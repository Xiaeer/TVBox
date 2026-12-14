package com.xiaeer.tvbox.data.model

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "episodes")
data class Episode(
    @PrimaryKey
    val id: String,
    val mediaId: String,
    val title: String?,
    val playUrl: String,
    val `index`: Int
)
