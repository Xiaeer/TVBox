package com.xiaeer.tvbox.parser

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.decodeFromJsonElement

data class LegacyMigrationResult(val rule: SourceRule? = null, val error: String? = null)

/**
 * 一次性把旧 API JSON 投影到 v2。这里不定义旧版领域模型，也不会执行旧规则。
 */
object LegacyRuleMigrator {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun migrate(raw: String): LegacyMigrationResult {
        return try {
            RuleValidator.checkInput(raw)
            val root = json.parseToJsonElement(raw) as? JsonObject
                ?: return LegacyMigrationResult(error = "规则根节点不是对象")
            if (root.int("schemaVersion") == SourceRule.CURRENT_SCHEMA_VERSION) {
                val rule = json.decodeFromJsonElement<SourceRule>(root)
                val validation = RuleValidator.validate(rule)
                return if (validation.isValid) LegacyMigrationResult(rule = rule)
                else LegacyMigrationResult(error = validation.message())
            }
            if (root.string("type", "api") != "api") {
                return LegacyMigrationResult(error = "旧 HTML 规则需重新导入 v2")
            }
            val categoriesObject = root.obj("categories")
            val staticCategories = categoriesObject?.array("staticCategories")
                ?.mapNotNull(::parseStaticCategory).orEmpty()
            val rule = SourceRule(
                name = root.string("name"),
                baseUrl = root.string("baseUrl"),
                headers = root.stringMap("headers"),
                imagePrefix = root.string("imagePrefix"),
                categories = CategoriesSpec(
                    static = staticCategories,
                    endpoint = categoriesObject?.string("url")?.takeIf(String::isNotBlank)?.let {
                        legacyRequest(categoriesObject.string("method", "GET"), it)
                    },
                    itemsPath = categoriesObject?.string("listPath", "$.data") ?: "$.data",
                    id = legacyField(categoriesObject?.string("idField", "id") ?: "id", required = true),
                    name = legacyField(categoriesObject?.string("nameField", "name") ?: "name", required = true),
                    childrenPath = categoriesObject?.string("childrenField")?.takeIf(String::isNotBlank)
                        ?.let { "$.${it}" }.orEmpty(),
                    childId = legacyField(categoriesObject?.string("childrenIdField", "id") ?: "id", required = true),
                    childName = legacyField(categoriesObject?.string("childrenNameField", "name") ?: "name", required = true)
                ),
                home = root.obj("homeList")?.let { migrateList(it, 18) },
                browse = root.obj("categoryList")?.let { migrateList(it, 18) },
                search = root.obj("search")?.let { migrateList(it, 12) },
                detail = root.obj("detail")?.let(::migrateDetail)
            )
            val validation = RuleValidator.validate(rule)
            if (validation.isValid) LegacyMigrationResult(rule = rule)
            else LegacyMigrationResult(error = validation.message())
        } catch (e: Exception) {
            LegacyMigrationResult(error = e.message ?: "旧规则转换失败")
        }
    }

    private fun migrateList(obj: JsonObject, defaultPageSize: Int): EndpointSpec {
        val coverPrefix = obj.string("coverPrefix")
        return EndpointSpec(
            request = legacyRequest(obj.string("method", "GET"), obj.string("url")),
            response = ResponseSpec(
                itemsPath = obj.string("listPath", "$.data.list"),
                totalPath = obj.string("totalPath"),
                fields = MediaFields(
                    id = legacyField(obj.string("idField", "id"), required = true),
                    title = legacyField(obj.string("titleField", "name"), required = true),
                    cover = legacyField(obj.string("coverField"), prefix = coverPrefix),
                    remarks = legacyField(obj.string("remarksField")),
                    score = legacyField(obj.string("scoreField")),
                    year = legacyField(obj.string("yearField")),
                    mediaType = legacyField(obj.string("mediaTypeField")),
                    area = legacyField(obj.string("areaField"))
                )
            ),
            pagination = PaginationSpec(
                pageStart = obj.int("pageStart", 1),
                pageSize = obj.int("pageSize", defaultPageSize)
            )
        )
    }

    private fun migrateDetail(obj: JsonObject): DetailSpec = DetailSpec(
        request = legacyRequest(obj.string("method", "GET"), obj.string("url")),
        dataPath = "$",
        fields = MediaFields(
            id = FieldSpec(path = "$.data.id", fallbackPaths = listOf("$.id")),
            title = FieldSpec(path = obj.string("titlePath", "$.data.name"), required = true),
            cover = FieldSpec(path = obj.string("coverPath"), prefix = obj.string("coverPrefix")),
            actor = FieldSpec(path = obj.string("actorPath")),
            director = FieldSpec(path = obj.string("directorPath")),
            summary = FieldSpec(path = obj.string("summaryPath")),
            area = FieldSpec(path = obj.string("areaPath")),
            year = FieldSpec(path = obj.string("yearPath")),
            mediaType = FieldSpec(path = obj.string("mediaTypePath")),
            remarks = FieldSpec(path = obj.string("remarksPath"))
        ),
        episodes = EpisodeSpec(
            itemsPath = obj.string("episodesPath", "$.data.urls"),
            title = legacyField(obj.string("episodeTitleField", "title")),
            url = legacyField(obj.string("episodeUrlField", "url"), required = true),
            vip = legacyField(obj.string("episodeVipField")),
            exclude = if (obj.bool("filterVip") && obj.string("episodeVipField").isNotBlank()) {
                listOf(ItemFilterSpec("$.${obj.string("episodeVipField")}", value = "true"))
            } else emptyList()
        )
    )

    private fun legacyField(field: String, required: Boolean = false, prefix: String = ""): FieldSpec =
        FieldSpec(path = field.takeIf(String::isNotBlank)?.let { if (it.startsWith("$")) it else "$.${it}" }.orEmpty(), required = required, prefix = prefix)

    private fun legacyRequest(method: String, url: String): RequestSpec {
        val query = url.substringAfter('?', "").split('&').mapNotNull { pair ->
            if (pair.isBlank()) return@mapNotNull null
            val key = pair.substringBefore('=')
            val value = pair.substringAfter('=', "")
            key to value
        }.toMap()
        return RequestSpec(method = method, path = url.substringBefore('?'), query = query)
    }

    private fun parseStaticCategory(element: JsonElement): StaticCategory? {
        val obj = element as? JsonObject ?: return null
        val id = obj.string("id").takeIf(String::isNotBlank) ?: return null
        return StaticCategory(
            id = id,
            name = obj.string("name"),
            children = obj.array("children")?.mapNotNull(::parseStaticCategory).orEmpty()
        )
    }

    private fun JsonObject.obj(key: String) = this[key] as? JsonObject
    private fun JsonObject.array(key: String) = this[key] as? JsonArray
    private fun JsonObject.string(key: String, default: String = "") =
        (this[key] as? JsonPrimitive)?.contentOrNull ?: default
    private fun JsonObject.int(key: String, default: Int = 0) =
        (this[key] as? JsonPrimitive)?.intOrNull ?: default
    private fun JsonObject.bool(key: String) =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: false
    private fun JsonObject.stringMap(key: String): Map<String, String> =
        obj(key)?.mapValues { (_, value) -> (value as? JsonPrimitive)?.contentOrNull.orEmpty() }.orEmpty()
}
