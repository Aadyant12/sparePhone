package dev.deskhand.ui

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * Keeps a screen clear of the camera cut-out, the system bars and the on-screen keyboard.
 *
 * The Nothing Phone (1) has a punch-hole camera in the top-left corner in portrait (on a side edge in
 * landscape). The app targets SDK 35, so Android 15 draws every window edge to edge and into the
 * cut-out area whatever cut-out mode it asks for; without this the dock's clock and the top of the
 * settings screen sit under the camera. Screens are padded by the insets the system reports rather
 * than a hard-coded hole, so rotation and the keyboard are handled too.
 */
internal object SafeArea {
    private val KEEP_CLEAR = WindowInsets.Type.displayCutout() or WindowInsets.Type.systemBars() or WindowInsets.Type.ime()

    /**
     * Shows [content] as the activity's screen inside a frame padded by the cut-out, the visible system
     * bars and the keyboard. The padding is filled with [background] (null = the theme's window background).
     */
    fun setContent(activity: Activity, content: View, background: Int? = null) {
        val window = activity.window
        // Same layout on Android 11–14 as on 15+: the window covers the cut-out and is padded here.
        window.setDecorFitsSystemWindows(false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        // Deliver the keyboard as an inset (padded below) instead of panning the window.
        @Suppress("DEPRECATION")
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        val frame = FrameLayout(activity)
        background?.let { frame.setBackgroundColor(it) }
        frame.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.setOnApplyWindowInsetsListener { view, insets ->
            val keepClear = insets.getInsets(KEEP_CLEAR)
            view.setPadding(keepClear.left, keepClear.top, keepClear.right, keepClear.bottom)
            // Consumed here, so the WebView doesn't also hand the cut-out to the page as a CSS safe area.
            WindowInsets.CONSUMED
        }
        activity.setContentView(frame)
    }
}
