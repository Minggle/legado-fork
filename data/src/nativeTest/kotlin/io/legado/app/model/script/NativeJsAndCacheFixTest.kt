package io.legado.app.model.script

import io.legado.app.data.entities.BaseSource
import io.legado.app.help.crypto.AsymmetricCrypto
import io.legado.app.help.crypto.Sign
import io.legado.app.help.http.StrResponse
import io.legado.app.help.image.ImageOps
import io.legado.app.help.image.ImageRef
import io.legado.app.help.source.SourceCacheProvider
import io.legado.app.help.source.SourceCacheProviders
import io.legado.app.help.source.SourceDebugLogger
import io.legado.app.help.source.SourceDebugLoggers
import io.legado.app.utils.InputStream
import io.legado.app.utils.JsURL
import io.legado.app.utils.URL
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.jsoup.Connection
import org.jsoup.nodes.Document

/**
 * Native QuickJS 桥接 / 线程栈检查 / 微任务泵送回归测试。
 *
 * 注: NativeSourceCacheProvider 位于 :core 模块 (当前未配置 nativeTest 源集),
 * 其并发锁 / TTL / SHA-256 文件名行为需在 :core 开启 nativeTest 后补测。
 */
class NativeJsAndCacheFixTest {

    @BeforeTest
    fun setUp() {
        registerNativeJsEngines(JsBindingInjector.imageOpsOrNull ?: NoopImageOps)
    }

    @Test
    fun strResponseAndJsUrlAndConnectionResponseInjectedIntoBindings() {
        val strResp = StrResponse("https://example.com/search?k=1", "<html>ok</html>")
        val jsUrl = JsURL("https://example.com/books/42?p=2")
        val connResp = FakeConnectionResponse(
            urlStr = "https://example.com/api",
            bodyText = "pong",
            headerMap = linkedMapOf("Content-Type" to "text/plain", "X-Test" to "ok"),
            multiHeaderMap = linkedMapOf(
                "Content-Type" to listOf("text/plain"),
                "X-Test" to listOf("ok"),
                "Set-Cookie" to listOf("a=1", "b=2"),
            ),
        )
        val scope = NativeJsEngine.getRuntimeScope(JsBindings()) as NativeJsScope
        try {
            // 模拟 WebBook.checkLogin 的 loginCheckJs 路径: result 为 StrResponse
            val bindings = buildScriptBindings {
                it["result"] = strResp
                it["u"] = jsUrl
                it["resp"] = connResp
            }
            val body = NativeJsEngine.evalInSubScope("result.body()", scope, bindings, null)
            assertEquals("<html>ok</html>", body)
            val returned = NativeJsEngine.evalInSubScope("result", scope, bindings, null)
            assertSame(strResp, returned)
            assertEquals(
                "example.com/books/42",
                NativeJsEngine.evalInSubScope("u.host + u.pathname", scope, bindings, null),
            )
            assertEquals(
                "ok",
                NativeJsEngine.evalInSubScope("resp.headers()['X-Test']", scope, bindings, null),
            )
            assertEquals(
                2,
                NativeJsEngine.evalInSubScope("resp.headers().size()", scope, bindings, null),
            )
            assertEquals(
                listOf("a=1", "b=2"),
                NativeJsEngine.evalInSubScope("resp.headers('Set-Cookie')", scope, bindings, null),
            )
            assertEquals(
                emptyList<Any?>(),
                NativeJsEngine.evalInSubScope("resp.headers(123)", scope, bindings, null),
            )
        } finally {
            scope.close()
        }
    }

