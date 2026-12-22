package io.legado.app.help

import io.legado.app.help.file.AppFilesDirs
import io.legado.app.help.source.SourceCacheProvider
import io.legado.app.help.source.SourceCacheProviders
import io.legado.app.utils.File
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import okio.IOException

/**
 * nativeMain: [SourceCacheProvider] 的 iOS / 鸿蒙 两端共用真实实现
 * (基于 kotlin.io.File + AppFilesDirs.filesDir)。
 *
 * 两端实现逻辑一致, 仅文件 API 不同 (iOS 原用 NSFileManager + NSData, 鸿蒙用 kotlin.io.File),
 * 统一用 [kotlin.io.File] (Kotlin/Native iOS/ohos target 标准库均支持, 基于 POSIX fs,
 * 行为与 JVM java.io.File 等价), 下沉到 nativeMain 共用。
 *
 * # 背景
 * app 端 [CacheManager] 持久化到 appDb.cacheDao (Room) + 内存 LruCache, 依赖 Android
 * Room + appCtx, 无法跨平台。desktop 端简化为 in-memory Map (进程退出即丢失)。
 * iOS/鸿蒙端用 kotlin.io.File 把缓存落到 `{AppFilesDirs.filesDir}/cache_manager/` 目录下
 * (与各端 BookStorage 用 `{filesDir}/book_cache/` 同源), 进程重启后缓存仍在,
 * 让 BaseSource.getLoginHeader/putLoginHeader/getLoginInfo/putLoginInfo/setVariable/
 * getVariable 等持久层调用在 iOS/鸿蒙端可用。
 *
 * # 设计
 * - 持久层 (get/put/delete): 每个 key 一个文件, 落在
 *   `{AppFilesDirs.filesDir}/cache_manager/` 目录下
 * - 内存层 (getFromMemory/putMemory/deleteMemory): in-memory HashMap (对应
 *   app 端 CacheManager.putMemory 的 LruCache 内存缓存语义, 进程退出即丢失,
 *   与 desktop DesktopSourceCacheProvider 一致)
 * - asBinding: 返回自身 (与 desktop 一致, 供 JS bindings["cache"] 绑定调用)
 *
 * # 文件名映射
 * key 可能含 `:`/`/` 等非 POSIX 文件名字符或超长 URL (如 `v_https://...`),
 * 用 [resolvePath] 计算 SHA-256 哈希 (`k_<64位hex>`), 彻底消除冲突与超 255 字节上限问题。
 *
 * # 与 desktop [io.legado.desktop.help.source.DesktopSourceCacheProvider] 区别
 * - desktop 持久层也用 in-memory Map (进程退出丢失), native 持久层用文件 (重启仍在)
 * - 内存层两端一致 (均 in-memory Map)
 *
 * 注册入口 (iOS/鸿蒙共用): [registerNativeSourceCacheProvider]
 *
 * 前置依赖: 各端 [registerIosAppFilesDir] / [registerOhosAppFilesDir] 需先注册
 * (本文件持久化目录从 [AppFilesDirs.get].filesDir 派生)。
 *
 * 模式参考 [io.legado.app.help.book.BookStorage] / desktop `DesktopSourceCacheProvider` /
 * app 端 `JsEnginesAndroid` 中的 SourceCacheProvider 桥接。
 */
class NativeSourceCacheProvider : SourceCacheProvider {

    /**
     * 持久化根目录: `{AppFilesDirs.filesDir}/cache_manager/`。
     *
     * 启动时确保目录存在 (mkdirs 失败静默, 后续真实 I/O 时再报错更易定位;
     * 与各端 BookStorage saveText 父目录创建行为对齐), 并在此清点回收整份写入被强杀留下的
     * 孤儿临时件: 本 provider 没有 LRU 与目录清点, 不回收它们就永久占空间。
     */
    private val cacheRoot: String = run {
        val filesDir = AppFilesDirs.get().filesDir
        val root = if (filesDir.endsWith("/")) "${filesDir}cache_manager" else "$filesDir/cache_manager"
        File(root).mkdirs()
        // 本 provider 无 LRU: 启动清点里回收整份写入被强杀留下的孤儿临时件 (不回收就永久占空间)
        deleteOrphanAtomicWriteTempFiles(root)
        root
    }

    /**
     * 内存层缓存 (对应 app 端 CacheManager.putMemory 的 LruCache 语义), 由 [memoryLock] 保护并发访问。
     */
    private val memoryLock = SynchronizedObject()
    private val memoryStore: HashMap<String, Any> = HashMap()

