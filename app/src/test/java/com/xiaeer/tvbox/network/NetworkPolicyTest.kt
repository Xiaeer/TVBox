package com.xiaeer.tvbox.network

import com.xiaeer.tvbox.data.AggregatedSearchCoordinator
import com.xiaeer.tvbox.data.MediaSourceRepository
import com.xiaeer.tvbox.data.model.Source
import com.xiaeer.tvbox.parser.ApiSourceParser
import com.xiaeer.tvbox.parser.ComputedSpec
import com.xiaeer.tvbox.parser.EndpointSpec
import com.xiaeer.tvbox.parser.ResponseSpec
import com.xiaeer.tvbox.parser.ParsedEpisode
import com.xiaeer.tvbox.parser.PlaySpec
import com.xiaeer.tvbox.parser.ResolvedPlayStream
import com.xiaeer.tvbox.parser.ServerTimeSync
import com.xiaeer.tvbox.parser.TimeSyncConfig
import com.xiaeer.tvbox.parser.RequestSpec
import com.xiaeer.tvbox.parser.SourceParserFactory
import com.xiaeer.tvbox.parser.SourceRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.zip.GZIPOutputStream

class NetworkPolicyTest {
    private val client = NetworkClient()
    private val server = ServerSocket(0, 3, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 4000 }
    private val rule = SourceRule(baseUrl = "http://127.0.0.1:${server.localPort}")
    private val request = RequestSpec(path = "/list")
    private val proxy = ProxyConfig("http", "127.0.0.1", server.localPort)

    @After
    fun close() {
        server.close()
        client.release()
    }

    private suspend fun <T> exchange(
        respond: (Socket) -> Unit,
        send: suspend () -> T
    ): T = coroutineScope {
        val serving = async(Dispatchers.IO) {
            server.accept().use { socket ->
                socket.soTimeout = 4000
                socket.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()
                respond(socket)
            }
        }
        val result = send()
        serving.await()
        result
    }

    private fun Socket.reply(status: String, body: ByteArray, headers: String = "") {
        val stream = getOutputStream()
        stream.write("HTTP/1.1 $status\r\nConnection: close\r\n$headers\r\n".toByteArray())
        stream.write(body)
        stream.flush()
    }

    @Test
    fun firstResultsArriveBeforeSlowSourceAndFinalGroupRetainsBoth() = runBlocking {
        val fields = """{"id":{"path":"$.id"},"title":{"path":"$.name"},"year":{"path":"$.year"},"mediaType":{"path":"$.type"}}"""
        fun source(name: String): Source {
            val raw = """{
                "schemaVersion":2, "name":"$name", "baseUrl":"${rule.baseUrl}",
                "categories":{"static":[{"id":"1","name":"TV"}]},
                "browse":{"request":{"path":"/list"},"response":{"fields":$fields}},
                "search":{"request":{"path":"/$name"},"response":{"fields":$fields}},
                "detail":{"request":{"path":"/detail/{vodId}"},"fields":$fields}
            }"""
            return Source(name, name, ruleJson = raw)
        }
        val firstResult = CompletableDeferred<String>()
        val serving = launch(Dispatchers.IO) {
            repeat(2) {
                val socket = server.accept()
                launch {
                    socket.use {
                        val lines = it.getInputStream().bufferedReader().lineSequence()
                            .takeWhile(String::isNotEmpty).toList()
                        if (lines.first().contains("/slow")) {
                            assertEquals("fast", withTimeout(4000) { firstResult.await() })
                        }
                        val body = """{"data":{"list":[{"id":"1","name":"Film","year":"2022","type":"movie"}]}}"""
                        it.reply("200 OK", body.toByteArray())
                    }
                }
            }
        }
        val repository = MediaSourceRepository(null, SourceParserFactory(client))
        val batch = AggregatedSearchCoordinator(repository).search(
            "Film", listOf(source("slow") to 1, source("fast") to 1)
        ) { partial -> firstResult.complete(partial.single().variants.single().sourceId) }
        serving.join()
        assertEquals(listOf("slow", "fast"), batch.items.single().variants.map { it.sourceId })
        assertEquals(0, batch.failedSources)
    }