    @Test
    fun missingBridgeMethodsEncodeUriStrToBytesToUrlAndLogWork() {
        val source = TestBaseSource()
        val prevLogger = SourceDebugLoggers.impl
        val logs = mutableListOf<String>()
        SourceDebugLoggers.impl = object : SourceDebugLogger {
            override fun log(key: String, msg: String, print: Boolean, state: Int, showTime: Boolean) {
                logs.add("$key:$msg")
            }
        }
        val scope = NativeJsEngine.getRuntimeScope(JsBindings()) as NativeJsScope
        try {
            val bindings = buildScriptBindings { it["java"] = source }
            val encUtf8 = NativeJsEngine.evalInSubScope(
                "java.encodeURI('中')", scope, bindings, null
            ) as? String
            assertEquals("%E4%B8%AD", encUtf8)
            val encGbk = NativeJsEngine.evalInSubScope(
                "java.encodeURI('中', 'GBK')", scope, bindings, null
            ) as? String
            assertEquals("%D6%D0", encGbk)
            val gbkBytes = NativeJsEngine.evalInSubScope(
                "java.strToBytes('中', 'GBK')", scope, bindings, null
            ) as? List<*>
            assertEquals(listOf(-42, -48), gbkBytes)
            assertEquals(
                "example.com/book/1",
                NativeJsEngine.evalInSubScope(
                    "var u = java.toURL('/book/1', 'https://example.com/'); u ? (u.host + u.pathname) : null;",
                    scope, bindings, null
                ),
            )
            val logged = NativeJsEngine.evalInSubScope(
                "java.log('hello-debug')", scope, bindings, null
            )
            assertEquals("hello-debug", logged)
            assertTrue(logs.any { it.contains("hello-debug") })
        } finally {
            SourceDebugLoggers.impl = prevLogger
            scope.close()
        }
    }

    @Test
    fun baseSourcePutGetEvalJsAndCacheMemoryObjectsWork() {
        val prevCache = SourceCacheProviders.impl
        val fakeCache = FakeSourceCacheProvider()
        SourceCacheProviders.impl = fakeCache
        val source = TestBaseSource()
        val scope = NativeJsEngine.getRuntimeScope(JsBindings()) as NativeJsScope
        try {
            val bindings = buildScriptBindings {
                it["source"] = source
                it["java"] = source
                it["cache"] = fakeCache
            }
            assertEquals(
                "saved",
                NativeJsEngine.evalInSubScope(
                    "source.put('tok', 'saved'); source.get('tok');", scope, bindings, null
                ),
            )
            assertEquals("saved", fakeCache.disk["v_${source.getKey()}_tok"])
            assertEquals(
                "v2",
                NativeJsEngine.evalInSubScope(
                    "java.getSource().put('k2', 'v2'); java.getSource().get('k2');",
                    scope, bindings, null
                ),
            )
            assertEquals(
                42,
                NativeJsEngine.evalInSubScope("source.evalJS('1 + 41')", scope, bindings, null),
            )
            val objOut = NativeJsEngine.evalInSubScope(
                "cache.putMemory('obj', {a: 1, b: [2, 3]}); cache.getFromMemory('obj');",
                scope, bindings, null
            ) as? Map<*, *>
            assertNotNull(objOut)
            assertEquals(1, objOut["a"])
            assertEquals(listOf(2, 3), objOut["b"])
            assertTrue(fakeCache.memory["obj"] is Map<*, *>)
        } finally {
            SourceCacheProviders.impl = prevCache
            scope.close()
        }
    }

    @Test
    fun uint8ArrayRoundTripAndDigestAndAsymmetricByteKeysWork() {
        val fakeCache = FakeSourceCacheProvider()
        val fakeAsym = FakeAsymmetricCrypto()
        val fakeSign = FakeSign()
        val utf8Bytes = "你好".encodeToByteArray()
        val emptyBytes = ByteArray(0)
        val expectedHash = io.legado.app.help.JsCryptoProviderNative.digestHex(utf8Bytes, "SHA-256")
        val source = TestBaseSource()
        val scope = NativeJsEngine.getRuntimeScope(JsBindings()) as NativeJsScope
        try {
            val bindings = buildScriptBindings {
                it["java"] = source
                it["cache"] = fakeCache
                it["result"] = utf8Bytes
                it["emptyBytes"] = emptyBytes
                it["asym"] = fakeAsym
                it["sign"] = fakeSign
            }
            assertEquals(
                expectedHash,
                NativeJsEngine.evalInSubScope(
                    "java.digestHex(result, 'SHA-256')", scope, bindings, null
                ),
            )
            assertEquals(
                expectedHash,
                NativeJsEngine.evalInSubScope(
                    "java.digestHex(Array.from(result), 'SHA-256')", scope, bindings, null
                ),
            )
            assertEquals(
                "你好",
                NativeJsEngine.evalInSubScope(
                    "java.bytesToStr(result, 'UTF-8')", scope, bindings, null
                ),
            )
            val roundTrip = NativeJsEngine.evalInSubScope(
                "cache.putMemory('raw', result); cache.getFromMemory('raw');",
                scope, bindings, null
            ) as? ByteArray
            assertNotNull(roundTrip)
            assertContentEquals(utf8Bytes, roundTrip)
            assertTrue(fakeCache.memory["raw"] is ByteArray)
            val emptyOut = NativeJsEngine.evalInSubScope(
                "emptyBytes", scope, bindings, null
            ) as? ByteArray
            assertNotNull(emptyOut)
            assertEquals(0, emptyOut.size)

            NativeJsEngine.evalInSubScope(
                "asym.setPrivateKey(result); asym.setPublicKey([1, 2, 3]); " +
                    "sign.setPrivateKey(result); sign.setPublicKey([4, 5, 6]);",
                scope, bindings, null
            )
            assertContentEquals(utf8Bytes, fakeAsym.privateKey)
            assertContentEquals(byteArrayOf(1, 2, 3), fakeAsym.publicKey)
            assertContentEquals(utf8Bytes, fakeSign.privateKey)
            assertContentEquals(byteArrayOf(4, 5, 6), fakeSign.publicKey)
        } finally {
            scope.close()
        }
    }