    /** 持久层文件读写锁 (保护过期删除与原子写入之间的并发竞态)。 */
    private val fileLock = SynchronizedObject()

    // ---- 持久层 (文件) ----

    override fun get(key: String): String? = synchronized(fileLock) {
        val file = File(resolvePath(key))
        if (!file.exists()) return null
        val bytes = file.readBytes()
        if (bytes.isEmpty()) return null
        val raw = bytes.decodeToString()
        if (raw.startsWith(TTL_PREFIX)) {
            val nl = raw.indexOf('\n', startIndex = TTL_PREFIX.length)
            if (nl < 0) {
                file.delete()
                return null
            }
            val deadline = raw.substring(TTL_PREFIX.length, nl).toLongOrNull()
            if (deadline == null || (deadline > 0L && systemCurrentTimeMillis() > deadline)) {
                file.delete()
                return null
            }
            return raw.substring(nl + 1)
        }
        return raw
    }

    override fun put(key: String, value: String) {
        writePersistent(key, value)
    }

    override fun put(key: String, value: String, saveTime: Int) {
        if (saveTime <= 0) {
            writePersistent(key, value)
            return
        }
        val deadline = systemCurrentTimeMillis() + saveTime.toLong() * 1000L
        writePersistent(key, "$TTL_PREFIX$deadline\n$value")
    }

    private fun writePersistent(key: String, payload: String) = synchronized(fileLock) {
        // 整份落盘 (同目录临时件 + 改名就位): 登录头/用户信息/书源变量按同一路径整读,
        // 直接覆盖写会在写完之前把条目截断, 读方会把半截内容当成已保存的值。
        // 落盘失败如实上抛: 调用方 (如 BaseSource.putLoginInfo) 靠它判定保存失败
        val path = resolvePath(key)
        if (!writeTextAtomically(path, payload)) {
            throw IOException("写入书源缓存失败: $path")
        }
    }

    override fun delete(key: String) = synchronized(fileLock) {
        val file = File(resolvePath(key))
        if (file.exists()) {
            file.delete()
        }
    }

    // ---- 内存层 (in-memory Map, 线程安全) ----

    override fun getFromMemory(key: String): Any? = synchronized(memoryLock) {
        memoryStore[key]
    }

    override fun putMemory(key: String, value: Any) {
        synchronized(memoryLock) {
            memoryStore[key] = value
        }
    }

    override fun deleteMemory(key: String) {
        synchronized(memoryLock) {
            memoryStore.remove(key)
        }
    }

    override fun clearMemoryByPrefixes(prefixes: List<String>) {
        if (prefixes.isEmpty()) return
        synchronized(memoryLock) {
            val toRemove = memoryStore.keys.filter { key -> prefixes.any { key.startsWith(it) } }
            for (key in toRemove) {
                memoryStore.remove(key)
            }
        }
    }

    // ---- JS 绑定 ----

    /**
     * 返回自身供 JS bindings["cache"] 绑定 (与 desktop DesktopSourceCacheProvider.asBinding 一致)。
     *
     * app 端 [CacheManager] 是 @JsApi 注解对象, JS 调用走 BaseSourceJsDispatcher 分派表;
     * iOS/鸿蒙/desktop 端无 @JsApi 注解处理, asBinding 返回自身让 JS 调用经反射 fallback
     * 调用 SourceCacheProvider 接口方法 (调用方 runCatching 兜底, 行为可控)。
     */
    override fun asBinding(): Any = this

    // ---- 工具 ----

    /**
     * 解析 key 对应的缓存文件路径: `{cacheRoot}/k_{sha256Hex}`。
     *
     * 用 SHA-256 哈希 (66 字节 ASCII) 彻底消除字符替换冲突与超长 key 触发 POSIX/APFS
     * 255 字节文件名上限导致的 IOException。
     */
    private fun resolvePath(key: String): String {
        return "$cacheRoot/k_${JsExtensionsPlatform.sha256Hex(key.encodeToByteArray())}"
    }

    private companion object {
        /** 带过期时间条目的内容前缀 (仅 saveTime > 0 时写入, 与无 TTL 原始文本零混淆)。 */
        const val TTL_PREFIX = "\u0000LEGADO_TTL:"
    }
}

/**
 * 注册 [NativeSourceCacheProvider] 到 [SourceCacheProviders] (iOS/鸿蒙共用)。
 *
 * 前置依赖: [AppFilesDirs] 已注册 (持久化目录从 AppFilesDirs.get().filesDir 派生)。
 */
fun registerNativeSourceCacheProvider() {
    SourceCacheProviders.impl = NativeSourceCacheProvider()
}
