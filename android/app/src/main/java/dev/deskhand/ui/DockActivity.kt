package dev.deskhand.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import dev.deskhand.deck.TapGate
import dev.deskhand.service.AppGraph
import dev.deskhand.service.Settings

/** Activities whose real touches count as user taps for the deck (see TapGate). */
abstract class TouchActivity : Activity() {
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_UP) TapGate.recordTouchUp(ev.eventTime)
        return super.dispatchTouchEvent(ev)
    }
}

/**
 * The dock: a full-screen WebView on http://localhost:8790/dock. Only the app's own pages may load,
 * because the page gets the DeskhandNative JavaScript bridge. [SafeArea] keeps the page out of the
 * camera cut-out (top-left in portrait); the strip beside the hole stays black.
 */
class DockActivity : TouchActivity() {
    private lateinit var web: WebView
    private val graph by lazy { AppGraph.get(this) }
    private val handler = Handler(Looper.getMainLooper())

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = !isLocal(request.url)

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                // The server may still be starting; try again shortly.
                if (request.isForMainFrame) handler.postDelayed({ web.loadUrl(URL) }, 2000)
            }
        }
        web.addJavascriptInterface(DockBridge(this, graph, web), "DeskhandNative")
        SafeArea.setContent(this, web, Color.BLACK)
        web.loadUrl(URL)
    }

    private fun isLocal(u: Uri): Boolean = u.scheme == "http" && (u.host == "localhost" || u.host == "127.0.0.1") && u.port == Settings.PORT

    private fun hideSystemBars() {
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onResume() {
        super.onResume()
        graph.presenter.dockResumed = true
        hideSystemBars()
    }

    override fun onPause() {
        graph.presenter.dockResumed = false
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        web.destroy()
        super.onDestroy()
    }

    companion object {
        val URL = "http://localhost:${Settings.PORT}/dock/index.html"
    }
}
