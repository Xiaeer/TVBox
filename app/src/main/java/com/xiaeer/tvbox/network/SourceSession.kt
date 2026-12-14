package com.xiaeer.tvbox.network

import com.xiaeer.tvbox.parser.SourceRule
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import okhttp3.Call
import okhttp3.EventListener
import java.io.IOException

/** 每次启用源都创建独立会话。停用或替换规则时，撤销旧会话下的解析、图片和分片请求。 */
internal class SourceSession(val rule: SourceRule) {
    private val lifetime = Job()
    val images = ImageHeaderRegistry(rule)
    val active: Boolean get() = lifetime.isActive

    fun revoke() = lifetime.cancel()

    suspend fun <T> run(block: suspend (SourceRule) -> T): T = coroutineScope {
        val operation = coroutineContext.job
        val registration = lifetime.invokeOnCompletion { operation.cancel() }
        try {
            ensureActive()
            block(rule)
        } finally {
            registration.dispose()
        }
    }

    fun mediaListener(): EventListener = object : EventListener() {
        private var registration: DisposableHandle? = null

        override fun callStart(call: Call) {
            registration = lifetime.invokeOnCompletion { call.cancel() }
        }

        override fun callEnd(call: Call) {
            registration?.dispose()
        }

        override fun callFailed(call: Call, ioe: IOException) {
            registration?.dispose()
        }
    }
}
