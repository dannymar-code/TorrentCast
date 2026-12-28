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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the phone awake and on Wi-Fi while the TV is reading from it, since
 * Android would otherwise put the app to sleep once the screen goes off.
 */
class PlaybackService : Service() {
    private val scope = MainScope()
    private var watching: Job? = null
    private lateinit var wake: PowerManager.WakeLock
    private lateinit var wifi: WifiManager.WifiLock

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Casting", NotificationManager.IMPORTANCE_LOW),
        )
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "torrentcast:casting")
        @Suppress("DEPRECATION")
        wifi = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "torrentcast:casting")
    }

    /** Identifies the newest request to run. */
    private var newest = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        newest = startId
        val now = player.state.value.now
        ServiceCompat.startForeground(
            this, NOTIFICATION, notification(now, player.state.value.device),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        when (intent?.action) {
            ACTION_TOGGLE -> player.togglePause()
            ACTION_STOP -> player.stop()
        }
        if (!wake.isHeld) wake.acquire(12 * 60 * 60 * 1000L)
        if (!wifi.isHeld) wifi.acquire()

        if (watching == null) {
            watching = scope.launch {
                player.state
                    // The position changes twice a second and isn't shown.
                    .map { it.now?.copy(positionMs = 0) to it.device }
                    .distinctUntilChanged()
                    .collect { (playing, device) ->
                        if (playing == null) {
                            // Naming the request leaves a newer one alone. Android ends the whole app if a
                            // service that was asked to start is stopped before it could.
                            stopSelf(newest)
                        } else {
                            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(playing, device))
                        }
                    }
            }
        }
        // Started and stopped again before this was delivered.
        if (player.state.value.now == null) stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (wake.isHeld) wake.release()
        if (wifi.isHeld) wifi.release()
        super.onDestroy()
    }

    private fun notification(now: NowPlaying?, device: String?): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val text = when (now?.phase) {
            Phase.PREPARING, Phase.FAILED -> now.message
            Phase.PAUSED -> "Paused on ${device ?: "TV"}"
            else -> "Playing on ${device ?: "TV"}"
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle(now?.video?.title ?: "TorrentCast")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .apply {
                if (now?.phase == Phase.PAUSED) addAction(R.drawable.ic_play, "Play", command(ACTION_TOGGLE))
                if (now?.phase == Phase.PLAYING) addAction(R.drawable.ic_pause, "Pause", command(ACTION_TOGGLE))
                addAction(R.drawable.ic_stop, "Stop", command(ACTION_STOP))
            }
            .build()
    }

    private fun command(action: String) = PendingIntent.getService(
        this, action.hashCode(), Intent(this, PlaybackService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        private const val CHANNEL = "casting"
        private const val NOTIFICATION = 1
        private const val ACTION_TOGGLE = "toggle"
        private const val ACTION_STOP = "stop"

        fun start(context: Context) =
            ContextCompat.startForegroundService(context, Intent(context, PlaybackService::class.java))
    }
}
