package dev.deskhand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rules from CLAUDE.md that are enforced by reading the source, so an agent editing one package
 * can't quietly break them.
 */
class ArchitectureTest {
    private val root: File = listOf("src/main/java/dev/deskhand", "android/app/src/main/java/dev/deskhand").map { File(it) }.first { it.isDirectory }

    private fun sources(): Map<String, String> =
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.associate { it.relativeTo(root).path.replace('\\', '/') to it.readText() }

    /** M9: only buttons you tap can send keys. Agents, MCP, REST and schedules must not reach the HID code. */
    @Test fun onlyTheDockAndPairingScreensReachTheBluetoothKeyboard() {
        val allowed = setOf("hid/HidKeyboard.kt", "hid/HidKeys.kt", "service/AppGraph.kt", "ui/DockBridge.kt", "ui/PairingActivity.kt", "ui/SettingsActivity.kt")
        val offenders = sources().filter { (path, text) ->
            path !in allowed && (text.contains("hidOutput") || text.contains("BluetoothHidOutput") || text.contains("HidKeyboard") || text.contains("import dev.deskhand.hid"))
        }.keys
        assertEquals("files reaching the HID keyboard: $offenders", emptySet<String>(), offenders)
    }

    /** Only DockActivity-family touch handlers may record user taps. */
    @Test fun onlyUiRecordsTouches() {
        val offenders = sources().filter { (path, text) -> !path.startsWith("ui/") && text.contains("TapGate.recordTouchUp") }.keys
        assertEquals(emptySet<String>(), offenders)
    }

    /** Every screen keeps clear of the camera cut-out (top-left punch hole on the Phone (1)) through SafeArea. */
    @Test fun screensUseSafeArea() {
        val offenders = sources().filter { (path, text) -> path.startsWith("ui/") && path != "ui/SafeArea.kt" && text.contains("setContentView(") }.keys
        assertEquals("screens calling setContentView directly (use SafeArea.setContent): $offenders", emptySet<String>(), offenders)
    }

    /** The skill engine, server, store and approvals stay Android-free so they are unit-testable. */
    @Test fun coreIsAndroidFree() {
        val coreDirs = listOf("core/", "skills/", "teach/", "llm/", "server/", "approvals/", "deck/", "store/Store.kt", "store/MemoryStore.kt",
            "service/Engine.kt", "service/Nightly.kt", "service/Scheduler.kt", "service/Settings.kt", "hid/HidKeys.kt")
        val offenders = sources().filter { (path, text) -> coreDirs.any { path.startsWith(it) } && Regex("^import android\\.", RegexOption.MULTILINE).containsMatchIn(text) }.keys
        assertEquals(emptySet<String>(), offenders)
    }

    /** Only the LLM client talks to the Claude API. */
    @Test fun onlyTheLlmClientCallsClaude() {
        val offenders = sources().filter { (path, text) -> !path.startsWith("llm/") && text.contains("api.anthropic.com") }.keys
        assertTrue("$offenders", offenders.isEmpty())
    }
}
