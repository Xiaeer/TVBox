package com.xiaeer.tvbox.parser

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 校验、依赖分析和实际请求使用相同的类型占位符语法。 */
internal object JsonBodyTemplate {
    private val typed = Regex("""\{([a-zA-Z]+):([A-Za-z0-9_.-]+)\}""")
    private val variable = Regex("""\{([A-Za-z0-9_.-]+)\}""")

    fun templates(body: JsonElement?): List<String> = buildList {
        fun collect(node: JsonElement, depth: Int) {
            require(depth <= 64) { "jsonBody 嵌套不能超过 64 层" }
            when (node) {
                is JsonObject -> node.values.forEach { collect(it, depth + 1) }
                is JsonArray -> node.forEach { collect(it, depth + 1) }
                is JsonPrimitive -> if (node.isString) {
                    val text = node.content
                    val match = typed.find(text)
                    if (match == null) {
                        add(text)
                    } else {
                        val (type, key) = match.destructured
                        require(text == match.value && type in setOf("int", "number", "bool")) {
                            "jsonBody 类型占位符必须独占整个值，类型仅支持 int、number、bool"
                        }
                        add("{$key}")
                    }
                }
            }
        }
        if (body != null) collect(body, 0)
    }

    fun resolve(spec: RequestSpec, variables: Map<String, String>, partial: Boolean): JsonElement? {
        // Kotlin null 表示省略该项，显式的 JSON null 作为 JsonNull 保留。
        fun expand(node: JsonElement): JsonElement? {
            when (node) {
                is JsonObject -> return JsonObject(buildMap {
                    node.forEach { (key, value) -> expand(value)?.let { put(key, it) } }
                })
                is JsonArray -> return JsonArray(node.mapNotNull { expand(it) })
                is JsonPrimitive -> if (!node.isString) return node
            }
            val text = node.content
            val match = typed.matchEntire(text)
            val key = match?.groupValues?.get(2)
            val template = if (key == null) text else "{$key}"
            if (partial && variable.findAll(template).any { it.groupValues[1] !in variables }) return null
            val value = RuleRequestBuilder.expand(template, variables)
            if (spec.omitIfBlank && value.isBlank()) return null
            val type = match?.groupValues?.get(1) ?: return JsonPrimitive(value)
            val converted = when (type) {
                "int" -> value.toLongOrNull()?.let { JsonPrimitive(it) }
                "number" -> value.toBigDecimalOrNull()?.let { JsonPrimitive(it) }
                "bool" -> value.toBooleanStrictOrNull()?.let { JsonPrimitive(it) }
                else -> null
            }
            return requireNotNull(converted) { "jsonBody 变量 $key 无法转换为 $type" }
        }
        return spec.jsonBody?.let { expand(it) }
    }
}
