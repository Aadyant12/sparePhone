package dev.deskhand.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.deskhand.deck.DeckAction
import dev.deskhand.deck.TapGate
import dev.deskhand.service.AppGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pairs the phone with the work laptop as a Bluetooth keyboard (M9). Check with IT that a
 * Bluetooth keyboard is allowed before pairing.
 */
@SuppressLint("MissingPermission")
class PairingActivity : TouchActivity() {
    private val graph by lazy { AppGraph.get(this) }
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var devices: LinearLayout
    private lateinit var form: Form

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        form = Form(this)
        val f = form
        f.section("Work laptop keyboard")
        f.note(
            "The phone shows up as \"Deskhand Keyboard\" (a Bluetooth keyboard + media remote). Nothing is installed on the laptop. " +
                "Only buttons you tap on the dock can send keys: agents, MCP calls and schedules can't. Check with IT that a Bluetooth keyboard is allowed before pairing.",
        )
        status = f.note("")
        f.button("1. Allow Bluetooth") {
            if (Build.VERSION.SDK_INT >= 31) {
                requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE), 2)
            } else {
                Toast.makeText(this, "No permission needed on this Android version", Toast.LENGTH_SHORT).show()
            }
        }
        f.button("2. Start the keyboard") { graph.hid.start(); refresh() }
        f.button("3. Make the phone discoverable for 2 minutes, then pair from the laptop") {
            if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Allow Bluetooth first", Toast.LENGTH_SHORT).show()
            } else {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120))
            }
        }
        f.note("Paired devices (tap to connect):")
        devices = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        f.root.addView(devices)
        f.button("Refresh device list") { listDevices() }
        f.button("Disconnect") { graph.hid.disconnect() }
        f.button("Test: type \"Deskhand keyboard works\" on the laptop") {
            val tap = TapGate.take(SystemClock.uptimeMillis(), graph.queue.busy.value)
            if (tap == null) {
                Toast.makeText(this, "Busy, try again", Toast.LENGTH_SHORT).show()
                return@button
            }
            graph.scope.launch {
                val r = graph.hidOutput.send(DeckAction.Text("Deskhand keyboard works"), tap)
                withContext(Dispatchers.Main) { Toast.makeText(this@PairingActivity, if (r.ok) "Sent" else r.message, Toast.LENGTH_SHORT).show() }
            }
        }
        SafeArea.setContent(this, f.scroll)
        listDevices()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        graph.hid.start()
        listDevices()
    }

    private fun listDevices() {
        devices.removeAllViews()
        val list = graph.hid.bondedDevices()
        if (list.isEmpty()) {
            devices.addView(TextView(this).apply { text = "(none yet; pair from the laptop's Bluetooth settings)" })
            return
        }
        for (d in list) {
            val label = (runCatching { d.name }.getOrNull() ?: "device") + "  " + d.address
            devices.addView(android.widget.Button(this).apply {
                text = label
                isAllCaps = false
                setOnClickListener {
                    val ok = graph.hid.connect(d)
                    Toast.makeText(this@PairingActivity, if (ok) "Connecting…" else "Connect refused (start the keyboard first)", Toast.LENGTH_SHORT).show()
                }
            })
        }
    }

    private fun refresh() {
        val h = graph.hid
        status.text = "State: ${h.state.name.lowercase()}" +
            (h.connectedDevice?.let { "\nConnected to: ${runCatching { it.name }.getOrNull() ?: it.address}" } ?: "") +
            (h.lastError?.let { "\nLast error: $it" } ?: "")
    }

    override fun onResume() {
        super.onResume()
        handler.post(tick)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        super.onPause()
    }
}
