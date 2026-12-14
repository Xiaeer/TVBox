package com.xiaeer.tvbox.data.model

import androidx.room.Entity

@Entity(tableName = "history", primaryKeys = ["mediaId", "episodeId"])
data class History(
    val mediaId: String,
    val episodeId: String,
    val title: String,
    val cover: String?,
    val sourceId: String?,
    val position: Long,
    val duration: Long?,
    val lastPlayed: Long
)
