package io.github.dannymarcode.torrentcast

import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.dannymarcode.torrentcast.core.Commands
import io.github.dannymarcode.torrentcast.core.Mode
import io.github.dannymarcode.torrentcast.core.Quality
import io.github.dannymarcode.torrentcast.core.StreamSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import kotlin.concurrent.thread

/** Drives the app's real player against a pretend Chromecast, from choosing a file to stopping. */
@RunWith(AndroidJUnit4::class)
class CastingTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var activity: ActivityScenario<MainActivity>
    private lateinit var player: Player
    private lateinit var tv: PretendTv

    /**
     * Fetches videos over the network as a Chromecast does. Like the Cast SDK, it
     * refuses to be used from anywhere but the main thread.
     */
    private inner class PretendTv(var refusals: Int = 0) : Tv {
        override val name = "Pretend TV"
        override val model = "Chromecast"
        override val address: InetAddress = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.toList() }.first { it is Inet4Address }

        var media: TvMedia? = null
        var loads = 0
        var seeks = 0
        var hangsOnSeek = false

        /** Accepts the next video but then never gets past loading. */
        var hangsOnLoad = false
        @Volatile var problem: String? = null
        @Volatile var subtitles: String? = null

        private fun onlyMainThread() = check(Looper.getMainLooper().isCurrentThread) { "Must be called from the main thread." }

        override fun load(media: TvMedia, onResult: (Boolean, String) -> Unit) {
            onlyMainThread()
            this.media = media
            loads++
            if (hangsOnLoad) {
                hangsOnLoad = false
                onResult(true, "")
                return player.status(media.url, TvStatus.BUFFERING)
            }
            watch(media, media.startMs) { ok -> onResult(ok, "pretend refusal") }
        }

        /** Loads the five seconds or so after [fromMs], then says it is playing. */
        private fun watch(media: TvMedia, fromMs: Long, onResult: (Boolean) -> Unit = {}) {
            player.status(media.url, TvStatus.BUFFERING)
            thread {
                val result = runCatching {
                    media.subtitlesUrl?.let { subtitles = String(fetch(it)) }
                    var body = fetch(media.url)
                    if (media.fragmented) {
                        check("hvc1" in String(body))
                        body = fetch(media.url.replace("index.m3u8", "video.m3u8"))
                        check(fetch(media.url.replace("index.m3u8", "init.mp4")).size > 500)
                    }
                    if (media.contentType == "application/x-mpegURL") {
                        val lengths = String(body).lines().filter { it.startsWith("#EXTINF:") }
                            .map { it.removePrefix("#EXTINF:").removeSuffix(",").toDouble() }
                        var end = 0.0
                        val first = lengths.indexOfFirst { end += it; end > fromMs / 1000.0 }
                        for (n in first..minOf(first + 1, lengths.lastIndex)) {
                            val segment = fetch(media.url.replace("index.m3u8", if (media.fragmented) "$n.m4s" else "$n.ts"))
                            check(segment.size > 10_000 && (media.fragmented || segment.size % 188 == 0)) { "segment $n is ${segment.size} bytes" }
                        }
                    } else {
                        check(body.size > 10_000)
                    }
                }
                problem = result.exceptionOrNull()?.toString()
                val refuse = refusals-- > 0
                instrumentation.runOnMainSync {
                    onResult(!refuse)
                    if (!refuse) {
                        player.status(media.url, TvStatus.PLAYING)
                        player.progress(media.url, fromMs)
                    }
                }
            }
        }

        private fun fetch(url: String): ByteArray {
            val connection = URL(url).openConnection() as HttpURLConnection
            check(connection.responseCode == 200) { "$url gave ${connection.responseCode}" }
            check(connection.getHeaderField("Access-Control-Allow-Origin") == "*")
            return connection.inputStream.use { it.readBytes() }
        }

        override fun play() { onlyMainThread(); player.status(media!!.url, TvStatus.PLAYING) }
        override fun pause() { onlyMainThread(); player.status(media!!.url, TvStatus.PAUSED) }
        override fun seek(positionMs: Long) {
            onlyMainThread()
            seeks++
            if (hangsOnSeek) player.status(media!!.url, TvStatus.BUFFERING) else watch(media!!, positionMs)
        }
        override fun stop() = onlyMainThread()
        override fun setVolume(volume: Float) = onlyMainThread()
    }

    @Before fun openApp() {
        activity = ActivityScenario.launch(MainActivity::class.java)
        onMain {
            player = context.player
            tv = PretendTv()
            player.connected(tv)
        }
    }

    @After fun closeApp() {
        onMain { player.disconnected() }
        activity.close()
    }

    private fun onMain(action: () -> Unit) = instrumentation.runOnMainSync(action)

    private fun waitFor(what: String, seconds: Int = 90, condition: (PlayerState) -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (!condition(player.state.value)) {
            val now = player.state.value.now
            check(now?.phase != Phase.FAILED) { "Failed waiting for $what: ${now?.message}. TV: ${tv.problem}" }
            check(System.currentTimeMillis() < end) { "Gave up waiting for $what. State: ${player.state.value}. TV: ${tv.problem}" }
            Thread.sleep(50)
        }
    }

    private fun open(asset: String): Selection {
        val file = File(context.cacheDir, asset)
        instrumentation.context.assets.open(asset).use { input -> file.outputStream().use { input.copyTo(it) } }
        onMain { player.select(Library.describe(context, Uri.fromFile(file))) }
        waitFor("$asset to be checked") { it.selection?.info != null || it.selection?.error != null }
        return player.state.value.selection!!
    }

    private fun play(asset: String, subtitles: Boolean = false) {
        val selection = open(asset)
        assertNull(selection.error)
        if (subtitles) onMain {
            player.changeSelection(selection.tracks.copy(subtitles = Subtitles.Embedded(selection.info!!.subtitles.single())))
        }
        onMain { player.playSelection(fromStart = true) }
        waitFor("$asset to play") { it.now?.phase == Phase.PLAYING }
        assertNull(tv.problem)
        Log.i("TorrentCastTest", "$asset played as ${player.state.value.now?.mode}")
    }

    private fun mode() = player.state.value.now?.mode

    @Test fun castsMkvThenPausesSeeksAndStops() {
        play("h264_ac3.mkv")
        assertEquals(Mode.REPACKAGE, mode())
        onMain { player.togglePause() }
        waitFor("pause") { it.now?.phase == Phase.PAUSED }
        onMain { player.togglePause() }
        onMain { player.seekTo(13_000) }
        waitFor("seek") { tv.seeks == 1 && it.now?.phase == Phase.PLAYING && it.now!!.positionMs == 13_000L }
        assertNull(tv.problem)
        onMain { player.stop() }
        assertNull(player.state.value.now)
    }

    @Test fun castsMp4AsItIs() {
        play("plain.mp4")
        assertEquals(Mode.DIRECT, mode())
    }

    @Test fun castsHevcByConverting() {
        play("hevc_dts.mkv")
        assertEquals(Mode.CONVERT, mode())
    }

    @Test fun jumpsFarIntoALongFilm() {
        play("long_hevc.mkv")
        for ((count, seconds) in listOf(600L, 1500L, 30L).withIndex()) {
            val begun = System.currentTimeMillis()
            onMain { player.seekTo(seconds * 1000) }
            waitFor("jump to $seconds s") { tv.seeks == count + 1 && it.now?.phase == Phase.PLAYING }
            assertNull(tv.problem)
            assertEquals(seconds * 1000, player.state.value.now!!.positionMs)
            Log.i("TorrentCastTest", "jump to $seconds s took ${System.currentTimeMillis() - begun} ms")
        }
        val alike = player.measureSimilarity()
        Log.i("TorrentCastTest", "figures ${player.liveFigures()}, similarity $alike")
        assertTrue("similarity $alike", alike!! > 0.8)
        Log.i("TorrentCastTest", "activity:\n${player.recentActivity()}")
    }

    @Test fun startsAgainWhenTheTvGetsStuck() {
        play("h264_ac3.mkv")
        tv.hangsOnSeek = true
        onMain { player.seekTo(12_000) }
        waitFor("the TV to be sent the video again") { tv.loads == 2 && it.now?.phase == Phase.PLAYING }
        assertEquals(12_000L, tv.media!!.startMs)
    }

    @Test fun sendsSubtitles() {
        play("subtitled.mkv", subtitles = true)
        assertTrue(tv.subtitles!!.startsWith("WEBVTT") && "Hello there" in tv.subtitles!!)
    }

    @Test fun triesHarderWhenTheTvRefuses() {
        tv.refusals = 2
        play("plain.mp4")
        assertEquals(3, tv.loads)
        assertEquals(Mode.CONVERT, mode())
    }

    private fun apply(settings: StreamSettings) {
        val loads = tv.loads
        onMain { player.changeSettings(settings) }
        waitFor("$settings") { tv.loads > loads && it.now?.phase == Phase.PLAYING }
        assertNull(tv.problem)
    }

    @Test fun appliesChosenSettingsWhilePlaying() {
        play("long_hevc.mkv")
        assertTrue(player.state.value.now!!.settings.isAutomatic)
        onMain { player.seekTo(600_000) }
        waitFor("jump") { tv.seeks == 1 && it.now?.phase == Phase.PLAYING }

        apply(StreamSettings(keepHevc = true))
        assertEquals(Mode.REPACKAGE, mode())
        assertTrue(tv.media!!.fragmented)
        assertEquals("carries on from the same place", 600_000L, tv.media!!.startMs)

        apply(StreamSettings(maxHeight = 480))
        assertEquals(Mode.CONVERT, mode())
        assertTrue(!tv.media!!.fragmented)
        assertEquals(480, player.state.value.now!!.plan!!.output(Quality.FULL_HD).height)
    }

    @Test fun goesBackToAutomaticWhenTheTvRefusesTheSettings() {
        play("long_hevc.mkv")
        tv.refusals = 1
        apply(StreamSettings(keepHevc = true))
        waitFor("automatic") { it.now?.phase == Phase.PLAYING && it.now!!.settings.isAutomatic }
        assertEquals(Mode.CONVERT, mode())
        assertEquals(3, tv.loads)
    }

    @Test fun goesBackToAutomaticWhenTheSettingsHangTheTv() {
        play("long_hevc.mkv")
        tv.hangsOnLoad = true
        onMain { player.changeSettings(StreamSettings(keepHevc = true)) }
        waitFor("automatic") { tv.loads == 3 && it.now?.phase == Phase.PLAYING && it.now!!.settings.isAutomatic }
    }

    @Test fun forgetsSettingsForTheNextVideo() {
        play("long_hevc.mkv")
        apply(StreamSettings(maxHeight = 480))
        play("plain.mp4")
        assertTrue(player.state.value.now!!.settings.isAutomatic)
        assertEquals(Mode.DIRECT, mode())
    }

    @Test fun convertsWithTheVideoChip() {
        onMain { player.changeSelectionSettings(StreamSettings()) }
        play("long_hevc.mkv")
        apply(StreamSettings(useChip = true))
        // The emulator has no real chip, only a program standing in for one, which may be too slow.
        assumeFalse(!player.state.value.now!!.settings.useChip && player.recentActivity().lines().takeLast(20).any { "only managed" in it })
        val now = player.state.value.now!!
        Log.i("TorrentCastTest", "video chip: ${now.settings} ${player.liveFigures()}, similarity ${player.measureSimilarity()}")
        Log.i("TorrentCastTest", "activity:\n${player.recentActivity()}")
        assertEquals(Mode.CONVERT, now.mode)
        assertTrue("fell back: ${player.recentActivity()}", now.settings.useChip)
        onMain { player.seekTo(600_000) }
        waitFor("jump") { tv.seeks == 1 && it.now?.phase == Phase.PLAYING }
        assertNull(tv.problem)
        // Remembered for the next video.
        assertTrue(open("plain.mp4").settings.useChip)
        onMain { player.changeSelectionSettings(StreamSettings()) }
    }

    @Test fun goesBackToTheProcessorWithoutAWorkingVideoChip() {
        val real = Commands.chipEncoder
        try {
            Commands.chipEncoder = "no_such_encoder"
            play("long_hevc.mkv")
            apply(StreamSettings(useChip = true))
            assertTrue(player.state.value.now!!.settings.isAutomatic)
            assertEquals(Mode.CONVERT, mode())
            assertTrue("shouldn't be remembered", !open("plain.mp4").settings.useChip)
        } finally {
            Commands.chipEncoder = real
        }
    }

    @Test fun changingYourMindQuicklyIsHarmless() {
        play("long_hevc.mkv")
        // Each of these interrupts the one before while it is still being prepared.
        for (height in listOf(720, 480, 720, 480)) {
            onMain { player.changeSettings(StreamSettings(maxHeight = height)) }
            Thread.sleep(400)
        }
        waitFor("the last one") { it.now?.phase == Phase.PLAYING && it.now!!.settings.maxHeight == 480 }
        Thread.sleep(1500)
        assertEquals(Phase.PLAYING, player.state.value.now?.phase)
    }

    @Test fun backingOutOfChoosingATvForgetsTheVideo() {
        onMain { player.disconnected() }
        open("plain.mp4")
        onMain {
            player.playSelection(fromStart = true)
            player.dismissSelection()
            player.connected(tv)
        }
        Thread.sleep(500)
        assertNull(player.state.value.now)
    }

    @Test fun carriesOnWhenTheTvStopsEarly() {
        play("long_hevc.mkv")
        onMain { player.progress(tv.media!!.url, 40_000) }
        onMain { player.status(tv.media!!.url, TvStatus.FINISHED) }
        waitFor("it to start again") { tv.loads == 2 && it.now?.phase == Phase.PLAYING }
        assertEquals(40_000L, tv.media!!.startMs)
        onMain { player.status(tv.media!!.url, TvStatus.CANCELLED) }
        waitFor("it to start again") { tv.loads == 3 && it.now?.phase == Phase.PLAYING }
        // Third time, say so rather than closing or going round for ever.
        onMain { player.status(tv.media!!.url, TvStatus.FINISHED) }
        assertEquals(Phase.FAILED, player.state.value.now?.phase)
        assertTrue("TV stopped early" in player.recentActivity())
    }

    @Test fun experimentalSettingsAreDroppedWhenTheTvStopsEarly() {
        play("long_hevc.mkv")
        apply(StreamSettings(easeOff = true))
        onMain { player.status(tv.media!!.url, TvStatus.FINISHED) }
        waitFor("automatic") { tv.loads == 3 && it.now?.phase == Phase.PLAYING && it.now!!.settings.isAutomatic }
        assertTrue(!open("plain.mp4").settings.hasExtras)
    }

    @Test fun finishesNormallyAtTheEnd() {
        play("plain.mp4")
        onMain { player.status(tv.media!!.url, TvStatus.FINISHED) }
        assertNull(player.state.value.now)
    }

    @Test fun losingTheTvIsExplainedAndCanBeRetried() {
        play("plain.mp4")
        onMain { player.disconnected(error = 7) }
        assertEquals(Phase.FAILED, player.state.value.now?.phase)
        onMain { player.retry() }
        assertEquals(Phase.FAILED, player.state.value.now?.phase)
        onMain { player.connected(tv) }
        waitFor("it to play again") { tv.loads == 2 && it.now?.phase == Phase.PLAYING }
    }

    private fun converters(): Int {
        val output = instrumentation.uiAutomation.executeShellCommand("ps -A -o ARGS")
        return ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().readLines().count { "libffmpeg.so" in it }
    }

    /** Leftover converters once used so much memory that Android closed the app. */
    @Test fun onlyOneConverterRunsAtATime() {
        play("long_hevc.mkv")
        var most = 0
        for (height in listOf(720, 480, 720, 480, 720, 480)) {
            onMain { player.changeSettings(StreamSettings(maxHeight = height)) }
            repeat(4) {
                Thread.sleep(150)
                most = maxOf(most, converters())
            }
        }
        assertTrue("$most converters at once", most <= 1)
        val begun = System.currentTimeMillis()
        onMain { player.stop() }
        while (converters() > 0) Thread.sleep(50)
        assertTrue("took ${System.currentTimeMillis() - begun} ms to stop", System.currentTimeMillis() - begun < 1500)
    }

    /** Android ends the app if a background task it promised is stopped before it has properly begun. */
    @Test fun stoppingAndStartingInQuickSuccessionIsHarmless() {
        val selection = open("plain.mp4")
        repeat(60) { round ->
            onMain {
                player.select(selection.video)
                player.playSelection(fromStart = true)
            }
            if (round % 3 > 0) Thread.sleep((round % 7) * 15L)
            onMain { player.stop() }
            if (round % 4 == 0) Thread.sleep((round % 5) * 20L)
        }
        Thread.sleep(12_000)
        play("plain.mp4")
    }

    @Test fun switchesVideos() {
        play("h264_ac3.mkv")
        val first = tv.media!!.url
        play("plain.mp4")
        assertTrue(first != tv.media!!.url)
    }

    @Test fun explainsPictures() {
        val selection = open("picture.jpg")
        assertNotNull(selection.error)
        assertTrue(selection.error!!, "picture" in selection.error!!)
    }
}
