package com.xiaeer.tvbox.parser

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** 唯一运行时规则格式。旧规则只会被迁移为该格式，不参与运行时解析。 */
@Serializable
data class SourceRule(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val name: String = "",
    val baseUrl: String = "",
    val headers: Map<String, String> = emptyMap(),
    val defaultQuery: Map<String, String> = emptyMap(),
    val imagePrefix: String = "",
    val preprocessScript: String = "",
    val computed: Map<String, ComputedSpec> = emptyMap(),
    val timeSync: TimeSyncConfig? = null,
    val categories: CategoriesSpec = CategoriesSpec(),
    val home: EndpointSpec? = null,
    val browse: EndpointSpec? = null,
    val search: EndpointSpec? = null,
    val detail: DetailSpec? = null,
    val play: PlaySpec? = null,
    val filters: List<FilterSpec> = emptyList(),
    val mappings: RuleMappings = RuleMappings()
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
    }
}

/** 仅用于媒体请求。显式配置空对象时不继承源请求头。 */
@Serializable
data class PlaySpec(
    val request: RequestSpec? = null,
    val preprocessScript: String? = null,
    val urlPath: String = "$.data.url",
    val headersPath: String = "",
    val script: String = "",
    val headers: Map<String, String> = emptyMap()
)

/**
 * 通用动态计算参数定义：
 * - `expression`：轻量内置表达式（不启动 QuickJS）
 * - `script`：纯计算 QuickJS 沙箱脚本，可返回单值（字符串/数字）或多字段 JSON 对象
 *
 * 在请求的 `path` / `query` / `headers` / `form` / `jsonBody` 中通过 `{computed.<key>}`
 * 或 `{computed.<key>.<field>}` 按需引用，未被引用的计算项不会执行。
 */
@Serializable
data class ComputedSpec(
    val expression: String = "",
    val script: String = ""
)

/**
 * 站点级服务器时钟校准与失败重试策略（与具体参数名/算法解耦）。
 */
@Serializable
data class TimeSyncConfig(
    val enabled: Boolean = true,
    val retryStatusCode: Int = 401
)

@Serializable
data class RequestSpec(
    val method: String = "GET",
    val path: String,
    val headers: Map<String, String> = emptyMap(),
    val query: Map<String, String> = emptyMap(),
    val form: Map<String, String> = emptyMap(),
    val jsonBody: JsonElement? = null,
    val omitIfBlank: Boolean = false,
    val computed: Map<String, ComputedSpec> = emptyMap(),
    val inheritDefaultHeaders: Boolean = true,
    val inheritDefaultQuery: Boolean = true
)

@Serializable
data class EndpointSpec(
    val request: RequestSpec,
    val response: ResponseSpec,
    val pagination: PaginationSpec = PaginationSpec()
)

@Serializable
data class ResponseSpec(
    val preprocessScript: String? = null,
    val itemsPath: String = "$.data.list",
    val totalPath: String = "",
    val pageCountPath: String = "",
    val businessCodePath: String = "",
    val businessSuccessValues: List<String> = emptyList(),
    val fields: MediaFields = MediaFields(),
    val exclude: List<ItemFilterSpec> = emptyList()
)

@Serializable
data class PaginationSpec(
    val pageStart: Int = 1,
    val pageSize: Int = 18
)

@Serializable
data class MediaFields(
    val id: FieldSpec = FieldSpec(required = true),
    val title: FieldSpec = FieldSpec(required = true),
    val cover: FieldSpec = FieldSpec(),
    val summary: FieldSpec = FieldSpec(),
    val actor: FieldSpec = FieldSpec(),
    val director: FieldSpec = FieldSpec(),
    val area: FieldSpec = FieldSpec(),
    val year: FieldSpec = FieldSpec(),
    val mediaType: FieldSpec = FieldSpec(),
    val remarks: FieldSpec = FieldSpec(),
    val score: FieldSpec = FieldSpec()
)

@Serializable
data class FieldSpec(
    val path: String = "",
    val fallbackPaths: List<String> = emptyList(),
    val required: Boolean = false,
    val prefix: String = "",
    val valueMap: Map<String, String> = emptyMap(),
    val transforms: List<FieldTransform> = emptyList()
)

@Serializable
data class FieldTransform(
    val name: String,
    val args: List<String> = emptyList()
)

