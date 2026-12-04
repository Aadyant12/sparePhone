package dev.deskhand.llm

import dev.deskhand.core.J
import dev.deskhand.core.arr
import dev.deskhand.core.obj
import dev.deskhand.core.str
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeClientTest {

    /** Fake Messages API: answers from a queue and records every request body. */
    private class FakeApi(private val replies: MutableList<Pair<Int, String>>) : HttpTransport {
        val requests = mutableListOf<JsonObject>()
        val headers = mutableListOf<Map<String, String>>()
        override fun post(url: String, headers: Map<String, String>, body: String, timeoutMs: Int): HttpResponse {
            require(url.endsWith("/v1/messages"))
            requests += J.parseObject(body)
            this.headers += headers
            val (code, text) = replies.removeAt(0)
            return HttpResponse(code, if (code == 529) mapOf("retry-after" to "1") else emptyMap(), text)
        }
    }

    private fun toolUse(id: String, name: String, input: String, inTok: Int = 1000, outTok: Int = 50) =
        200 to """{"content":[{"type":"text","text":"thinking"},{"type":"tool_use","id":"$id","name":"$name","input":$input}],"stop_reason":"tool_use","usage":{"input_tokens":$inTok,"output_tokens":$outTok}}"""

    private val tools = listOf(
        ToolDef("observe", "o", J.parseObject("""{"type":"object","properties":{}}""")),
        ToolDef("done", "d", J.parseObject("""{"type":"object","properties":{}}""")),
    )

    @Test fun toolLoopRunsUntilATerminalToolAndCostsTokens() = runBlocking {
        val api = FakeApi(mutableListOf(
            toolUse("t1", "observe", "{}"),
            529 to """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""",
            toolUse("t2", "observe", "{}"),
            toolUse("t3", "observe", "{}"),
            toolUse("t4", "done", "{}"),
        ))
        var observations = 0
        val client = ClaudeClient({ "sk-test" }, { "claude-haiku-5-5" }, transport = api, sleep = {})
        val r = client.runToolLoop("sys", listOf(ContentBlock.Text("goal")), tools, { name, _ ->
            if (name == "observe") ToolOutcome.text("screen ${++observations}", prunable = true) else ToolOutcome.terminal("ok")
        }, maxSteps = 10, costCapUsd = 1.0)
        assertEquals(LoopStatus.TERMINATED, r.status)
        assertEquals("done", r.terminalTool)
        assertEquals(4, r.steps)
        assertEquals(4000L, r.inputTokens)
        // Haiku 5.5 under 100k tokens: $0.10 in / $0.50 out per million.
        assertEquals(4 * (1000 * 0.10 + 50 * 0.50) / 1_000_000.0, r.costUsd, 1e-12)
        assertEquals("sk-test", api.headers[0]["x-api-key"])
        assertEquals("2023-06-01", api.headers[0]["anthropic-version"])

        // The last request: tool results echo tool_use ids, and older screens were collapsed.
        val last = api.requests.last()
        val results = last.arr("messages")!!.filterIsInstance<JsonObject>().filter { it.str("role") == "user" }
            .flatMap { (it["content"] as? JsonArray)?.filterIsInstance<JsonObject>() ?: emptyList() }
            .filter { it.str("type") == "tool_result" }
        assertEquals(listOf("t1", "t2", "t3"), results.map { it.str("tool_use_id") })
        val texts = results.map { ((it["content"] as JsonArray)[0] as JsonObject).str("text") }
        assertEquals(listOf(ClaudeClient.PLACEHOLDER, "screen 2", "screen 3"), texts)
        assertEquals("claude-haiku-5-5", last.str("model"))
        assertEquals("observe", last.arr("tools")!!.filterIsInstance<JsonObject>().first().str("name"))
    }

    private fun thinkingToolUse(id: String) =
        200 to """{"content":[{"type":"thinking","thinking":"look at the screen","signature":"sig-$id"},{"type":"tool_use","id":"$id","name":"observe","input":{}}],"stop_reason":"tool_use","usage":{"input_tokens":100,"output_tokens":10}}"""

    private fun thinkingTypes(req: JsonObject): List<List<String?>> =
        req.arr("messages")!!.filterIsInstance<JsonObject>().filter { it.str("role") == "assistant" }
            .map { m -> (m["content"] as JsonArray).filterIsInstance<JsonObject>().map { it.str("type") } }

    @Test fun thinkingAfterACollapsedScreenIsDropped() = runBlocking {
        val api = FakeApi(mutableListOf(thinkingToolUse("t1"), thinkingToolUse("t2"), thinkingToolUse("t3"), thinkingToolUse("t4"), toolUse("t5", "done", "{}")))
        val client = ClaudeClient({ "k" }, { "claude-haiku-5-5" }, transport = api, sleep = {})
        var n = 0
        val r = client.runToolLoop("s", listOf(ContentBlock.Text("g")), tools, { name, _ ->
            if (name == "observe") ToolOutcome.text("screen ${++n}", prunable = true) else ToolOutcome.terminal("ok")
        }, maxSteps = 10, costCapUsd = 1.0)
        assertEquals(LoopStatus.TERMINATED, r.status)
        // Request 4 collapses screen 1 (sent after turn 1), so turns 2 and 3 lose their thinking; turn 1 keeps it.
        val req4 = thinkingTypes(api.requests[3])
        assertEquals(listOf("thinking", "tool_use"), req4[0])
        assertEquals(listOf("tool_use"), req4[1])
        assertEquals(listOf("tool_use"), req4[2])
    }

    @Test fun signatureErrorDropsThinkingAndRetriesOnce() = runBlocking {
        val api = FakeApi(mutableListOf(
            thinkingToolUse("t1"),
            400 to """{"type":"error","error":{"type":"invalid_request_error","message":"messages.1.content.0: Invalid `signature` in `thinking` block."}}""",
            toolUse("t2", "done", "{}"),
        ))
        val client = ClaudeClient({ "k" }, { "claude-haiku-5-5" }, transport = api, sleep = {})
        val r = client.runToolLoop("s", listOf(ContentBlock.Text("g")), tools, { name, _ ->
            if (name == "observe") ToolOutcome.text("screen") else ToolOutcome.terminal("ok")
        }, maxSteps = 10, costCapUsd = 1.0)
        assertEquals(LoopStatus.TERMINATED, r.status)
        assertEquals(listOf("tool_use"), thinkingTypes(api.requests[2])[0])
    }

    @Test fun stopsAtTheCostCap() = runBlocking {
        val api = FakeApi(MutableList(10) { toolUse("t$it", "observe", "{}", inTok = 200_000, outTok = 2000) })
        val client = ClaudeClient({ "k" }, { "claude-sonnet-5-5" }, transport = api, sleep = {})
        val r = client.runToolLoop("s", listOf(ContentBlock.Text("g")), tools, { _, _ -> ToolOutcome.text("x") }, 40, costCapUsd = 1.0)
        assertEquals(LoopStatus.COST_CAP, r.status)
        assertTrue(r.costUsd <= 1.0 + 0.5)
        assertTrue(r.steps < 10)
    }

    @Test fun nudgesOnceThenGivesUpWhenNoToolIsCalled() = runBlocking {
        val text = 200 to """{"content":[{"type":"text","text":"I am done"}],"stop_reason":"end_turn","usage":{"input_tokens":10,"output_tokens":5}}"""
        val api = FakeApi(mutableListOf(text, text))
        val r = ClaudeClient({ "k" }, { "claude-haiku-5-5" }, transport = api, sleep = {})
            .runToolLoop("s", listOf(ContentBlock.Text("g")), tools, { _, _ -> ToolOutcome.text("x") }, 10, 1.0)
        assertEquals(LoopStatus.NO_TOOL, r.status)
        assertEquals("I am done", r.lastText)
    }

    @Test fun errorsAreReportedNotThrown() = runBlocking {
        val api = FakeApi(mutableListOf(400 to """{"type":"error","error":{"type":"invalid_request_error","message":"bad image"}}"""))
        val r = ClaudeClient({ "k" }, { "claude-haiku-5-5" }, transport = api, sleep = {})
            .runToolLoop("s", listOf(ContentBlock.Image(byteArrayOf(1))), tools, { _, _ -> ToolOutcome.text("x") }, 10, 1.0)
        assertEquals(LoopStatus.ERROR, r.status)
        assertTrue(r.error!!.contains("bad image"))
        val noKey = ClaudeClient({ null }, { "claude-haiku-5-5" }, transport = api, sleep = {})
        assertEquals(false, noKey.isConfigured)
        assertTrue(noKey.runToolLoop("s", emptyList(), tools, { _, _ -> ToolOutcome.text("x") }, 1, 1.0).error!!.contains("API key"))
    }

    @Test fun structuredForcesTheTool() = runBlocking {
        val api = FakeApi(mutableListOf(toolUse("t1", "define_skill", """{"name":"x","params":[],"outputs":{}}""")))
        val r = ClaudeClient({ "k" }, { "claude-haiku-5-5" }, transport = api, sleep = {})
            .structured("s", "p", ToolDef("define_skill", "d", J.parseObject("""{"type":"object"}""")), 0.1)
        assertEquals("x", r.input!!.str("name"))
        assertEquals("define_skill", api.requests[0].obj("tool_choice")!!.str("name"))
    }

    @Test fun pricingTiers() {
        assertEquals(200_000 * 0.50 / 1e6 + 1_000 * 2.50 / 1e6, Pricing.cost("claude-haiku-5-5", 200_000, 1_000), 1e-12)
        assertEquals(50_000 * 0.10 / 1e6 + 1_000 * 0.50 / 1e6, Pricing.cost("claude-haiku-5-5", 50_000, 1_000), 1e-12)
        assertEquals(2.0 + 10.0, Pricing.cost("claude-sonnet-5-5", 1_000_000, 1_000_000), 1e-9)
        assertEquals(8.0, Pricing.cost("some-future-model", 1_000_000, 0), 1e-9)
        assertEquals(1.0, Pricing.cost("claude-sonnet-5-5", 1_000_000, 0, Price(1.0, 1.0)), 1e-9)
    }
}
