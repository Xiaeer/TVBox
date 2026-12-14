package com.xiaeer.tvbox

import android.app.Application
import android.content.Context
import android.security.NetworkSecurityPolicy
import androidx.core.content.edit
import androidx.media3.common.util.Log as MediaLog
import androidx.media3.common.util.UnstableApi
import coil3.Extras
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.network.NetworkFetcher
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.okhttp.asNetworkClient
import coil3.request.crossfade
import com.xiaeer.tvbox.data.AppDatabase
import com.xiaeer.tvbox.data.MediaSourceRepository
import com.xiaeer.tvbox.network.NetworkClient
import com.xiaeer.tvbox.network.ProxyConfig
import com.xiaeer.tvbox.network.SourceCover
import com.xiaeer.tvbox.parser.SourceParserFactory
import java.io.IOException

/**
 * 应用全局类 - 初始化全局单例
 */
class TVBoxApplication : Application(), SingletonImageLoader.Factory {

    companion object {
        lateinit var instance: TVBoxApplication
        lateinit var repository: MediaSourceRepository
        lateinit var parserFactory: SourceParserFactory
        lateinit var networkClient: NetworkClient

        private const val PREFS_NAME = "tvbox_prefs"
        private const val KEY_PROXY_TYPE = "proxy_type"
        private const val KEY_PROXY_HOST = "proxy_host"
        private const val KEY_PROXY_PORT = "proxy_port"

        /**
         * 更新全局代理设置
         */
        fun updateProxy(config: ProxyConfig) {
            networkClient.updateProxy(config) {
                instance.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
                    putString(KEY_PROXY_TYPE, config.type)
                    putString(KEY_PROXY_HOST, config.host)
                    putInt(KEY_PROXY_PORT, config.port)
                }
            }
        }

        fun getProxyConfig(): ProxyConfig = networkClient.getProxyConfig()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        // 播放器自身的异常日志可能包含带签名的媒体地址，发布包只保留应用层的错误摘要。
        if (!BuildConfig.DEBUG) MediaLog.setLogLevel(MediaLog.LOG_LEVEL_OFF)
        instance = this
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val type = prefs.getString(KEY_PROXY_TYPE, "none") ?: "none"
        val proxy = if (type == "none") ProxyConfig() else ProxyConfig(
            type,
            prefs.getString(KEY_PROXY_HOST, "") ?: "",
            prefs.getInt(KEY_PROXY_PORT, 0)
        )
        val policy = NetworkSecurityPolicy.getInstance()
        networkClient = NetworkClient(proxy) { host ->
            when (BuildConfig.BUILD_TYPE) {
                "debug" -> host == "127.0.0.1"
                "personal" -> host != "127.0.0.1" && policy.isCleartextTrafficPermitted(host)
                else -> false
            }
        }
        parserFactory = SourceParserFactory(networkClient)
        repository = MediaSourceRepository(AppDatabase.getDatabase(this), parserFactory)
    }

    @OptIn(coil3.annotation.ExperimentalCoilApi::class)
    override fun newImageLoader(context: coil3.PlatformContext): ImageLoader {
        val sourceKey = Extras.Key<String?>(null)
        val images = object : coil3.network.NetworkClient {
            override suspend fun <T> executeRequest(
                request: NetworkRequest,
                block: suspend (NetworkResponse) -> T
            ): T {
                val sourceId = request.extras[sourceKey] ?: throw IOException("封面缺少来源")
                repository.ensureRulesMigrated()
                val session = repository.activeSession(sourceId) ?: throw IOException("来源已停用")
                val calls = networkClient.mediaCalls(session, image = true)
                return calls.asNetworkClient().executeRequest(request, block)
            }
        }
        return ImageLoader.Builder(context)
            .components {
                add(Interceptor { chain ->
                    val cover = chain.request.data as? SourceCover ?: return@Interceptor chain.proceed()
                    val request = chain.request.newBuilder()
                        .data(cover.url)
                        .memoryCacheKeyExtra("sourceId", cover.sourceId)
                        .diskCacheKey(cover.cacheKey)
                        .apply { extras[sourceKey] = cover.sourceId }
                        .build()
                    chain.withRequest(request).proceed()
                })
                add(NetworkFetcher.Factory(networkClient = { images }))
            }
            .crossfade(true)
            .build()
    }
}
