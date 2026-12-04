package dev.deskhand.a11y

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import dev.deskhand.core.Log
import dev.deskhand.deck.TapGate
import dev.deskhand.skills.ActResult
import dev.deskhand.skills.BridgeAction
import dev.deskhand.skills.BridgeUnavailableException
import dev.deskhand.skills.ScreenBridge
import dev.deskhand.skills.UiTree
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import kotlin.coroutines.resume

/** ScreenBridge backed by the live DeskhandAccessibilityService. */
class A11yScreenBridge : ScreenBridge {

    private val dumper = TreeDumper()
    private val lock = Any()
    private var refs: Map<String, AccessibilityNodeInfo> = emptyMap()
    private val directExecutor = Executor { it.run() }

    override val isAvailable: Boolean get() = DeskhandAccessibilityService.instance != null

    private fun svc(): DeskhandAccessibilityService =
        DeskhandAccessibilityService.instance ?: throw BridgeUnavailableException("Accessibility service is not enabled (Settings → Accessibility → Deskhand skills)")

    private fun screenSize(s: AccessibilityService): Pair<Int, Int> {
        val wm = s.getSystemService(WindowManager::class.java)
        val b = wm.currentWindowMetrics.bounds
        return b.width() to b.height()
    }

    /** The active app window; falls back to the top application window when the active one is System UI. */
    private fun pickRoot(s: AccessibilityService): AccessibilityNodeInfo? {
        val active = s.rootInActiveWindow
        if (active != null && active.packageName?.toString() != SYSTEM_UI) return active
        val wins = runCatching { s.windows }.getOrNull() ?: return active
        return wins.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.layer }
            .firstNotNullOfOrNull { it.root }
            ?: active
    }

    override suspend fun dumpTree(): UiTree = withContext(Dispatchers.IO) {
        val s = svc()
        val (w, h) = screenSize(s)
        val root = pickRoot(s) ?: return@withContext UiTree(null, emptyList(), w, h, System.currentTimeMillis()).also { synchronized(lock) { refs = emptyMap() } }
        val r = dumper.dump(root, w, h, System.currentTimeMillis())
        synchronized(lock) { refs = r.refs }
        r.tree
    }

    private fun node(ref: String): AccessibilityNodeInfo? = synchronized(lock) { refs[ref] }

    override suspend fun act(action: BridgeAction): ActResult = withContext(Dispatchers.IO) {
        val s = svc()
        when (action) {
            is BridgeAction.Tap -> tap(s, action.ref)
            is BridgeAction.TapAt -> {
                TapGate.recordInjected(SystemClock.uptimeMillis())
                if (gestureTap(s, action.x.toFloat(), action.y.toFloat())) ActResult(true) else ActResult(false, "gesture cancelled")
            }
            is BridgeAction.SetText -> setText(s, action.ref, action.text)
            is BridgeAction.Scroll -> scroll(s, action.ref, action.direction)
            is BridgeAction.Back -> ActResult(s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            is BridgeAction.Home -> ActResult(s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            is BridgeAction.Launch -> launch(s, action.pkg, action.fresh)
        }
    }

    private suspend fun tap(s: AccessibilityService, ref: String): ActResult {
        val n = node(ref) ?: return ActResult(false, "unknown ref $ref (dump the screen first)")
        if (!n.refresh()) return ActResult(false, "node $ref is gone from the screen")
        TapGate.recordInjected(SystemClock.uptimeMillis())
        var target: AccessibilityNodeInfo? = n
        var hops = 0
        while (target != null && !target.isClickable && hops < 6) {
            target = target.parent
            hops++
        }
        if (target != null && target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return ActResult(true, if (hops == 0) "click" else "click on ancestor (+$hops)")
        }
        val r = Rect()
        n.getBoundsInScreen(r)
        if (r.isEmpty) return ActResult(false, "node has no on-screen bounds")
        return if (gestureTap(s, r.exactCenterX(), r.exactCenterY())) ActResult(true, "gesture at centre") else ActResult(false, "click refused and gesture cancelled")
    }

    private suspend fun setText(s: AccessibilityService, ref: String, text: String): ActResult {
        val n = node(ref) ?: return ActResult(false, "unknown ref $ref")
        if (!n.refresh()) return ActResult(false, "node $ref is gone from the screen")
        var target = n
        if (!target.isEditable) {
            // A search bar or container: click it, then type into whatever input took focus.
            TapGate.recordInjected(SystemClock.uptimeMillis())
            n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            delay(300)
            target = s.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable } ?: n
        }
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) ActResult(true) else ActResult(false, "set text refused")
    }

    private suspend fun scroll(s: AccessibilityService, ref: String?, dir: String): ActResult {
        val target = if (ref != null) node(ref)?.takeIf { it.refresh() } ?: return ActResult(false, "unknown ref $ref")
        else synchronized(lock) { refs.values.filter { it.isScrollable } }.maxByOrNull { n -> Rect().also { n.getBoundsInScreen(it) }.let { it.width().toLong() * it.height() } }
            ?: return ActResult(false, "nothing scrollable on screen")
        TapGate.recordInjected(SystemClock.uptimeMillis())
        val directional = when (dir) {
            "down" -> AccessibilityAction.ACTION_SCROLL_DOWN
            "up" -> AccessibilityAction.ACTION_SCROLL_UP
            "left" -> AccessibilityAction.ACTION_SCROLL_LEFT
            else -> AccessibilityAction.ACTION_SCROLL_RIGHT
        }
        if (target.actionList.any { it.id == directional.id } && target.performAction(directional.id)) return ActResult(true, "scroll $dir")
        val generic = if (dir == "down" || dir == "right") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        if (target.performAction(generic)) return ActResult(true, "scroll ${if (generic == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) "forward" else "backward"}")
        // Last resort: a swipe inside the node's bounds.
        val r = Rect()
        target.getBoundsInScreen(r)
        val (x1, y1, x2, y2) = when (dir) {
            "down" -> listOf(r.exactCenterX(), r.top + r.height() * 0.75f, r.exactCenterX(), r.top + r.height() * 0.25f)
            "up" -> listOf(r.exactCenterX(), r.top + r.height() * 0.25f, r.exactCenterX(), r.top + r.height() * 0.75f)
            "left" -> listOf(r.left + r.width() * 0.25f, r.exactCenterY(), r.left + r.width() * 0.75f, r.exactCenterY())
            else -> listOf(r.left + r.width() * 0.75f, r.exactCenterY(), r.left + r.width() * 0.25f, r.exactCenterY())
        }
        return if (gesture(s, Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, 350)) ActResult(true, "swipe $dir") else ActResult(false, "scroll refused")
    }

    private fun launch(s: AccessibilityService, pkg: String, fresh: Boolean): ActResult {
        val intent = s.packageManager.getLaunchIntentForPackage(pkg) ?: return ActResult(false, "$pkg is not installed or has no launcher activity")
        // A fresh launch clears the app's task so it starts from its launcher screen. (Force-stopping
        // other apps is not possible without root on Android 14+.)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or if (fresh) Intent.FLAG_ACTIVITY_CLEAR_TASK else Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            s.startActivity(intent)
            ActResult(true)
        } catch (e: Exception) {
            ActResult(false, "launch failed: ${e.message}")
        }
    }

    private suspend fun gestureTap(s: AccessibilityService, x: Float, y: Float): Boolean =
        gesture(s, Path().apply { moveTo(x, y) }, 60)

    private suspend fun gesture(s: AccessibilityService, path: Path, durationMs: Long): Boolean {
        TapGate.recordInjected(SystemClock.uptimeMillis())
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val ok = s.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(true) }
                    override fun onCancelled(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(false) }
                }, null)
                if (!ok && cont.isActive) cont.resume(false)
            }
        }
    }

    override suspend fun screenshot(): ByteArray? {
        val s = DeskhandAccessibilityService.instance ?: return null
        repeat(2) { attempt ->
            val shot = takeOnce(s)
            if (shot != null) return shot
            if (attempt == 0) delay(400) // the API refuses screenshots taken less than ~1/3 s apart
        }
        return null
    }

    private suspend fun takeOnce(s: AccessibilityService): ByteArray? {
        val bitmap: Bitmap = suspendCancellableCoroutine<Bitmap?> { cont ->
            s.takeScreenshot(Display.DEFAULT_DISPLAY, directExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val hw = result.hardwareBuffer
                    val bmp = try {
                        Bitmap.wrapHardwareBuffer(hw, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                    } finally {
                        hw.close()
                    }
                    if (cont.isActive) cont.resume(bmp)
                }

                override fun onFailure(errorCode: Int) {
                    Log.w("screenshot failed: error $errorCode")
                    if (cont.isActive) cont.resume(null)
                }
            })
        } ?: return null
        return withContext(Dispatchers.Default) {
            val scaled = if (bitmap.width > 720) Bitmap.createScaledBitmap(bitmap, 720, (bitmap.height * 720f / bitmap.width).toInt(), true) else bitmap
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
            if (scaled !== bitmap) scaled.recycle()
            bitmap.recycle()
            out.toByteArray()
        }
    }

    companion object {
        private const val SYSTEM_UI = "com.android.systemui"
    }
}
