package com.xiaeer.tvbox.util

import android.util.Log
import com.xiaeer.tvbox.BuildConfig

/** 异常消息及其原因可能包含请求地址或规则原文，日志只保留异常类型。 */
object LogUtil {
    private const val TAG = "TVBox"

    fun d(message: String, throwable: Throwable? = null) = write(Log.DEBUG, message, throwable)
    fun i(message: String, throwable: Throwable? = null) = write(Log.INFO, message, throwable)
    fun w(message: String, throwable: Throwable? = null) = write(Log.WARN, message, throwable)
    fun e(message: String, throwable: Throwable? = null) = write(Log.ERROR, message, throwable)

    private fun write(priority: Int, message: String, throwable: Throwable?) {
        if (!BuildConfig.DEBUG && priority < Log.WARN) return
        val summary = if (throwable == null) message else "$message (${throwable.javaClass.simpleName})"
        try {
            Log.println(priority, TAG, summary)
        } catch (_: RuntimeException) {
            // 本地 JVM 单元测试中 android.util.Log 未被 mock 时静默忽略
        }
    }
}
