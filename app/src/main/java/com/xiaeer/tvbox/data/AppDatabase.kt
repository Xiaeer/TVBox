package com.xiaeer.tvbox.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.xiaeer.tvbox.data.dao.*
import com.xiaeer.tvbox.data.model.*

@Database(
    entities = [
        Source::class, MediaItem::class, Episode::class, History::class, Favorite::class,
        MediaContent::class, MediaVariant::class, PlaybackProgress::class
    ],
    version = 6,
    exportSchema = true
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun sourceDao(): SourceDao
    abstract fun mediaDao(): MediaDao
    abstract fun episodeDao(): EpisodeDao
    abstract fun historyDao(): HistoryDao
    abstract fun favoriteDao(): FavoriteDao
    abstract fun mediaContentDao(): MediaContentDao
    abstract fun mediaVariantDao(): MediaVariantDao
    abstract fun playbackProgressDao(): PlaybackProgressDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getDatabase(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: buildDatabase(context, "tvbox_db").also { INSTANCE = it }
            }

        internal fun buildDatabase(context: Context, name: String): AppDatabase =
            Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, name)
                .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                .build()
    }
}

private val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX index_media_contents_lastPlayedAt_id ON media_contents(lastPlayedAt, id)")
        db.execSQL("CREATE INDEX index_media_contents_favoriteAt_id ON media_contents(favoriteAt, id)")
        // 联合索引的首列仍覆盖按影片、来源版本查找的外键查询。
        db.execSQL("CREATE INDEX index_playback_progress_contentId_lastPlayed ON playback_progress(contentId, lastPlayed)")
        db.execSQL("CREATE INDEX index_playback_progress_variantId_lastPlayed ON playback_progress(variantId, lastPlayed)")
        db.execSQL("DROP INDEX index_playback_progress_contentId")
        db.execSQL("DROP INDEX index_playback_progress_variantId")
    }
}

internal val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE media_contents ADD COLUMN coverSourceId TEXT")
        // 只回填能确定归属的旧封面，多来源记录由下次成功加载详情补齐。
        db.execSQL(
            """UPDATE media_contents SET coverSourceId = (
                SELECT MIN(sourceId) FROM media_variants
                WHERE contentId = media_contents.id GROUP BY contentId
                HAVING COUNT(*) = COUNT(sourceId) AND MIN(sourceId) = MAX(sourceId)
            ) WHERE cover IS NOT NULL"""
        )
    }
}

private val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE playback_progress ADD COLUMN playGroupId TEXT")
    }
}

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `media_contents` (
                        `id` TEXT NOT NULL, `normalizedTitle` TEXT NOT NULL, `title` TEXT NOT NULL,
                        `year` TEXT, `mediaType` TEXT, `cover` TEXT, `favoriteAt` INTEGER,
                        `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                        `lastPlayedAt` INTEGER, PRIMARY KEY(`id`))"""
                )
                db.execSQL(
                    """CREATE INDEX IF NOT EXISTS `index_media_contents_normalizedTitle_year_mediaType`
                        ON `media_contents` (`normalizedTitle`, `year`, `mediaType`)"""
                )
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `media_variants` (
                        `id` TEXT NOT NULL, `contentId` TEXT NOT NULL, `sourceId` TEXT,
                        `sourceName` TEXT NOT NULL, `mediaId` TEXT NOT NULL,
                        `lastSuccessAt` INTEGER, `invalid` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`),
                        FOREIGN KEY(`contentId`) REFERENCES `media_contents`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"""
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_media_variants_contentId` ON `media_variants` (`contentId`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_media_variants_sourceId_mediaId` ON `media_variants` (`sourceId`, `mediaId`)")
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `playback_progress` (
                        `variantId` TEXT NOT NULL, `episodeId` TEXT NOT NULL,
                        `contentId` TEXT NOT NULL, `episodeIndex` INTEGER NOT NULL,
                        `episodeTitle` TEXT, `position` INTEGER NOT NULL,
                        `duration` INTEGER NOT NULL, `lastPlayed` INTEGER NOT NULL,
                        PRIMARY KEY(`variantId`, `episodeId`),
                        FOREIGN KEY(`variantId`) REFERENCES `media_variants`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`contentId`) REFERENCES `media_contents`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"""
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_playback_progress_contentId` ON `playback_progress` (`contentId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_playback_progress_variantId` ON `playback_progress` (`variantId`)")

                db.execSQL(
                    """CREATE TEMP TABLE `_v3_groups` AS
                        SELECT sourceId, mediaId,
                               'content:' || lower(hex(randomblob(16))) AS contentId,
                               'variant:' || lower(hex(randomblob(16))) AS variantId,
                               MAX(title) AS title, MAX(cover) AS cover,
                               MAX(favoriteAt) AS favoriteAt, MAX(lastPlayedAt) AS lastPlayedAt
                        FROM (
                            SELECT sourceId, mediaId, title, cover, addedAt AS favoriteAt, NULL AS lastPlayedAt FROM favorites
                            UNION ALL
                            SELECT sourceId, mediaId, title, cover, NULL AS favoriteAt, lastPlayed AS lastPlayedAt FROM history
                        ) GROUP BY sourceId, mediaId"""
                )
                db.execSQL(
                    """INSERT INTO media_contents
                        (id, normalizedTitle, title, year, mediaType, cover, favoriteAt, createdAt, updatedAt, lastPlayedAt)
                        SELECT contentId, lower(trim(title)), title, NULL, NULL, cover, favoriteAt,
                               COALESCE(favoriteAt, lastPlayedAt, 0),
                               MAX(COALESCE(favoriteAt, 0), COALESCE(lastPlayedAt, 0)), lastPlayedAt
                        FROM _v3_groups"""
                )
                db.execSQL(
                    """INSERT INTO media_variants
                        (id, contentId, sourceId, sourceName, mediaId, lastSuccessAt, invalid, updatedAt)
                        SELECT g.variantId, g.contentId, g.sourceId,
                               COALESCE((SELECT name FROM sources WHERE id = g.sourceId), '来源已失效'),
                               g.mediaId, g.lastPlayedAt,
                               CASE WHEN g.sourceId IS NULL OR NOT EXISTS(SELECT 1 FROM sources WHERE id = g.sourceId) THEN 1 ELSE 0 END,
                               MAX(COALESCE(g.favoriteAt, 0), COALESCE(g.lastPlayedAt, 0))
                        FROM _v3_groups g"""
                )
                db.execSQL(
                    """INSERT INTO playback_progress
                        (variantId, episodeId, contentId, episodeIndex, episodeTitle, position, duration, lastPlayed)
                        SELECT g.variantId, h.episodeId, g.contentId,
                               CASE WHEN instr(h.episodeId, '_ep') > 0
                                    THEN CAST(substr(h.episodeId, instr(h.episodeId, '_ep') + 3) AS INTEGER)
                                    ELSE 0 END,
                               NULL, h.position, COALESCE(h.duration, 0), h.lastPlayed
                        FROM history h JOIN _v3_groups g
                        ON h.mediaId = g.mediaId AND h.sourceId IS g.sourceId"""
                )
                db.execSQL("DROP TABLE `_v3_groups`")
            }
        }
