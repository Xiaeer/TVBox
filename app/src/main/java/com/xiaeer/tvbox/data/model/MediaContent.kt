package com.xiaeer.tvbox.data.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "media_contents",
    indices = [
        Index(value = ["normalizedTitle", "year", "mediaType"]),
        Index(value = ["lastPlayedAt", "id"]),
        Index(value = ["favoriteAt", "id"])
    ]
)
data class MediaContent(
    @PrimaryKey val id: String,
    val normalizedTitle: String,
    val title: String,
    val year: String?,
    val mediaType: String?,
    val cover: String?,
    val favoriteAt: Long?,
    val createdAt: Long,
    val updatedAt: Long,
    val lastPlayedAt: Long?,
    val coverSourceId: String? = null
)
