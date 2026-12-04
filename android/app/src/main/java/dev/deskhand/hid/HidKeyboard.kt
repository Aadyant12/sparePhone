package dev.deskhand.hid

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dev.deskhand.core.J
import dev.deskhand.core.Log
import dev.deskhand.deck.DeckAction
import dev.deskhand.deck.DeckOutput
import dev.deskhand.deck.DeckResult
import dev.deskhand.deck.UserTap
import dev.deskhand.service.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.Executors

/**
 * Makes the phone a Bluetooth keyboard + media remote (BluetoothHidDevice, Android 9+, no root).
 * Registers on start, reconnects to the last host every 30 s while it is away.
 *
 * This class is only reachable through [BluetoothHidOutput], which demands a fresh UserTap.
 */
@SuppressLint("MissingPermission") // every entry point checks hasPermission() first
class HidKeyboard(private val context: Context, private val settings: Settings, private val scope: CoroutineScope) {

    enum class State { UNAVAILABLE, NO_PERMISSION, STARTING, REGISTERED, CONNECTED }

    @Volatile var state: State = State.UNAVAILABLE
        private set
    @Volatile var connectedDevice: BluetoothDevice? = null
        private set
    @Volatile var lastError: String? = null
        private set

    private var hid: BluetoothHidDevice? = null
    private var reconnectJob: Job? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val sendLock = Mutex()

    private val adapter: BluetoothAdapter?
        get() = context.getSystemService(BluetoothManager::class.java)?.adapter

    /** Android 12+ needs the runtime BLUETOOTH_CONNECT permission; Android 11 uses the install-time BLUETOOTH one. */
    fun hasPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            Log.i("HID app registered=$registered plugged=${pluggedDevice?.address}")
            if (!registered) {
                state = State.STARTING
                connectedDevice = null
                return
            }
            if (state != State.CONNECTED) state = State.REGISTERED
            (pluggedDevice ?: lastDevice())?.let { runCatching { hid?.connect(it) } }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, newState: Int) {
            Log.i("HID ${device.address} state=$newState")
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectedDevice = device
                    state = State.CONNECTED
                    settings.hidLastDevice = device.address
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (connectedDevice?.address == device.address) connectedDevice = null
                    if (state == State.CONNECTED) state = State.REGISTERED
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            // Some hosts poll the current report after connecting; answer with "nothing pressed".
            val size = if (id.toInt() == HidDescriptor.CONSUMER_REPORT_ID) 2 else 8
            runCatching { hid?.replyReport(device, type, id, ByteArray(size)) }
        }

        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray) {
            // LED state (caps lock etc.); nothing to do.
        }
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            val h = proxy as BluetoothHidDevice
            hid = h
            val sdp = BluetoothHidDeviceAppSdpSettings(
                "Deskhand Keyboard", "Deskhand desk deck", "Deskhand",
                BluetoothHidDevice.SUBCLASS1_COMBO, HidDescriptor.REPORT_MAP,
            )
            val ok = runCatching { h.registerApp(sdp, null, null, executor, callback) }.getOrDefault(false)
            if (!ok) {
                lastError = "registerApp refused (another app may own the HID profile)"
                Log.w("HID: $lastError")
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            hid = null
            state = State.STARTING
        }
    }

    fun start() {
        if (adapter == null) { state = State.UNAVAILABLE; lastError = "no Bluetooth adapter"; return }
        if (!hasPermission()) { state = State.NO_PERMISSION; return }
        if (hid != null) return
        state = State.STARTING
        val ok = adapter!!.getProfileProxy(context, profileListener, BluetoothProfile.HID_DEVICE)
        if (!ok) { state = State.UNAVAILABLE; lastError = "HID device profile not supported"; return }
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            while (isActive) {
                delay(30_000)
                if (state == State.REGISTERED) lastDevice()?.let { runCatching { hid?.connect(it) } }
            }
        }
    }

    fun stop() {
        reconnectJob?.cancel()
        reconnectJob = null
        runCatching { hid?.unregisterApp() }
        hid?.let { runCatching { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it) } }
        hid = null
        if (state != State.NO_PERMISSION) state = State.UNAVAILABLE
    }

    private fun lastDevice(): BluetoothDevice? {
        val addr = settings.hidLastDevice ?: return null
        if (!hasPermission()) return null
        return runCatching { adapter?.getRemoteDevice(addr) }.getOrNull()
    }

    fun bondedDevices(): List<BluetoothDevice> =
        if (!hasPermission()) emptyList() else runCatching { adapter?.bondedDevices?.toList() }.getOrNull() ?: emptyList()

    fun connect(device: BluetoothDevice): Boolean {
        if (!hasPermission()) return false
        settings.hidLastDevice = device.address
        return runCatching { hid?.connect(device) ?: false }.getOrDefault(false)
    }

    fun disconnect() {
        val d = connectedDevice ?: return
        runCatching { hid?.disconnect(d) }
    }

    fun statusJson(): JsonObject = J.obj(
        "state" to state.name.lowercase(),
        "device" to connectedDevice?.let { runCatching { if (hasPermission()) it.name else null }.getOrNull() ?: it.address },
        "error" to lastError,
    )

    private fun send(id: Int, report: ByteArray): Boolean {
        val d = connectedDevice ?: return false
        val h = hid ?: return false
        return runCatching { h.sendReport(d, id, report) }.getOrDefault(false)
    }

    internal suspend fun press(stroke: KeyMap.Stroke): Boolean = sendLock.withLock {
        val keys = if (stroke.key == 0) emptyList() else listOf(stroke.key)
        val down = send(HidDescriptor.KEYBOARD_REPORT_ID, HidDescriptor.keyboardReport(stroke.modifiers, keys))
        delay(25)
        val up = send(HidDescriptor.KEYBOARD_REPORT_ID, HidDescriptor.keyboardReport(0, emptyList()))
        down && up
    }

    internal suspend fun media(usage: Int): Boolean = sendLock.withLock {
        val down = send(HidDescriptor.CONSUMER_REPORT_ID, HidDescriptor.consumerReport(usage))
        delay(40)
        val up = send(HidDescriptor.CONSUMER_REPORT_ID, HidDescriptor.consumerReport(0))
        down && up
    }

    /** Types text with a short pause between keys (US layout). Returns characters that couldn't be typed. */
    internal suspend fun type(text: String, perKeyDelayMs: Long = 18): String {
        val skipped = StringBuilder()
        for (c in text.replace("\r\n", "\n")) {
            val s = KeyMap.forChar(c)
            if (s == null) { skipped.append(c); continue }
            if (!press(s)) return skipped.append(" (stopped: not connected)").toString()
            delay(perKeyDelayMs)
        }
        return skipped.toString()
    }
}

