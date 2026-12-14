package com.xiaeer.tvbox.data.model

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

@Entity(
    tableName = "playback_progress",
    primaryKeys = ["variantId", "episodeId"],
    foreignKeys = [
        ForeignKey(
            entity = MediaVariant::class,
            parentColumns = ["id"],
            childColumns = ["variantId"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = MediaContent::class,
            parentColumns = ["id"],
            childColumns = ["contentId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["contentId", "lastPlayed"]), Index(value = ["variantId", "lastPlayed"])]
)
data class PlaybackProgress(
    val variantId: String,
    val episodeId: String,
    val contentId: String,
    val episodeIndex: Int,
    val episodeTitle: String?,
    val position: Long,
    val duration: Long,
    val lastPlayed: Long,
    val playGroupId: String? = null
)
