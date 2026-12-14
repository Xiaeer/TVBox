package com.xiaeer.tvbox.network

import com.xiaeer.tvbox.data.model.MediaContent
import com.xiaeer.tvbox.parser.ParsedMediaItem
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** 同一 CDN 地址可能按来源返回不同内容。来源标识仅用于进程内请求和本地缓存。 */
@ConsistentCopyVisibility
data class SourceCover private constructor(val sourceId: String, val url: String) {
    val cacheKey: String get() = "cover:$sourceId:$url"

    companion object {
        fun from(sourceId: String?, url: String?): SourceCover? {
            val address = url?.trim() ?: return null
            if (sourceId.isNullOrBlank()) return null
            if (!address.startsWith("https://", true) && !address.startsWith("http://", true)) return null
            val parsed = address.toHttpUrlOrNull() ?: return null
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
            return SourceCover(sourceId, address)
        }
    }
}

val ParsedMediaItem.sourceCover: SourceCover? get() = SourceCover.from(sourceId, cover)
val MediaContent.sourceCover: SourceCover? get() = SourceCover.from(coverSourceId, cover)
