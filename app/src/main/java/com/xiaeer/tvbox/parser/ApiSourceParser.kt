package com.xiaeer.tvbox.parser

import com.xiaeer.tvbox.network.MediaHeaders
import com.xiaeer.tvbox.network.NetworkClient
import com.xiaeer.tvbox.network.isCredentialHeader
import com.xiaeer.tvbox.util.LogUtil
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.TreeMap

/** 单一 v2 JSON API 解析器。 */
class ApiSourceParser(private val networkClient: NetworkClient?) {
    internal constructor() : this(null)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private data class JsonFetchResult(
        val element: JsonElement? = null,
        val errorMessage: String? = null
    )

    suspend fun fetchCategories(rule: SourceRule): List<ParsedCategory> {
        if (rule.categories.static.isNotEmpty()) {
            return rule.categories.static.map(::mapStaticCategory)
        }
        val request = rule.categories.endpoint ?: return emptyList()
        val root = requestJson(rule, request, emptyMap(), rule.categories.preprocessScript).element ?: return emptyList()
        val list = JsonPathReader.read(root, rule.categories.itemsPath) as? JsonArray ?: return emptyList()
        return list.mapNotNull { item ->
            val id = JsonPathReader.text(item, rule.categories.id) ?: return@mapNotNull null
            val name = JsonPathReader.text(item, rule.categories.name) ?: return@mapNotNull null
            val children = if (rule.categories.childrenPath.isBlank()) emptyList() else {
                (JsonPathReader.read(item, rule.categories.childrenPath) as? JsonArray)
                    ?.mapNotNull { child ->
                        val childId = JsonPathReader.text(child, rule.categories.childId) ?: return@mapNotNull null
                        val childName = JsonPathReader.text(child, rule.categories.childName) ?: return@mapNotNull null
                        ParsedCategory(childId, childName)
                    }.orEmpty()
            }
            ParsedCategory(id, name, children)
        }
    }

    suspend fun fetchHomeList(rule: SourceRule, categoryId: String): ParserResult {
        val endpoint = rule.home ?: rule.browse ?: return ParserResult(emptyList())
        val defaults = rule.filters.filter { it.appliesTo(categoryId) }
            .associate { it.key to it.defaultValue }
        return fetchList(rule, endpoint, variables(categoryId, endpoint.pagination.pageStart, endpoint, defaults))
    }

    suspend fun fetchCategoryList(
        rule: SourceRule,
        categoryId: String,
        page: Int,
        filters: Map<String, String>
    ): ParserResult {
        val endpoint = rule.browse ?: return ParserResult(emptyList())
        return fetchList(rule, endpoint, variables(categoryId, page, endpoint, filters))
    }

    suspend fun search(rule: SourceRule, keyword: String, page: Int): ParserResult {
        val endpoint = rule.search ?: return ParserResult(emptyList())
        val variables = mapOf(
            "keyword" to keyword,
            "page" to page.toString(),
            "pageSize" to endpoint.pagination.pageSize.toString()
        )
        return fetchList(rule, endpoint, variables)
    }

    suspend fun fetchDetail(rule: SourceRule, vodId: String): ParsedMediaItem? {
        val spec = rule.detail ?: return null
        val root = requestJson(rule, spec.request, mapOf("vodId" to vodId), spec.preprocessScript).element ?: return null
        val data = JsonPathReader.read(root, spec.dataPath) ?: return null
        if (matchesAny(data, spec.exclude)) return null
        if (!hasRequiredFields(data, spec.fields)) return null
        val title = JsonPathReader.text(data, spec.fields.title) ?: return null
        val id = JsonPathReader.text(data, spec.fields.id) ?: vodId
        return mediaItem(data, spec.fields, rule, id, title).copy(
            playGroups = extractPlayGroups(data, spec.episodes, rule.play)
        )
    }

    suspend fun resolvePlayStream(rule: SourceRule, vodId: String, episode: ParsedEpisode): ResolvedPlayStream? {
        val play = rule.play
        val budget = ScriptBudget()
        val variables = mapOf(
            "vodId" to vodId,
            "episodeId" to episode.id.orEmpty(),
            "groupId" to episode.groupId.orEmpty(),
            "episodeUrl" to episode.playUrl
        )
        val headers = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
        headers.putAll(MediaHeaders.forPlayback(rule))
        fun mergeHeaders(element: JsonElement?) {
            if (element !is JsonObject) return
            element.forEach { (name, value) ->
                if (value is JsonPrimitive && value.isString && MediaHeaders.accepts(name, value.content)) {
                    headers[name] = value.content
                }
            }
        }

        var url = episode.playUrl
        val response = play?.request?.let { request ->
            val result = requestJson(rule, request, variables, play.preprocessScript, budget).element ?: return null
            url = JsonPathReader.scalar(result, play.urlPath).orEmpty()
            if (play.headersPath.isNotBlank()) mergeHeaders(JsonPathReader.read(result, play.headersPath))
            result
        }
        if (play != null && play.script.isNotBlank()) {
            val context = buildJsonObject {
                put("vars", buildJsonObject { variables.forEach { (key, value) -> put(key, value) } })
                put("url", url)
                if (response != null) put("response", response)
            }
            val output = JsSandbox.evaluate(play.script, context, budget = budget)
            url = when {
                output is JsonPrimitive && output.isString -> output.content
                output is JsonObject -> {
                    mergeHeaders(output["headers"])
                    JsonPathReader.scalar(output, "$.url") ?: return null
                }
                else -> return null
            }
        }
        val parsed = url.toHttpUrlOrNull() ?: return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        return ResolvedPlayStream(parsed.toString(), headers.toMap())
    }

