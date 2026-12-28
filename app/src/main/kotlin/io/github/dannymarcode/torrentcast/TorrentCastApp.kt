package io.github.dannymarcode.torrentcast

import android.app.Application
import android.content.Context
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions
import io.github.dannymarcode.torrentcast.core.ActivityLog
import java.io.File

class TorrentCastApp : Application() {
    private val log by lazy { ActivityLog(File(filesDir, "report.txt")) }
    private val saveList by lazy { SaveList(this) }
    val torrents by lazy { Torrents(this, log, saveList) }
    val saves by lazy { Saves(this, saveList, torrents, log) }
    val player by lazy {
        Player(this, log, torrents).also {
            torrents.attach(it)
            CastConnection(this, it).open()
        }
    }
}

val Context.player: Player get() = (applicationContext as TorrentCastApp).player
val Context.saves: Saves get() = (applicationContext as TorrentCastApp).saves
val Context.torrents: Torrents get() = (applicationContext as TorrentCastApp).torrents

/** Read by the Cast SDK, through the manifest. */
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions = CastOptions.Builder()
        // Google's own player on the TV; every cast device has it and it needs no registration.
        .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
        .setStopReceiverApplicationWhenEndingSession(true)
        // TorrentCast shows its own notification because it also has to keep the web server alive.
        .setCastMediaOptions(CastMediaOptions.Builder().setNotificationOptions(null).build())
        .build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}
