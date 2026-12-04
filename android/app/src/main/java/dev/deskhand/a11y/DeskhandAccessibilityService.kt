package dev.deskhand.a11y

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import dev.deskhand.core.Log
import dev.deskhand.service.AppGraph
import dev.deskhand.service.DeskhandService

/**
 * The accessibility service the user enables once in Settings → Accessibility. It does nothing on
 * its own: A11yScreenBridge uses the live instance to read the screen and act.
 */
class DeskhandAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i("accessibility service connected")
        DeskhandService.start(this)
        // Right after a reboot, put the dock up so the phone goes back to being a desk device.
        if (SystemClock.elapsedRealtime() < 10 * 60_000L) {
            runCatching { AppGraph.get(this).presenter.showDock() }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastEventUptime = SystemClock.uptimeMillis()
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        Log.i("accessibility service unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile var instance: DeskhandAccessibilityService? = null
            private set

        /** Uptime of the last window/content change event; used to wait for the screen to settle. */
        @Volatile var lastEventUptime: Long = 0
            private set
    }
}
