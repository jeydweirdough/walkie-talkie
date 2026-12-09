package app.walkie.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.walkie.MainActivity
import app.walkie.R
import app.walkie.WalkieApp
import app.walkie.group.GroupPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the walkie-talkie alive with the screen off: foreground notification, partial wake lock
 * and a low-latency Wi-Fi lock. Runs only while you're in a group.
 */
class WalkieService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Walkie-talkie", NotificationManager.IMPORTANCE_LOW))
        val types = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else 0
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, build("Connecting…"), types)
        } catch (e: Exception) {
            // e.g. started from background on Android 14 without mic permission: run without it.
            stopSelf()
            return
        }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "walkie:session").apply { acquire(6 * 60 * 60 * 1000L) }
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(mode, "walkie:wifi")?.apply { acquire() }

        val graph = (application as WalkieApp).graph
        scope.launch {
            graph.group.state.map { s ->
                when (s.phase) {
                    GroupPhase.IDLE -> null
                    GroupPhase.CONNECTING -> "Joining ${s.joiningName.orEmpty()}…"
                    GroupPhase.RECOVERING -> "${s.info?.name}: reconnecting…"
                    GroupPhase.JOINED -> "${s.info?.name} · ${s.channel?.let { "${it.label} ${it.name}" }.orEmpty()}" +
                        (s.incomingSpeaker?.let { " · ${it.speakerName} talking" } ?: "")
                }
            }.distinctUntilChanged().collect { text ->
                if (text == null) stopSelf()
                else nm.notify(NOTIFICATION_ID, build(text))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_LEAVE) (application as WalkieApp).graph.net { group.leave() }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    private fun build(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val leave = PendingIntent.getService(
            this, 1, Intent(this, WalkieService::class.java).setAction(ACTION_LEAVE), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_walkie)
            .setContentTitle("Walkie-talkie on")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Leave", leave)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val CHANNEL = "walkie_session"
        private const val NOTIFICATION_ID = 7
        private const val ACTION_LEAVE = "app.walkie.LEAVE"

        fun start(context: Context) = runCatching {
            ContextCompat.startForegroundService(context, Intent(context, WalkieService::class.java))
        }

        fun stop(context: Context) = context.stopService(Intent(context, WalkieService::class.java))
    }
}