    private suspend fun fetchList(
        rule: SourceRule,
        endpoint: EndpointSpec,
        variables: Map<String, String>
    ): ParserResult {
        val fetched = requestJson(rule, endpoint.request, variables, endpoint.response.preprocessScript)
        val root = fetched.element
            ?: return ParserResult(emptyList(), errorMessage = fetched.errorMessage ?: "网络请求或响应解析失败")
        return parseListResponse(rule, endpoint, root)
    }

    internal suspend fun parseListResponse(
        rule: SourceRule,
        endpoint: EndpointSpec,
        body: String
    ): ParserResult {
        val script = endpoint.response.preprocessScript ?: rule.preprocessScript
        val fetched = decodeResponse(NetworkClient.NetworkResponse(200, body), script)
        val root = fetched.element ?: return ParserResult(emptyList(), errorMessage = fetched.errorMessage)
        return parseListResponse(rule, endpoint, root)
    }

    private fun parseListResponse(
        rule: SourceRule,
        endpoint: EndpointSpec,
        root: JsonElement
    ): ParserResult {
        val response = endpoint.response
        if (response.businessCodePath.isNotBlank() && response.businessSuccessValues.isNotEmpty()) {
            val code = JsonPathReader.scalar(root, response.businessCodePath)
            if (code !in response.businessSuccessValues) {
                return ParserResult(emptyList(), errorMessage = "接口返回业务错误，请检查数据源配置")
            }
        }
        val array = JsonPathReader.read(root, response.itemsPath)
        val list = when (array) {
            null -> emptyList()
            is JsonArray -> array
            else -> return ParserResult(emptyList(), errorMessage = "接口返回的列表格式与规则不符")
        }
        val items = list.mapNotNull { item ->
            if (matchesAny(item, response.exclude)) return@mapNotNull null
            if (!hasRequiredFields(item, response.fields)) return@mapNotNull null
            val id = JsonPathReader.text(item, response.fields.id) ?: return@mapNotNull null
            val title = JsonPathReader.text(item, response.fields.title) ?: return@mapNotNull null
            mediaItem(item, response.fields, rule, id, title)
        }
        val pageCount = when {
            response.pageCountPath.isNotBlank() ->
                (JsonPathReader.read(root, response.pageCountPath) as? JsonPrimitive)?.intOrNull ?: 0
            response.totalPath.isNotBlank() -> {
                val total = (JsonPathReader.read(root, response.totalPath) as? JsonPrimitive)?.intOrNull ?: 0
                if (total > 0) (total + endpoint.pagination.pageSize - 1) / endpoint.pagination.pageSize else 0
            }
            else -> 0
        }
        return ParserResult(items = items, pageCount = pageCount)
    }

    private suspend fun requestJson(
        rule: SourceRule,
        request: RequestSpec,
        variables: Map<String, String>,
        preprocessScript: String?,
        budget: ScriptBudget = ScriptBudget()
    ): JsonFetchResult {
        val client = networkClient ?: return JsonFetchResult(errorMessage = "未初始化网络客户端")
        val script = preprocessScript ?: rule.preprocessScript
        val response = client.execute(rule, request, variables, preprocess = script.isNotBlank(), budget = budget)
        if (!response.isSuccessful) {
            return JsonFetchResult(errorMessage = response.errorMessage ?: "HTTP 请求失败 (${response.code})")
        }
        return decodeResponse(response, script, budget)
    }

    private suspend fun decodeResponse(
        response: NetworkClient.NetworkResponse,
        script: String,
        budget: ScriptBudget = ScriptBudget()
    ): JsonFetchResult {
        val body = if (script.isBlank()) {
            response.body
        } else {
            if (response.body.length > JsSandbox.MAX_CONTEXT_CHARS) {
                return JsonFetchResult(errorMessage = "响应超出脚本处理上限")
            }
            val context = buildJsonObject {
                put("body", response.body)
                put("statusCode", response.code)
                put("headers", buildJsonObject {
                    response.headers.forEach { (key, value) ->
                        if (!isCredentialHeader(key)) put(key.lowercase(), value)
                    }
                })
            }
            val result = JsSandbox.evaluate(script, context, budget = budget)
            when {
                result is JsonObject || result is JsonArray -> return JsonFetchResult(element = result)
                result is JsonPrimitive && result.isString -> result.content
                else -> return JsonFetchResult(errorMessage = "响应预处理失败，请检查脚本和输入输出长度")
            }
        }
        return try {
            RuleValidator.checkJsonDepth(body)
            val element = if (script.isBlank()) json.parseToJsonElement(body) else Json.parseToJsonElement(body)
            JsonFetchResult(element = element)
        } catch (e: Exception) {
            LogUtil.e("Invalid JSON response", e)
            JsonFetchResult(errorMessage = "响应不是有效 JSON")
        }
    }

