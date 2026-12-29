package io.github.dannymarcode.torrentcast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.dannymarcode.torrentcast.ui.describe
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Keeps downloads going while the app is out of sight, and shows how they are doing. */
class SaveService : Service() {
    private val scope = MainScope()
    private var watching: Job? = null
    private var newest = 0
    private lateinit var wake: PowerManager.WakeLock
    private lateinit var wifi: WifiManager.WifiLock

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        makeChannel(this)
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "torrentcast:saving")
        @Suppress("DEPRECATION")
        wifi = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "torrentcast:saving")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        newest = startId
        val saves = saves
        ServiceCompat.startForeground(
            this, ONGOING, notification(saves.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        if (intent?.action == ACTION_PAUSE) saves.pause(saves.state.value.filter { it.isActive })
        if (!wake.isHeld) wake.acquire(24 * 60 * 60 * 1000L)
        if (!wifi.isHeld) wifi.acquire()
        if (watching == null) watching = scope.launch {
            saves.state.collect { all ->
                if (all.none { it.isActive }) stopSelf(newest)
                else getSystemService(NotificationManager::class.java).notify(ONGOING, notification(all))
                // Android drops updates that come too often, and the last one matters.
                delay(500)
            }
        }
        if (saves.state.value.none { it.isActive }) stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (wake.isHeld) wake.release()
        if (wifi.isHeld) wifi.release()
        super.onDestroy()
    }

    private fun notification(all: List<Save>): Notification {
        val groups = SaveGroup.of(all).filter { it.isActive }
        val group = groups.firstOrNull { it.current?.state != SaveState.WAITING } ?: groups.firstOrNull()
        val pause = PendingIntent.getService(
            this, 0, Intent(this, SaveService::class.java).setAction(ACTION_PAUSE), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(group?.title ?: "Downloading")
            .setContentText(group?.let(::describe).orEmpty())
            .setProgress(100, ((group?.progress ?: 0.0) * 100).toInt(), group == null || group.files.size == 1 && group.current?.state != SaveState.DOWNLOADING)
            .setContentIntent(openApp(this))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .addAction(R.drawable.ic_pause, "Pause", pause)
            .build()
    }

    companion object {
        private const val CHANNEL = "saving"
        private const val ONGOING = 2
        private const val ACTION_PAUSE = "pause"

        fun start(context: Context) {
            // Android refuses if the app isn't in sight. Downloading then goes on for as long as it lets us.
            runCatching { ContextCompat.startForegroundService(context, Intent(context, SaveService::class.java)) }
                .onFailure { Log.w("TorrentCast", "couldn't start the download service", it) }
        }

        fun announce(context: Context, group: SaveGroup) {
            makeChannel(context)
            val done = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_download).setContentTitle(group.title)
                .setContentText(if (group.files.size == 1) "Downloaded. It's under Downloads." else "${group.files.size} files downloaded. They're under Downloads.")
                .setContentIntent(openApp(context)).setAutoCancel(true).build()
            // Does nothing if notifications aren't allowed.
            runCatching { context.getSystemService(NotificationManager::class.java).notify(group.torrentId, 3, done) }
        }

        private fun openApp(context: Context) =
            PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

        private fun makeChannel(context: Context) = context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
    }
}
