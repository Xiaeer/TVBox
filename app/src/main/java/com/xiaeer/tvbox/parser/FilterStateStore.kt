package com.xiaeer.tvbox.parser

import android.content.Context
import androidx.core.content.edit

class FilterStateStore(context: Context) {
    private val prefs = context.getSharedPreferences("source_filter_state_v2", Context.MODE_PRIVATE)

    fun available(rule: SourceRule, categoryId: String): List<FilterSpec> =
        rule.filters.filter { it.appliesTo(categoryId) && it.optionsFor(categoryId).isNotEmpty() }

    fun load(rule: SourceRule, sourceId: String, categoryId: String): Map<String, String> {
        val editor = prefs.edit()
        val result = available(rule, categoryId).associate { filter ->
            val key = key(sourceId, categoryId, filter.key)
            val saved = prefs.getString(key, filter.defaultValue) ?: filter.defaultValue
            val valid = saved.takeIf { value -> filter.optionsFor(categoryId).any { it.value == value } }
                ?: filter.defaultValue.also { editor.remove(key) }
            filter.key to valid
        }
        editor.apply()
        return result
    }

    fun save(sourceId: String, categoryId: String, values: Map<String, String>) {
        prefs.edit {
            values.forEach { (filterKey, value) -> putString(key(sourceId, categoryId, filterKey), value) }
        }
    }

    fun reset(rule: SourceRule, sourceId: String, categoryId: String): Map<String, String> {
        val values = available(rule, categoryId).associate { it.key to it.defaultValue }
        save(sourceId, categoryId, values)
        return values
    }

    fun activeCount(rule: SourceRule, categoryId: String, values: Map<String, String>): Int =
        available(rule, categoryId).count { values[it.key] != null && values[it.key] != it.defaultValue }

    private fun key(sourceId: String, categoryId: String, filterKey: String) =
        "filter:$sourceId:$categoryId:$filterKey"
}
