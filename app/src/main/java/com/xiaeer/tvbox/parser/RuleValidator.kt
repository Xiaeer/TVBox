package com.xiaeer.tvbox.parser

import com.xiaeer.tvbox.network.MediaHeaders
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class RuleValidationResult(val errors: List<String>) {
    val isValid: Boolean get() = errors.isEmpty()
    fun message(): String = errors.joinToString("\n")
}

object RuleValidator {
    internal const val MAX_RULE_CHARS = 512 * 1024
    internal const val MAX_JSON_DEPTH = 96
    internal const val MAX_COMPUTED = 32
    internal const val MAX_EXPRESSION_CHARS = 8192

    /** 在反序列化递归字段前拒绝过深的输入，忽略字符串内部的括号。 */
    fun checkInput(raw: String) {
        require(raw.length <= MAX_RULE_CHARS) { "规则不能超过 $MAX_RULE_CHARS 个字符" }
        checkJsonDepth(raw)
    }

    internal fun checkJsonDepth(raw: String) {
        var depth = 0
        var quoted = false
        var escaped = false
        for (char in raw) {
            when {
                escaped -> escaped = false
                quoted && char == '\\' -> escaped = true
                char == '"' -> quoted = !quoted
                !quoted && (char == '[' || char == '{') -> {
                    depth++
                    require(depth <= MAX_JSON_DEPTH) { "JSON 嵌套不能超过 $MAX_JSON_DEPTH 层" }
                }
                !quoted && (char == ']' || char == '}') -> depth--
            }
        }
    }

    private val methods = setOf("GET", "POST")
    private val canonicalTypes = setOf("movie", "series", "variety", "anime", "short_drama")
    private val variables = setOf("categoryId", "typeId1", "typeId", "page", "pageSize", "keyword", "vodId")
    private val computedKeyPattern = Regex("""^[A-Za-z0-9_-]+$""")
    private val placeholderPattern = Regex("""\{([A-Za-z0-9_.-]+)\}""")