/**
 * The work-laptop deck. Enforced in code, not by convention: every send needs a fresh [UserTap],
 * which only a real touch on the dock (or the pairing screen) can mint. Only keys, media keys and
 * text are allowed.
 */
class BluetoothHidOutput(private val keyboard: HidKeyboard, private val uptime: () -> Long) : DeckOutput {
    override val isConnected: Boolean get() = keyboard.state == HidKeyboard.State.CONNECTED

    override suspend fun send(action: DeckAction, tap: UserTap): DeckResult {
        if (!tap.consume(uptime())) return DeckResult(false, "the Bluetooth keyboard only sends keys you tap")
        if (!isConnected) return DeckResult(false, "work laptop not connected (${keyboard.state.name.lowercase()})")
        return when (action) {
            is DeckAction.Keys -> {
                val stroke = try { KeyMap.parseCombo(action.keys) } catch (e: IllegalArgumentException) { return DeckResult(false, e.message ?: "bad combo") }
                if (keyboard.press(stroke)) DeckResult(true) else DeckResult(false, "send failed")
            }
            is DeckAction.Media -> {
                val usage = KeyMap.MEDIA[action.key] ?: return DeckResult(false, "unknown media key ${action.key}")
                if (keyboard.media(usage)) DeckResult(true) else DeckResult(false, "send failed")
            }
            is DeckAction.Text -> {
                val skipped = keyboard.type(action.text)
                if (skipped.isEmpty()) DeckResult(true) else DeckResult(false, "could not type: $skipped")
            }
            else -> DeckResult(false, "the work deck only sends keys, media keys and text")
        }
    }
}
