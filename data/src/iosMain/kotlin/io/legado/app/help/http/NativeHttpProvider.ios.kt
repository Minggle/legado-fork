@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package io.legado.app.help.http

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.http
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.setHTTPShouldHandleCookies
import kotlin.io.encoding.Base64

/**
 * iOS actual: Ktor Darwin engine (两端仅引擎工厂不同, 共享实现在 KmpHttpTypes.native.kt)。
 * 代理为纯 URL, 账号密码经请求级 Proxy-Authorization (Darwin 连接代理字典不带凭证)。
 */
internal actual fun buildNativeProxyClient(
    host: String,
    port: Int,
    username: String?,
    password: String?,
): KmpHttpClient = KmpHttpClientBuilder()
    .proxy(host, port, username, password)
    .build()

internal actual fun nativeKtorHttpClient(
    proxyHost: String?,
    proxyPort: Int,
    proxyUsername: String?,
    proxyPassword: String?,
    clientConfig: HttpClientConfig<*>.() -> Unit,
): Pair<HttpClient, String?> {
    val client = HttpClient(Darwin) {
        clientConfig()
        engine {
            // 禁用系统共享 Cookie 存储与 URLCache, 保证仅走 SharedCookieStore / callCookies,
            // 避免未启用 CookieJar 的请求泄露 Cookie 或残留已清除的 cf_clearance
            configureSession {
                setHTTPShouldSetCookies(false)
                setHTTPCookieStorage(null)
                setURLCache(null)
                setRequestCachePolicy(NSURLRequestReloadIgnoringLocalCacheData)
            }
            configureRequest {
                setHTTPShouldHandleCookies(false)
            }
            proxyHost?.let { proxy = ProxyBuilder.http("http://$it:$proxyPort") }
        }
    }
    val proxyAuthHeader = if (!proxyUsername.isNullOrEmpty() && !proxyPassword.isNullOrEmpty()) {
        "Basic " + Base64.encode("$proxyUsername:$proxyPassword".encodeToByteArray())
    } else {
        null
    }
    return client to proxyAuthHeader
}
