package com.xiaeer.tvbox.data.model

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "media_variants",
    foreignKeys = [
        ForeignKey(
            entity = MediaContent::class,
            parentColumns = ["id"],
            childColumns = ["contentId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["contentId"]),
        Index(value = ["sourceId", "mediaId"], unique = true)
    ]
)
data class MediaVariant(
    @PrimaryKey val id: String,
    val contentId: String,
    val sourceId: String?,
    val sourceName: String,
    val mediaId: String,
    val lastSuccessAt: Long?,
    val invalid: Boolean,
    val updatedAt: Long
)
