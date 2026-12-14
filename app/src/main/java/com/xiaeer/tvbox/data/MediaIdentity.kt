package com.xiaeer.tvbox.data

import java.text.Normalizer
import java.util.Locale

object MediaIdentity {
    private val separators = Regex("[\\s·•・_—–-]+")
    private val punctuation = Regex("[，,。.!！?？:：;；'\"“”‘’()（）【】\\[\\]{}]")
    private val spaces = Regex("\\s+")
    private val yearPattern = Regex("(?:19|20)\\d{2}")

    fun normalizeTitle(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .trim()
        .replace(separators, " ")
        .replace(punctuation, "")
        .replace(spaces, "")

    fun normalizeYear(value: String?): String? =
        value?.let { yearPattern.find(it)?.value }

    fun normalizeType(value: String?): String? {
        val normalized = value?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return null
        return when {
            normalized in setOf("电影", "影片", "movie", "film", "1") -> "movie"
            normalized in setOf("电视剧", "连续剧", "剧集", "tv", "series", "2") -> "series"
            normalized in setOf("综艺", "variety", "3") -> "variety"
            normalized in setOf("动漫", "动画", "anime", "4") -> "anime"
            normalized in setOf("短剧", "short_drama", "14") -> "short_drama"
            else -> normalized
        }
    }
}
