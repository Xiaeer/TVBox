package com.xiaeer.tvbox.parser

import com.xiaeer.tvbox.util.LogUtil
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * 服务器时间同步器 — 按域名隔离维护本地与服务器的时间偏移。
 *
 * 从 HTTP Date 响应头获取服务器时间，不同源各自维护偏移，避免多源并存时互相覆盖。
 * 签名求值阶段通过 [withHost] 绑定当前线程请求 host，使内置函数 `timestamp()` 自动读取对应源偏移。
 */
object ServerTimeSync {

    /** 同步间隔：1 小时 */
    private const val SYNC_INTERVAL = 3_600_000L
    private const val DEFAULT_HOST = "__default__"

    private data class ClockState(
        @Volatile var timeOffset: Long = 0L,
        @Volatile var lastSyncTime: Long = 0L,
        @Volatile var hasSynced: Boolean = false
    )

    private val states = ConcurrentHashMap<String, ClockState>()
    private val currentHost = ThreadLocal<String?>()

    private fun normalizeHost(host: String?): String =
        host?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: DEFAULT_HOST

    private fun stateFor(host: String?): ClockState =
        states.computeIfAbsent(normalizeHost(host)) { ClockState() }

    /**
     * 在当前线程上下文中绑定目标 host，执行完毕自动恢复，供表达式求值期间读取对应域名时间偏移。
     */
    fun <T> withHost(host: String?, block: () -> T): T {
        val previous = currentHost.get()
        currentHost.set(host)
        return try {
            block()
        } finally {
            if (previous == null) currentHost.remove() else currentHost.set(previous)
        }
    }

    /**
     * 是否需要同步时间：首次未同步 或 距上次同步超过 1 小时
     */
    fun shouldSyncTime(host: String? = currentHost.get()): Boolean {
        val state = stateFor(host)
        return !state.hasSynced || (System.currentTimeMillis() - state.lastSyncTime > SYNC_INTERVAL)
    }

    /**
     * 签名失败时调用，强制对应域名下次同步
     */
    fun onSignFailed(host: String? = currentHost.get()) {
        stateFor(host).hasSynced = false
    }

    /**
     * 从 HTTP Date 响应头更新指定域名的服务器时间偏移
     */
    fun updateServerTime(dateHeader: String?, host: String? = currentHost.get()) {
        if (dateHeader.isNullOrBlank()) return
        try {
            val sdf = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("GMT")
            val serverDate = sdf.parse(dateHeader) ?: return
            val serverTime = serverDate.time
            val localTime = System.currentTimeMillis()
            val state = stateFor(host)
            state.timeOffset = serverTime - localTime
            state.lastSyncTime = localTime
            state.hasSynced = true
            LogUtil.d("Time offset updated: ${state.timeOffset}ms")
        } catch (e: Exception) {
            LogUtil.w("Failed to parse server time")
        }
    }

    /**
     * 获取校正后的时间戳（秒）
     */
    fun getCorrectedTimestamp(host: String? = currentHost.get()): Long =
        getCorrectedTimestampMillis(host) / 1000

    /**
     * 获取校正后的时间戳（毫秒）
     */
    fun getCorrectedTimestampMillis(host: String? = currentHost.get()): Long =
        System.currentTimeMillis() + stateFor(host).timeOffset

    /** 清理全部时间偏移缓存（主要供测试使用） */
    internal fun resetAll() {
        states.clear()
        currentHost.remove()
    }
}