    fun validate(rule: SourceRule): RuleValidationResult {
        val errors = mutableListOf<String>()
        if (rule.schemaVersion != SourceRule.CURRENT_SCHEMA_VERSION) {
            errors += "$.schemaVersion 必须为 ${SourceRule.CURRENT_SCHEMA_VERSION}"
        }
        if (rule.name.isBlank()) errors += "$.name 不能为空"
        val base = rule.baseUrl.toHttpUrlOrNull()
        if (base == null || base.username.isNotEmpty() || base.password.isNotEmpty()) {
            errors += "$.baseUrl 必须为不含账号密码的 HTTP(S) 地址"
        }

        validateScript("$.preprocessScript", rule.preprocessScript, errors)
        validateScript("$.categories.preprocessScript", rule.categories.preprocessScript, errors)
        validateScript("$.detail.preprocessScript", rule.detail?.preprocessScript, errors)
        validateScript("$.play.preprocessScript", rule.play?.preprocessScript, errors)
        validateComputedMap("$.computed", rule.computed, errors)
        validateTemplateMap("$.headers", rule.headers, rule.computed.keys, errors)
        validateTemplateMap("$.defaultQuery", rule.defaultQuery, rule.computed.keys, errors)
        rule.play?.let { play ->
            validateScript("$.play.script", play.script, errors)
            play.request?.let { request ->
                validateRequest("$.play.request", request, rule, errors)
                if (play.urlPath.isBlank() && play.script.isBlank()) {
                    errors += "$.play 需要 urlPath 或 script"
                }
            }
        }
        rule.play?.headers?.forEach { (name, value) ->
            if (!MediaHeaders.accepts(name, value)) {
                errors += "$.play.headers 仅支持静态 User-Agent、Referer 和 Origin，地址不得带凭据、查询或片段"
            }
        }

        rule.timeSync?.let { sync ->
            if (sync.retryStatusCode !in 100..599) {
                errors += "$.timeSync.retryStatusCode 必须为有效 HTTP 状态码 (100..599)"
            }
        }

        if (rule.categories.static.isEmpty() && rule.categories.endpoint == null) {
            errors += "$.categories 必须配置 static 或 endpoint"
        }
        rule.categories.endpoint?.let {
            validateRequest("$.categories.endpoint", it, rule, errors)
        }
        rule.home?.let { validateEndpoint("$.home", it, rule, errors) }
        rule.browse?.let { validateEndpoint("$.browse", it, rule, errors) }
            ?: errors.add("$.browse 不能为空")
        rule.search?.let { validateEndpoint("$.search", it, rule, errors) }
        rule.detail?.let { detail ->
            validateRequest("$.detail.request", detail.request, rule, errors)
            validateFields("$.detail.fields", detail.fields, errors)
            if (detail.episodes.itemsPath.isBlank()) errors += "$.detail.episodes.itemsPath 不能为空"
            val canResolve = rule.play?.request != null || !rule.play?.script.isNullOrBlank()
            if (detail.episodes.url.path.isBlank() && (!canResolve || detail.episodes.id.path.isBlank())) {
                errors += "$.detail.episodes 需要 url 或可用于播放解析的 id"
            }
        } ?: errors.add("$.detail 不能为空")

        val duplicateFilters = rule.filters.groupingBy(FilterSpec::key).eachCount().filterValues { it > 1 }
        duplicateFilters.keys.forEach { errors += "$.filters 存在重复 key: $it" }
        rule.filters.forEachIndexed { index, filter ->
            if (filter.key.isBlank()) errors += "$.filters[$index].key 不能为空"
            if (filter.label.isBlank()) errors += "$.filters[$index].label 不能为空"
            if (filter.categoryOptions.isEmpty() && filter.options.none { it.value == filter.defaultValue }) {
                errors += "$.filters[$index].defaultValue 不在可选项中"
            }
            filter.categoryOptions.forEach { (categoryId, options) ->
                if (options.none { it.value == filter.defaultValue }) {
                    errors += "$.filters[$index].categoryOptions[$categoryId] 缺少默认值"
                }
            }
        }
        rule.mappings.mediaType.forEach { (key, value) ->
            if (key.isBlank() || value !in canonicalTypes) {
                errors += "$.mappings.mediaType[$key] 必须映射到规范媒体类型"
            }
        }
        return RuleValidationResult(errors)
    }

    private fun validateScript(path: String, script: String?, errors: MutableList<String>) {
        if (script != null && script.length > JsSandbox.MAX_SCRIPT_CHARS) {
            errors += "$path 长度不能超过 ${JsSandbox.MAX_SCRIPT_CHARS} 个字符"
        }
    }

    private fun validateComputedMap(
        path: String,
        computed: Map<String, ComputedSpec>,
        errors: MutableList<String>
    ) {
        if (computed.size > MAX_COMPUTED) {
            errors += "$path 最多允许 $MAX_COMPUTED 个计算项"
            return
        }
        computed.forEach { (key, spec) ->
            if (spec.expression.length > MAX_EXPRESSION_CHARS) {
                errors += "$path.$key.expression 超过表达式长度上限"
            }
            if (!computedKeyPattern.matches(key)) {
                errors += "$path.$key 命名仅支持字母、数字、下划线与短横线"
            }
            if (spec.expression.isBlank() && spec.script.isBlank()) {
                errors += "$path.$key 必须配置 expression 或 script"
            }
            validateScript("$path.$key.script", spec.script, errors)
        }
    }

    private fun validateTemplateMap(
        path: String,
        entries: Map<String, String>,
        declaredComputed: Set<String>,
        errors: MutableList<String>
    ) {
        val templates = entries.keys + entries.values
        validatePlaceholders(path, templates, declaredComputed, errors)
    }

