package io.legado.app.help.http

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpHeaders
import io.legado.app.utils.JsURL
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.isRetryableNetworkError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class NativeHttpAndUrlFixTest {

    // ===== NetworkUtils.getAbsoluteURL & JsURL =====

    @Test
    fun getAbsoluteUrlDoesNotProduceDoubleSlashWithoutTrailingSlash() {
        assertEquals(
            "https://example.com/search.php?q=abc",
            NetworkUtils.getAbsoluteURL("https://example.com", "search.php?q=abc"),
        )
        assertEquals(
            "https://example.com/?page=2",
            NetworkUtils.getAbsoluteURL("https://example.com", "?page=2"),
        )
    }

    @Test
    fun getAbsoluteUrlMatchesJdkForQueryFragmentEmptyAndDotSegments() {
        // 与 JDK 21 java.net.URL(URL(base), spec) 逐条对齐
        assertEquals(
            "https://example.com/?page=2",
            NetworkUtils.getAbsoluteURL("https://example.com/search.php", "?page=2"),
        )
        assertEquals(
            "https://example.com/dir/?page=2",
            NetworkUtils.getAbsoluteURL("https://example.com/dir/search.php", "?page=2"),
        )
        assertEquals(
            "https://example.com/search.php#sec",
            NetworkUtils.getAbsoluteURL("https://example.com/search.php", "#sec"),
        )
        assertEquals(
            "https://example.com/search.php?a=1#sec",
            NetworkUtils.getAbsoluteURL("https://example.com/search.php?a=1", "#sec"),
        )
        assertEquals(
            "https://example.com/search.php?a=1",
            NetworkUtils.getAbsoluteURL("https://example.com/search.php?a=1", ""),
        )
        assertEquals(
            "https://example.com/a/d.html",
            NetworkUtils.getAbsoluteURL("https://example.com/a/b/c.html", "../d.html"),
        )
        assertEquals(
            "https://example.com/a/b/d.html",
            NetworkUtils.getAbsoluteURL("https://example.com/a/b/c.html", "./d.html"),
        )
        assertEquals(
            "https://example.com/../d.html",
            NetworkUtils.getAbsoluteURL("https://example.com/a/b/c", "../../../d.html"),
        )
        assertEquals(
            "https://user:pass@example.com/c.html",
            NetworkUtils.getAbsoluteURL("https://user:pass@example.com/a/b.html", "../c.html"),
        )
        assertEquals(
            "http://[::1]:8080/search.php",
            NetworkUtils.getAbsoluteURL("http://[::1]:8080", "search.php"),
        )
        assertEquals(
            "",
            NetworkUtils.getAbsoluteURL("https://example.com", "javascript:void(0)"),
        )
        assertEquals(
            "relative.html",
            NetworkUtils.getAbsoluteURL("data:text/html,hi", "relative.html"),
        )
    }

    @Test
    fun jsUrlParsesUserInfoAndIpv6Authority() {
        val withUser = JsURL("https://user:pass@example.com:8443/search?q=1")
        assertEquals("example.com", withUser.host)
        assertEquals("https://example.com:8443", withUser.origin)
        assertEquals("/search", withUser.pathname)
        assertEquals("1", withUser.searchParams?.get("q"))

        val ipv6WithPort = JsURL("http://[::1]:8080/api")
        assertEquals("[::1]", ipv6WithPort.host)
        assertEquals("http://[::1]:8080", ipv6WithPort.origin)
        assertEquals("/api", ipv6WithPort.pathname)

        val ipv6Bare = JsURL("https://[2001:db8::1]/books")
        assertEquals("[2001:db8::1]", ipv6Bare.host)
        assertEquals("https://[2001:db8::1]", ipv6Bare.origin)

        val userAndIpv6 = JsURL("http://u:p@[::1]:9000/x")
        assertEquals("[::1]", userAndIpv6.host)
        assertEquals("http://[::1]:9000", userAndIpv6.origin)

        val noPortUser = JsURL("https://user@example.com/list")
        assertEquals("example.com", noPortUser.host)
        assertEquals("https://example.com", noPortUser.origin)
    }

    // ===== String.toKmpRequestBody charset 编码 =====

    @Test
    fun stringToKmpRequestBodyRespectsContentTypeCharset() {
        val gbkBody = "斗破".toKmpRequestBody(
            "application/x-www-form-urlencoded; charset=GBK".toKmpMediaType()
        ) as NativeKmpRequestBody
        assertContentEquals(
            byteArrayOf(0xB6.toByte(), 0xB7.toByte(), 0xC6.toByte(), 0xC6.toByte()),
            gbkBody.bytes,
        )

        val quotedGbkBody = "中".toKmpRequestBody(
            "text/plain; charset=\"GB2312\"".toKmpMediaType()
        ) as NativeKmpRequestBody
        assertContentEquals(
            byteArrayOf(0xD6.toByte(), 0xD0.toByte()),
            quotedGbkBody.bytes,
        )

        val big5Body = "中".toKmpRequestBody(
            "application/x-www-form-urlencoded; charset=Big5".toKmpMediaType()
        ) as NativeKmpRequestBody
        assertContentEquals(
            byteArrayOf(0xA4.toByte(), 0xA4.toByte()),
            big5Body.bytes,
        )

        val utf8Default = "中".toKmpRequestBody(
            "application/json".toKmpMediaType()
        ) as NativeKmpRequestBody
        assertContentEquals("中".encodeToByteArray(), utf8Default.bytes)

        val unknownFallback = "中".toKmpRequestBody(
            "text/plain; charset=X-NO-SUCH-CHARSET".toKmpMediaType()
        ) as NativeKmpRequestBody
        assertContentEquals("中".encodeToByteArray(), unknownFallback.bytes)
    }

    // ===== Ktor unsafe header 过滤 =====

    @Test
    fun toKtorHttpRequestBuilderSkipsUnsafeHeadersCaseInsensitively() {
        val req = KmpRequestBuilder()
            .url("https://example.com/search")
            .addHeader("Transfer-Encoding", "chunked")
            .addHeader("transfer-encoding", "gzip")
            .addHeader("Upgrade", "websocket")
            .addHeader("UPGRADE", "h2c")
            .addHeader("User-Agent", "TestUA")
            .addHeader("Referer", "https://example.com/")
            .post("{\"k\":\"v\"}".toKmpRequestBody("application/json; charset=UTF-8".toKmpMediaType()))
            .build()

        val ktorReq = req.toKtorHttpRequestBuilder()
        assertFalse(ktorReq.headers.contains("Transfer-Encoding"))
        assertFalse(ktorReq.headers.contains("Upgrade"))
        assertEquals("TestUA", ktorReq.headers["User-Agent"])
        assertEquals("https://example.com/", ktorReq.headers["Referer"])
        assertEquals("application/json; charset=UTF-8", ktorReq.headers[HttpHeaders.ContentType])
    }

    // ===== 重定向 Location 规范化 =====

    @Test
    fun canonicalizeRedirectLocationHandlesNonAsciiSpacesBarePercentAndRelative() {
        assertEquals(
            "https://example.com/search?key=%E6%96%97%E7%A0%B4%20%E8%8B%8D%E7%A9%B9",
            canonicalizeRedirectLocation("https://example.com/go", "/search?key=斗破 苍穹"),
        )
        assertEquals(
            "https://example.com/50%25off",
            canonicalizeRedirectLocation("https://example.com/go", "/50%off"),
        )
        assertEquals(
            "https://cdn.example.com/%E4%B9%A6%E5%90%8D/1.html",
            canonicalizeRedirectLocation("https://example.com/go", "//cdn.example.com/书名/1.html"),
        )
        assertEquals(
            "https://example.com/a,b/search.php?key=%E6%96%97%E7%A0%B4",
            canonicalizeRedirectLocation("https://example.com/a,b/search.php", "?key=斗破"),
        )
        assertEquals(
            "https://example.com/book/%E6%96%97%E7%A0%B4.html",
            canonicalizeRedirectLocation("https://example.com/a/b/c.html", "../../book/斗破.html"),
        )
        assertEquals(
            "https://example.com/list.php#%E7%AB%A0%E8%8A%82",
            canonicalizeRedirectLocation("https://example.com/list.php", "#章节"),
        )
        assertNull(canonicalizeRedirectLocation("https://example.com/", ""))
        assertNull(canonicalizeRedirectLocation("https://example.com/", "javascript:alert(1)"))
    }

    // ===== 超时异常 cause 链识别 =====

    @Test
    fun isRetryableNetworkErrorInspectsCauseChainAndTimeoutCancellation() {
        val wrappedConnect = IOException("failed", ConnectTimeoutException("slow"))
        assertTrue(isRetryableNetworkError(wrappedConnect))

        val wrappedRequest = IOException("failed", HttpRequestTimeoutException("https://example.com", 1000L))
        assertTrue(isRetryableNetworkError(wrappedRequest))

        val timeoutCancel = runBlocking {
            runCatching {
                withTimeout(1.milliseconds) {
                    delay(50.milliseconds)
                }
            }.exceptionOrNull()!!
        }
        assertTrue(isRetryableNetworkError(timeoutCancel))
        assertTrue(isRetryableNetworkError(IOException("outer", timeoutCancel)))

        assertTrue(isRetryableNetworkError(IOException("Timed out waiting for 15000 ms")))
        assertFalse(isRetryableNetworkError(CancellationException("user cancelled")))
        assertFalse(isRetryableNetworkError(IOException("HTTP 404", IllegalStateException("bad"))))
    }

    // ===== callTimeout(Duration.ZERO) 语义与 KtorClient 复用 =====

    @Test
    fun clientBuilderPreservesZeroCallTimeoutAndPoolsKtorClients() {
        val defaultClient = KmpHttpClientBuilder().build()
        assertEquals(15_000L, defaultClient.callTimeoutMillis)
        assertEquals(15_000L, defaultClient.readTimeoutMillis)

        val unlimitedJsoupLike = defaultClient.newBuilder()
            .readTimeout(30.seconds)
            .callTimeout(Duration.ZERO)
            .build()
        assertEquals(0L, unlimitedJsoupLike.callTimeoutMillis)
        assertEquals(30_000L, unlimitedJsoupLike.readTimeoutMillis)
        assertSame(defaultClient.ktorClient, unlimitedJsoupLike.ktorClient)

        val noRedirect1 = defaultClient.newBuilder()
            .followRedirects(false)
            .readTimeout(20.seconds)
            .build()
        val noRedirect2 = defaultClient.newBuilder()
            .followRedirects(false)
            .readTimeout(40.seconds)
            .callTimeout(Duration.ZERO)
            .build()
        assertNotSame(defaultClient.ktorClient, noRedirect1.ktorClient)
        assertSame(noRedirect1.ktorClient, noRedirect2.ktorClient)
        assertEquals(0L, noRedirect2.callTimeoutMillis)
        assertEquals(40_000L, noRedirect2.readTimeoutMillis)
    }
}
