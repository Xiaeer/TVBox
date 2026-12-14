package com.xiaeer.tvbox.parser

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** 规则引擎使用的确定性 JSON 路径读取器，支持对象字段、数字数组索引以及基础值数组转文本。 */
object JsonPathReader {
    private val tokenRegex = Regex("""([^\.\[\]]+)|\[(\d+)\]""")

    fun read(root: JsonElement, path: String): JsonElement? {
        if (path.isBlank() || path == "$") return root
        var current: JsonElement = root
        val normalized = path.removePrefix("$").removePrefix(".")
        for (match in tokenRegex.findAll(normalized)) {
            current = when {
                match.groupValues[1].isNotEmpty() ->
                    (current as? JsonObject)?.get(match.groupValues[1]) ?: return null
                match.groupValues[2].isNotEmpty() ->
                    (current as? JsonArray)?.getOrNull(match.groupValues[2].toInt()) ?: return null
                else -> return null
            }
            if (current is JsonNull) return null
        }
        return current
    }

    fun text(root: JsonElement, field: FieldSpec): String? {
        val paths = listOf(field.path) + field.fallbackPaths
        val raw = paths.asSequence()
            .filter(String::isNotBlank)
            .mapNotNull { elementToText(read(root, it)) }
            .firstOrNull { it.isNotBlank() }
            ?: return null
        if (field.transforms.size > 16) return null
        val mapped = field.transforms.fold(field.valueMap[raw] ?: raw) { value, transform ->
            ExpressionEngine.applyTransform(transform.name, value, transform.args)
        }
        return when {
            mapped.isBlank() -> null
            field.prefix.isBlank() || mapped.startsWith("http://") || mapped.startsWith("https://") -> mapped
            else -> field.prefix + mapped
        }
    }

    fun scalar(root: JsonElement, path: String): String? =
        (read(root, path) as? JsonPrimitive)?.contentOrNull

    private fun elementToText(element: JsonElement?): String? = when (element) {
        is JsonPrimitive -> element.contentOrNull
        is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            .filter(String::isNotEmpty)
            .takeIf(List<String>::isNotEmpty)
            ?.joinToString(" / ")
        else -> null
    }
}
