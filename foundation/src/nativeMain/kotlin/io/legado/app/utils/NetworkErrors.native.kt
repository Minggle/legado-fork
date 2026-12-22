package io.legado.app.utils

/**
 * Native (iOS / 鸿蒙) 侧网络超时/连接错误判断。
 *
 * nativeMain 无 ktor-client 依赖 (仅 iosMain 有), 故按类名匹配 Ktor 的
 * HttpRequestTimeoutException / ConnectTimeoutException / SocketTimeoutException,
 * 并对含 timeout/connect 关键字的 IO 异常兜底。
 */
actual fun isRetryableNetworkError(e: Throwable): Boolean {
    var cur: Throwable? = e
    var depth = 0
    while (cur != null && depth++ < 8) {
        val name = cur::class.qualifiedName ?: cur::class.simpleName ?: ""
        if (name.endsWith("HttpRequestTimeoutException") ||
            name.endsWith("ConnectTimeoutException") ||
            name.endsWith("SocketTimeoutException") ||
            name.endsWith("TimeoutCancellationException") ||
            name.endsWith("ConnectException")
        ) {
            return true
        }
        val message = cur.message?.lowercase()
        if (message != null && (
                message.contains("timeout") ||
                    message.contains("timed out") ||
                    message.contains("connection refused")
                )
        ) {
            return true
        }
        cur = cur.cause
    }
    return false
}
