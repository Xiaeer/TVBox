package com.xiaeer.tvbox.data.model

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "media_items")
data class MediaItem(
    @PrimaryKey
    val id: String,
    val title: String,
    val cover: String?,
    val summary: String?,
    val categories: List<String>?,
    val sourceId: String?
)
