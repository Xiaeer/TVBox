package com.xiaeer.tvbox.parser

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.FunctionBinding
import com.dokar.quickjs.binding.define
import com.xiaeer.tvbox.parser.functions.CommonFunctions
import com.xiaeer.tvbox.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class ScriptRequestContext(
    val method: String = "GET",
    val baseUrl: String = "",
    val host: String? = null,
    val path: String = "",
    val vars: Map<String, String> = emptyMap(),
    val query: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val form: Map<String, String> = emptyMap(),
    val jsonBody: JsonElement? = null,
    val computed: Map<String, JsonElement> = emptyMap()
)

/**
 * 纯计算 QuickJS 安全沙箱：
 * - 运行在独立原生 C 引擎中，不暴露任何 Java/Android 类、网络、文件或系统权限
 * - 对单次求值限制引擎内存、调用栈、执行时间和传入传出的字符串长度
 * - 仅注入白名单纯计算工具 `tvbox.*` 与请求上下文快照 `ctx`
 */
object JsSandbox {

    private const val MEMORY_LIMIT_BYTES = 8L * 1024 * 1024
    private const val MAX_STACK_BYTES = 512L * 1024
    private val engines = Semaphore(2)
    internal const val MAX_SCRIPT_CHARS = 64 * 1024
    internal const val MAX_CONTEXT_CHARS = 128 * 1024
    internal const val MAX_RESULT_CHARS = 64 * 1024

    private val commonFunctions by lazy { CommonFunctions.getFunctions() }

    /**
     * 执行一条动态参数计算脚本，返回标量（字符串/数字/布尔）或 JSON 对象（多字段复用）。
     */
    suspend fun evalComputed(
        script: String,
        context: ScriptRequestContext,
        timestampSec: Long = ServerTimeSync.getCorrectedTimestamp(context.host),
        timestampMs: Long = ServerTimeSync.getCorrectedTimestampMillis(context.host),
        budget: ScriptBudget = ScriptBudget()
    ): JsonElement? = withContext(Dispatchers.Default) {
        if (script.length > MAX_SCRIPT_CHARS || script.isBlank()) return@withContext null
        evaluate(script, buildContextJson(context, timestampSec, timestampMs), context.host, timestampSec, timestampMs, budget)
    }

