package dev.deskhand.service

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import dev.deskhand.a11y.A11yScreenBridge
import dev.deskhand.a11y.DeskhandAccessibilityService
import dev.deskhand.approvals.NtfyApprovalGate
import dev.deskhand.approvals.NtfyClient
import dev.deskhand.core.Ids
import dev.deskhand.core.J
import dev.deskhand.core.Log
import dev.deskhand.deck.DockLayout
import dev.deskhand.deck.LaptopHub
import dev.deskhand.hid.BluetoothHidOutput
import dev.deskhand.hid.HidKeyboard
import dev.deskhand.llm.ClaudeClient
import dev.deskhand.llm.Price
import dev.deskhand.server.Api
import dev.deskhand.server.HttpServer
import dev.deskhand.server.McpHandler
import dev.deskhand.skills.DefaultSkillRunner
import dev.deskhand.skills.DockPresenter
import dev.deskhand.skills.RunQueue
import dev.deskhand.store.SqliteStore
import dev.deskhand.teach.DefaultCompiler
import dev.deskhand.teach.DefaultRepairer
import dev.deskhand.teach.LlmTeacher
import dev.deskhand.ui.DockActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.net.BindException

/** Starts DockActivity; uses the accessibility service's context so it may start from the background. */
class AndroidDockPresenter(private val app: Context) : DockPresenter {
    @Volatile var dockResumed = false

    override val isDockInFront: Boolean get() = dockResumed

    override fun showDock() {
        val ctx: Context = DeskhandAccessibilityService.instance ?: app
        ctx.startActivity(
            Intent(ctx, DockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }
}

/**
 * Every long-lived object, created once per process. The foreground service calls start()/stop();
 * activities read from it. Everything that matters runs on [scope], which outlives activities.
 */
class AppGraph private constructor(val app: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val version: String = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "dev"

    val settings: Settings = AndroidSettings(app)
    val store = SqliteStore(app)
    val bridge = A11yScreenBridge()
    val ntfy = NtfyClient(settings)
    val approvals = NtfyApprovalGate(ntfy, settings, store)
    val presenter = AndroidDockPresenter(app)
    val queue = RunQueue(scope, presenter)
    val runner = DefaultSkillRunner(bridge, approvals)
    val llm = ClaudeClient(
        apiKey = { settings.claudeApiKey },
        model = { settings.model },
        priceOverride = {
            val i = settings.priceInputPerM
            val o = settings.priceOutputPerM
            if (i != null && o != null) Price(i, o) else null
        },
    )
    val teacher = LlmTeacher(bridge, llm, { settings.teachCostCapUsd })
    val compiler = DefaultCompiler(runner, llm)
    val repairer = DefaultRepairer(bridge, runner, compiler, llm, { store.lastRun(it, true) }, { settings.repairCostCapUsd })
    val engine = Engine(store, runner, queue, approvals, settings, teacher, compiler, scope)
    val nightly = Nightly(store, runner, queue, repairer, settings)
    val laptop = LaptopHub(uptime = { SystemClock.uptimeMillis() })
    val hid = HidKeyboard(app, settings, scope)
    val hidOutput = BluetoothHidOutput(hid) { SystemClock.uptimeMillis() }
    /** Read-only token for the dock WebView; new every process start. */
    val dockToken: String = Ids.token()
    val scheduler = Scheduler(scope, store, engine, nightly, queue, settings, ntfy, { presenter.isDockInFront }, { wakeScreen() })
    val mcp = McpHandler(engine, version)
    val api = Api(
        engine, bridge, settings, nightly, scheduler, mcp, laptop, scope, dockToken,
        assets = ::asset, layout = ::layoutJson, hidStatus = { hid.statusJson() }, appVersion = version,
    )
    private val server = HttpServer(Settings.PORT, api.router(), scope)

    @Volatile var started = false
        private set
    @Volatile var serverError: String? = null
        private set

    fun start() {
        if (started) return
        started = true
        queue.start()
        approvals.start(scope)
        scheduler.start()
        hid.start()
        scope.launch {
            // The port can stay busy for a moment after a restart; keep trying.
            var attempt = 0
            while (true) {
                try {
                    withContext(Dispatchers.IO) { server.start() }
                    serverError = null
                    break
                } catch (e: BindException) {
                    serverError = "port ${Settings.PORT} busy: ${e.message}"
                    Log.w("server bind failed (attempt ${++attempt}): ${e.message}")
                    delay(3000)
                }
            }
        }
        Log.i("Deskhand $version started")
    }

    fun stop() {
        if (!started) return
        started = false
        scheduler.stop()
        server.stop()
        approvals.stop()
        hid.stop()
        queue.stop()
    }

    fun asset(path: String): ByteArray? = try {
        app.assets.open(path).use { it.readBytes() }
    } catch (e: Exception) {
        null
    }

    fun layoutJson(): JsonObject {
        store.getMeta(META_LAYOUT)?.let { s -> runCatching { return J.parseObject(s) } }
        return asset("dock/default-layout.json")?.let { runCatching { J.parseObject(it.toString(Charsets.UTF_8)) }.getOrNull() }
            ?: J.obj("widgets" to emptyList<Any>())
    }

    fun layout(): DockLayout = DockLayout(layoutJson())

    /** Saves a layout edited on the dock. Returns the problems; empty means saved. */
    fun saveLayout(text: String): List<String> {
        val o = try { J.parseObject(text) } catch (e: Exception) { return listOf("not valid JSON: ${e.message}") }
        val problems = DockLayout.validate(o)
        if (problems.isEmpty()) {
            store.setMeta(META_LAYOUT, J.str(o))
            store.audit("dock.layout", "dock", "layout saved")
        }
        return problems
    }

    /** Turns the screen on (for the nightly run) by waking the device and showing the dock. */
    suspend fun wakeScreen() {
        val pm = app.getSystemService(PowerManager::class.java)
        if (pm.isInteractive) return
        @Suppress("DEPRECATION")
        val wl = pm.newWakeLock(PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE, "deskhand:wake")
        wl.acquire(10_000)
        runCatching { presenter.showDock() }
        delay(1500)
    }

    companion object {
        const val META_LAYOUT = "dock.layout"

        @Volatile private var instance: AppGraph? = null

        fun get(context: Context): AppGraph = instance ?: synchronized(this) {
            instance ?: AppGraph(context.applicationContext).also { instance = it }
        }

        fun getIfCreated(): AppGraph? = instance
    }
}
