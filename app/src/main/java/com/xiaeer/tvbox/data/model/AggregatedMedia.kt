package com.xiaeer.tvbox.data.model

import androidx.room.Embedded
import androidx.room.Relation

data class AggregatedMedia(
    @Embedded val content: MediaContent,
    @Relation(parentColumn = "id", entityColumn = "contentId")
    val variants: List<MediaVariant>,
    @Embedded val latestProgress: PlaybackProgress?,
    val totalCount: Int
) {
    val preferredVariant: MediaVariant?
        get() {
            val progressVariantId = latestProgress?.variantId
            return variants.filterNot(MediaVariant::invalid)
                .maxByOrNull { it.lastSuccessAt ?: 0L }
                ?: variants.firstOrNull { it.id == progressVariantId }
                ?: variants.maxByOrNull { it.lastSuccessAt ?: 0L }
        }
}
