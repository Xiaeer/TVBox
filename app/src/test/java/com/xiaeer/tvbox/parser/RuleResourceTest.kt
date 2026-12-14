package com.xiaeer.tvbox.parser

import com.xiaeer.tvbox.network.NetworkClient
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class RuleResourceTest {
    @Test
    fun scriptTimeExcludesNetworkWaitAndShrinksEachTimeout() = runBlocking {
        var now = 0L
        val budget = ScriptBudget { now }
        repeat(2) {
            assertEquals("ok", budget.evaluate(100) { timeout ->
                assertEquals(1500L, timeout)
                now += 1_400_000_000L
                "ok"
            })
            now += 30_000_000_000L
        }
        assertNull(budget.evaluate(100) { timeout ->
            assertEquals(200L, timeout)
            now += 201_000_000L
            "too late"
        })
        assertNull(budget.evaluate(100) { error("time exceeded") })
    }

    @Test
    fun scriptBudgetsLimitTotalsAndAreIndependent() = runBlocking {
        val calls = ScriptBudget()
        repeat(8) { assertEquals("ok", calls.evaluate(100) { "ok" }) }
        assertNull(calls.evaluate(1) { error("too many calls") })
        val context = ScriptBudget()
        repeat(4) { assertNotNull(context.evaluate(JsSandbox.MAX_CONTEXT_CHARS) { "ok" }) }
        assertNull(context.evaluate(1) { error("context limit exceeded") })
        val results = ScriptBudget()
        repeat(2) { assertNotNull(results.evaluate(100) { "a".repeat(JsSandbox.MAX_RESULT_CHARS) }) }
        assertNull(results.evaluate(1) { error("result limit exceeded") })
        assertEquals("fresh", ScriptBudget().evaluate(1) { "fresh" })
    }

    @Test
    fun ruleSizeDepthAndTransformExpansionAreBounded() {
        RuleValidator.checkInput("""{"text":"${"[".repeat(200)}"}""")
        assertThrows(IllegalArgumentException::class.java) { RuleValidator.checkInput("[".repeat(97)) }
        assertThrows(IllegalArgumentException::class.java) {
            RuleValidator.checkInput("a".repeat(RuleValidator.MAX_RULE_CHARS + 1))
        }
        assertEquals("", ExpressionEngine.eval("trim(".repeat(18) + "'a'" + ")".repeat(18)))
        assertEquals("", ExpressionEngine.applyTransform("padLeft", "1", listOf("65537")))
        assertEquals("", ExpressionEngine.applyTransform("replace", "a".repeat(1024), listOf("a", "b".repeat(65))))
        assertEquals("aba", ExpressionEngine.applyTransform("replace", "b", listOf("", "a")))
        assertEquals("001", ExpressionEngine.eval("padLeft('1',3)"))
    }

    @Test
    fun absolutePathKeepsVariableDataInsideOneComponent() = runBlocking {
        val source = SourceRule(baseUrl = "https://example.com")
        val spec = RequestSpec(path = "https://cdn.example.com/v/{vodId}?q={keyword}&fixed=1")
        val id = "abc/42?#"
        val keyword = "a&b=2#c"
        val built = RuleRequestBuilder.build(source, spec, mapOf("vodId" to id, "keyword" to keyword))
        val url = built.url.toHttpUrl()
        assertEquals(listOf("v", id), url.pathSegments)
        assertEquals(keyword, url.queryParameter("q"))
        assertEquals("1", url.queryParameter("fixed"))
        assertEquals(2, url.querySize)
        assertNull(url.fragment)
    }

    @Test
    fun importChecksCompiledNetworkPolicyWithoutChangingStoredRules() {
        val raw = requireNotNull(javaClass.classLoader?.getResource("parser/example_rule.json")).readText()
        val client = NetworkClient(allowHttpHost = { it == "192.168.1.10" })
        try {
            val factory = SourceParserFactory(client)
            val allowed = raw.replace("https://api.example.com", "http://192.168.1.10:8090")
            assertEquals("http://192.168.1.10:8090", factory.requireImportableRule(allowed).baseUrl)
            val blocked = allowed.replace("192.168.1.10", "192.168.1.11")
            assertNotNull(factory.parseRule(blocked))
            assertThrows(IllegalArgumentException::class.java) { factory.requireImportableRule(blocked) }
            val invalid = raw.replace("https://api.example.com", "https://user:password@example.com")
            assertNull(factory.parseRule(invalid))
        } finally {
            client.release()
        }
    }
}