    internal suspend fun evaluate(
        script: String,
        context: JsonObject,
        host: String? = null,
        timestampSec: Long = ServerTimeSync.getCorrectedTimestamp(host),
        timestampMs: Long = ServerTimeSync.getCorrectedTimestampMillis(host),
        budget: ScriptBudget = ScriptBudget()
    ): JsonElement? = withContext(Dispatchers.Default) {
        if (script.length > MAX_SCRIPT_CHARS || script.isBlank()) return@withContext null
        try {
            engines.withPermit {
                currentCoroutineContext().ensureActive()
                if (!fitsContext(context)) return@withPermit null
                val ctxJson = context.toString()
                if (ctxJson.length > MAX_CONTEXT_CHARS) return@withPermit null
                val raw = budget.evaluate(ctxJson.length) { timeoutMs ->
                    evalRaw(script, ctxJson, host, timestampSec, timestampMs, timeoutMs)
                } ?: return@withPermit null
                currentCoroutineContext().ensureActive()
                RuleValidator.checkJsonDepth(raw)
                Json.parseToJsonElement(raw).takeUnless { it is JsonNull }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogUtil.e("JsSandbox.evaluate failed", e)
            null
        }
    }

    /** 在构造脚本上下文字符串前限制嵌套与原始内容总量，转义后的实际长度另行校验。 */
    private fun fitsContext(element: JsonElement): Boolean {
        var remaining = MAX_CONTEXT_CHARS
        fun visit(node: JsonElement, depth: Int): Boolean {
            if (depth > RuleValidator.MAX_JSON_DEPTH || remaining <= 0) return false
            remaining--
            return when (node) {
                is JsonPrimitive -> {
                    remaining -= node.content.length
                    remaining >= 0
                }
                is JsonArray -> node.all { visit(it, depth + 1) }
                is JsonObject -> node.all { (key, value) ->
                    remaining -= key.length
                    visit(value, depth + 1)
                }
            }
        }
        return visit(element, 0)
    }

    private suspend fun evalRaw(
        script: String,
        ctxJson: String,
        host: String?,
        timestampSec: Long,
        timestampMs: Long,
        timeoutMs: Long
    ): String? = QuickJs.create(Dispatchers.Default).use { qjs ->
        qjs.memoryLimit = MEMORY_LIMIT_BYTES
        qjs.maxStackSize = MAX_STACK_BYTES
        qjs.evaluationTimeoutMillis = timeoutMs

        registerPureHelpers(qjs, host, timestampSec, timestampMs)

        val escapedCtxJson = JsonPrimitive(ctxJson).toString()
        val wrappedScript = buildString {
            append("(function() {\n")
            append("  'use strict';\n")
            append("  const ctx = Object.freeze(JSON.parse(").append(escapedCtxJson).append("));\n")
            append("  const __res = (function(ctx, tvbox) {\n")
            append(script).append('\n')
            append("  })(ctx, tvbox);\n")
            append("  if (__res === null || __res === undefined) return '';\n")
            append("  const output = JSON.stringify(__res);\n")
            append("  return typeof output === 'string' && output.length <= $MAX_RESULT_CHARS ? output : '';\n")
            append("})();")
        }

        val output = qjs.evaluate<String?>(wrappedScript, filename = "source_rule.js", asModule = false)
        output?.takeIf { it.length <= MAX_RESULT_CHARS && it.isNotBlank() }
    }

    private fun registerPureHelpers(
        qjs: QuickJs,
        host: String?,
        timestampSec: Long,
        timestampMs: Long
    ) {
        qjs.define("tvbox") {
            function("md5", pureFn("md5", host))
            function("sha256", pureFn("sha256", host))
            function("hmacSha256", pureFn("hmacSha256", host))
            function("base64Encode", pureFn("base64Encode", host))
            function("base64Decode", pureFn("base64Decode", host))
            function("urlEncode", pureFn("urlEncode", host))
            function("urlDecode", pureFn("urlDecode", host))
            function("decrypt", pureFn("decrypt", host))
            function("timestamp", FunctionBinding { timestampSec.toString() })
            function("timestampMs", FunctionBinding { timestampMs.toString() })
        }
    }

    private fun pureFn(name: String, host: String?): FunctionBinding<String> = FunctionBinding { args ->
        if (args.size > 8) return@FunctionBinding ""
        var remaining = MAX_CONTEXT_CHARS
        val strArgs = args.map { arg ->
            val text = when (arg) {
                null -> ""
                is String -> arg
                is Number, is Boolean -> arg.toString()
                else -> return@FunctionBinding ""
            }
            remaining -= text.length
            if (remaining < 0) return@FunctionBinding ""
            text
        }
        ServerTimeSync.withHost(host) {
            commonFunctions[name]?.invoke(strArgs)?.takeIf { it.length <= MAX_CONTEXT_CHARS }.orEmpty()
        }
    }

    private fun buildContextJson(
        context: ScriptRequestContext,
        timestampSec: Long,
        timestampMs: Long
    ): JsonObject = buildJsonObject {
        put("method", context.method)
        put("baseUrl", context.baseUrl)
        put("host", context.host.orEmpty())
        put("path", context.path)
        put("vars", mapToJsonObject(context.vars))
        put("query", mapToJsonObject(context.query))
        put("headers", mapToJsonObject(context.headers))
        put("form", mapToJsonObject(context.form))
        put("jsonBody", context.jsonBody ?: JsonObject(emptyMap()))
        put("computed", buildJsonObject {
            context.computed.forEach { (k, v) -> put(k, v) }
        })
        put("timestamp", timestampSec)
        put("timestampMs", timestampMs)
    }

    private fun mapToJsonObject(map: Map<String, String>): JsonObject = buildJsonObject {
        map.forEach { (k, v) -> put(k, v) }
    }
}
