package com.xiaeer.tvbox.parser

import com.xiaeer.tvbox.network.origin
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class ResolvedRequest(
    val method: String,
    val url: String,
    val host: String?,
    val headers: Map<String, String>,
    val form: Map<String, String>,
    val jsonBody: JsonElement?
)

/**
 * 统一请求构造器：
 * - 按作用域合并全局与单接口默认头/默认查询参数（支持 `inheritDefaultHeaders` / `inheritDefaultQuery`）
 * - 按需解析所有 `{computed.<key>}` / `{computed.<key>.<field>}` 动态参数（支持 path/query/headers/form/jsonBody 任意位置）
 * - 在正确的 URL 组件中编码变量，避免字符串拼接注入问题
 */
object RuleRequestBuilder {
    private val placeholder = Regex("""\{([A-Za-z0-9_.-]+)\}""")
    private val scriptComputedRef = Regex("""ctx\.computed\.([A-Za-z0-9_-]+)""")
    private val requestBodyOrUrlRef = Regex("""\bctx\.(path|query|headers|form|jsonBody)\b""")

    suspend fun build(
        rule: SourceRule,
        spec: RequestSpec,
        variables: Map<String, String>,
        timestampSec: Long? = null,
        timestampMs: Long? = null,
        budget: ScriptBudget = ScriptBudget()
    ): ResolvedRequest {
        val baseUrl = rule.baseUrl.toHttpUrl()
        val target = if (spec.path.isAbsoluteUrl()) spec.path.toHttpUrl() else baseUrl
        val sameOrigin = baseUrl.origin == target.origin
        // 在执行 computed 前隔离源级凭据，跨源接口只使用显式声明的请求参数。
        val rawHeaders = if (sameOrigin && spec.inheritDefaultHeaders) rule.headers + spec.headers else spec.headers
        val rawQuery = if (sameOrigin && spec.inheritDefaultQuery) rule.defaultQuery + spec.query else spec.query
        val rawForm = spec.form
        val bodyTemplates = JsonBodyTemplate.templates(spec.jsonBody)

        val allVariables = LinkedHashMap<String, String>(variables)
        val effectiveComputed = LinkedHashMap<String, ComputedSpec>().apply {
            putAll(rule.computed)
            putAll(spec.computed)
        }

        require(effectiveComputed.size <= RuleValidator.MAX_COMPUTED) { "计算项过多" }
        val host = target.host
        val templates = buildList {
            if (spec.path.isAbsoluteUrl()) {
                addAll(target.pathSegments)
                target.query?.let(::add)
            } else {
                add(spec.path)
            }
            addAll(rawQuery.keys)
            addAll(rawQuery.values)
            addAll(rawHeaders.keys)
            addAll(rawHeaders.values)
            addAll(rawForm.keys)
            addAll(rawForm.values)
            addAll(bodyTemplates)
        }
        val references = templates.asSequence().flatMap { placeholder.findAll(it) }
            .groupingBy { it.groupValues[1] }.eachCount()
        fun checkExpansion() {
            // 在替换前累计同一个变量在全部模板中出现的次数，防止重复展开产生大字符串。
            val size = references.entries.sumOf { (name, count) ->
                count.toLong() * (allVariables[name]?.length ?: 0)
            }
            require(size <= RuleValidator.MAX_RULE_CHARS) { "请求模板展开超出长度限制" }
        }
        checkExpansion()
        val referencedKeys = collectReferencedComputedKeys(references.keys, effectiveComputed)

        if (referencedKeys.isNotEmpty()) {
            val resolvedTsSec = timestampSec ?: ServerTimeSync.getCorrectedTimestamp(host)
            val resolvedTsMs = timestampMs ?: ServerTimeSync.getCorrectedTimestampMillis(host)
            val computedJson = LinkedHashMap<String, JsonElement>()

            val orderedKeys = resolveEvaluationOrder(
                referencedKeys = referencedKeys,
                effectiveComputed = effectiveComputed,
                pathTemplates = listOf(spec.path),
                queryTemplates = rawQuery.keys + rawQuery.values,
                headerTemplates = rawHeaders.values,
                formTemplates = rawForm.values,
                jsonBodyTemplates = bodyTemplates
            )

            for (key in orderedKeys) {
                val computedSpec = effectiveComputed[key] ?: continue
                val value = evaluateComputedEntry(
                    computedSpec = computedSpec,
                    rule = rule,
                    spec = spec,
                    host = host,
                    rawHeaders = rawHeaders,
                    rawQuery = rawQuery,
                    rawForm = rawForm,
                    variables = allVariables,
                    computedJson = computedJson,
                    timestampSec = resolvedTsSec,
                    timestampMs = resolvedTsMs,
                    budget = budget
                ) ?: continue
                computedJson[key] = value
                registerComputedVariables(key, value, allVariables)
                checkExpansion()
            }
        }

        val base = buildUrlBuilder(rule, spec.path, allVariables)
        rawQuery.forEach { (key, value) ->
            val expanded = expand(value, allVariables)
            if (!spec.omitIfBlank || expanded.isNotBlank()) {
                base.addQueryParameter(expand(key, allVariables), expanded)
            }
        }
        val builtUrl = base.build()
        require(builtUrl.origin == target.origin) { "路径变量不能改变请求来源" }
        return ResolvedRequest(
            method = spec.method.uppercase(),
            url = builtUrl.toString(),
            host = builtUrl.host,
            headers = rawHeaders.mapValues { expand(it.value, allVariables) },
            form = rawForm.mapValues { expand(it.value, allVariables) },
            jsonBody = JsonBodyTemplate.resolve(spec, allVariables, partial = false)
        )
    }