    @OptIn(ObsoleteWorkersApi::class)
    @Test
    fun crossThreadEvalAndBytecodeUpdateStackTop() {
        val scope = NativeJsEngine.getRuntimeScope(JsBindings()) as NativeJsScope
        val compiled = NativeJsEngine.compile("function sum(n){return n<=0?0:n+sum(n-1);} sum(50);")
        val worker = Worker.start()
        try {
            val result = worker.execute(TransferMode.SAFE, { scope to compiled }) { (s, c) ->
                val evalRes = NativeJsEngine.eval(
                    "function f(n){return n<=0?0:n+f(n-1);} f(50);", s, null
                )
                val subRes = NativeJsEngine.evalInSubScope(
                    "function g(n){return n<=0?0:n+g(n-1);} g(50);", s, JsBindings(), null
                )
                val bcRes = c.eval(s, null)
                listOf(evalRes, subRes, bcRes)
            }.result
            assertEquals(listOf(1275, 1275, 1275), result)
        } finally {
            worker.requestTermination().result
            scope.close()
        }
    }

    @Test
    fun promiseMicrotasksArePumpedOnTopLevelEval() {
        val scope = NativeJsEngine.getRuntimeScope(JsBindings()) as NativeJsScope
        try {
            val obj = NativeJsEngine.evalInSubScope(
                "var out = {v: 0}; Promise.resolve(42).then(function(x){ out.v = x; }); out;",
                scope, JsBindings(), null
            ) as? Map<*, *>
            assertNotNull(obj)
            assertEquals(42, obj["v"])

            val err = assertFailsWith<NativeScriptException> {
                NativeJsEngine.evalInSubScope(
                    "Promise.resolve().then(function(){ throw new Error('microtask-boom'); });",
                    scope, JsBindings(), null
                )
            }
            assertTrue(err.message.orEmpty().contains("microtask-boom"))
        } finally {
            scope.close()
        }
    }

    private class TestBaseSource : BaseSource {
        override var concurrentRate: String? = null
        override var loginUrl: String? = null
        override var loginUi: String? = null
        override var header: String? = null
        override var enabledCookieJar: Boolean? = null
        override var enableDangerousApi: Boolean? = null
        override var jsLib: String? = null
        override fun getTag(): String = "TestSource"
        override fun getKey(): String = "https://example.com"
        override fun getSourceType(): Int = 0
    }

    private class FakeSourceCacheProvider : SourceCacheProvider {
        val disk = HashMap<String, String>()
        val memory = HashMap<String, Any>()
        override fun get(key: String): String? = disk[key]
        override fun put(key: String, value: String) {
            disk[key] = value
        }
        override fun delete(key: String) {
            disk.remove(key)
        }
        override fun getFromMemory(key: String): Any? = memory[key]
        override fun putMemory(key: String, value: Any) {
            memory[key] = value
        }
        override fun deleteMemory(key: String) {
            memory.remove(key)
        }
    }

