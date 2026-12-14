package com.xiaeer.tvbox.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.xiaeer.tvbox.data.model.PlaybackProgress

@Dao
interface PlaybackProgressDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(progress: PlaybackProgress)

    @Query("SELECT * FROM playback_progress WHERE contentId = :contentId ORDER BY lastPlayed DESC, rowid DESC LIMIT 1")
    suspend fun getLatestForContent(contentId: String): PlaybackProgress?

    @Query("SELECT * FROM playback_progress WHERE variantId = :variantId ORDER BY lastPlayed DESC, rowid DESC LIMIT 1")
    suspend fun getLatestForVariant(variantId: String): PlaybackProgress?

    @Query("UPDATE playback_progress SET contentId = :targetContentId WHERE contentId = :fromContentId")
    suspend fun moveToContent(fromContentId: String, targetContentId: String)
}
