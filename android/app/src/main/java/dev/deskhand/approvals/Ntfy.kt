package dev.deskhand.approvals

import dev.deskhand.core.Clock
import dev.deskhand.core.Ids
import dev.deskhand.core.J
import dev.deskhand.core.Log
import dev.deskhand.core.str
import dev.deskhand.service.Settings
import dev.deskhand.skills.Risk
import dev.deskhand.store.Store
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/** Push a plain notification to your daily phone. */
interface Notifier {
    suspend fun notify(title: String, message: String, priority: Int = 3, tags: List<String> = emptyList()): Boolean
}

/** Minimal ntfy client: JSON publish, and a reconnecting JSON-stream subscription. */
class NtfyClient(private val settings: Settings) : Notifier {

    private fun base(): String = settings.ntfyServer.trimEnd('/')

    private fun authHeader(): String? = settings.ntfyToken?.takeIf { it.isNotBlank() }?.let { "Bearer $it" }

    /** Publishes a JSON message (https://docs.ntfy.sh/publish/#publish-as-json). */
    suspend fun publish(message: JsonObject): Boolean = withContext(Dispatchers.IO) {
        try {
            val conn = URL(base()).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("Content-Type", "application/json")
            authHeader()?.let { conn.setRequestProperty("Authorization", it) }
            val bytes = J.str(message).toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            (if (code >= 400) conn.errorStream else conn.inputStream)?.close()
            conn.disconnect()
            if (code !in 200..299) Log.w("ntfy publish failed: HTTP $code")
            code in 200..299
        } catch (e: Exception) {
            Log.w("ntfy publish failed: ${e.message}")
            false
        }
    }

    override suspend fun notify(title: String, message: String, priority: Int, tags: List<String>): Boolean {
        if (!settings.ntfyConfigured) return false
        return publish(buildJsonObject {
            put("topic", settings.ntfyRequestTopic)
            put("title", title)
            put("message", message)
            put("priority", priority.coerceIn(1, 5))
            if (tags.isNotEmpty()) put("tags", JsonArray(tags.map { JsonPrimitive(it) }))
        })
    }

    /** URL an action button POSTs to. */
    fun topicUrl(topic: String) = base() + "/" + topic

