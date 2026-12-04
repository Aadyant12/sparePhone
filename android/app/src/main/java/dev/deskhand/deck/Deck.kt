package dev.deskhand.deck

import dev.deskhand.core.J
import dev.deskhand.core.str
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One thing a deck button does on a laptop. */
sealed class DeckAction {
    /** e.g. "cmd+shift+m", "ctrl+alt+t", "f5". */
    data class Keys(val keys: String) : DeckAction()
    /** play_pause | next | previous | volume_up | volume_down | mute */
    data class Media(val key: String) : DeckAction()
    data class OpenUrl(val url: String) : DeckAction()
    data class OpenApp(val name: String) : DeckAction()
    data class Clipboard(val text: String) : DeckAction()
    /** Runs a command by name; the laptop agent only runs names listed in its own config. */
    data class Shell(val name: String) : DeckAction()
    /** Types text (snippets). */
    data class Text(val text: String) : DeckAction()

    fun toJson(): JsonObject = when (this) {
        is Keys -> J.obj("type" to "keys", "keys" to keys)
        is Media -> J.obj("type" to "media", "key" to key)
        is OpenUrl -> J.obj("type" to "url", "url" to url)
        is OpenApp -> J.obj("type" to "app", "name" to name)
        is Clipboard -> J.obj("type" to "clipboard", "text" to text)
        is Shell -> J.obj("type" to "shell", "name" to name)
        is Text -> J.obj("type" to "text", "text" to text)
    }

    companion object {
        val MEDIA_KEYS = setOf("play_pause", "next", "previous", "volume_up", "volume_down", "mute")

        fun fromJson(o: JsonObject): DeckAction {
            fun need(k: String) = o.str(k) ?: throw IllegalArgumentException("deck action '${o.str("type")}' needs '$k'")
            return when (o.str("type")) {
                "keys" -> Keys(need("keys"))
                "media" -> Media(need("key").also { require(it in MEDIA_KEYS) { "media key must be one of $MEDIA_KEYS" } })
                "url" -> OpenUrl(need("url"))
                "app" -> OpenApp(need("name"))
                "clipboard" -> Clipboard(need("text"))
                "shell" -> Shell(need("name"))
                "text" -> Text(need("text"))
                else -> throw IllegalArgumentException("unknown deck action type '${o.str("type")}'")
            }
        }
    }
}

data class DeckResult(val ok: Boolean, val message: String = "")

/**
 * Proof that a human just tapped the dock. Only [TapGate.take] creates one, and it only does so
 * within a short window after a real touch on DockActivity while no skill run, teach session or
 * accessibility gesture is in progress. Single use.
 */
class UserTap internal constructor(val issuedAtUptime: Long) {
    private val used = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Consumes the tap; true only the first time and only while fresh. */
    fun consume(nowUptime: Long): Boolean = nowUptime - issuedAtUptime in 0..TapGate.WINDOW_MS && used.compareAndSet(false, true)
}

object TapGate {
    const val WINDOW_MS = 1500L

    private val lastTouchUp = AtomicLong(-1)
    private val lastInjected = AtomicLong(-1)
    private val lastTaken = AtomicReference<Long>(-1)

    /** DockActivity.dispatchTouchEvent calls this for every real ACTION_UP. */
    fun recordTouchUp(uptimeMs: Long) = lastTouchUp.set(uptimeMs)

    /** The accessibility bridge calls this whenever it injects a gesture or click. */
    fun recordInjected(uptimeMs: Long) = lastInjected.set(uptimeMs)

    /**
     * Returns a tap token if a real touch happened in the last [WINDOW_MS], the screen is not being
     * driven by a skill (screenBusy), and no gesture was injected recently. Each touch yields one token.
     */
    fun take(nowUptime: Long, screenBusy: Boolean): UserTap? {
        if (screenBusy) return null
        val touch = lastTouchUp.get()
        if (touch < 0 || nowUptime - touch !in 0..WINDOW_MS) return null
        val inj = lastInjected.get()
        if (inj >= 0 && nowUptime - inj in 0..(WINDOW_MS + 1000)) return null
        if (lastTaken.getAndSet(touch) == touch) return null
        return UserTap(touch)
    }

    /** Tests only. */
    internal fun reset() {
        lastTouchUp.set(-1); lastInjected.set(-1); lastTaken.set(-1)
    }
}

/**
 * Where a dock button's action goes. Both implementations demand a [UserTap]: deck actions are for
 * buttons you tap, never for agents, MCP calls or schedules.
 */
interface DeckOutput {
    val isConnected: Boolean
    suspend fun send(action: DeckAction, tap: UserTap): DeckResult
}