    private fun validateEndpoint(
        path: String,
        endpoint: EndpointSpec,
        rule: SourceRule,
        errors: MutableList<String>
    ) {
        validateRequest("$path.request", endpoint.request, rule, errors)
        validateScript("$path.response.preprocessScript", endpoint.response.preprocessScript, errors)
        if (endpoint.response.itemsPath.isBlank()) errors += "$path.response.itemsPath 不能为空"
        validateFields("$path.response.fields", endpoint.response.fields, errors)
        if (endpoint.pagination.pageSize <= 0) errors += "$path.pagination.pageSize 必须大于 0"
    }

    private fun validateRequest(
        path: String,
        request: RequestSpec,
        rule: SourceRule,
        errors: MutableList<String>
    ) {
        if (request.method.uppercase() !in methods) errors += "$path.method 仅支持 GET/POST"
        if (request.path.isBlank()) errors += "$path.path 不能为空"
        if (request.path.startsWith("http://") || request.path.startsWith("https://")) {
            val authority = request.path.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            val absolute = request.path.toHttpUrlOrNull()
            if (absolute == null || absolute.username.isNotEmpty() || absolute.password.isNotEmpty() ||
                placeholderPattern.containsMatchIn(authority)
            ) {
                errors += "$path.path 必须使用固定的 HTTP(S) 主机和端口"
            }
        }
        if (!request.path.startsWith("http") && request.path.contains('?')) {
            errors += "$path.path 不能内嵌查询参数，请使用 query"
        }
        // 旧版 encodeDefaults 会为表单写入一个空对象。
        val hasBody = request.jsonBody != null && request.jsonBody != JsonObject(emptyMap())
        if (request.form.isNotEmpty() && hasBody) {
            errors += "$path 不能同时配置 form 和 jsonBody"
        }
        if (request.method.equals("GET", true) && hasBody) errors += "$path.jsonBody 仅用于 POST"
        validateComputedMap("$path.computed", request.computed, errors)

        val declaredComputed = rule.computed.keys + request.computed.keys
        if (declaredComputed.size > MAX_COMPUTED) {
            errors += "$path 合并后最多允许 $MAX_COMPUTED 个计算项"
        }
        val templates = buildList {
            add(request.path)
            addAll(request.headers.values)
            addAll(request.query.keys)
            addAll(request.query.values)
            addAll(request.form.values)
            try {
                addAll(JsonBodyTemplate.templates(request.jsonBody))
            } catch (e: IllegalArgumentException) {
                errors += "$path.${e.message}"
            }
        }
        validatePlaceholders(path, templates, declaredComputed, errors, rule.filters.map { it.key }.toSet())
    }

    private fun validatePlaceholders(
        path: String,
        templates: Iterable<String>,
        declaredComputed: Set<String>,
        errors: MutableList<String>,
        filters: Set<String>? = null
    ) {
        placeholderPattern.findAll(templates.joinToString("\n"))
            .map { it.groupValues[1] }
            .forEach { token ->
                when {
                    token in variables -> Unit
                    path == "$.play.request" && token in setOf("episodeUrl", "episodeId", "groupId") -> Unit
                    token.startsWith("filter.") -> {
                        if (filters != null && token.removePrefix("filter.") !in filters) {
                            errors += "$path 引用了未声明的筛选项: $token"
                        }
                    }
                    token.startsWith("computed.") -> {
                        val key = token.removePrefix("computed.").substringBefore('.')
                        if (key.isBlank() || key !in declaredComputed) {
                            errors += "$path 引用了未声明的动态参数: $token"
                        }
                    }
                    else -> errors += "$path 引用了未知变量: $token"
                }
            }
    }

    private fun validateFields(path: String, fields: MediaFields, errors: MutableList<String>) {
        val all = listOf(fields.id, fields.title, fields.cover, fields.summary, fields.actor, fields.director,
            fields.area, fields.year, fields.mediaType, fields.remarks, fields.score)
        if (all.any { it.transforms.size > 16 }) errors += "$path 每个字段最多允许 16 步转换"
        if (fields.id.path.isBlank()) errors += "$path.id.path 不能为空"
        if (fields.title.path.isBlank()) errors += "$path.title.path 不能为空"
    }
}
