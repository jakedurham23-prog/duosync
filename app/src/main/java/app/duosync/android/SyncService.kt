package app.duosync.android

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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import app.duosync.core.DuoSyncNode
import app.duosync.core.Role
import app.duosync.core.SyncStatus

/**
 * Foreground service that keeps the sync running while Nuvio is on screen (TV) or while the phone
 * screen is off with headphones in.
 */
class SyncService : Service() {

    lateinit var prefs: Prefs; private set
    lateinit var player: NuvioSessionPlayer; private set
    lateinit var node: DuoSyncNode; private set

    private val main = Handler(Looper.getMainLooper())
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile var status: SyncStatus = SyncStatus(); private set
    @Volatile var lastError: String = ""; private set
    private val listeners = mutableSetOf<() -> Unit>()

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        player = NuvioSessionPlayer(this)
        node = DuoSyncNode(prefs.identity, prefs, player, prefs.settings, clock = { android.os.SystemClock.elapsedRealtime() }) {
            Log.i(TAG, it)
        }
        node.engine.onSettingsChanged = { prefs.settings = it }
        node.engine.onStatus = { s ->
            status = s
            main.post {
                updateNotification(s)
                listeners.toList().forEach { it() }
            }
        }
        node.onLinkError = { e -> lastError = e; main.post { listeners.toList().forEach { it() } } }

        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        multicastLock = wifi.createMulticastLock("duosync-discovery").apply { setReferenceCounted(false); acquire() }
        @Suppress("DEPRECATION")
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "duosync-lowlatency").apply { setReferenceCounted(false); acquire() }

        startInForeground()
        player.start()
        node.start()
        // Re-check every few seconds for Nuvio sessions and granted access.
        main.post(object : Runnable {
            override fun run() {
                if (!player.accessGranted) player.start() else player.refresh()
                main.postDelayed(this, 5_000)
            }
        })
    }

    fun onAccessChanged() = main.post { player.start() }

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            prefs.enabled = false
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        main.removeCallbacksAndMessages(null)
        node.close()
        player.stop()
        multicastLock?.release()
        wifiLock?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------- notification ----------

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val n = buildNotification(getString(R.string.status_waiting))
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun updateNotification(s: SyncStatus) {
        val text = when {
            !s.connected -> getString(R.string.status_waiting)
            s.role == Role.MASTER -> getString(R.string.notif_master, s.peerName)
            else -> getString(R.string.notif_follower, s.peerName)
        }
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, SyncService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .build()
    }

    companion object {
        private const val TAG = "DuoSync"
        private const val CHANNEL = "sync"
        private const val NOTIF_ID = 1
        const val ACTION_STOP = "app.duosync.STOP"
        @Volatile var instance: SyncService? = null

        fun start(context: Context) {
            Prefs(context).enabled = true
            context.startForegroundService(Intent(context, SyncService::class.java))
        }
    }
}
