package com.xiaeer.tvbox.parser

import com.xiaeer.tvbox.network.NetworkClient
import com.xiaeer.tvbox.util.LogUtil
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 所有来源统一经由唯一的 v2 JSON 解析器。 */
class SourceParserFactory(private val networkClient: NetworkClient) {
    private val parser = ApiSourceParser(networkClient)
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        prettyPrint = true
        encodeDefaults = true
    }

    private fun decodeRule(raw: String): SourceRule {
        RuleValidator.checkInput(raw)
        return try {
            json.decodeFromString<SourceRule>(raw)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("规则 JSON 无法解析，请检查格式和字段类型", e)
        }
    }

    fun requireRule(raw: String): SourceRule {
        val rule = decodeRule(raw)
        val validation = RuleValidator.validate(rule)
        require(validation.isValid) { validation.errors.take(5).joinToString("\n") }
        return rule
    }

    fun requireImportableRule(raw: String): SourceRule {
        val rule = requireRule(raw)
        networkClient.checkRuleAddresses(rule)
        return rule
    }

    fun parseRule(ruleJson: String): SourceRule? = try {
        requireRule(ruleJson)
    } catch (e: IllegalArgumentException) {
        LogUtil.e("parseRule failed", e)
        null
    }

    fun validateRule(ruleJson: String): RuleValidationResult = try {
        RuleValidator.validate(decodeRule(ruleJson))
    } catch (e: IllegalArgumentException) {
        RuleValidationResult(listOf(e.message ?: "规则格式无效"))
    }

    fun encodeRule(rule: SourceRule): String = json.encodeToString(rule)

    suspend fun fetchCategories(rule: SourceRule) = parser.fetchCategories(rule)
    suspend fun fetchHomeList(rule: SourceRule, typeId1: String = "1") =
        parser.fetchHomeList(rule, typeId1)

    suspend fun fetchCategoryList(
        rule: SourceRule,
        categoryId: String,
        page: Int,
        filters: Map<String, String> = emptyMap()
    ) = parser.fetchCategoryList(rule, categoryId, page, filters)

    suspend fun fetchDetail(rule: SourceRule, vodId: String) = parser.fetchDetail(rule, vodId)
    suspend fun resolvePlayStream(rule: SourceRule, vodId: String, episode: ParsedEpisode) =
        parser.resolvePlayStream(rule, vodId, episode)

    suspend fun search(rule: SourceRule, keyword: String, page: Int = 1) =
        parser.search(rule, keyword, page)
}
