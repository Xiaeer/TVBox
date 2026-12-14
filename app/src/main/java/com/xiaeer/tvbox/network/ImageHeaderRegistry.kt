package com.xiaeer.tvbox.network

import com.xiaeer.tvbox.parser.SourceRule
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 只在规则声明的图片或接口来源上使用静态媒体请求头。
 */
internal class ImageHeaderRegistry(rule: SourceRule) {
    private val headers = MediaHeaders.filter(rule.headers)
    private val origins: Set<HttpOrigin>

    init {
        val urls = buildList {
            if (rule.imagePrefix.isNotBlank()) add(rule.imagePrefix)
            if (rule.baseUrl.isNotBlank()) add(rule.baseUrl)
            rule.home?.response?.fields?.cover?.prefix?.takeIf(String::isNotBlank)?.let(::add)
            rule.browse?.response?.fields?.cover?.prefix?.takeIf(String::isNotBlank)?.let(::add)
            rule.search?.response?.fields?.cover?.prefix?.takeIf(String::isNotBlank)?.let(::add)
            rule.detail?.fields?.cover?.prefix?.takeIf(String::isNotBlank)?.let(::add)
        }
        origins = urls.mapNotNull { it.toHttpUrlOrNull()?.origin }.toSet()
    }

    fun headersFor(url: HttpUrl): Map<String, String> =
        if (url.origin in origins) headers else emptyMap()
}
