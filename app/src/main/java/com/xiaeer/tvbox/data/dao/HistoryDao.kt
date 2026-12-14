package com.xiaeer.tvbox.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.xiaeer.tvbox.data.model.History
import kotlinx.coroutines.flow.Flow

@Dao
interface HistoryDao {
    @Query("SELECT * FROM history ORDER BY lastPlayed DESC")
    fun getAll(): Flow<List<History>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(history: History)

    @Query("DELETE FROM history WHERE mediaId = :mediaId AND episodeId = :episodeId")
    suspend fun delete(mediaId: String, episodeId: String)

    @Query("DELETE FROM history WHERE mediaId = :mediaId")
    suspend fun deleteByMediaId(mediaId: String)

    @Query("SELECT * FROM history WHERE mediaId = :mediaId ORDER BY lastPlayed DESC LIMIT 1")
    suspend fun getLatestByMediaId(mediaId: String): History?

    @Query("SELECT * FROM history ORDER BY lastPlayed DESC")
    suspend fun getAllSync(): List<History>

    @Query("DELETE FROM history")
    suspend fun clearAll()
}
