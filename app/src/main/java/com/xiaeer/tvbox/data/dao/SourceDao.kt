package com.xiaeer.tvbox.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.xiaeer.tvbox.data.model.Source
import kotlinx.coroutines.flow.Flow

@Dao
interface SourceDao {
    @Query("SELECT * FROM sources ORDER BY priority DESC")
    fun getAll(): Flow<List<Source>>

    @Query("SELECT * FROM sources WHERE enabled = 1 ORDER BY priority DESC")
    fun getEnabled(): Flow<List<Source>>

    @Query("SELECT * FROM sources WHERE enabled = 1 AND searchable = 1 ORDER BY priority DESC")
    fun getSearchable(): Flow<List<Source>>

    @Query("SELECT * FROM sources ORDER BY priority DESC")
    suspend fun getAllSync(): List<Source>

    @Query("SELECT * FROM sources WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): Source?

    @Query("SELECT id FROM sources WHERE enabled = 1")
    suspend fun enabledIds(): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM sources WHERE id = :id AND enabled = 1)")
    suspend fun isEnabled(id: String): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(source: Source)

    @Query("DELETE FROM sources WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE sources SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)
}
