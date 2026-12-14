package com.xiaeer.tvbox.parser

internal class ScriptEvaluationException : IllegalArgumentException("动态参数脚本执行失败或超过资源限制")

/** 一次逻辑请求独占。顺序执行的签名、校时重试、响应预处理和播放解析共用额度。 */
class ScriptBudget internal constructor(private val nanoTime: () -> Long = System::nanoTime) {
    private var callsLeft = 8
    private var contextLeft = 512 * 1024
    private var resultLeft = 128 * 1024
    private var nanosLeft = 3_000_000_000L

    internal suspend fun evaluate(
        contextLength: Int,
        run: suspend (timeoutMs: Long) -> String?
    ): String? {
        val timeout = minOf(1500L, nanosLeft / 1_000_000)
        if (callsLeft <= 0 || timeout <= 0 || contextLength > contextLeft || resultLeft <= 0) return null
        callsLeft--
        contextLeft -= contextLength
        val start = nanoTime()
        val output = try {
            run(timeout)
        } finally {
            nanosLeft -= nanoTime() - start
        } ?: return null
        resultLeft -= output.length
        return output.takeIf { nanosLeft >= 0 && resultLeft >= 0 }
    }
}
