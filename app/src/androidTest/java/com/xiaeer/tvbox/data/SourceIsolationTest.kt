package com.xiaeer.tvbox.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.xiaeer.tvbox.network.NetworkClient
import com.xiaeer.tvbox.parser.ParsedEpisode
import com.xiaeer.tvbox.parser.ParsedMediaItem
import com.xiaeer.tvbox.parser.SourceParserFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class SourceIsolationTest {
    @Test
    fun disableAndDeleteRevokeOldRequestsWithoutLosingHistory() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val client = NetworkClient()
        val repository = MediaSourceRepository(database, SourceParserFactory(client))
        val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5000 }
        val origin = "http://127.0.0.1:${server.localPort}"
        val fields = """{"id":{"path":"$.id"},"title":{"path":"$.name"}}"""
        val raw = """{
            "schemaVersion":2, "name":"Local", "baseUrl":"$origin",
            "categories":{"static":[{"id":"1","name":"Sample"}]},
            "browse":{"request":{"path":"/list"},"response":{"fields":$fields}},
            "detail":{"request":{"path":"/detail/{vodId}"},"fields":$fields}
        }"""
        try {
            repository.addSource("Local", raw)
            val source = database.sourceDao().getAllSync().single()
            val episode = ParsedEpisode(0, playUrl = "$origin/video")
            val media = ParsedMediaItem("42", "Sample", cover = "$origin/cover")
            val saved = requireNotNull(repository.registerMediaVariant(source, media))
            repository.setFavorite(saved.contentId, true)
            repository.updatePlaybackProgress(saved.contentId, saved.variantId, "ep", 1, "One", "group", 5000, 9000)
            assertNotNull(repository.resolvePlayStream(source, "42", episode))

            val detail = async(Dispatchers.IO) { repository.fetchDetail(source, "42") }
            server.accept().use { socket ->
                socket.soTimeout = 4000
                socket.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotBlank() }.toList()
                repository.setSourceEnabled(source.id, false)
                assertNull(withTimeout(1500) { detail.await() })
                assertEquals(-1, socket.getInputStream().read())
            }

            // 页面仍持有 enabled=true 的旧对象，仓库必须根据当前状态拒绝它。
            assertNull(repository.getRule(source))
            assertNull(repository.resolvePlayStream(source, "42", episode))
            assertNull(repository.reresolveVariant(saved.variantId))
            repository.markVariantInvalid(saved.variantId)
            val history = database.mediaContentDao().getHistory().single()
            assertFalse(history.variants.single().invalid)
            assertEquals(source.id, history.content.coverSourceId)
            assertEquals(5000L, history.latestProgress?.position)
            assertNotNull(history.content.favoriteAt)
            repository.setSourceEnabled(source.id, true)
            assertNotNull(repository.resolvePlayStream(source, "42", episode))
            repository.deleteSource(source.id)
            assertNull(repository.getRule(source))
            assertNull(repository.resolvePlayStream(source, "42", episode))
            assertTrue(database.mediaContentDao().getHistory().single().variants.single().invalid)
        } finally {
            server.close()
            client.release()
            database.close()
        }
    }
}
