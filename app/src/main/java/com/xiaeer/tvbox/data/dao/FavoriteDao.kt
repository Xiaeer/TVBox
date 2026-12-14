package com.xiaeer.tvbox.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.xiaeer.tvbox.data.model.Favorite
import kotlinx.coroutines.flow.Flow

@Dao
interface FavoriteDao {
    @Query("SELECT * FROM favorites ORDER BY addedAt DESC")
    fun getAll(): Flow<List<Favorite>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(favorite: Favorite)

    @Query("DELETE FROM favorites WHERE mediaId = :mediaId")
    suspend fun delete(mediaId: String)

    @Query("SELECT * FROM favorites WHERE mediaId = :mediaId LIMIT 1")
    suspend fun getById(mediaId: String): Favorite?

    @Query("SELECT * FROM favorites ORDER BY addedAt DESC")
    suspend fun getAllSync(): List<Favorite>
}
