package com.xiaeer.tvbox.parser

import com.xiaeer.tvbox.parser.functions.FunctionProvider
import com.xiaeer.tvbox.parser.functions.FunctionRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * 表达式函数引擎
 *
 * 解析并执行规则 JSON 中的内置表达式函数调用（编译时内置，不执行任何外部代码）。
 * 函数实现按分类放在 functions/ 目录下，通过 FunctionRegistry 聚合。
 */
object ExpressionEngine {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val functionProviders: List<FunctionProvider> = FunctionRegistry.providers

    /** 函数名 → 实现的查找表（首次使用时构建一次） */
    private val functionRegistry: Map<String, (List<String>) -> String> by lazy {
        functionProviders.flatMap { it.getFunctions().toList() }.toMap()
    }

    /**
     * 求值一个表达式，返回字符串结果。
     */
    fun eval(expression: String, context: Any? = null): String {
        if (expression.isBlank() || expression.length > RuleValidator.MAX_EXPRESSION_CHARS) return ""
        return try {
            evaluate(expression, context, 0)
        } catch (_: IllegalArgumentException) {
            ""
        }
    }

    private fun evaluate(expression: String, context: Any?, depth: Int): String {
        require(depth <= 16) { "表达式嵌套过深" }

        val trimmed = expression.trim()

        if (isStringLiteral(trimmed)) {
            return unquote(trimmed)
        }

        if (trimmed.startsWith("$.")) {
            return evalJsonPath(trimmed, context)
        }

        if (isFunctionCall(trimmed)) {
            return evalFunction(trimmed, context, depth)
        }

        return trimmed
    }

    fun evalBoolean(expression: String, context: Any? = null): Boolean {
        val result = eval(expression, context)
        return result.isNotBlank() &&
            result != "false" &&
            result != "0" &&
            result != "null"
    }

    /** 字段转换只允许调用已注册的内置函数，不解析或执行外部代码。 */
    fun applyTransform(name: String, value: String, args: List<String>): String {
        val function = functionRegistry[name] ?: return value
        if (value.length > JsSandbox.MAX_RESULT_CHARS || args.size > 16 ||
            args.any { it.length > RuleValidator.MAX_EXPRESSION_CHARS }
        ) return ""
        return try {
            function(listOf(value) + args).takeIf { it.length <= JsSandbox.MAX_RESULT_CHARS }.orEmpty()
        } catch (_: Exception) {
            value
        }
    }

    fun resolveTemplate(template: String, variables: Map<String, String>): String {
        var result = template
        variables.forEach { (key, value) ->
            result = result.replace("{$key}", value)
        }
        return result
    }

    private fun evalFunction(expr: String, context: Any?, depth: Int): String {
        val funcName = expr.substringBefore('(').trim()
        val argsStr = expr.substringAfter('(').removeSuffix(")").trim()
        val args = parseArgs(argsStr, context, depth + 1)

        // if 是引擎内置的控制函数，不走注册表
        if (funcName == "if") {
            return ifCond(args)
        }

        val func = functionRegistry[funcName]
        return if (func != null) {
            try {
                func(args).takeIf { it.length <= JsSandbox.MAX_RESULT_CHARS }.orEmpty()
            } catch (_: Exception) {
                ""
            }
        } else {
            expr
        }
    }

    /**
     * 解析参数列表，支持嵌套函数调用以及引号内反斜杠转义（如 \"、\'、\\）。
     */
    private fun parseArgs(argsStr: String, context: Any?, nesting: Int): List<String> {
        if (argsStr.isBlank()) return emptyList()

        val args = mutableListOf<String>()
        var current = StringBuilder()
        var remaining = JsSandbox.MAX_RESULT_CHARS
        fun addArgument() {
            require(args.size < 64)
            val value = evaluate(current.toString().trim(), context, nesting)
            remaining -= value.length
            require(remaining >= 0)
            args.add(value)
        }
        var depth = 0
        var inSingleQuote = false
        var inDoubleQuote = false
        var escaped = false

        for (c in argsStr) {
            if (escaped) {
                current.append(c)
                escaped = false
                continue
            }
            if (c == '\\' && (inSingleQuote || inDoubleQuote)) {
                current.append(c)
                escaped = true
                continue
            }
            when {
                c == '\'' && !inDoubleQuote -> inSingleQuote = !inSingleQuote
                c == '"' && !inSingleQuote -> inDoubleQuote = !inDoubleQuote
                c == '(' && !inSingleQuote && !inDoubleQuote -> depth++
                c == ')' && !inSingleQuote && !inDoubleQuote -> depth--
                c == ',' && depth == 0 && !inSingleQuote && !inDoubleQuote -> {
                    addArgument()
                    current = StringBuilder()
                    continue
                }
            }
            current.append(c)
        }

        if (current.isNotBlank()) {
            addArgument()
        }

        return args
    }

    private fun ifCond(args: List<String>): String {
        if (args.size < 2) return ""
        val cond = args[0].isNotBlank() && args[0] != "false" && args[0] != "0" && args[0] != "null"
        return if (cond) args[1] else args.getOrNull(2) ?: ""
    }

    /** 复用 JsonPathReader 求值路径，支持直接传入已解析的 JsonElement 避免重复反序列化 */
    private fun evalJsonPath(path: String, context: Any?): String {
        if (context == null) return ""
        return try {
            val element = when (context) {
                is JsonElement -> context
                is String -> json.parseToJsonElement(context)
                else -> json.parseToJsonElement(context.toString())
            }
            when (val target = JsonPathReader.read(element, path)) {
                null, is JsonNull -> ""
                is JsonPrimitive -> target.content
                else -> target.toString()
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun isStringLiteral(s: String): Boolean {
        if (s.length < 2) return false
        return (s.startsWith("'") && s.endsWith("'")) ||
            (s.startsWith("\"") && s.endsWith("\""))
    }

    private fun unquote(s: String): String {
        val inner = s.substring(1, s.length - 1)
        val result = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            if (inner[i] == '\\' && i + 1 < inner.length) {
                when (val next = inner[i + 1]) {
                    '"', '\'', '\\' -> result.append(next)
                    'n' -> result.append('\n')
                    't' -> result.append('\t')
                    else -> {
                        result.append('\\')
                        result.append(next)
                    }
                }
                i += 2
            } else {
                result.append(inner[i])
                i++
            }
        }
        return result.toString()
    }

    private fun isFunctionCall(s: String): Boolean =
        s.contains('(') && s.endsWith(")") && !s.startsWith("$.")
}
