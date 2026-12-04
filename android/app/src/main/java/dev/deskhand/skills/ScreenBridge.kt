package dev.deskhand.skills

/** Something the runner, teacher or repairer can do to the screen. Refs come from the latest dumpTree(). */
sealed class BridgeAction {
    data class Tap(val ref: String) : BridgeAction()
    data class TapAt(val x: Int, val y: Int) : BridgeAction()
    data class SetText(val ref: String, val text: String) : BridgeAction()
    /** Scrolls the node `ref` (or the largest scrollable node when null). direction: up|down|left|right. */
    data class Scroll(val ref: String?, val direction: String) : BridgeAction()
    data class Launch(val pkg: String, val fresh: Boolean = false) : BridgeAction()
    object Back : BridgeAction() { override fun toString() = "Back" }
    object Home : BridgeAction() { override fun toString() = "Home" }
}

data class ActResult(val ok: Boolean, val message: String = "")

class BridgeUnavailableException(msg: String) : IllegalStateException(msg)

/**
 * The accessibility bridge seen from the skill engine. On the phone it is backed by
 * DeskhandAccessibilityService; in tests by a scripted fake app. Keeping it behind this interface
 * lets the runner, compiler and repairer be unit-tested on recorded trees without a phone.
 */
interface ScreenBridge {
    /** False when the accessibility service is not enabled. */
    val isAvailable: Boolean

    suspend fun dumpTree(): UiTree

    suspend fun act(action: BridgeAction): ActResult

    /** JPEG, about 720 px wide; null if the screenshot failed or is not supported. */
    suspend fun screenshot(): ByteArray?

    suspend fun launch(pkg: String, fresh: Boolean = false): ActResult = act(BridgeAction.Launch(pkg, fresh))
}
