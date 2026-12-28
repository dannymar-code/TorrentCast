package io.github.dannymarcode.torrentcast

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.dannymarcode.torrentcast.core.StreamSettings
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import kotlin.concurrent.thread

/**
 * Casts a file to a pretend TV that watches in real time, so that a script can use the phone for
 * other things meanwhile and see whether the picture would have paused.
 *
 * adb shell am start -n io.github.dannymarcode.torrentcast/.PretendCastActivity --es path /sdcard/Movies/x.mkv
 */
class PretendCastActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val player = player
        val chip = intent.getBooleanExtra("chip", false)
        player.connected(RealTimeTv(player))
        player.select(Library.describe(this, Uri.fromFile(File(intent.getStringExtra("path")!!))))
        val main = Handler(Looper.getMainLooper())
        fun playWhenReady() {
            val selection = player.state.value.selection
            when {
                selection?.error != null -> Log.e("PretendTv", "error ${selection.error}")
                selection?.info == null -> main.postDelayed(::playWhenReady, 100)
                else -> {
                    player.changeSelectionSettings(StreamSettings(useChip = chip))
                    player.playSelection(fromStart = true)
                }
            }
        }
        playWhenReady()
        finish()
    }
}

private class RealTimeTv(private val player: Player) : Tv {
    override val name = "Pretend TV"
    override val model = "Chromecast"
    override val address: InetAddress? = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var showing = 0

    override fun load(media: TvMedia, onResult: (Boolean, String) -> Unit) {
        val turn = ++showing
        player.status(media.url, TvStatus.BUFFERING)
        thread { runCatching { watch(media, turn, onResult) }.onFailure { Log.e("PretendTv", "gave up: $it") } }
    }

    /** Keeps 12 seconds in hand, as a small and forgetful TV might. */
    private fun watch(media: TvMedia, turn: Int, onResult: (Boolean, String) -> Unit) {
        val lengths = String(fetch(media.url)).lines().filter { it.startsWith("#EXTINF:") }
            .map { it.removePrefix("#EXTINF:").removeSuffix(",").toDouble() }
        val begun = System.nanoTime()
        var loaded = 0.0
        var paused = 0.0
        for ((n, length) in lengths.withIndex()) {
            val asked = System.nanoTime()
            fetch(media.url.replace("index.m3u8", "$n.ts"))
            if (turn != showing) return
            val now = System.nanoTime()
            val watched = (now - begun) / 1e9 - paused
            val late = watched - loaded
            if (n > 0 && late > 0) {
                paused += late
                Log.w("PretendTv", "PAUSED for %.1f s before part %d".format(late, n))
            }
            loaded += length
            if (n == 0) paused = (now - begun) / 1e9
            val inHand = loaded - ((now - begun) / 1e9 - paused)
            Log.i("PretendTv", "part %d took %.1f s, %.1f s in hand, %s".format(n, (now - asked) / 1e9, inHand, player.liveFigures()))
            if (n == 1) main.post { onResult(true, ""); player.status(media.url, TvStatus.PLAYING) }
            main.post { player.progress(media.url, ((loaded - inHand) * 1000).toLong()) }
            if (inHand > 12) Thread.sleep(((inHand - 12) * 1000).toLong())
        }
    }

    private fun fetch(url: String): ByteArray {
        val connection = URL(url).openConnection() as HttpURLConnection
        check(connection.responseCode == 200) { "$url gave ${connection.responseCode}" }
        return connection.inputStream.use { it.readBytes() }
    }

    override fun play() = Unit
    override fun pause() = Unit
    override fun seek(positionMs: Long) = Unit
    override fun stop() { showing++ }
    override fun setVolume(volume: Float) = Unit
}
