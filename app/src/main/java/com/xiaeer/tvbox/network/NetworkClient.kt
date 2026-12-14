package com.xiaeer.tvbox.network

import com.xiaeer.tvbox.parser.RequestSpec
import com.xiaeer.tvbox.parser.ResolvedRequest
import com.xiaeer.tvbox.parser.RuleRequestBuilder
import com.xiaeer.tvbox.parser.ServerTimeSync
import com.xiaeer.tvbox.parser.SourceRule
import com.xiaeer.tvbox.parser.ScriptBudget
import com.xiaeer.tvbox.parser.ScriptEvaluationException
import com.xiaeer.tvbox.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class ProxyConfig(val type: String = "none", val host: String = "", val port: Int = 0) {
    fun isValid(): Boolean {
        if (type == "none") return host.isEmpty() && port == 0
        if (type != "http" && type != "socks") return false
        if (port !in 1..65535 || host.isBlank() || host.length > 253) return false
        return runCatching { HttpUrl.Builder().host(host) }.isSuccess
    }

    internal fun toProxy(): Proxy {
        require(isValid()) { "代理地址或端口无效" }
        if (type == "none") return Proxy.NO_PROXY
        val proxyType = if (type == "socks") Proxy.Type.SOCKS else Proxy.Type.HTTP
        val normalizedHost = HttpUrl.Builder().scheme("http").host(host).build().host
        return Proxy(proxyType, InetSocketAddress.createUnresolved(normalizedHost, port))
    }
}