    private suspend fun evaluateComputedEntry(
        computedSpec: ComputedSpec,
        rule: SourceRule,
        spec: RequestSpec,
        host: String?,
        rawHeaders: Map<String, String>,
        rawQuery: Map<String, String>,
        rawForm: Map<String, String>,
        variables: Map<String, String>,
        computedJson: Map<String, JsonElement>,
        timestampSec: Long,
        timestampMs: Long,
        budget: ScriptBudget
    ): JsonElement? {
        if (computedSpec.script.isNotBlank()) {
            val partialPath = expandPartialPath(rule, spec.path, variables)
            val context = ScriptRequestContext(
                method = spec.method.uppercase(),
                baseUrl = rule.baseUrl,
                host = host,
                path = partialPath,
                vars = variables.filterKeys { !it.startsWith("computed.") },
                query = expandPartialMap(rawQuery, variables).filterValues { !spec.omitIfBlank || it.isNotBlank() },
                headers = expandPartialMap(rawHeaders, variables),
                form = expandPartialMap(rawForm, variables),
                jsonBody = JsonBodyTemplate.resolve(spec, variables, partial = true),
                computed = computedJson
            )
            return JsSandbox.evalComputed(computedSpec.script, context, timestampSec, timestampMs, budget)
                ?: throw ScriptEvaluationException()
        }
        if (computedSpec.expression.isNotBlank()) {
            val result = ServerTimeSync.withHost(host) {
                ExpressionEngine.eval(computedSpec.expression)
            }
            return if (result.isNotEmpty()) JsonPrimitive(result) else null
        }
        return null
    }

    private fun registerComputedVariables(
        key: String,
        value: JsonElement,
        target: MutableMap<String, String>
    ) {
        when (value) {
            is JsonPrimitive -> {
                val text = value.contentOrNull ?: return
                target["computed.$key"] = text
            }
            is JsonObject -> {
                target["computed.$key"] = value.toString()
                value.forEach { (field, fieldVal) ->
                    if (field.isNotBlank() && fieldVal !is JsonNull) {
                        val text = when (fieldVal) {
                            is JsonPrimitive -> fieldVal.contentOrNull
                            else -> fieldVal.toString()
                        }
                        if (text != null) {
                            target["computed.$key.$field"] = text
                        }
                    }
                }
            }
            else -> target["computed.$key"] = value.toString()
        }
    }

    private fun collectReferencedComputedKeys(
        references: Set<String>,
        declaredComputed: Map<String, ComputedSpec>
    ): Set<String> {
        val queue = ArrayDeque<String>()
        references.filter { it.startsWith("computed.") }.forEach {
            queue.addLast(it.removePrefix("computed.").substringBefore('.'))
        }
        val collected = LinkedHashSet<String>()
        while (queue.isNotEmpty()) {
            val key = queue.removeFirst()
            if (!collected.add(key)) continue
            val script = declaredComputed[key]?.script.orEmpty()
            if (script.isNotBlank()) {
                scriptComputedRef.findAll(script).forEach { match ->
                    val dep = match.groupValues[1]
                    if (dep in declaredComputed && dep !in collected) {
                        queue.addLast(dep)
                    }
                }
            }
        }
        return collected
    }

    /**
     * 对被引用的动态参数做拓扑排序（带环路保护）：
     * 1. 显式依赖：脚本中访问了 `ctx.computed.<dep>` 则先算 `<dep>`；
     * 2. 请求槽位依赖：脚本中访问了 `ctx.path` / `ctx.query` / `ctx.headers` / `ctx.form` / `ctx.jsonBody`
     *    时，优先计算填充到对应槽位的其他动态参数，确保签名脚本读到的是已展开的真实请求内容。
     */
    private fun resolveEvaluationOrder(
        referencedKeys: Set<String>,
        effectiveComputed: Map<String, ComputedSpec>,
        pathTemplates: Iterable<String>,
        queryTemplates: Iterable<String>,
        headerTemplates: Iterable<String>,
        formTemplates: Iterable<String>,
        jsonBodyTemplates: Iterable<String>
    ): List<String> {
        val candidates = effectiveComputed.keys.filter { it in referencedKeys }
        val slotProducers = mapOf(
            "path" to extractComputedKeysFromTemplates(pathTemplates),
            "query" to extractComputedKeysFromTemplates(queryTemplates),
            "headers" to extractComputedKeysFromTemplates(headerTemplates),
            "form" to extractComputedKeysFromTemplates(formTemplates),
            "jsonBody" to extractComputedKeysFromTemplates(jsonBodyTemplates)
        )
        val deps = candidates.associateWith { key ->
            val script = effectiveComputed[key]?.script.orEmpty()
            buildSet {
                scriptComputedRef.findAll(script).forEach { match ->
                    val dep = match.groupValues[1]
                    if (dep != key && dep in referencedKeys) add(dep)
                }
                requestBodyOrUrlRef.findAll(script).forEach { match ->
                    val slot = match.groupValues[1]
                    slotProducers[slot]?.forEach { producer ->
                        if (producer != key && producer in referencedKeys) add(producer)
                    }
                }
            }
        }

        val result = ArrayList<String>(candidates.size)
        val visiting = HashSet<String>()
        val visited = HashSet<String>()

        fun visit(key: String) {
            if (key in visited || key in visiting) return
            visiting.add(key)
            deps[key]?.forEach { dep -> visit(dep) }
            visiting.remove(key)
            visited.add(key)
            result.add(key)
        }

        candidates.forEach(::visit)
        return result
    }

