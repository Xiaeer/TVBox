package com.xiaeer.tvbox.data.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.xiaeer.tvbox.data.model.AggregatedMedia
import com.xiaeer.tvbox.data.model.MediaContent
import kotlinx.coroutines.flow.Flow

// 同一时间按稳定的次序排列。每部只取最近一集，来源列表由 Room 批量加载。
private const val CONTENT_WITH_PROGRESS = """
    FROM media_contents c
    LEFT JOIN playback_progress p ON p.rowid = (
        SELECT rowid FROM playback_progress WHERE contentId = c.id
        ORDER BY lastPlayed DESC, rowid DESC LIMIT 1
    )
"""
private const val HISTORY = """
    SELECT c.*, p.*, (SELECT COUNT(*) FROM media_contents WHERE lastPlayedAt IS NOT NULL) AS totalCount
    $CONTENT_WITH_PROGRESS
    WHERE c.lastPlayedAt IS NOT NULL ORDER BY c.lastPlayedAt DESC, c.id DESC
"""
private const val FAVORITES = """
    SELECT c.*, p.*, (SELECT COUNT(*) FROM media_contents WHERE favoriteAt IS NOT NULL) AS totalCount
    $CONTENT_WITH_PROGRESS
    WHERE c.favoriteAt IS NOT NULL ORDER BY c.favoriteAt DESC, c.id DESC
"""

data class SearchPreference(
    val normalizedTitle: String,
    val year: String,
    val mediaType: String,
    val contentId: String,
    val sourceId: String?,
    val mediaId: String?
)

@Dao
interface MediaContentDao {
    @Transaction
    @Query("$HISTORY LIMIT :limit")
    fun observeHistory(limit: Int): Flow<List<AggregatedMedia>>

    @Transaction
    @Query("$FAVORITES LIMIT :limit")
    fun observeFavorites(limit: Int): Flow<List<AggregatedMedia>>

    @Transaction
    @Query("$HISTORY LIMIT :limit OFFSET :offset")
    suspend fun getHistory(limit: Int = -1, offset: Int = 0): List<AggregatedMedia>

    @Transaction
    @Query("$FAVORITES LIMIT :limit OFFSET :offset")
    suspend fun getFavorites(limit: Int = -1, offset: Int = 0): List<AggregatedMedia>

    @Transaction
    @Query("SELECT c.*, p.*, 1 AS totalCount $CONTENT_WITH_PROGRESS WHERE c.id = :id LIMIT 1")
    suspend fun getAggregated(id: String): AggregatedMedia?

    @Query("""
        SELECT * FROM media_contents WHERE lastPlayedAt IS NOT NULL
        AND coverSourceId IS NOT NULL AND (cover LIKE 'https://%' OR cover LIKE 'http://%')
        ORDER BY lastPlayedAt DESC, id DESC LIMIT 1
    """)
    suspend fun latestHistoryCover(): MediaContent?

    @Query("""
        SELECT * FROM media_contents WHERE favoriteAt IS NOT NULL
        AND coverSourceId IS NOT NULL AND (cover LIKE 'https://%' OR cover LIKE 'http://%')
        ORDER BY favoriteAt DESC, id DESC LIMIT 1
    """)
    suspend fun latestFavoriteCover(): MediaContent?

    // 首选最近成功的有效来源，再回退到最近观看和已失效的来源，与详情入口一致。
    @Query("""
        SELECT c.normalizedTitle, c.year, c.mediaType, c.id AS contentId, v.sourceId, v.mediaId
        FROM media_contents c
        LEFT JOIN media_variants v ON v.id = COALESCE(
            (SELECT id FROM media_variants WHERE contentId = c.id AND invalid = 0
                ORDER BY lastSuccessAt DESC, rowid LIMIT 1),
            (SELECT variantId FROM playback_progress WHERE contentId = c.id
                ORDER BY lastPlayed DESC, rowid DESC LIMIT 1),
            (SELECT id FROM media_variants WHERE contentId = c.id
                ORDER BY lastSuccessAt DESC, rowid LIMIT 1)
        )
        WHERE c.normalizedTitle IN (:titles) AND c.year IS NOT NULL AND c.mediaType IS NOT NULL
    """)
    suspend fun searchPreferences(titles: List<String>): List<SearchPreference>

    @Query("SELECT * FROM media_contents WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): MediaContent?

    @Query("SELECT * FROM media_contents WHERE normalizedTitle = :title AND year = :year AND mediaType = :mediaType LIMIT 1")
    suspend fun findMergeCandidate(title: String, year: String, mediaType: String): MediaContent?

    @Upsert
    suspend fun upsert(content: MediaContent)

    @Query("UPDATE media_contents SET favoriteAt = :favoriteAt, updatedAt = :updatedAt WHERE id = :contentId")
    suspend fun setFavorite(contentId: String, favoriteAt: Long?, updatedAt: Long)

    @Query("UPDATE media_contents SET lastPlayedAt = :lastPlayedAt, updatedAt = :lastPlayedAt WHERE id = :contentId")
    suspend fun setLastPlayed(contentId: String, lastPlayedAt: Long)

    @Query("DELETE FROM media_contents WHERE id = :contentId")
    suspend fun delete(contentId: String)
}
