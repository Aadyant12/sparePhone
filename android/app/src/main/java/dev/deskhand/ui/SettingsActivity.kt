package dev.deskhand.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings as AndroidSettingsUi
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.deskhand.core.Ids
import dev.deskhand.service.AppGraph
import dev.deskhand.service.DeskhandService
import dev.deskhand.service.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Small helpers for building screens in code (no layout XML to keep the resource surface tiny). */
internal class Form(private val activity: Activity) {
    val root = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val pad = dp(16)
        setPadding(pad, pad, pad, pad * 3)
    }
    val scroll = ScrollView(activity).apply { addView(root) }

    fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    fun section(title: String) = TextView(activity).apply {
        text = title
        textSize = 20f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(20), 0, dp(6))
        root.addView(this)
    }

    fun note(text: String, mono: Boolean = false) = TextView(activity).apply {
        this.text = text
        textSize = 14f
        setTextIsSelectable(true)
        if (mono) typeface = Typeface.MONOSPACE
        setPadding(0, dp(2), 0, dp(6))
        root.addView(this)
    }

    fun field(label: String, value: String?, hint: String = "", secret: Boolean = false, number: Boolean = false): EditText {
        note(label)
        return EditText(activity).apply {
            setText(value ?: "")
            this.hint = hint
            isSingleLine = true
            inputType = when {
                secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                number -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            root.addView(this)
        }
    }

    fun check(label: String, value: Boolean) = CheckBox(activity).apply {
        text = label
        isChecked = value
        root.addView(this)
    }

    fun button(label: String, onClick: () -> Unit) = Button(activity).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
        root.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    fun copy(label: String, text: String) {
        val cm = activity.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(activity, "$label copied", Toast.LENGTH_SHORT).show()
    }
}

