package com.xiaeer.tvbox.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.xiaeer.tvbox.data.model.Episode
import kotlinx.coroutines.flow.Flow

@Dao
interface EpisodeDao {
    @Query("SELECT * FROM episodes WHERE mediaId = :mediaId ORDER BY `index` ASC")
    fun getForMedia(mediaId: String): Flow<List<Episode>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(episode: Episode)

    @Query("DELETE FROM episodes WHERE mediaId = :mediaId")
    suspend fun deleteForMedia(mediaId: String)
}
