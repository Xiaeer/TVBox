package com.xiaeer.tvbox.parser

import com.xiaeer.tvbox.data.SearchAggregation
import com.xiaeer.tvbox.network.ImageHeaderRegistry
import com.xiaeer.tvbox.network.MediaHeaders
import com.xiaeer.tvbox.network.NetworkClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class RuleV2Test {
    private val lenientJson = Json { ignoreUnknownKeys = true }

    private val fields = MediaFields(
        id = FieldSpec("$.id", required = true),
        title = FieldSpec("$.name", required = true),
        cover = FieldSpec("$.pic"),
        year = FieldSpec("$.year"),
        mediaType = FieldSpec("$.typeId1")
    )

    private val endpoint = EndpointSpec(
        request = RequestSpec(path = "/search/{keyword}/{filter.area}/{page}/{pageSize}"),
        response = ResponseSpec(
            itemsPath = "$.data.data[0].list",
            totalPath = "$.data.total",
            fields = fields,
            exclude = listOf(ItemFilterSpec("$.vip", value = "true"))
        ),
        pagination = PaginationSpec(pageSize = 12)
    )

    private val rule = SourceRule(
        name = "test",
        baseUrl = "https://example.com",
        categories = CategoriesSpec(static = listOf(StaticCategory("1", "电影"))),
        browse = endpoint,
        search = endpoint,
        detail = DetailSpec(
            request = RequestSpec(path = "/detail/{vodId}"),
            fields = fields,
            episodes = EpisodeSpec(url = FieldSpec("$.url", required = true))
        ),
        filters = listOf(
            FilterSpec("area", "地区", "0", options = listOf(FilterOption("全部", "0")))
        ),
        mappings = RuleMappings(mapOf("1" to "movie"))
    )

    @Test
    fun nestedArrayPathAndNullListAreSupported() = runBlocking {
        val parser = ApiSourceParser()
        val mixed = resource("parser/search_mixed.json")
        val result = parser.parseListResponse(rule, endpoint, mixed)
        assertEquals(1, result.items.size)
        assertEquals("免费影片", result.items.single().title)
        assertEquals("movie", result.items.single().mediaType)
        assertEquals(3, result.pageCount)

        val empty = parser.parseListResponse(rule, endpoint, resource("parser/search_empty.json"))
        assertTrue(empty.items.isEmpty())
        assertEquals(0, empty.pageCount)
    }

    @Test
    fun playGroupsMatchStableEpisodesAndSkipEmptyLines() {
        val data = Json.parseToJsonElement("""
            {"groups":[
              {"id":"a","name":"主线","list":[{"eid":"1"},{"eid":"2"}]},
              {"id":"empty","list":[]},
              {"id":"b","name":"备用","list":[{"eid":"3"},{"eid":"1"}]}
            ]}
        """.trimIndent())
        val spec = EpisodeSpec(groupsPath = "$.groups", itemsPath = "$.list", id = FieldSpec("$.eid"))
        val parser = ApiSourceParser()
        val groups = parser.extractPlayGroups(data, spec, PlaySpec(request = RequestSpec(path = "/play")))
        assertEquals(listOf("主线", "备用"), groups.map { it.name })
        assertEquals(1, groups.last().matchingIndex("1", null))
        assertNull(groups.last().matchingIndex("2", null))
        assertEquals("b", groups.last().episodes.first().groupId)
        assertEquals("id:1", groups.first().episodes.first().progressId)
        assertTrue(parser.extractPlayGroups(data, spec, null).isEmpty())

        val flat = Json.parseToJsonElement("""
            {"urls":[{"url":"a","title":"重复"},{"url":"b","title":"重复"},{"url":"c","title":"唯一"}]}
        """.trimIndent())
        val single = parser.extractPlayGroups(flat, EpisodeSpec(), null).single()
        assertNull(single.id)
        assertNull(single.matchingIndex(null, "重复"))
        assertEquals(2, single.matchingIndex(null, "唯一"))
        assertEquals("episode:1", single.episodes.first().progressId)
    }

    @Test
    fun playSupportsDirectAndLocalResolutionWithRestrictedHeaders() = runBlocking {
        val parser = ApiSourceParser()
        val episode = ParsedEpisode(1, playUrl = "https://media.example.com/first.m3u8")
        assertEquals(episode.playUrl, parser.resolvePlayStream(rule, "42", episode)?.url)
        val play = PlaySpec(script = """
            return {url: ctx.vars.episodeUrl + "?v=" + ctx.vars.vodId,
                    headers: {Referer: "https://player.example.com/", Cookie: "private"}};
        """.trimIndent())
        val stream = requireNotNull(parser.resolvePlayStream(rule.copy(play = play), "42", episode))
        assertEquals(episode.playUrl + "?v=42", stream.url)
        assertEquals(mapOf("Referer" to "https://player.example.com/"), stream.headers)
        assertNull(parser.resolvePlayStream(rule, "42", episode.copy(playUrl = "file:///private")))
        assertNull(parser.resolvePlayStream(rule.copy(play = PlaySpec(script = "return null;")), "42", episode))
    }

    @Test
    fun playRequestUsesTypedEpisodeIdAndPreprocessesBeforeResolving() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 5000
        val client = NetworkClient()
        try {
            val requestBody = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader()
                    val headers = reader.lineSequence().takeWhile(String::isNotBlank).toList()
                    val size = headers.first { it.startsWith("Content-Length:", true) }.substringAfter(':').trim().toInt()
                    val body = CharArray(size) { reader.read().toChar() }
                    val payload = """raw:{"stream":"https://cdn.example.com/","headers":{"origin":"https://player.example.com","Cookie":"no"}}"""
                    val response = "HTTP/1.1 200 OK\r\nContent-Length: ${payload.length}\r\nConnection: close\r\n\r\n$payload"
                    socket.getOutputStream().write(response.toByteArray())
                    body.concatToString()
                }
            }
            val play = PlaySpec(
                request = RequestSpec(method = "POST", path = "/play", jsonBody = buildJsonObject {
                    put("id", "{int:episodeId}")
                    put("video", "{vodId}")
                }),
                preprocessScript = "return ctx.body.slice(4);",
                urlPath = "$.stream",
                headersPath = "$.headers",
                headers = mapOf("Origin" to "https://old.example.com"),
                script = "return ctx.url + ctx.vars.episodeId + '.m3u8';"
            )
            val source = rule.copy(baseUrl = "http://127.0.0.1:${server.localPort}", play = play)
            assertTrue(RuleValidator.validate(source).isValid)
            val episode = ParsedEpisode(1, playUrl = "", id = "9")
            val stream = requireNotNull(ApiSourceParser(client).resolvePlayStream(source, "42", episode))
            assertEquals("""{"id":9,"video":"42"}""", requestBody.await())
            assertEquals("https://cdn.example.com/9.m3u8", stream.url)
            assertEquals(mapOf("Origin" to "https://player.example.com"), stream.headers)
        } finally {
            server.close()
            client.release()
        }
    }

    @Test
    fun scriptAndResponseJsonShareTheRuleDepthLimit() = runBlocking {
        val parser = ApiSourceParser()
        val nested = "[".repeat(97) + "0" + "]".repeat(97)
        val context = ScriptRequestContext()
        assertNull(JsSandbox.evalComputed("return $nested;", context))
        assertNotNull(JsSandbox.evalComputed("return '['.repeat(200);", context))

        for (script in listOf("", "return ctx.body;", "return JSON.parse(ctx.body);")) {
            val spec = endpoint.copy(response = endpoint.response.copy(preprocessScript = script))
            val result = parser.parseListResponse(rule, spec, nested)
            assertNotNull(result.errorMessage)
        }
    }

    @Test
    fun preprocessSupportsDefaultOverrideOptOutAndFailure() = runBlocking {
        val parser = ApiSourceParser()
        val source = rule.copy(preprocessScript = "return JSON.parse(ctx.body.slice(4));")
        val body = resource("parser/search_mixed.json")
        assertEquals(1, parser.parseListResponse(source, endpoint, "raw:$body").items.size)
        val override = endpoint.copy(response = endpoint.response.copy(
            preprocessScript = "return ctx.statusCode === 200 ? ctx.body.slice(1) : null;"
        ))
        assertEquals(1, parser.parseListResponse(source, override, "#$body").items.size)
        val disabled = endpoint.copy(response = endpoint.response.copy(preprocessScript = ""))
        assertEquals(1, parser.parseListResponse(source, disabled, body).items.size)
        val failed = parser.parseListResponse(source, endpoint, body)
        assertTrue(failed.errorMessage.orEmpty().contains("预处理失败"))
        assertTrue(failed.items.isEmpty())
    }

    @Test
    fun requestVariablesAreEncodedInTheirUrlComponents() = runBlocking {
        val resolved = RuleRequestBuilder.build(
            rule,
            endpoint.request,
            mapOf("keyword" to "复仇者 联盟", "filter.area" to "中国大陆", "page" to "1", "pageSize" to "12")
        )
        assertTrue(resolved.url.contains("%E5%A4%8D%E4%BB%87%E8%80%85%20%E8%81%94%E7%9B%9F"))
        assertTrue(resolved.url.contains("%E4%B8%AD%E5%9B%BD%E5%A4%A7%E9%99%86"))
    }

    @Test
    fun requestBuilderPreservesBaseUrlPathPrefix() = runBlocking {
        val prefixedRule = rule.copy(baseUrl = "https://example.com/api/v2")
        val resolved = RuleRequestBuilder.build(
            prefixedRule,
            RequestSpec(path = "/vod/list/{page}", query = mapOf("ac" to "detail")),
            mapOf("page" to "3")
        )
        assertEquals("https://example.com/api/v2/vod/list/3?ac=detail", resolved.url)
    }

    @Test
    fun validatorRejectsUnknownFilterAndComputedReferences() {
        val invalidFilter = rule.copy(filters = emptyList())
        val filterResult = RuleValidator.validate(invalidFilter)
        assertFalse(filterResult.isValid)
        assertTrue(filterResult.errors.any { it.contains("未声明") })

        val invalidComputed = rule.copy(
            defaultQuery = mapOf("sig" to "{computed.missing}")
        )
        val computedResult = RuleValidator.validate(invalidComputed)
        assertFalse(computedResult.isValid)
        assertTrue(computedResult.errors.any { it.contains("computed.missing") })
    }

    @Test
    fun fieldFallbackMappingAndSafeTransformsWorkTogether() {
        val value = JsonPathReader.text(
            buildJsonObject { put("fallback", "  MOVIE  ") },
            FieldSpec(
                path = "$.missing",
                fallbackPaths = listOf("$.fallback"),
                valueMap = mapOf("  MOVIE  " to "  Film  "),
                transforms = listOf(FieldTransform("trim"), FieldTransform("toLowerCase"))
            )
        )
        assertEquals("film", value)
    }

    @Test
    fun jsonPathReaderJoinsPrimitiveArraysIntoText() {
        val root = buildJsonObject {
            put("actors", buildJsonArray {
                add(JsonPrimitive("张三"))
                add(JsonPrimitive("李四"))
                add(JsonPrimitive(" "))
            })
        }
        val value = JsonPathReader.text(root, FieldSpec(path = "$.actors"))
        assertEquals("张三 / 李四", value)
    }

    @Test
    fun serverTimeSyncIsolatesOffsetsByHost() {
        ServerTimeSync.resetAll()
        try {
            ServerTimeSync.updateServerTime("Thu, 01 Jan 2026 00:00:00 GMT", host = "host-a.example.com")
            ServerTimeSync.updateServerTime("Thu, 01 Jan 2026 01:00:00 GMT", host = "host-b.example.com")

            val tsA = ServerTimeSync.withHost("host-a.example.com") { ExpressionEngine.eval("timestamp()").toLong() }
            val tsB = ServerTimeSync.withHost("host-b.example.com") { ExpressionEngine.eval("timestamp()").toLong() }
            assertTrue("Expected ~3600s difference between isolated hosts, got ${tsB - tsA}", kotlin.math.abs((tsB - tsA) - 3600L) <= 2L)
        } finally {
            ServerTimeSync.resetAll()
        }
    }

    @Test
    fun imageHeaderRegistryScopesMediaHeadersToMatchingOriginsOnly() {
        val siteRule = rule.copy(
            baseUrl = "https://api.site-a.example.com",
            imagePrefix = "https://img.site-a.example.com/posters/",
            headers = mapOf("Referer" to "https://www.site-a.example.com/", "Cookie" to "private")
        )
        val registry = ImageHeaderRegistry(siteRule)
        val other = ImageHeaderRegistry(siteRule.copy(headers = mapOf("User-Agent" to "Other")))
        assertEquals(mapOf("User-Agent" to "Other"), other.headersFor(siteRule.imagePrefix.toHttpUrl()))

        val expected = mapOf("Referer" to "https://www.site-a.example.com/")
        assertEquals(expected, registry.headersFor(siteRule.imagePrefix.toHttpUrl()))
        assertEquals(expected, registry.headersFor(siteRule.baseUrl.toHttpUrl()))
        assertTrue(registry.headersFor("http://img.site-a.example.com/".toHttpUrl()).isEmpty())
        assertTrue(registry.headersFor("https://img.site-a.example.com:8443/".toHttpUrl()).isEmpty())
        assertTrue(registry.headersFor("https://cdn.other-site.example.com/".toHttpUrl()).isEmpty())
    }

    @Test
    fun playbackAcceptsOnlyStaticMediaHeadersAndCanDisableInheritance() {
        val source = rule.copy(headers = mapOf(
            "user-agent" to "Test",
            "Referer" to "{computed.ref}",
            "Cookie" to "private",
            "Authorization" to "private",
            "X-Token" to "private"
        ))
        assertEquals(mapOf("user-agent" to "Test"), MediaHeaders.forPlayback(source))
        assertTrue(MediaHeaders.forPlayback(source.copy(play = PlaySpec())).isEmpty())
        val play = PlaySpec(headers = mapOf("Origin" to "https://player.example.com"))
        assertEquals(play.headers, MediaHeaders.forPlayback(source.copy(play = play)))
        assertTrue(RuleValidator.validate(rule.copy(play = play)).isValid)
        for (invalid in listOf("Cookie" to "private", "Referer" to "value\r\nX-Token: private")) {
            assertFalse(RuleValidator.validate(rule.copy(play = PlaySpec(headers = mapOf(invalid)))).isValid)
        }
    }

    @Test
    fun crossOriginRequestsDoNotInheritDefaultsEvenInsideScripts() = runBlocking {
        val source = rule.copy(headers = mapOf("Cookie" to "private"), defaultQuery = mapOf("key" to "private"))
        val same = RequestSpec(path = "https://EXAMPLE.com:443/api/{page}")
        val resolved = RuleRequestBuilder.build(source, same, mapOf("page" to "1"))
        assertEquals(source.headers, resolved.headers)
        assertEquals("https://example.com/api/1?key=private", resolved.url)
        for (origin in listOf("https://example.com:8443", "http://example.com", "https://other.example.com")) {
            val request = RequestSpec(
                path = "$origin/api",
                headers = mapOf("X-Check" to "{computed.check}"),
                computed = mapOf("check" to ComputedSpec(script = "return ctx.headers.Cookie || ctx.query.key || 'ok';"))
            )
            val result = RuleRequestBuilder.build(source, request, emptyMap())
            assertEquals(mapOf("X-Check" to "ok"), result.headers)
            assertEquals("$origin/api", result.url)
        }
    }

    @Test
    fun apiRedirectsStayOnTheOriginalPort() = runBlocking {
        val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 5000
        val client = NetworkClient()
        val source = rule.copy(baseUrl = "http://127.0.0.1:${server.localPort}")
        try {
            val redirects = async(Dispatchers.IO) {
                for (location in listOf("/same-origin", "http://127.0.0.1:1/other")) {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val lines = socket.getInputStream().bufferedReader().lineSequence()
                        lines.takeWhile { it.isNotBlank() }.toList()
                        val response = "HTTP/1.1 302 Found\r\nLocation: $location\r\n" +
                            "Content-Length: 0\r\nConnection: close\r\n\r\n"
                        socket.getOutputStream().write(response.toByteArray())
                    }
                }
            }
            val blocked = client.execute(source, RequestSpec(path = "/start"), emptyMap())
            redirects.await()
            assertTrue(blocked.errorMessage.orEmpty().contains("跨源"))
        } finally {
            server.close()
            client.release()
        }
    }

    @Test
    fun expressionEngineHandlesEscapedQuotesHmacAndDecryptWithIv() {
        assertEquals("TVBox", ExpressionEngine.applyTransform("base64Decode", "VFZC\r\nb3g", emptyList()))
        assertEquals("VFZCb3g=", ExpressionEngine.applyTransform("base64Encode", "TVBox", emptyList()))
        val extracted = ExpressionEngine.eval("""regex("url=\"https://example.com/1.m3u8\"", "https://[^\"]+", 0)""")
        assertEquals("https://example.com/1.m3u8", extracted)

        val mac = ExpressionEngine.eval("hmacSha256('hello', 'secret')")
        assertEquals("88aab3ede8d3adf94d26ab90d3bafd4a2083070c3bcce9c014ee04a443847c0b", mac)

        val key = "1234567890abcdef"
        val iv = "fedcba0987654321"
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.toByteArray(), "AES"), IvParameterSpec(iv.toByteArray()))
        val encrypted = Base64.getEncoder().encodeToString(cipher.doFinal("tvbox-secret".toByteArray()))
        val decrypted = ExpressionEngine.applyTransform("decrypt", encrypted, listOf(key, "AES/CBC/PKCS5Padding", iv))
        assertEquals("tvbox-secret", decrypted)
    }

    @Test
    fun legacyApiRuleMigratesWithoutKeepingV1RuntimeModel() {
        val old = """
            {"name":"old","type":"api","baseUrl":"https://example.com",
             "categories":{"url":"","staticCategories":[{"id":"1","name":"电影"}]},
             "categoryList":{"url":"/list/{page}","idField":"id","titleField":"name"},
             "detail":{"url":"/detail/{vodId}","titlePath":"$.data.name","episodesPath":"$.data.urls","episodeUrlField":"url"}}
        """.trimIndent()
        val migrated = LegacyRuleMigrator.migrate(old)
        assertEquals(2, migrated.rule?.schemaVersion)
        assertTrue(RuleValidator.validate(requireNotNull(migrated.rule)).isValid)
    }

    @Test
    fun aggregationIsConservativeAndMissingMetadataStaysSourceSpecific() {
        val a = ParsedMediaItem("1", "测试·影片", year = "2024", mediaType = "movie")
        val b = ParsedMediaItem("2", "测试 影片", year = "2024年", mediaType = "电影")
        val remake = b.copy(id = "3", year = "2023")
        val missing = b.copy(id = "4", year = null)
        assertEquals(SearchAggregation.identityKey(a, "a"), SearchAggregation.identityKey(b, "b"))
        assertNotEquals(SearchAggregation.identityKey(a, "a"), SearchAggregation.identityKey(remake, "b"))
        assertNotEquals(SearchAggregation.identityKey(missing, "a"), SearchAggregation.identityKey(missing, "b"))
    }

    @Test
    fun autoNextEpisodeResolvesNextOnlyWhenEnabledAndAvailable() {
        assertEquals(1, com.xiaeer.tvbox.ui.DetailActivity.resolveNextAutoEpisodeIndex(true, 0, 5))
        assertEquals(4, com.xiaeer.tvbox.ui.DetailActivity.resolveNextAutoEpisodeIndex(true, 3, 5))
        assertEquals(null, com.xiaeer.tvbox.ui.DetailActivity.resolveNextAutoEpisodeIndex(true, 4, 5))
        assertEquals(null, com.xiaeer.tvbox.ui.DetailActivity.resolveNextAutoEpisodeIndex(false, 0, 5))
        assertEquals(null, com.xiaeer.tvbox.ui.DetailActivity.resolveNextAutoEpisodeIndex(true, 0, 1))
        assertEquals(null, com.xiaeer.tvbox.ui.DetailActivity.resolveNextAutoEpisodeIndex(true, 0, 0))
    }

    @Test
    fun computedParamsSupportPathHeaderBodyMultiFieldAndSelectiveInheritance() = runBlocking {
        val dynamicRule = rule.copy(
            computed = mapOf(
                // 这个全局参数放在 defaultQuery，但 detail 关掉继承时绝不会被调用（若误调用会抛异常）
                "unusedGlobal" to ComputedSpec(script = "throw new Error('must not run');"),
                "token" to ComputedSpec(script = "return 'tk_' + ctx.vars.vodId;"),
                "auth" to ComputedSpec(
                    script = """
                        const sig = tvbox.hmacSha256(ctx.path + ':' + ctx.timestamp, 'secret');
                        return { ts: String(ctx.timestamp), sign: sig };
                    """.trimIndent()
                )
            ),
            defaultQuery = mapOf("global_q" to "{computed.unusedGlobal}")
        )

        val detailReq = RequestSpec(
            method = "POST",
            path = "/v1/{computed.token}/detail/{vodId}",
            inheritDefaultQuery = false,
            computed = mapOf(
                "localTicket" to ComputedSpec(script = "return tvbox.md5(ctx.vars.vodId + ':' + ctx.computed.auth.ts);")
            ),
            query = mapOf("t" to "{computed.auth.ts}"),
            headers = mapOf("X-Sign" to "{computed.auth.sign}"),
            jsonBody = buildJsonObject {
                put("id", "{vodId}")
                put("ticket", "{computed.localTicket}")
            }
        )

        assertTrue(
            RuleValidator.validate(dynamicRule.copy(detail = dynamicRule.detail!!.copy(request = detailReq))).isValid
        )

        val resolved = RuleRequestBuilder.build(
            rule = dynamicRule,
            spec = detailReq,
            variables = mapOf("vodId" to "99"),
            timestampSec = 1700000000L,
            timestampMs = 1700000000000L
        )

        assertEquals("https://example.com/v1/tk_99/detail/99?t=1700000000", resolved.url)
        val expectedHmac = ExpressionEngine.eval("hmacSha256('/v1/tk_99/detail/99:1700000000', 'secret')")
        assertEquals(expectedHmac, resolved.headers["X-Sign"])
        val body = requireNotNull(resolved.jsonBody).jsonObject
        assertEquals("99", body.getValue("id").jsonPrimitive.content)
        assertEquals(ExpressionEngine.eval("md5('99:1700000000')"), body.getValue("ticket").jsonPrimitive.content)
    }

    @Test
    fun nestedJsonKeepsTypesAndOmitsBlankValuesBeforeSigning() = runBlocking {
        val request = RequestSpec(
            method = "POST",
            path = "/list",
            omitIfBlank = true,
            query = mapOf("area" to "{filter.area}"),
            headers = mapOf("X-Sign" to "{computed.sign}"),
            computed = mapOf(
                "sign" to ComputedSpec(script = "return JSON.stringify(ctx.jsonBody) + Object.keys(ctx.query).length;"),
                "enabled" to ComputedSpec(script = "return true;")
            ),
            jsonBody = Json.parseToJsonElement(
                """[{"page":"{int:page}","area":"{int:filter.area}","id":"{page}","flags":[true,null,"{bool:computed.enabled}",2,"{number:pageSize}"]}]"""
            )
        )
        val variables = mapOf("filter.area" to "", "page" to "3", "pageSize" to "2.5")
        val resolved = RuleRequestBuilder.build(rule, request, variables)
        val expected = """[{"page":3,"id":"3","flags":[true,null,true,2,2.5]}]"""
        assertEquals(expected, resolved.jsonBody.toString())
        assertEquals(expected + "0", resolved.headers["X-Sign"])
        assertEquals("https://example.com/list", resolved.url)
        val invalid = runCatching { RuleRequestBuilder.build(rule, request, variables + ("page" to "three")) }
        assertTrue(invalid.exceptionOrNull() is IllegalArgumentException)
        for (bad in listOf("{bool:computed.missing}", "{int:filter.missing}", "page={int:page}", "{other:page}")) {
            val body = buildJsonArray { add(buildJsonObject { put("value", bad) }) }
            val invalidRule = rule.copy(browse = endpoint.copy(request = request.copy(jsonBody = body)))
            assertFalse(RuleValidator.validate(invalidRule).isValid)
        }
    }

    @Test
    fun quickJsLimitsScriptContextAndSerializedResultLengths() = runBlocking {
        val script = "return 1;" + " ".repeat(JsSandbox.MAX_SCRIPT_CHARS)
        val oversized = rule.copy(computed = mapOf("large" to ComputedSpec(script = script)))
        assertFalse(RuleValidator.validate(oversized).isValid)
        assertNull(JsSandbox.evalComputed(script, ScriptRequestContext()))
        val largeContext = ScriptRequestContext(path = "a".repeat(JsSandbox.MAX_CONTEXT_CHARS))
        assertNull(JsSandbox.evalComputed("return 1;", largeContext))
        val result = JsSandbox.evalComputed("return 'a'.repeat(${JsSandbox.MAX_RESULT_CHARS});", ScriptRequestContext())
        assertNull(result)
    }

    @Test
    fun quickJsSandboxIsolatesHostAndHandlesErrorsAndTimeoutSafely() = runBlocking {
        val ctx = ScriptRequestContext(host = "api.example.com", path = "/test")

        val probe = JsSandbox.evalComputed(
            "return typeof java + ':' + typeof Packages + ':' + typeof fetch;",
            ctx
        )
        assertEquals("undefined:undefined:undefined", probe?.jsonPrimitive?.contentOrNull)

        assertNull(JsSandbox.evalComputed("throw new Error('boom');", ctx))
        assertNull(JsSandbox.evalComputed("while (true) {}", ctx))
    }

    @Test
    fun exampleRuleValidatesAndRecomputesQueryTimeForEachRequest() = runBlocking {
        val parsed = lenientJson.decodeFromString<SourceRule>(resource("parser/example_rule.json"))
        val validation = RuleValidator.validate(parsed)
        assertTrue(validation.message(), validation.isValid)

        val request = requireNotNull(parsed.detail).request
        for (timestamp in listOf(1700000000L, 1700000060L)) {
            val result = RuleRequestBuilder.build(
                rule = parsed,
                spec = request,
                variables = mapOf("vodId" to "42"),
                timestampSec = timestamp,
                timestampMs = timestamp * 1000
            )
            assertEquals("https://api.example.com/detail/42?time=$timestamp", result.url)
        }
    }

    private fun resource(path: String): String =
        requireNotNull(javaClass.classLoader?.getResource(path)).readText()
}
