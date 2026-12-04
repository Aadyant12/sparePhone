package dev.deskhand.deck

import dev.deskhand.core.Clock
import dev.deskhand.core.Ids
import dev.deskhand.core.J
import dev.deskhand.core.Log
import dev.deskhand.core.bool
import dev.deskhand.core.double
import dev.deskhand.core.str
import dev.deskhand.server.WebSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

data class LaptopState(
    val connected: Boolean = false,
    val host: String? = null,
    val os: String? = null,
    val cpu: Double? = null,
    val ram: Double? = null,
    val gpu: Double? = null,
    val app: String? = null,
    val updatedAt: Long = 0,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("connected", connected)
        host?.let { put("host", it) }
        os?.let { put("os", it) }
        cpu?.let { put("cpu", it) }
        ram?.let { put("ram", it) }
        gpu?.let { put("gpu", it) }
        app?.let { put("app", it) }
        put("updatedAt", updatedAt)
    }
}

/**
 * The personal laptop's agent connects here over WebSocket (/ws) with the pairing token. One laptop
 * at a time; a new connection replaces the old one.
 *
 * Protocol (JSON text frames):
 *  agent → phone: {"type":"hello","host","os"} | {"type":"stats","cpu","ram","gpu","app"} | {"type":"app","app"} | {"type":"result","id","ok","error"}
 *  phone → agent: {"type":"action","id","action":{...DeckAction}}
 */
class LaptopHub(
    private val clock: Clock = Clock.System,
    /** Monotonic clock matching TapGate's (SystemClock.uptimeMillis on the phone). */
    private val uptime: () -> Long = { System.nanoTime() / 1_000_000 },
) : DeckOutput {
    @Volatile var state = LaptopState()
        private set

    @Volatile private var socket: WebSocket? = null
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<DeckResult>>()

    override val isConnected: Boolean get() = socket?.isOpen == true

    suspend fun serve(ws: WebSocket) {
        socket?.close(4000)
        socket = ws
        state = state.copy(connected = true, updatedAt = clock.now())
        Log.i("laptop agent connected")
        try {
            coroutineScope {
                val pinger = launch {
                    while (isActive && ws.isOpen) { delay(30_000); runCatching { ws.ping() } }
                }
                while (true) {
                    val msg = ws.receive() ?: break
                    handle(msg)
                }
                pinger.cancel()
            }
        } finally {
            if (socket === ws) {
                socket = null
                state = state.copy(connected = false, updatedAt = clock.now())
                waiting.values.forEach { it.complete(DeckResult(false, "laptop disconnected")) }
                waiting.clear()
                Log.i("laptop agent disconnected")
            }
        }
    }

    internal fun handle(text: String) {
        val o = runCatching { J.parseObject(text) }.getOrNull() ?: return
        when (o.str("type")) {
            "hello" -> state = state.copy(host = o.str("host"), os = o.str("os"), updatedAt = clock.now())
            "stats" -> state = state.copy(
                cpu = o.double("cpu"), ram = o.double("ram"), gpu = o.double("gpu"),
                app = o.str("app") ?: state.app, updatedAt = clock.now(),
            )
            "app" -> state = state.copy(app = o.str("app"), updatedAt = clock.now())
            "result" -> o.str("id")?.let { id ->
                waiting.remove(id)?.complete(DeckResult(o.bool("ok") == true, o.str("error") ?: o.str("output") ?: ""))
            }
        }
    }

    override suspend fun send(action: DeckAction, tap: UserTap): DeckResult {
        if (!tap.consume(uptime())) return DeckResult(false, "deck actions need a fresh tap on the dock")
        val ws = socket ?: return DeckResult(false, "laptop agent not connected")
        val id = Ids.newId("act")
        val d = CompletableDeferred<DeckResult>()
        waiting[id] = d
        return try {
            ws.send(J.str(buildJsonObject { put("type", "action"); put("id", id); put("action", action.toJson()) }))
            withTimeoutOrNull(10_000) { d.await() } ?: DeckResult(false, "laptop did not answer")
        } catch (e: Exception) {
            DeckResult(false, "send failed: ${e.message}")
        } finally {
            waiting.remove(id)
        }
    }
}
