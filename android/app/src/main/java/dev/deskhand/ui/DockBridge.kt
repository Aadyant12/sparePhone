package dev.deskhand.ui

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import android.webkit.JavascriptInterface
import android.webkit.WebView
import dev.deskhand.core.J
import dev.deskhand.core.Log
import dev.deskhand.deck.DeckResult
import dev.deskhand.deck.TapGate
import dev.deskhand.deck.UserTap
import dev.deskhand.service.AppGraph
import dev.deskhand.skills.Trigger
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject

/**
 * JavaScript bridge for the dock page ("DeskhandNative"). Buttons are identified by id only; what a
 * button does comes from the saved layout. Pressing a button and saving the layout require a real
 * tap on this activity (TapGate), so nothing but your finger can trigger them, and this is the only
 * code path that reaches the Bluetooth keyboard.
 */
class DockBridge(private val activity: Activity, private val graph: AppGraph, private val web: WebView) {

    private fun callback(cb: String, result: JsonObject) {
        val safeCb = JSONObject.quote(cb.filter { it.isLetterOrDigit() || it == '_' || it == '-' })
        val js = "window.deskhandCallback && window.deskhandCallback($safeCb, ${J.str(result)})"
        web.post { web.evaluateJavascript(js, null) }
    }

    private fun takeTap(): UserTap? = TapGate.take(SystemClock.uptimeMillis(), graph.queue.busy.value)

    @JavascriptInterface
    fun token(): String = graph.dockToken

    @JavascriptInterface
    fun version(): String = graph.version

    /** Presses a dock button: runs its skill, or sends its deck action to the laptop or the work keyboard. */
    @JavascriptInterface
    fun press(buttonId: String, cb: String) {
        val tap = takeTap()
        if (tap == null) {
            callback(cb, J.obj("ok" to false, "message" to "Tap the button directly (busy or not a real tap)"))
            return
        }
        val layout = graph.layout()
        val skillId = layout.runSkillOf(buttonId)
        if (skillId != null) {
            tap.consume(SystemClock.uptimeMillis())
            graph.scope.launch {
                val result = try {
                    val rec = graph.engine.run(skillId, emptyMap(), Trigger.DOCK)
                    J.obj("ok" to rec.passed, "status" to rec.status.wire(), "message" to (rec.error ?: ""), "outputs" to rec.outputs)
                } catch (e: Exception) {
                    J.obj("ok" to false, "message" to (e.message ?: "run failed"))
                }
                callback(cb, result)
            }
            return
        }
        val button = layout.button(buttonId)
        if (button == null) {
            callback(cb, J.obj("ok" to false, "message" to "Unknown button $buttonId"))
            return
        }
        val output = if (button.target == "work") graph.hidOutput else graph.laptop
        graph.scope.launch {
            val r: DeckResult = try {
                output.send(button.action, tap)
            } catch (e: Exception) {
                DeckResult(false, e.message ?: "failed")
            }
            graph.store.audit("deck.press", "dock", "${button.label} → ${button.target}: ${if (r.ok) "ok" else r.message}")
            callback(cb, J.obj("ok" to r.ok, "message" to r.message))
        }
    }

    /** Saves a layout edited on the dock's edit page. */
    @JavascriptInterface
    fun saveLayout(json: String, cb: String) {
        val tap = takeTap()
        if (tap == null) {
            callback(cb, J.obj("ok" to false, "problems" to JsonArray(listOf(JsonPrimitive("Tap Save directly")))))
            return
        }
        tap.consume(SystemClock.uptimeMillis())
        val problems = graph.saveLayout(json)
        callback(cb, J.obj("ok" to problems.isEmpty(), "problems" to JsonArray(problems.map { JsonPrimitive(it) })))
    }

    @JavascriptInterface
    fun openSettings() {
        activity.runOnUiThread {
            try {
                activity.startActivity(Intent(activity, SettingsActivity::class.java))
            } catch (e: Exception) {
                Log.w("openSettings failed", e)
            }
        }
    }
}