    private class FakeAsymmetricCrypto : AsymmetricCrypto {
        var privateKey: ByteArray? = null
        var publicKey: ByteArray? = null
        override fun setPrivateKey(key: ByteArray): AsymmetricCrypto = apply { privateKey = key }
        override fun setPrivateKey(key: String): AsymmetricCrypto = apply { privateKey = key.encodeToByteArray() }
        override fun setPublicKey(key: ByteArray): AsymmetricCrypto = apply { publicKey = key }
        override fun setPublicKey(key: String): AsymmetricCrypto = apply { publicKey = key.encodeToByteArray() }
        override fun decrypt(data: Any, usePublicKey: Boolean?): ByteArray = ByteArray(0)
        override fun decryptStr(data: Any, usePublicKey: Boolean?): String = ""
        override fun encrypt(data: Any, usePublicKey: Boolean?): ByteArray = ByteArray(0)
        override fun encryptHex(data: Any, usePublicKey: Boolean?): String = ""
        override fun encryptBase64(data: Any, usePublicKey: Boolean?): String = ""
    }

    private class FakeSign : Sign {
        var privateKey: ByteArray? = null
        var publicKey: ByteArray? = null
        override fun setPrivateKey(key: ByteArray): Sign = apply { privateKey = key }
        override fun setPrivateKey(key: String): Sign = apply { privateKey = key.encodeToByteArray() }
        override fun setPublicKey(key: ByteArray): Sign = apply { publicKey = key }
        override fun setPublicKey(key: String): Sign = apply { publicKey = key.encodeToByteArray() }
    }

    private class FakeConnectionResponse(
        private val urlStr: String,
        private val bodyText: String,
        private val headerMap: Map<String, String>,
        private val multiHeaderMap: Map<String, List<String>>,
    ) : Connection.Response {
        override fun statusCode(): Int = 200
        override fun statusMessage(): String = "OK"
        override fun charset(): String? = "UTF-8"
        override fun charset(charset: String?): Connection.Response = this
        override fun contentType(): String? = headerMap["Content-Type"]
        override fun parse(): Document = error("unused")
        override fun body(): String = bodyText
        override fun bodyAsBytes(): ByteArray = bodyText.encodeToByteArray()
        override fun readFully(): Connection.Response = this
        override fun bufferUp(): Connection.Response = this
        override fun bodyStream(): InputStream = error("unused")
        override fun url(): URL? = URL(urlStr)
        override fun url(url: URL): Connection.Response = this
        override fun url(url: String): Connection.Response = this
        override fun method(): Connection.Method = Connection.Method.GET
        override fun header(name: String): String? = headerMap[name]
        override fun headers(name: String): List<String> = multiHeaderMap[name].orEmpty()
        override fun header(name: String, value: String?): Connection.Response = this
        override fun addHeader(name: String, value: String?): Connection.Response = this
        override fun hasHeader(name: String): Boolean = headerMap.containsKey(name)
        override fun hasHeaderWithValue(name: String, value: String): Boolean =
            multiHeaderMap[name].orEmpty().any { it.equals(value, ignoreCase = true) }
        override fun removeHeader(name: String): Connection.Response = this
        override fun headers(): Map<String, String> = headerMap
        override fun multiHeaders(): Map<String, List<String>> = multiHeaderMap
        override fun cookie(name: String): String? = null
        override fun cookie(name: String, value: String): Connection.Response = this
        override fun hasCookie(name: String): Boolean = false
        override fun removeCookie(name: String): Connection.Response = this
        override fun cookies(): Map<String, String> = emptyMap()
    }

    private object NoopImageOps : ImageOps {
        override fun decode(bytes: ByteArray): ImageRef = error("unused")
        override fun decode(base64: String): ImageRef = error("unused")
        override fun encode(img: ImageRef, format: String, quality: Int): ByteArray = error("unused")
        override fun split(img: ImageRef, rows: Int, cols: Int): List<ImageRef> = error("unused")
        override fun stitch(imgs: List<ImageRef>, direction: String): ImageRef = error("unused")
        override fun crop(img: ImageRef, x: Int, y: Int, w: Int, h: Int): ImageRef = error("unused")
        override fun rotate(img: ImageRef, deg: Int): ImageRef = error("unused")
        override fun flip(img: ImageRef, direction: String): ImageRef = error("unused")
        override fun size(img: ImageRef): Map<String, Int> = error("unused")
    }
}