@Serializable
data class ItemFilterSpec(
    val path: String,
    val operator: String = "equals",
    val value: String = "true"
)

@Serializable
data class CategoriesSpec(
    val preprocessScript: String? = null,
    val static: List<StaticCategory> = emptyList(),
    val endpoint: RequestSpec? = null,
    val itemsPath: String = "$.data",
    val id: FieldSpec = FieldSpec(path = "$.id", required = true),
    val name: FieldSpec = FieldSpec(path = "$.name", required = true),
    val childrenPath: String = "",
    val childId: FieldSpec = FieldSpec(path = "$.id", required = true),
    val childName: FieldSpec = FieldSpec(path = "$.name", required = true)
)

@Serializable
data class StaticCategory(
    val id: String,
    val name: String,
    val children: List<StaticCategory> = emptyList()
)

@Serializable
data class DetailSpec(
    val preprocessScript: String? = null,
    val request: RequestSpec,
    val dataPath: String = "$.data",
    val fields: MediaFields,
    val exclude: List<ItemFilterSpec> = emptyList(),
    val episodes: EpisodeSpec = EpisodeSpec()
)

@Serializable
data class EpisodeSpec(
    val groupsPath: String = "",
    val groupId: FieldSpec = FieldSpec(path = "$.id"),
    val groupName: FieldSpec = FieldSpec(path = "$.name"),
    val id: FieldSpec = FieldSpec(),
    val itemsPath: String = "$.urls",
    val title: FieldSpec = FieldSpec(path = "$.title"),
    val url: FieldSpec = FieldSpec(path = "$.url", required = true),
    val vip: FieldSpec = FieldSpec(),
    val exclude: List<ItemFilterSpec> = emptyList()
)

@Serializable
data class FilterSpec(
    val key: String,
    val label: String,
    val defaultValue: String,
    val categories: List<String> = emptyList(),
    val options: List<FilterOption> = emptyList(),
    val categoryOptions: Map<String, List<FilterOption>> = emptyMap()
) {
    fun optionsFor(categoryId: String): List<FilterOption> =
        categoryOptions[categoryId] ?: options

    fun appliesTo(categoryId: String): Boolean =
        categories.isEmpty() || categoryId in categories
}

@Serializable
data class FilterOption(val label: String, val value: String)

@Serializable
data class RuleMappings(
    val mediaType: Map<String, String> = emptyMap()
)

data class ParserResult(
    val items: List<ParsedMediaItem>,
    val nextPageUrl: String? = null,
    val pageCount: Int = 0,
    val errorMessage: String? = null
)

@Serializable
data class ParsedMediaItem(
    val id: String,
    val title: String,
    val cover: String? = null,
    val summary: String? = null,
    val actor: String? = null,
    val director: String? = null,
    val area: String? = null,
    val year: String? = null,
    val mediaType: String? = null,
    val remarks: String? = null,
    val score: String? = null,
    val categories: List<String> = emptyList(),
    val playGroups: List<ParsedPlayGroup> = emptyList(),
    val sourceId: String? = null
) {
    val episodes: List<ParsedEpisode> get() = playGroups.firstOrNull()?.episodes.orEmpty()
}

@Serializable
data class ParsedPlayGroup(
    val id: String?,
    val name: String,
    val episodes: List<ParsedEpisode>
) {
    /** 切线时只用可确认的同一集续播，避免缺集或排序不同导致串集。 */
    fun matchingIndex(episodeId: String?, title: String?): Int? {
        if (episodeId != null) {
            return episodes.indices.singleOrNull { episodes[it].id == episodeId }
        }
        if (title.isNullOrBlank()) return null
        return episodes.indices.singleOrNull { episodes[it].title == title }
    }
}

@Serializable
data class ParsedEpisode(
    val index: Int,
    val title: String? = null,
    val playUrl: String,
    val vip: Boolean = false,
    val id: String? = null,
    val groupId: String? = null
) {
    val progressId: String get() = if (id == null) "episode:$index" else "id:$id"
}

data class ResolvedPlayStream(
    val url: String,
    val headers: Map<String, String>
)

@Serializable
data class ParsedCategory(
    val id: String,
    val name: String,
    val children: List<ParsedCategory> = emptyList()
)
