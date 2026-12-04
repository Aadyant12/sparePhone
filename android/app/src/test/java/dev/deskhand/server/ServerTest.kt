package dev.deskhand.server

import dev.deskhand.approvals.Decision
import dev.deskhand.core.J
import dev.deskhand.core.arr
import dev.deskhand.core.obj
import dev.deskhand.core.str
import dev.deskhand.deck.LaptopHub
import dev.deskhand.service.Engine
import dev.deskhand.service.MemorySettings
import dev.deskhand.service.Nightly
import dev.deskhand.skills.DefaultSkillRunner
import dev.deskhand.skills.RunQueue
import dev.deskhand.skills.SkillCodec
import dev.deskhand.store.MemoryStore
import dev.deskhand.testing.FakeClock
import dev.deskhand.testing.FixedApprovals
import dev.deskhand.testing.Phones
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import java.util.Base64

class ServerTest {
    private lateinit var scope: CoroutineScope
    private lateinit var server: HttpServer
    private lateinit var settings: MemorySettings
    private lateinit var approvals: FixedApprovals
    private lateinit var laptop: LaptopHub
    private var port = 0

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = FakeClock()
        val app = Phones.settingsApp(clock)
        settings = MemorySettings()
        approvals = FixedApprovals()
        val store = MemoryStore()
        val runner = DefaultSkillRunner(app, approvals, clock, clock.sleep)
        val queue = RunQueue(scope).also { it.start() }
        val engine = Engine(store, runner, queue, approvals, settings, null, null, scope, clock)
        val nightly = Nightly(store, runner, queue, null, settings, clock)
        laptop = LaptopHub(clock) { System.nanoTime() / 1_000_000 }
        val api = Api(engine, app, settings, nightly, null, McpHandler(engine, "test"), laptop, scope, "docktoken",
            assets = { p -> if (p == "dock/index.html") "<html>dock</html>".toByteArray() else null },
            layout = { J.obj("widgets" to emptyList<Any>()) })
        server = HttpServer(0, api.router(), scope, bindHost = "127.0.0.1")
        server.start()
        port = server.boundPort
        val skill = javaClass.classLoader!!.let { SkillCodec.parse(java.io.File(listOf("../../skills", "skills").first { java.io.File(it).isDirectory }, "settings-battery.json").readText()) }
        engine.saveSkill(skill, "test", "test")
        engine.saveSkill(SkillCodec.parse("""{"id":"toggle","app":{"package":"com.google.android.deskclock"},"kind":"act","risk":"medium","steps":[
          {"op":"launch","package":"com.google.android.deskclock","fresh":true},{"op":"tap","sel":{"id":"onoff"},"commit":true}],"outputs":{}}"""), "t", "t")
    }

    @After fun tearDown() {
        server.stop()
        scope.cancel()
    }

    private data class Resp(val code: Int, val body: String, val headers: Map<String, String>)

    private fun http(method: String, path: String, body: String? = null, token: String? = settings.serverToken, headers: Map<String, String> = emptyMap()): Resp {
        val c = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        c.requestMethod = method
        token?.let { c.setRequestProperty("Authorization", "Bearer $it") }
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        val text = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
        val h = c.headerFields.filterKeys { it != null }.mapKeys { it.key.lowercase() }.mapValues { it.value.first() }
        return Resp(code, text, h)
    }

    @Test fun healthNeedsTheToken() {
        assertEquals(Resp(200, "ok", emptyMap()).body, http("GET", "/health").body)
        assertEquals(401, http("GET", "/health", token = null).code)
        assertEquals(401, http("GET", "/health", token = "wrong").code)
        assertEquals(401, http("GET", "/health", token = "docktoken").code)
        assertEquals(404, http("GET", "/nope").code)
        assertEquals(405, http("DELETE", "/health").code)
        // HttpURLConnection drops Origin, so send this one by hand (a browser would include it).
        Socket("127.0.0.1", port).use { s ->
            s.getOutputStream().write("GET /health HTTP/1.1\r\nHost: x\r\nOrigin: http://evil.example\r\nAuthorization: Bearer ${settings.serverToken}\r\n\r\n".toByteArray())
            assertEquals("HTTP/1.1 403 Forbidden", BufferedReader(InputStreamReader(s.getInputStream())).readLine())
        }
    }

    @Test fun dockTokenIsReadOnly() {
        assertEquals(200, http("GET", "/api/dock/state", token = "docktoken").code)
        assertEquals(401, http("GET", "/skills", token = "docktoken").code)
        assertEquals(401, http("POST", "/mcp", "{}", token = "docktoken").code)
        assertEquals(200, http("GET", "/dock/index.html", token = null).code)
        assertEquals(400, http("GET", "/dock/..%2F..%2Fsecret", token = null).code)
    }

    @Test fun skillsRunAndRunRecords() {
        val list = J.parse(http("GET", "/skills").body) as kotlinx.serialization.json.JsonArray
        assertEquals(2, list.size)
        val run = J.parseObject(http("POST", "/skills/settings-battery/run", "{}").body)
        assertEquals("pass", run.str("status"))
        assertEquals("85", run.obj("outputs")!!.str("battery_percent"))
        val rec = J.parseObject(http("GET", "/runs/${run.str("id")}?trees=all").body)
        assertTrue(rec.arr("steps")!!.all { (it as JsonObject).containsKey("tree") })
        val bad = http("POST", "/skills", """{"id":"x"}""")
        assertEquals(400, bad.code)
        assertTrue(bad.body.contains("problems"))
        assertEquals(422, http("POST", "/skills/settings-battery/run", """{"params":{"nope":"1"}}""").code)
        assertEquals(404, http("POST", "/skills/missing/run", "{}").code)
    }

    @Test fun expectContinueChunkedAndKeepAlive() {
        Socket("127.0.0.1", port).use { s ->
            val out = s.getOutputStream()
            val inp = BufferedReader(InputStreamReader(s.getInputStream()))
            val tok = settings.serverToken
            // 1) Expect: 100-continue with a chunked body (what curl does for larger uploads)
            out.write("POST /skills/settings-battery/run HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer $tok\r\nExpect: 100-continue\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
            out.flush()
            assertEquals("HTTP/1.1 100 Continue", inp.readLine())
            inp.readLine()
            out.write("2\r\n{}\r\n0\r\n\r\n".toByteArray())
            out.flush()
            assertEquals("HTTP/1.1 200 OK", inp.readLine())
            var len = 0
            while (true) {
                val l = inp.readLine()
                if (l.isEmpty()) break
                if (l.startsWith("Content-Length:")) len = l.substringAfter(':').trim().toInt()
            }
            val buf = CharArray(len)
            var off = 0
            while (off < len) off += inp.read(buf, off, len - off)
            assertTrue(String(buf).contains("\"pass\""))
            // 2) same connection, second request
            out.write("GET /health HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer $tok\r\n\r\n".toByteArray())
            out.flush()
            assertEquals("HTTP/1.1 200 OK", inp.readLine())
        }
    }

    @Test fun webSocketAcceptKeyMatchesRfc6455() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WebSocket.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
    }

    private fun wsFrame(text: String): ByteArray {
        val payload = text.toByteArray()
        val mask = ByteArray(4).also { SecureRandom().nextBytes(it) }
        val out = java.io.ByteArrayOutputStream()
        out.write(0x81)
        require(payload.size < 126)
        out.write(0x80 or payload.size)
        out.write(mask)
        payload.forEachIndexed { i, b -> out.write(b.toInt() xor mask[i % 4].toInt()) }
        return out.toByteArray()
    }

    @Test fun laptopWebSocketNeedsLaptopTokenAndUpdatesState() {
        assertEquals(401, http("GET", "/ws", token = settings.serverToken).code)
        Socket("127.0.0.1", port).use { s ->
            val key = Base64.getEncoder().encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) })
            s.getOutputStream().write(("GET /ws HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n" +
                "Sec-WebSocket-Key: $key\r\nAuthorization: Bearer ${settings.laptopToken}\r\n\r\n").toByteArray())
            val inp = BufferedReader(InputStreamReader(s.getInputStream()))
            assertEquals("HTTP/1.1 101 Switching Protocols", inp.readLine())
            val headers = generateSequence { inp.readLine() }.takeWhile { it.isNotEmpty() }.toList()
            assertTrue(headers.contains("Sec-WebSocket-Accept: ${WebSocket.acceptKey(key)}"))
            s.getOutputStream().write(wsFrame("""{"type":"hello","host":"mbp","os":"darwin"}"""))
            s.getOutputStream().write(wsFrame("""{"type":"stats","cpu":12.5,"ram":40,"gpu":null,"app":"Code"}"""))
            s.getOutputStream().flush()
            val deadline = System.currentTimeMillis() + 3000
            while (laptop.state.app != "Code" && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue(laptop.isConnected)
            assertEquals("mbp", laptop.state.host)
            assertEquals(12.5, laptop.state.cpu!!, 0.001)
            val dock = J.parseObject(http("GET", "/api/dock/state", token = "docktoken").body)
            assertEquals("Code", dock.obj("laptop")!!.str("app"))
        }
    }

    // ---- MCP (M7) -------------------------------------------------------------------------

    private fun rpc(body: String, session: String? = null, accept: String = "application/json, text/event-stream") =
        http("POST", "/mcp", body, headers = buildMap { put("Accept", accept); session?.let { put("Mcp-Session-Id", it) } })

    @Test fun mcpInitializeListAndCall() {
        val init = rpc("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}""")
        assertEquals(200, init.code)
        val sid = init.headers["mcp-session-id"]!!
        assertEquals("2025-06-18", J.parseObject(init.body).obj("result")!!.str("protocolVersion"))
        assertEquals(202, rpc("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", sid).code)

        val tools = J.parseObject(rpc("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""", sid).body)
        assertEquals(listOf("list_skills", "run_skill", "skill_health"), tools.obj("result")!!.arr("tools")!!.map { (it as JsonObject).str("name") })

        // A tool call answered over SSE (the client accepts text/event-stream).
        val call = rpc("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"run_skill","arguments":{"id":"settings-battery"}}}""", sid)
        assertEquals("text/event-stream", call.headers["content-type"])
        val data = call.body.lineSequence().first { it.startsWith("data: ") }.removePrefix("data: ")
        val result = J.parseObject(data).obj("result")!!
        assertEquals(false, result["isError"].toString().toBoolean())
        assertEquals("85", result.obj("structuredContent")!!.obj("outputs")!!.str("battery_percent"))

        // Plain JSON when the client only accepts JSON.
        val list = J.parseObject(rpc("""{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"list_skills","arguments":{}}}""", sid, "application/json").body)
        assertTrue(list.toString().contains("settings-battery"))

        assertEquals(404, rpc("""{"jsonrpc":"2.0","id":5,"method":"tools/list"}""", "bogus-session").code)
        assertEquals(400, http("POST", "/mcp", """{"jsonrpc":"2.0","id":6,"method":"ping"}""", headers = mapOf("MCP-Protocol-Version" to "1999-01-01")).code)
        assertTrue(J.parseObject(rpc("""{"jsonrpc":"2.0","id":7,"method":"nope"}""", sid).body).obj("error")!!.str("message")!!.contains("not found"))
        assertEquals(405, http("GET", "/mcp").code)
    }

    @Test fun mediumRiskNeedsApprovalWhenAnAgentAsks() {
        approvals.decision = Decision.DENIED
        val denied = J.parseObject(rpc("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"run_skill","arguments":{"id":"toggle"}}}""", accept = "application/json").body)
        val r = denied.obj("result")!!
        assertEquals("true", r["isError"].toString())
        assertEquals("denied", r.obj("structuredContent")!!.str("status"))
        assertEquals(1, approvals.requests.size)
        // The same skill from the admin API (you) runs without asking.
        val direct = J.parseObject(http("POST", "/skills/toggle/run", "{}").body)
        assertEquals("pass", direct.str("status"))
        assertEquals(1, approvals.requests.size)
    }
}
