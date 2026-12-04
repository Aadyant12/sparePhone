package dev.deskhand.approvals

import dev.deskhand.core.J
import dev.deskhand.core.arr
import dev.deskhand.core.str
import dev.deskhand.server.HttpServer
import dev.deskhand.server.Response
import dev.deskhand.server.Router
import dev.deskhand.service.MemorySettings
import dev.deskhand.skills.Risk
import dev.deskhand.store.MemoryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** A tiny ntfy look-alike: JSON publish at /, raw publish at /{topic}, JSON stream at /{topic}/json. */
class FakeNtfy(scope: CoroutineScope) {
    val published = CopyOnWriteArrayList<JsonObject>()
    private val subscribers = ConcurrentHashMap<String, CopyOnWriteArrayList<Channel<String>>>()
    private var n = 0
    val server: HttpServer

    fun subscriberCount(topic: String) = subscribers[topic]?.size ?: 0

    private fun deliver(topic: String, message: String) {
        val line = J.str(J.obj("id" to "m${++n}", "time" to System.currentTimeMillis() / 1000, "event" to "message", "topic" to topic, "message" to message))
        subscribers[topic]?.forEach { it.trySend(line) }
    }

    init {
        val r = Router()
        r.post("/") { req ->
            val o = req.json()
            published += o
            deliver(o.str("topic")!!, o.str("message") ?: "")
            Response.json(J.obj("id" to "p$n"))
        }
        r.post("/{topic}") { req -> deliver(req.param("topic"), req.text()); Response.json(J.obj("ok" to true)) }
        r.get("/{topic}/json") { req ->
            val topic = req.param("topic")
            val ch = Channel<String>(Channel.UNLIMITED)
            subscribers.getOrPut(topic) { CopyOnWriteArrayList() }.add(ch)
            Response.Stream(200, "application/x-ndjson") { w ->
                try {
                    w.write(J.str(J.obj("event" to "open", "topic" to topic)) + "\n")
                    for (line in ch) w.write(line + "\n")
                } finally {
                    subscribers[topic]?.remove(ch)
                }
            }
        }
        server = HttpServer(0, r, scope, bindHost = "127.0.0.1")
        server.start()
    }

    fun url() = "http://127.0.0.1:${server.boundPort}"
}

class ApprovalTest {
    private lateinit var scope: CoroutineScope
    private lateinit var ntfy: FakeNtfy
    private val settings = MemorySettings()

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ntfy = FakeNtfy(scope)
        settings.ntfyServer = ntfy.url()
    }

    @After fun tearDown() {
        ntfy.server.stop()
        scope.cancel()
    }

    private fun post(url: String, body: String) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.outputStream.use { it.write(body.toByteArray()) }
        c.inputStream.use { it.readBytes() }
    }

    @Test fun approveButtonRoundTripAndNonceCheck() = runBlocking {
        val store = MemoryStore()
        val gate = NtfyApprovalGate(NtfyClient(settings), settings, store, timeoutMs = 10_000)
        gate.start(scope)
        withTimeout(5000) { while (ntfy.subscriberCount(settings.ntfyResponseTopic) == 0) delay(20) }

        val decision = scope.async { gate.request("Send \"on my way\" to Sam?", Risk.HIGH, mapOf("skill" to "send-msg")) }
        withTimeout(5000) { while (ntfy.published.isEmpty()) delay(20) }
        val msg = ntfy.published.single()
        assertEquals(settings.ntfyRequestTopic, msg.str("topic"))
        assertTrue(msg.str("message")!!.contains("on my way"))
        assertEquals("5", msg["priority"].toString())
        val actions = msg.arr("actions")!!.map { it as JsonObject }
        assertEquals(listOf("Approve", "Deny"), actions.map { it.str("label") })
        val approve = actions[0]
        assertEquals("http", approve.str("action"))
        assertEquals("${ntfy.url()}/${settings.ntfyResponseTopic}", approve.str("url"))

        // Someone who saw the request topic but forges the nonce is ignored.
        val forged = J.parseObject(approve.str("body")!!).let { J.obj("requestId" to it.str("requestId"), "decision" to "approve", "nonce" to "guess") }
        post(approve.str("url")!!, J.str(forged))
        delay(300)
        assertFalse(decision.isCompleted)

        // The real button.
        post(approve.str("url")!!, approve.str("body")!!)
        assertEquals(Decision.APPROVED, withTimeout(5000) { decision.await() })
        assertTrue(store.listAudit(20).any { it.kind == "approval.bad_nonce" })
        gate.stop()
    }

    @Test fun noAnswerMeansDeny() = runBlocking {
        val gate = NtfyApprovalGate(NtfyClient(settings), settings, null, timeoutMs = 300)
        gate.start(scope)
        assertEquals(Decision.TIMEOUT, gate.request("x", Risk.MEDIUM))
        assertFalse(Decision.TIMEOUT.approved)
        gate.stop()
    }

    @Test fun denyButtonAndUnconfigured() = runBlocking {
        val gate = NtfyApprovalGate(NtfyClient(settings), settings, null, timeoutMs = 10_000)
        gate.start(scope)
        withTimeout(5000) { while (ntfy.subscriberCount(settings.ntfyResponseTopic) == 0) delay(20) }
        val d = scope.async { gate.request("x", Risk.MEDIUM) }
        withTimeout(5000) { while (ntfy.published.isEmpty()) delay(20) }
        val deny = ntfy.published.single().arr("actions")!!.map { it as JsonObject }[1]
        post(deny.str("url")!!, deny.str("body")!!)
        assertEquals(Decision.DENIED, withTimeout(5000) { d.await() })
        gate.stop()

        val off = MemorySettings().apply { ntfyRequestTopic = "" }
        assertEquals(Decision.UNAVAILABLE, NtfyApprovalGate(NtfyClient(off), off, null).request("x", Risk.HIGH))
    }

    @Test fun notifierPublishesToTheRequestTopic() = runBlocking {
        assertTrue(NtfyClient(settings).notify("Deskhand nightly check", "2 passed, 1 repaired, 0 broken"))
        assertEquals("Deskhand nightly check", ntfy.published.single().str("title"))
    }
}
