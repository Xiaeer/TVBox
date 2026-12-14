package com.xiaeer.tvbox.data.model

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "favorites")
data class Favorite(
    @PrimaryKey
    val mediaId: String,
    val title: String,
    val cover: String?,
    val sourceId: String?,
    val addedAt: Long
)
