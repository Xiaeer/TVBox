package com.xiaeer.tvbox.data

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import com.xiaeer.tvbox.data.model.MediaContent
import com.xiaeer.tvbox.data.model.MediaVariant
import com.xiaeer.tvbox.data.model.PlaybackProgress
import com.xiaeer.tvbox.network.NetworkClient
import com.xiaeer.tvbox.parser.SourceParserFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class DatabaseMigrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "migration-${System.nanoTime()}.db"

    @After
    fun cleanup() {
        context.deleteDatabase(name)
    }

    @Test
    fun limitedPagesKeepTotalAndLatestProgressWhenTimesTie() = runBlocking {
        val database = AppDatabase.buildDatabase(context, name)
        val client = NetworkClient()
        try {
            val dao = database.mediaContentDao()
            val repository = MediaSourceRepository(database, SourceParserFactory(client))
            for (index in 10..21) {
                val id = index.toString()
                dao.upsert(MediaContent(id, id, id, "2022", "movie", null, 1, 1, 1, 50))
            }
            database.mediaVariantDao().upsert(MediaVariant("v", "21", "s", "TV", "m", 1, false, 1))
            val first = PlaybackProgress("v", "ep1", "21", 1, "One", 800, 1000, 50, "a")
            repository.saveProgress(first)
            repository.saveProgress(first.copy(episodeId = "ep2", episodeIndex = 2, playGroupId = "b"))
            assertEquals("ep2", repository.latestProgress("v")?.episodeId)
            val preview = dao.observeHistory(10).first()
            assertEquals(10, preview.size)
            assertEquals(12, preview.first().totalCount)
            assertEquals("b", preview.first().latestProgress?.playGroupId)
            assertNull(preview.last().latestProgress)
            val pages = preview + dao.getHistory(10, 10)
            assertEquals((21 downTo 10).map { it.toString() }, pages.map { it.content.id })
            assertEquals(12, dao.observeFavorites(10).first().first().totalCount)
            assertEquals("m", dao.searchPreferences(listOf("21")).single().mediaId)
        } finally {
            database.close()
            client.release()
        }
    }

    @Test
    fun missingMigrationLeavesOriginalDataIntact() {
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE favorites (mediaId TEXT PRIMARY KEY)")
            db.execSQL("INSERT INTO favorites VALUES ('keep')")
            db.version = 1
        }
        val database = AppDatabase.buildDatabase(context, name)
        try {
            assertThrows(IllegalStateException::class.java) {
                database.openHelper.writableDatabase
            }
        } finally {
            database.close()
        }

        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            assertEquals(1, db.version)
            db.rawQuery("SELECT mediaId FROM favorites", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("keep", cursor.getString(0))
            }
        }
    }

    @Test
    fun versionTwoPreservesDisabledSourceFavoriteAndEpisodeProgress() = runBlocking {
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL(
                """CREATE TABLE sources (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL,
                   url TEXT NOT NULL, ruleJson TEXT, type TEXT NOT NULL, priority INTEGER NOT NULL,
                   searchable INTEGER NOT NULL, enabled INTEGER NOT NULL)"""
            )
            db.execSQL(
                """CREATE TABLE media_items (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL,
                   cover TEXT, summary TEXT, categories TEXT, sourceId TEXT)"""
            )
            db.execSQL(
                """CREATE TABLE episodes (id TEXT NOT NULL PRIMARY KEY, mediaId TEXT NOT NULL,
                   title TEXT, playUrl TEXT NOT NULL, `index` INTEGER NOT NULL)"""
            )
            db.execSQL(
                """CREATE TABLE favorites (mediaId TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL,
                   cover TEXT, sourceId TEXT, addedAt INTEGER NOT NULL)"""
            )
            db.execSQL(
                """CREATE TABLE history (mediaId TEXT NOT NULL, episodeId TEXT NOT NULL,
                   title TEXT NOT NULL, cover TEXT, sourceId TEXT, position INTEGER NOT NULL,
                   duration INTEGER, lastPlayed INTEGER NOT NULL, PRIMARY KEY(mediaId, episodeId))"""
            )
            db.execSQL("INSERT INTO sources VALUES ('s', 'Local', '', '{}', 'api', 0, 1, 0)")
            db.execSQL("INSERT INTO favorites VALUES ('movie', 'Movie', '/cover', 's', 200)")
            db.execSQL("INSERT INTO history VALUES ('movie', 'movie_ep3', 'Movie', '/cover', 's', 5000, 9000, 300)")
            db.version = 2
        }

        val database = AppDatabase.buildDatabase(context, name)
        try {
            val source = database.sourceDao().getAllSync().single()
            assertFalse(source.enabled)
            assertEquals("{}", source.ruleJson)
            val entry = database.mediaContentDao().getHistory().single()
            assertEquals(entry.content.id, database.mediaContentDao().getFavorites().single().content.id)
            assertEquals(200L, entry.content.favoriteAt)
            assertEquals(source.id, entry.content.coverSourceId)
            val progress = requireNotNull(entry.latestProgress)
            assertEquals("movie_ep3", progress.episodeId)
            assertEquals(3, progress.episodeIndex)
            assertEquals(5000L, progress.position)
            assertNull(progress.playGroupId)
        } finally {
            database.close()
        }
    }
}
