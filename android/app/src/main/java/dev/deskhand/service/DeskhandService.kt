package dev.deskhand.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import dev.deskhand.core.Log
import dev.deskhand.ui.SettingsActivity
import java.net.Inet4Address

/**
 * The always-running foreground service that owns the server, scheduler and run queue (via AppGraph).
 * While the phone is charging it holds a partial wake lock and a Wi-Fi lock so the server keeps
 * answering with the screen off.
 */
class DeskhandService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private lateinit var graph: AppGraph

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = updateLocks()
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val n = notification()
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIF_ID, n)
        graph = AppGraph.get(this)
        graph.start()
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(powerReceiver, f, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(powerReceiver, f)
        updateLocks()
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REFRESH_NOTIFICATION) {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification())
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        runCatching { unregisterReceiver(powerReceiver) }
        releaseLocks()
        graph.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun isCharging(): Boolean {
        val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        return sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
    }

    private fun updateLocks() {
        val want = graph.settings.keepAwakeWhileCharging && isCharging()
        if (want && wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "deskhand:server").apply {
                setReferenceCounted(false)
                acquire()
            }
            wifiLock = getSystemService(WifiManager::class.java)?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "deskhand:wifi")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            Log.i("charging: holding wake lock")
        } else if (!want && wakeLock != null) {
            releaseLocks()
            Log.i("not charging: released wake lock")
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        wakeLock = null
        wifiLock = null
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Deskhand service", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, SettingsActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val ip = localIp(this)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle("Deskhand is running")
            .setContentText(if (ip != null) "http://$ip:${Settings.PORT}" else "Server on port ${Settings.PORT}")
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        private const val CHANNEL = "deskhand.service"
        private const val NOTIF_ID = 1
        const val ACTION_REFRESH_NOTIFICATION = "dev.deskhand.REFRESH_NOTIFICATION"

        @Volatile var running = false
            private set

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, DeskhandService::class.java))
            } catch (e: Exception) {
                Log.w("could not start the service: ${e.message}")
            }
        }

        /** The phone's IPv4 address on the current network (Wi-Fi), for display. */
        fun localIp(context: Context): String? {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
            return lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        }
    }
}

/** Restarts the service after a reboot or an app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            Log.i("boot/update: starting service")
            DeskhandService.start(context)
        }
    }
}