    /**
     * Streams messages from a topic until cancelled, reconnecting with backoff. `since` starts at the
     * subscription time and then follows the last message id, so nothing is missed across reconnects.
     */
    fun subscribe(scope: CoroutineScope, topic: () -> String, onMessage: suspend (JsonObject) -> Unit): Job = scope.launch(Dispatchers.IO) {
        var since: String = (System.currentTimeMillis() / 1000).toString()
        var backoff = 2_000L
        while (isActive) {
            val t = topic()
            if (t.isBlank() || settings.ntfyServer.isBlank()) { delay(10_000); continue }
            var conn: HttpURLConnection? = null
            try {
                val url = "${base()}/${URLEncoder.encode(t, "UTF-8")}/json?since=${URLEncoder.encode(since, "UTF-8")}"
                conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 15_000
                conn.readTimeout = 90_000 // ntfy sends keepalives about every 45 s
                authHeader()?.let { conn.setRequestProperty("Authorization", it) }
                if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
                backoff = 2_000L
                BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { r ->
                    while (isActive) {
                        val line = r.readLine() ?: break
                        if (line.isBlank()) continue
                        val o = runCatching { J.parseObject(line) }.getOrNull() ?: continue
                        if (o.str("event") != "message") continue
                        o.str("id")?.let { since = it }
                        try { onMessage(o) } catch (e: Exception) { Log.w("ntfy handler failed", e) }
                    }
                }
            } catch (e: Exception) {
                if (isActive) Log.w("ntfy subscription to $t dropped: ${e.message}; retrying in ${backoff / 1000}s")
            } finally {
                conn?.disconnect()
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(60_000)
        }
    }
}

/**
 * Approvals over ntfy (M7):
 *  1. Publish the request to the request topic with Approve/Deny action buttons.
 *  2. Each button POSTs {requestId, decision, nonce} to the response topic, which the phone streams.
 *  3. Wait up to 5 minutes; no answer means deny. The nonce is per request and compared in constant time.
 */
class NtfyApprovalGate(
    private val ntfy: NtfyClient,
    private val settings: Settings,
    private val store: Store?,
    private val clock: Clock = Clock.System,
    private val timeoutMs: Long = 5 * 60_000L,
) : ApprovalGate {

    private class Pending(val nonce: String, val result: CompletableDeferred<Decision>)

    private val pending = ConcurrentHashMap<String, Pending>()
    private var subscription: Job? = null

    fun start(scope: CoroutineScope) {
        if (subscription != null) return
        subscription = ntfy.subscribe(scope, { settings.ntfyResponseTopic }) { handle(it.str("message") ?: "") }
    }

    fun stop() {
        subscription?.cancel()
        subscription = null
        pending.values.forEach { it.result.complete(Decision.DENIED) }
        pending.clear()
    }

    /** Handles one response-topic message body. Returns true if it resolved a pending request. */
    fun handle(body: String): Boolean {
        val o = runCatching { J.parseObject(body) }.getOrNull() ?: return false
        val id = o.str("requestId") ?: return false
        val p = pending[id] ?: return false
        if (!Ids.secretEquals(p.nonce, o.str("nonce"))) {
            Log.w("approval $id: bad nonce, ignored")
            store?.audit("approval.bad_nonce", "ntfy", id, now = clock.now())
            return false
        }
        val d = when (o.str("decision")) {
            "approve" -> Decision.APPROVED
            else -> Decision.DENIED
        }
        return p.result.complete(d)
    }

    override suspend fun request(summary: String, risk: Risk, details: Map<String, String>): Decision {
        if (!settings.ntfyConfigured) {
            store?.audit("approval", "deskhand", "unavailable (ntfy not configured): $summary", now = clock.now())
            return Decision.UNAVAILABLE
        }
        val id = Ids.newId("apr")
        val nonce = Ids.token(24)
        val p = Pending(nonce, CompletableDeferred())
        pending[id] = p
        try {
            val respUrl = ntfy.topicUrl(settings.ntfyResponseTopic)
            fun action(label: String, decision: String) = buildJsonObject {
                put("action", "http")
                put("label", label)
                put("url", respUrl)
                put("method", "POST")
                put("body", J.str(J.obj("requestId" to id, "decision" to decision, "nonce" to nonce)))
                settings.ntfyToken?.takeIf { it.isNotBlank() }?.let { tok -> put("headers", J.obj("Authorization" to "Bearer $tok")) }
                put("clear", true)
            }
            val detailText = details.entries.joinToString("\n") { "${it.key}: ${it.value}" }
            val ok = ntfy.publish(buildJsonObject {
                put("topic", settings.ntfyRequestTopic)
                put("title", "Approve (${risk.name.lowercase()} risk)?")
                put("message", summary + if (detailText.isNotEmpty()) "\n\n$detailText" else "")
                put("priority", if (risk == Risk.HIGH) 5 else 4)
                put("tags", JsonArray(listOf(JsonPrimitive("warning"))))
                put("actions", JsonArray(listOf(action("Approve", "approve"), action("Deny", "deny"))))
            })
            store?.audit("approval.request", "deskhand", "$id ${risk.name.lowercase()}: $summary", now = clock.now())
            if (!ok) return Decision.UNAVAILABLE
            val d = withTimeoutOrNull(timeoutMs) { p.result.await() } ?: Decision.TIMEOUT
            store?.audit("approval.result", "ntfy", "$id: ${d.name.lowercase()}", now = clock.now())
            return d
        } finally {
            pending.remove(id)
        }
    }
}
