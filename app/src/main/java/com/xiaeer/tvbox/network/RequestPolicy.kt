package com.xiaeer.tvbox.network

import com.xiaeer.tvbox.parser.SourceRule
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import java.net.ProtocolException

internal data class HttpOrigin(val scheme: String, val host: String, val port: Int)

internal val HttpUrl.origin: HttpOrigin
    get() = HttpOrigin(scheme, host, port)

/** 封面、视频及 HLS 分片都可能由独立的 CDN 提供，不能复制接口鉴权头。 */
internal object MediaHeaders {
    private val names = setOf("User-Agent", "Referer", "Origin")

    fun accepts(name: String, value: String): Boolean {
        if (names.none { it.equals(name, ignoreCase = true) }) return false
        if (value.any { it != '\t' && it !in ' '..'~' } || '{' in value || '}' in value) return false
        if (name.equals("User-Agent", true)) return true
        // 媒体头可能到达其他 CDN，不能携带 URL 凭据、查询或片段。
        val url = value.toHttpUrlOrNull() ?: return false
        return url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null &&
            (!name.equals("Origin", true) || url.encodedPath == "/")
    }

    fun forPlayback(rule: SourceRule): Map<String, String> =
        filter(rule.play?.headers ?: rule.headers)

    fun filter(headers: Map<String, String>): Map<String, String> =
        headers.filter { (name, value) -> accepts(name, value) }
}

internal class RequestRejectedException(message: String) : ProtocolException(message)

internal fun isCredentialHeader(name: String): Boolean = when (val key = name.lowercase()) {
    "cookie", "cookie2", "set-cookie", "set-cookie2", "authorization", "proxy-authorization",
    "authentication-info", "proxy-authentication-info" -> true
    else -> "token" in key || "api-key" in key || "apikey" in key || "api_key" in key
}

/** 首次发出请求前检查目标。重定向需在 OkHttp 选择下一条连接前再次检查。 */
internal class TransportPolicy(private val allowHttpHost: (String) -> Boolean) : Interceptor {
    fun checkUrl(url: HttpUrl) {
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw RequestRejectedException("地址不能包含用户名或密码")
        }
        if (!url.isHttps && !allowHttpHost(url.host)) {
            throw RequestRejectedException("该地址未获准使用明文 HTTP，请使用 HTTPS")
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        checkUrl(request.url)
        if (!request.url.isHttps && request.headers.names().any(::isCredentialHeader)) {
            throw RequestRejectedException("禁止通过明文 HTTP 发送认证头")
        }
        return chain.proceed(request)
    }

    fun redirects(api: Boolean) = Interceptor { chain ->
        val response = chain.proceed(chain.request())
        if (!response.isRedirect) return@Interceptor response
        val from = response.request.url
        val location = response.header("Location") ?: return@Interceptor response
        val to = from.resolve(location) ?: return@Interceptor response
        try {
            if (from.isHttps && !to.isHttps) throw RequestRejectedException("禁止 HTTPS 降级重定向")
            if (api && from.origin != to.origin) throw RequestRejectedException("禁止接口跨源重定向")
            checkUrl(to)
            response
        } catch (e: RequestRejectedException) {
            response.close()
            throw e
        }
    }
}