    private fun extractComputedKeysFromTemplates(templates: Iterable<String>): Set<String> = buildSet {
        templates.forEach { template ->
            placeholder.findAll(template).forEach { match ->
                val token = match.groupValues[1]
                if (token.startsWith("computed.")) {
                    val key = token.removePrefix("computed.").substringBefore('.')
                    if (key.isNotBlank()) add(key)
                }
            }
        }
    }

    private fun String.isAbsoluteUrl(): Boolean =
        startsWith("http://") || startsWith("https://")

    /** 用相同的 URL 路径处理签名上下文和最终请求，避免变量改变路径层级及查询参数。 */
    private fun absolutePath(
        url: HttpUrl,
        variables: Map<String, String>,
        partial: Boolean
    ): HttpUrl.Builder {
        val builder = url.newBuilder()
        url.pathSegments.forEachIndexed { index, segment ->
            if (placeholder.containsMatchIn(segment)) {
                val value = if (partial) expandAvailable(segment, variables) else expand(segment, variables)
                builder.setPathSegment(index, value)
            }
        }
        return builder
    }

    private fun expandPartialPath(
        rule: SourceRule,
        rawPath: String,
        variables: Map<String, String>
    ): String {
        if (rawPath.isAbsoluteUrl()) {
            return absolutePath(rawPath.toHttpUrl(), variables, partial = true).build().encodedPath
        }
        val expanded = expandAvailable(rawPath, variables)
        val basePath = rule.baseUrl.toHttpUrlOrNull()?.encodedPath?.trimEnd('/').orEmpty()
        val trimmedRel = expanded.substringBefore('?').trim('/')
        return when {
            trimmedRel.isEmpty() -> basePath.ifEmpty { "/" }
            basePath.isEmpty() || basePath == "/" -> "/$trimmedRel"
            else -> "$basePath/$trimmedRel"
        }
    }

    private fun expandPartialMap(
        raw: Map<String, String>,
        variables: Map<String, String>
    ): Map<String, String> = buildMap {
        raw.forEach { (k, v) ->
            val ek = expandAvailable(k, variables)
            val ev = expandAvailable(v, variables)
            // 尚未解析出 computed 占位符的条目不写入中间上下文，避免脚本读到字面量 "{computed.xxx}"
            if (!placeholder.containsMatchIn(ek) && !placeholder.containsMatchIn(ev)) {
                put(ek, ev)
            }
        }
    }

    private fun expandAvailable(template: String, variables: Map<String, String>): String =
        placeholder.replace(template) { match ->
            variables[match.groupValues[1]] ?: match.value
        }

    private fun buildUrlBuilder(
        rule: SourceRule,
        rawPath: String,
        variables: Map<String, String>
    ): HttpUrl.Builder {
        return if (rawPath.isAbsoluteUrl()) {
            val url = rawPath.toHttpUrl()
            val builder = absolutePath(url, variables, partial = false)
            if (placeholder.containsMatchIn(url.query.orEmpty())) {
                builder.query(null)
                for (index in 0 until url.querySize) {
                    val name = expand(url.queryParameterName(index), variables)
                    val value = url.queryParameterValue(index)?.let { expand(it, variables) }
                    builder.addQueryParameter(name, value)
                }
            }
            builder
        } else {
            // 保留 baseUrl 中已有的路径前缀（如 https://host/api.php），再按段拼接相对路径
            rule.baseUrl.trimEnd('/').toHttpUrl().newBuilder().apply {
                val segments = rawPath.substringBefore('?').trim('/').split('/').filter(String::isNotEmpty)
                segments.forEach { segment ->
                    val value = expand(segment, variables)
                    require(value != "." && value != "..") { "路径不能包含相对目录" }
                    addPathSegment(value)
                }
            }
        }
    }

    fun expand(template: String, variables: Map<String, String>): String =
        placeholder.replace(template) { match ->
            variables[match.groupValues[1]]
                ?: throw IllegalArgumentException("缺少规则变量: ${match.groupValues[1]}")
        }
}