    private fun mediaItem(
        element: JsonElement,
        fields: MediaFields,
        rule: SourceRule,
        id: String,
        title: String
    ): ParsedMediaItem {
        val rawType = JsonPathReader.text(element, fields.mediaType)
        val canonicalType = rawType?.let { rule.mappings.mediaType[it] ?: it }
        val cover = JsonPathReader.text(element, fields.cover)?.let { raw ->
            if (raw.startsWith("http://") || raw.startsWith("https://") || rule.imagePrefix.isBlank()) raw
            else rule.imagePrefix + raw
        }
        return ParsedMediaItem(
            id = id,
            title = title,
            cover = cover,
            summary = JsonPathReader.text(element, fields.summary),
            actor = JsonPathReader.text(element, fields.actor),
            director = JsonPathReader.text(element, fields.director),
            area = JsonPathReader.text(element, fields.area),
            year = JsonPathReader.text(element, fields.year),
            mediaType = canonicalType,
            remarks = JsonPathReader.text(element, fields.remarks),
            score = JsonPathReader.text(element, fields.score)
        )
    }

    internal fun extractPlayGroups(data: JsonElement, spec: EpisodeSpec, play: PlaySpec?): List<ParsedPlayGroup> {
        if (spec.groupsPath.isBlank()) {
            val episodes = extractEpisodes(data, spec, play, null)
            return if (episodes.isEmpty()) emptyList() else listOf(ParsedPlayGroup(null, "", episodes))
        }
        val groups = JsonPathReader.read(data, spec.groupsPath) as? JsonArray ?: return emptyList()
        return groups.mapIndexedNotNull { index, group ->
            val name = JsonPathReader.text(group, spec.groupName)
            val id = JsonPathReader.text(group, spec.groupId) ?: name ?: (index + 1).toString()
            val episodes = extractEpisodes(group, spec, play, id)
            if (episodes.isEmpty()) return@mapIndexedNotNull null
            ParsedPlayGroup(id, name ?: "线路 ${index + 1}", episodes)
        }
    }

    private fun extractEpisodes(
        data: JsonElement,
        spec: EpisodeSpec,
        play: PlaySpec?,
        groupId: String?
    ): List<ParsedEpisode> {
        val array = JsonPathReader.read(data, spec.itemsPath) as? JsonArray ?: return emptyList()
        return array.mapIndexedNotNull { index, item ->
            if (matchesAny(item, spec.exclude)) return@mapIndexedNotNull null
            val id = JsonPathReader.text(item, spec.id)
            val url = JsonPathReader.text(item, spec.url).orEmpty()
            if (url.isBlank() && (id == null || (play?.request == null && play?.script.isNullOrBlank()))) {
                return@mapIndexedNotNull null
            }
            val vip = JsonPathReader.text(item, spec.vip)?.toBooleanStrictOrNull() ?: false
            ParsedEpisode(
                index = index + 1,
                title = JsonPathReader.text(item, spec.title),
                groupId = groupId,
                id = id,
                playUrl = url,
                vip = vip
            )
        }
    }

    private fun matchesAny(item: JsonElement, filters: List<ItemFilterSpec>): Boolean =
        filters.any { filter ->
            val actual = JsonPathReader.scalar(item, filter.path)
            when (filter.operator) {
                "notEquals" -> actual != filter.value
                "blank" -> actual.isNullOrBlank()
                "truthy" -> actual.equals("true", true) || actual == "1"
                else -> actual.equals(filter.value, ignoreCase = true)
            }
        }

    private fun hasRequiredFields(item: JsonElement, fields: MediaFields): Boolean =
        listOf(
            fields.id,
            fields.title,
            fields.cover,
            fields.summary,
            fields.actor,
            fields.director,
            fields.area,
            fields.year,
            fields.mediaType,
            fields.remarks,
            fields.score
        ).all { field -> !field.required || JsonPathReader.text(item, field) != null }

    private fun variables(
        categoryId: String,
        page: Int,
        endpoint: EndpointSpec,
        filters: Map<String, String>
    ): Map<String, String> = buildMap {
        put("categoryId", categoryId)
        put("typeId1", categoryId)
        put("typeId", categoryId)
        put("page", page.toString())
        put("pageSize", endpoint.pagination.pageSize.toString())
        filters.forEach { (key, value) -> put("filter.$key", value) }
    }

    private fun mapStaticCategory(category: StaticCategory): ParsedCategory =
        ParsedCategory(category.id, category.name, category.children.map(::mapStaticCategory))
}