class NetworkClient(
    initialProxy: ProxyConfig = ProxyConfig(),
    allowHttpHost: (String) -> Boolean = { it == "127.0.0.1" }
) {
    private val transport = TransportPolicy(allowHttpHost)

    companion object {
        internal const val API_MAX_BYTES = 4L * 1024 * 1024
        internal const val SCRIPT_MAX_BYTES = 512L * 1024
    }

    data class NetworkResponse(
        val code: Int,
        val body: String,
        val headers: Map<String, String> = emptyMap(),
        val errorMessage: String? = null
    ) {
        val isSuccessful: Boolean get() = code in 200..299 && errorMessage == null
    }

    data class TestResult(val success: Boolean, val message: String)

    private data class Clients(
        val config: ProxyConfig,
        val api: OkHttpClient,
        val media: OkHttpClient
    )

    // 共享连接池和调度器。切换路由只影响后续新请求，旧请求可正常收尾。
    private val base = OkHttpClient.Builder()
        .addInterceptor(transport)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile private var clients = buildClients(initialProxy)

    private fun buildClients(config: ProxyConfig): Clients {
        val builder = base.newBuilder()
        if (config.isValid()) {
            builder.proxy(config.toProxy())
        } else {
            // 恢复到损坏的偏好时仍可进入设置修复，避免意外直连。
            builder.addInterceptor { throw IOException("代理配置无效，请重新设置或清除代理") }
        }
        val shared = builder.build()
        val api = shared.newBuilder()
            .callTimeout(30, TimeUnit.SECONDS)
            .addNetworkInterceptor(transport.redirects(api = true))
            .build()
        val media = shared.newBuilder()
            .eventListenerFactory { call ->
                call.request().tag(SourceSession::class.java)?.mediaListener() ?: EventListener.NONE
            }
            .addInterceptor { chain ->
                val session = chain.request().tag(SourceSession::class.java)
                if (session?.active != true) throw IOException("来源已停用或不存在")
                chain.proceed(chain.request())
            }
            .addNetworkInterceptor(transport.redirects(api = false))
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val session = chain.call().request().tag(SourceSession::class.java)
                if (session?.active != true) throw IOException("来源已停用或不存在")
                if (request.tag(ImageHeaderRegistry::class.java) == null) {
                    return@addNetworkInterceptor chain.proceed(request)
                }
                // 每一跳都重新匹配来源，接口凭据及其他源的图片头不能随重定向转发。
                val image = request.newBuilder()
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36")
                session.images.headersFor(request.url).forEach { (name, value) -> image.header(name, value) }
                chain.proceed(image.build())
            }
            .build()
        return Clients(config, api, media)
    }

    internal fun checkRuleAddresses(rule: SourceRule) {
        val urls = listOfNotNull(
            rule.baseUrl, rule.imagePrefix, rule.categories.endpoint?.path,
            rule.home?.request?.path, rule.browse?.request?.path, rule.search?.request?.path,
            rule.detail?.request?.path, rule.play?.request?.path
        )
        try {
            urls.forEach { raw -> raw.toHttpUrlOrNull()?.let(transport::checkUrl) }
        } catch (e: RequestRejectedException) {
            throw IllegalArgumentException(e.message, e)
        }
    }

    fun getProxyConfig(): ProxyConfig = clients.config

    @Synchronized
    fun updateProxy(config: ProxyConfig, persist: () -> Unit) {
        require(config.isValid()) { "代理地址或端口无效" }
        val next = buildClients(config)
        persist()
        clients = next
    }

    internal fun mediaCalls(session: SourceSession?, image: Boolean): Call.Factory = Call.Factory { request ->
        val tagged = request.newBuilder().tag(SourceSession::class.java, session)
        if (image) tagged.tag(ImageHeaderRegistry::class.java, session?.images)
        clients.media.newCall(tagged.build())
    }

    suspend fun execute(
        rule: SourceRule,
        spec: RequestSpec,
        variables: Map<String, String>,
        preprocess: Boolean = false,
        budget: ScriptBudget = ScriptBudget()
    ): NetworkResponse = withContext(Dispatchers.IO) {
        try {
            val timeSync = rule.timeSync?.takeIf { it.enabled }
            val maxBytes = if (preprocess) SCRIPT_MAX_BYTES else API_MAX_BYTES
            val initial = RuleRequestBuilder.build(rule, spec, variables, budget = budget)
            val host = initial.host
            val response = clients.api.newCall(toOkHttpRequest(initial)).awaitResponse(maxBytes, timeSync?.retryStatusCode)
            val result = if (timeSync != null && response.code == timeSync.retryStatusCode) {
                ServerTimeSync.onSignFailed(host)
                ServerTimeSync.updateServerTime(response.headers["date"], host)
                val retry = RuleRequestBuilder.build(rule, spec, variables, budget = budget)
                clients.api.newCall(toOkHttpRequest(retry)).awaitResponse(maxBytes)
            } else response

            if (timeSync != null && ServerTimeSync.shouldSyncTime(host)) {
                ServerTimeSync.updateServerTime(result.headers["date"], host)
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogUtil.e("Rule request failed", e)
            val message = when (e) {
                is RequestRejectedException, is ScriptEvaluationException -> e.message
                else -> e.javaClass.simpleName
            }
            NetworkResponse(-1, "", errorMessage = "网络请求失败: $message")
        }
    }

    private fun toOkHttpRequest(resolved: ResolvedRequest): Request {
        val builder = Request.Builder().url(resolved.url)
        resolved.headers.forEach { (key, value) -> builder.addHeader(key, value) }
        when (resolved.method) {
            "GET" -> builder.get()
            "POST" -> {
                val body = when {
                    resolved.form.isNotEmpty() -> FormBody.Builder().apply {
                        resolved.form.forEach { (key, value) -> add(key, value) }
                    }.build()
                    resolved.jsonBody != null -> resolved.jsonBody.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                    else -> ByteArray(0).toRequestBody(null)
                }
                builder.post(body)
            }
            else -> throw IllegalArgumentException("Unsupported method: ${resolved.method}")
        }
        return builder.build()
    }

    // 回调在 OkHttp 工作线程读取并关闭响应，取消钩子一直保留到正文读取完成。
    private suspend fun Call.awaitResponse(
        maxBytes: Long,
        retryCode: Int? = null
    ): NetworkResponse = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        if (!continuation.isActive) return@suspendCancellableCoroutine
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use { readResponse(it, maxBytes, retryCode) }
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                    return
                }
                continuation.resume(result)
            }
        })
    }

    private fun readResponse(response: Response, maxBytes: Long, retryCode: Int?): NetworkResponse {
        val code = response.code
        val headers = response.headers.toMultimap().mapValues { it.value.joinToString(",") }
        if (!response.isSuccessful) {
            return NetworkResponse(code, "", headers, "HTTP 请求失败 ($code)")
        }
        val body = response.body
        if (maxBytes == 0L || code == retryCode || body == null) return NetworkResponse(code, "", headers)

        // 透明解压后按实际字节数判断。未知长度、分块和 gzip 都必须在转成字符串前通过检查。
        if (body.contentLength() > maxBytes || body.source().request(maxBytes + 1)) {
            return NetworkResponse(code, "", headers, "接口响应超过 ${maxBytes / 1024} KiB 上限")
        }
        return NetworkResponse(code, body.string(), headers)
    }

    /** 只用临时路由探测状态码，不保存配置、不读取页面内容。 */
    suspend fun testConnection(config: ProxyConfig, url: HttpUrl): TestResult {
        return try {
            val probe = base.newBuilder()
                .proxy(config.toProxy())
                .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                .callTimeout(10, TimeUnit.SECONDS)
                .followRedirects(false)
                .build()
            val request = Request.Builder().url(url).build()
            val response = probe.newCall(request).awaitResponse(maxBytes = 0L)
            TestResult(response.isSuccessful, "HTTP ${response.code}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TestResult(false, if (e is RequestRejectedException) e.message.orEmpty() else e.javaClass.simpleName)
        }
    }

    fun release() {
        base.dispatcher.cancelAll()
        base.connectionPool.evictAll()
        base.dispatcher.executorService.shutdown()
    }
}