/** Settings, status and setup shortcuts. This is the app's launcher screen. */
class SettingsActivity : Activity() {
    private val graph by lazy { AppGraph.get(this) }
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DeskhandService.start(this)
        build()
    }

    override fun onResume() {
        super.onResume()
        if (::status.isInitialized) refreshStatus()
    }

    private fun refreshStatus() {
        val s = graph.settings
        val ip = DeskhandService.localIp(this)
        val pm = getSystemService(PowerManager::class.java)
        status.text = buildString {
            append("Server: ").append(if (ip != null) "http://$ip:${Settings.PORT}" else "no network").append('\n')
            append("Service: ").append(if (DeskhandService.running) "running" else "not running").append('\n')
            graph.serverError?.let { append("Server error: ").append(it).append('\n') }
            append("Accessibility: ").append(if (graph.bridge.isAvailable) "on" else "OFF — enable it below").append('\n')
            append("Battery optimisation: ").append(if (pm.isIgnoringBatteryOptimizations(packageName)) "unrestricted" else "RESTRICTED — fix below").append('\n')
            append("Claude API key: ").append(if (s.claudeApiKey.isNullOrBlank()) "not set" else "set (${s.model})").append('\n')
            append("Laptop agent: ").append(if (graph.laptop.isConnected) "connected (${graph.laptop.state.host})" else "not connected").append('\n')
            append("Work keyboard: ").append(graph.hid.state.name.lowercase()).append('\n')
            append("Skills: ").append(graph.store.listSkills().size)
        }
    }

    private fun build() {
        val f = Form(this)
        val s = graph.settings
        f.section("Deskhand")
        status = f.note("")
        refreshStatus()
        f.button("Open the dock") { startActivity(Intent(this, DockActivity::class.java)) }

        f.section("Setup")
        f.button("1. Enable the accessibility service") { startActivity(Intent(AndroidSettingsUi.ACTION_ACCESSIBILITY_SETTINGS)) }
        f.button("2. Allow running in the background (unrestricted battery)") {
            val i = Intent(AndroidSettingsUi.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            runCatching { startActivity(i) }.onFailure { startActivity(Intent(AndroidSettingsUi.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
        f.button("3. Allow notifications") {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            else Toast.makeText(this, "Notifications are allowed by default on this Android version", Toast.LENGTH_SHORT).show()
        }
        f.button("4. Pair the work laptop (Bluetooth keyboard)") { startActivity(Intent(this, PairingActivity::class.java)) }

        f.section("Access from your laptop")
        val ip = DeskhandService.localIp(this) ?: "<phone-ip>"
        val curl = "curl -H \"Authorization: Bearer ${s.serverToken}\" http://$ip:${Settings.PORT}/health"
        val mcp = "claude mcp add --transport http deskhand http://$ip:${Settings.PORT}/mcp --header \"Authorization: Bearer ${s.serverToken}\""
        f.note("Server token (admin):")
        f.note(s.serverToken, mono = true)
        f.button("Copy curl health check") { f.copy("curl command", curl) }
        f.button("Copy Claude Code MCP command") { f.copy("MCP command", mcp) }
        f.note("Laptop agent pairing token (only opens /ws):")
        f.note(s.laptopToken, mono = true)
        f.button("Copy laptop agent token") { f.copy("laptop token", s.laptopToken) }
        f.button("Regenerate both tokens") {
            s.serverToken = Ids.token()
            s.laptopToken = Ids.token()
            recreate()
        }

        f.section("Claude")
        val apiKey = f.field("API key (stored encrypted with the Android Keystore)", null, if (s.claudeApiKey.isNullOrBlank()) "sk-ant-…" else "•••• saved — type to replace", secret = true)
        val model = f.field("Model for teach and repair", s.model, Settings.DEFAULT_MODEL)
        val teachCap = f.field("Cost cap per teach session (USD)", s.teachCostCapUsd.toString(), number = true)
        val repairCap = f.field("Cost cap per repair (USD)", s.repairCostCapUsd.toString(), number = true)
        val budget = f.field("Nightly repair budget (USD)", s.nightlyBudgetUsd.toString(), number = true)
        val priceIn = f.field("Price override: input USD per million tokens (blank = built-in table)", s.priceInputPerM?.toString(), number = true)
        val priceOut = f.field("Price override: output USD per million tokens", s.priceOutputPerM?.toString(), number = true)

        f.section("Approvals and summaries (ntfy)")
        f.note("Install the ntfy app on your daily phone and subscribe to the request topic below. The phone listens on the response topic for your Approve/Deny taps.")
        val ntfyServer = f.field("ntfy server", s.ntfyServer, Settings.DEFAULT_NTFY)
        val reqTopic = f.field("Request topic (subscribe to this on your daily phone)", s.ntfyRequestTopic)
        val respTopic = f.field("Response topic", s.ntfyResponseTopic)
        val ntfyToken = f.field("Access token (self-hosted ntfy only, optional)", null, if (s.ntfyToken.isNullOrBlank()) "" else "•••• saved", secret = true)
        f.button("Copy request topic") { f.copy("topic", s.ntfyRequestTopic) }
        f.button("Send a test notification") {
            graph.scope.launch {
                val ok = graph.ntfy.notify("Deskhand", "Test notification from your desk phone.")
                withContext(Dispatchers.Main) { Toast.makeText(this@SettingsActivity, if (ok) "Sent" else "Failed (check server/topic)", Toast.LENGTH_SHORT).show() }
            }
        }

        f.section("Schedule")
        val nightlyH = f.field("Nightly check hour (0-23)", s.nightlyHour.toString(), number = true)
        val nightlyM = f.field("Nightly check minute", s.nightlyMinute.toString(), number = true)
        val summaryH = f.field("Summary hour", s.summaryHour.toString(), number = true)
        val onlyDock = f.check("Refresh widgets only while the dock is on screen", s.refreshOnlyWhenDockVisible)
        val returnDock = f.check("Return to the dock after every run", s.returnToDock)
        val keepAwake = f.check("Keep the CPU and Wi-Fi awake while charging (server answers with the screen off)", s.keepAwakeWhileCharging)
        f.button("Run the nightly check now") {
            graph.scope.launch { graph.scheduler.runNightlyNow() }
            Toast.makeText(this, "Nightly check started", Toast.LENGTH_SHORT).show()
        }

        f.section("")
        f.button("Save settings") {
            apiKey.text.toString().takeIf { it.isNotBlank() }?.let { s.claudeApiKey = it }
            s.model = model.text.toString()
            teachCap.text.toString().toDoubleOrNull()?.let { s.teachCostCapUsd = it }
            repairCap.text.toString().toDoubleOrNull()?.let { s.repairCostCapUsd = it }
            budget.text.toString().toDoubleOrNull()?.let { s.nightlyBudgetUsd = it }
            s.priceInputPerM = priceIn.text.toString().toDoubleOrNull()
            s.priceOutputPerM = priceOut.text.toString().toDoubleOrNull()
            s.ntfyServer = ntfyServer.text.toString()
            s.ntfyRequestTopic = reqTopic.text.toString()
            s.ntfyResponseTopic = respTopic.text.toString()
            ntfyToken.text.toString().takeIf { it.isNotBlank() }?.let { s.ntfyToken = it }
            nightlyH.text.toString().toIntOrNull()?.let { s.nightlyHour = it }
            nightlyM.text.toString().toIntOrNull()?.let { s.nightlyMinute = it }
            summaryH.text.toString().toIntOrNull()?.let { s.summaryHour = it }
            s.refreshOnlyWhenDockVisible = onlyDock.isChecked
            s.returnToDock = returnDock.isChecked
            s.keepAwakeWhileCharging = keepAwake.isChecked
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
            recreate()
        }
        f.button("Clear the Claude API key") { s.claudeApiKey = null; recreate() }
        f.root.addView(View(this), LinearLayout.LayoutParams(1, f.dp(40)))
        SafeArea.setContent(this, f.scroll)
    }
}