    @Test
    fun disabledSourceCannotResolveCachedOrDirectPlayback() = runBlocking {
        val raw = requireNotNull(javaClass.classLoader?.getResource("parser/example_rule.json")).readText()
        val local = raw.replace("https://api.example.com", rule.baseUrl)
        val source = Source("test", "test", ruleJson = local, enabled = false)
        val repository = MediaSourceRepository(null, SourceParserFactory(client))
        assertNotNull(repository.getRule(source.copy(enabled = true)))
        assertNull(repository.getRule(source))
        assertNull(repository.fetchDetail(source, "42"))
        assertNull(repository.resolvePlayStream(source, "42", ParsedEpisode(0, playUrl = rule.baseUrl)))
    }

    @Test
    fun limitsApplyAfterDecompressionAndIncludeUnknownLengths() = runBlocking {
        val bytes = ByteArray(NetworkClient.SCRIPT_MAX_BYTES.toInt()) { 'x'.code.toByte() }
        val atLimit = exchange({ it.reply("200 OK", bytes) }) {
            client.execute(rule, request, emptyMap(), preprocess = true)
        }
        assertEquals(bytes.size, atLimit.body.length)
        val compressed = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { gzip ->
                repeat(8) { gzip.write(bytes) }
                gzip.write(1)
            }
        }.toByteArray()
        val overLimit = exchange({ it.reply("200 OK", compressed, "Content-Encoding: gzip\r\n") }) {
            client.execute(rule, request, emptyMap())
        }
        assertEquals(200, overLimit.code)
        assertFalse(overLimit.isSuccessful)
        assertTrue(overLimit.body.isEmpty())
        val unknown = exchange({ it.reply("200 OK", bytes + 1.toByte()) }) {
            client.execute(rule, request, emptyMap(), preprocess = true)
        }
        assertFalse(unknown.isSuccessful)
        assertTrue(unknown.body.isEmpty())
    }

    @Test
    fun cancellationAfterHeadersClosesConnectionWithoutWaitingForBody() = runBlocking {
        val firstByte = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        exchange({ socket ->
            socket.reply("200 OK", byteArrayOf(1), "Content-Length: 2\r\n")
            firstByte.complete(Unit)
            assertEquals(-1, socket.getInputStream().read())
            closed.complete(Unit)
        }) {
            val call = launch { client.execute(rule, request, emptyMap()) }
            withTimeout(2000) { firstByte.await() }
            delay(150)
            withTimeout(1000) {
                call.cancelAndJoin()
                closed.await()
            }
        }
    }

    @Test
    fun proxyProbeDoesNotChangeRoutesAndUsesHttpStatus() = runBlocking {
        val target = "http://127.0.0.1:1/check".toHttpUrl()
        val error = exchange({ it.reply("503 Unavailable", "error".toByteArray()) }) {
            client.testConnection(proxy, target)
        }
        assertFalse(error.success)
        assertEquals("HTTP 503", error.message)
        val success = exchange({ it.reply("204 No Content", byteArrayOf()) }) {
            client.testConnection(proxy, target)
        }
        assertTrue(success.success)
        assertEquals(ProxyConfig(), client.getProxyConfig())
    }

    @Test
    fun mediaHeadersRejectUrlCredentialsAndQueryStrings() {
        assertTrue(MediaHeaders.accepts("Referer", "https://example.com/watch"))
        assertFalse(MediaHeaders.accepts("Referer", "https://user:pass@example.com/"))
        assertFalse(MediaHeaders.accepts("Referer", "https://example.com/watch?token=private"))
        assertFalse(MediaHeaders.accepts("Origin", "https://example.com/path"))
    }

    @Test
    fun httpExceptionsCannotSendCredentialsOrFollowPublicRedirects() = runBlocking {
        val credentials = rule.copy(headers = mapOf("Authorization" to "synthetic"))
        val result = client.execute(credentials, request, emptyMap())
        assertTrue(result.errorMessage.orEmpty().contains("认证头"))
        val session = SourceSession(rule)
        val calls = client.mediaCalls(session, image = true)
        val blocked = exchange({ socket ->
            socket.reply("302 Found", byteArrayOf(), "Location: http://example.invalid/image\r\n")
        }) {
            assertThrows(RequestRejectedException::class.java) {
                calls.newCall(Request.Builder().url(rule.baseUrl).build()).execute().close()
            }
        }
        assertTrue(blocked.message.orEmpty().contains("明文"))
        val probe = client.testConnection(proxy, "http://example.invalid/".toHttpUrl())
        assertFalse(probe.success)
        assertTrue(probe.message.contains("明文"))
    }

    private fun computedRequest(count: Int) = RequestSpec(
        path = "/list",
        query = (1..count).associate { "q$it" to "{computed.c$it}" },
        computed = (1..count).associate { "c$it" to ComputedSpec(script = "return 'value';") }
    )

    @Test
    fun retryCannotResetScriptBudget() = runBlocking {
        val source = rule.copy(timeSync = TimeSyncConfig())
        try {
            val result = exchange({ it.reply("401 Unauthorized", byteArrayOf()) }) {
                client.execute(source, computedRequest(5), emptyMap())
            }
            assertFalse(result.isSuccessful)
            assertTrue(result.errorMessage.orEmpty().contains("脚本"))
        } finally {
            ServerTimeSync.resetAll()
        }
    }

    @Test
    fun preprocessingReceivesOrdinaryHeadersWithoutCredentials() = runBlocking {
        val headers = listOf(
            "Set-Cookie", "Set-Cookie2", "aUtHoRiZaTiOn", "Proxy-Authorization",
            "Authentication-Info", "X-Access-Token", "X-Api-Key", "ApiKey", "api_key"
        ).joinToString("") { "$it: private\r\n" } + "X-Mode: public\r\n"
        val script = """
            if (ctx.headers['x-mode'] !== 'public') return null;
            if (Object.values(ctx.headers).includes('private')) return null;
            return { data: { list: [] } };
        """.trimIndent()
        val source = rule.copy(browse = EndpointSpec(request, ResponseSpec(preprocessScript = script)))
        val result = exchange({ it.reply("200 OK", "{}".toByteArray(), headers) }) {
            ApiSourceParser(client).fetchHomeList(source, "1")
        }
        assertNull(result.errorMessage)
    }

    @Test
    fun playbackRequestPreprocessingAndFinalResolutionShareOneBudget() = runBlocking {
        val parser = ApiSourceParser(client)
        suspend fun resolve(count: Int): ResolvedPlayStream? {
            val source = rule.copy(play = PlaySpec(
                request = computedRequest(count),
                preprocessScript = "return JSON.parse(ctx.body);",
                script = "return 'https://example.com/ok.m3u8';"
            ))
            return exchange({ it.reply("200 OK", "{}".toByteArray()) }) {
                parser.resolvePlayStream(source, "42", ParsedEpisode(0, playUrl = ""))
            }
        }
        assertEquals("https://example.com/ok.m3u8", resolve(6)?.url)
        assertNull(resolve(7))
    }

    @Test
    fun invalidPortAndFailedSavePreservePreviousRoute() {
        client.updateProxy(proxy) {}
        for (port in listOf(0, -1, 65536)) {
            assertThrows(IllegalArgumentException::class.java) {
                client.updateProxy(proxy.copy(port = port)) { fail("Should not persist invalid settings") }
            }
        }
        assertThrows(IllegalStateException::class.java) {
            client.updateProxy(ProxyConfig()) { error("save failed") }
        }
        assertEquals(proxy, client.getProxyConfig())
    }

    @Test
    fun switchingProxyKeepsActiveMediaButDisablingSourceStopsIt() = runBlocking {
        val session = SourceSession(rule)
        val calls = client.mediaCalls(session, image = false)
        val reading = CompletableDeferred<Unit>()
        exchange({ socket ->
            socket.reply("200 OK", byteArrayOf(42), "Content-Length: 2\r\n")
            assertEquals(-1, socket.getInputStream().read())
        }) {
            val call = calls.newCall(Request.Builder().url(rule.baseUrl).build())
            val result = async(Dispatchers.IO) {
                call.execute().use { response ->
                    val input = requireNotNull(response.body).byteStream()
                    assertEquals(42, input.read())
                    reading.complete(Unit)
                    runCatching { input.read() }
                }
            }
            withTimeout(2000) { reading.await() }
            client.updateProxy(proxy) {}
            assertFalse(call.isCanceled())
            session.revoke()
            assertTrue(withTimeout(1000) { result.await() }.isFailure)
            assertTrue(call.isCanceled())
        }
    }

    @Test
    fun existingMediaFactoryFollowsNewProxyAndRevocation() = runBlocking {
        val session = SourceSession(rule)
        val calls = client.mediaCalls(session, image = false)
        val target = Request.Builder().url("http://127.0.0.1:1/movie").build()
        client.updateProxy(proxy) {}
        val code = exchange({ it.reply("204 No Content", byteArrayOf()) }) {
            calls.newCall(target).execute().use { it.code }
        }
        assertEquals(204, code)
        session.revoke()
        val call = calls.newCall(target)
        assertThrows(java.io.IOException::class.java) { call.execute().close() }
        assertTrue(call.isCanceled())
    }
}
