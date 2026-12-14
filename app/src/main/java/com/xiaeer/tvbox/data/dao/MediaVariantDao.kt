package com.xiaeer.tvbox.data.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.xiaeer.tvbox.data.model.MediaVariant

@Dao
interface MediaVariantDao {
    @Query("SELECT * FROM media_variants WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): MediaVariant?

    @Query("SELECT * FROM media_variants WHERE sourceId = :sourceId AND mediaId = :mediaId LIMIT 1")
    suspend fun find(sourceId: String, mediaId: String): MediaVariant?

    @Query("SELECT * FROM media_variants WHERE contentId = :contentId ORDER BY invalid ASC, lastSuccessAt DESC")
    suspend fun getByContent(contentId: String): List<MediaVariant>

    @Upsert
    suspend fun upsert(variant: MediaVariant)

    @Query("UPDATE media_variants SET mediaId = :mediaId, invalid = 0, lastSuccessAt = :time, updatedAt = :time WHERE id = :variantId")
    suspend fun markResolved(variantId: String, mediaId: String, time: Long)

    // 正在请求的来源可能刚被手动停用。停用不代表该影片线路失效。
    @Query(
        """UPDATE media_variants SET invalid = 1, updatedAt = :time
           WHERE id = :variantId AND NOT EXISTS (
               SELECT 1 FROM sources WHERE sources.id = media_variants.sourceId AND enabled = 0
           )"""
    )
    suspend fun markInvalid(variantId: String, time: Long)

    @Query("UPDATE media_variants SET invalid = 1, updatedAt = :time WHERE sourceId = :sourceId")
    suspend fun markSourceInvalid(sourceId: String, time: Long)

    @Query("UPDATE media_variants SET contentId = :targetContentId, updatedAt = :time WHERE contentId = :fromContentId")
    suspend fun moveToContent(fromContentId: String, targetContentId: String, time: Long)

    @Query("DELETE FROM media_variants WHERE id = :variantId")
    suspend fun delete(variantId: String)
}
