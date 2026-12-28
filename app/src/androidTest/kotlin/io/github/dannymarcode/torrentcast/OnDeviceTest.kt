package io.github.dannymarcode.torrentcast

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.dannymarcode.torrentcast.core.AudioTrack
import io.github.dannymarcode.torrentcast.core.DeviceProfile
import io.github.dannymarcode.torrentcast.core.HlsSession
import io.github.dannymarcode.torrentcast.core.MediaInfo
import io.github.dannymarcode.torrentcast.core.MediaServer
import io.github.dannymarcode.torrentcast.core.Mode
import io.github.dannymarcode.torrentcast.core.Planner
import io.github.dannymarcode.torrentcast.core.Quality
import io.github.dannymarcode.torrentcast.core.StreamSettings
import io.github.dannymarcode.torrentcast.core.SubtitleTrack
import io.github.dannymarcode.torrentcast.core.Tools
import io.github.dannymarcode.torrentcast.core.VideoTrack
import io.github.dannymarcode.torrentcast.torrent.TorrentFile
import io.github.dannymarcode.torrentcast.ui.PlayerPage
import io.github.dannymarcode.torrentcast.ui.TorrentCastActions
import io.github.dannymarcode.torrentcast.ui.TorrentCastTheme
import io.github.dannymarcode.torrentcast.ui.SelectionDetails
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Runs the shipped native programs on a real Android system, reading files the way the app does. */
@RunWith(AndroidJUnit4::class)
class OnDeviceTest {
    @get:Rule val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val native = context.applicationInfo.nativeLibraryDir
    private val tools = Tools("$native/libffmpeg.so", "$native/libmediaprobe.so")

    private fun play(asset: String, expected: Mode) {
        val file = File(context.cacheDir, asset)
        instrumentation.context.assets.open(asset).use { input -> file.outputStream().use { input.copyTo(it) } }
        val server = MediaServer()
        val entry = server.publish(ContentSource(context, Uri.fromFile(file)))
        val info = tools.probe(entry.sourceUrl())
        val plan = Planner.plan(info, asset, DeviceProfile())
        assertEquals(expected, plan.mode)
        val session = HlsSession(plan, tools, File(context.cacheDir, "test"), sourceUrl = entry::sourceUrl)
        entry.serveSession(session)
        try {
            session.prepare(0)
            for (n in plan.segments.indices + 0) {
                val url = entry.playlistUrl("127.0.0.1").replace("index.m3u8", "$n.ts")
                val connection = URL(url).openConnection() as HttpURLConnection
                assertEquals("segment $n: ${session.lastError}", 200, connection.responseCode)
                val body = connection.inputStream.readBytes()
                assertTrue(body.size > 10_000 && body.size % 188 == 0 && body[0] == 0x47.toByte())
                File(context.getExternalFilesDir(null), "$asset.$n.ts").writeBytes(body)
            }
        } finally {
            session.close()
            server.close()
        }
    }

    @Test fun repackagesMkv() = play("h264_ac3.mkv", Mode.REPACKAGE)
    @Test fun convertsHevc() = play("hevc_dts.mkv", Mode.CONVERT)
    @Test fun convertsAv1() = play("av1_opus.mkv", Mode.CONVERT)

    private val info = MediaInfo(
        "matroska,webm", 6960.0, VideoTrack(0, "h264", 100, 41, 1920, 804, "yuv420p", 23.976, false, false, 0),
        listOf(AudioTrack(1, "ac3", 0, 6, 48000, true, "eng", ""), AudioTrack(2, "aac", 1, 2, 48000, false, "jpn", "")),
        listOf(SubtitleTrack(3, "subrip", true, false, false, "eng", "")),
        (0..1739).map { it * 4.0 },
    )
    private val video = Video(Uri.EMPTY, "Harbour Lights (2024) 1080p.mkv", 4_310_000_000)

    private val plan = Planner.plan(info, video.fileName, DeviceProfile())
    private val tv = PlayerState(device = "Living Room TV", deviceModel = "Chromecast", volume = 0.5f)

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val picture = compose.onRoot().captureToImage().asAndroidBitmap()
        File(context.getExternalFilesDir(null), "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun understandsWhatOlderVersionsRemembered() {
        val store = context.getSharedPreferences("history test", android.content.Context.MODE_PRIVATE)
        val history = History(store)
        val videos = (1..3).map { TorrentFile(it, "Show/Show.S01E0$it.mkv", 500_000_000) }
        store.edit().putString("a", "false/605000/Show.S01E02").commit()
        assertEquals(Watched("Show.S01E02", 605_000, false), history.summary("a"))
        assertEquals(mapOf(2 to Seen(605_000, false)), history.seen("a", videos))
        assertEquals(2, history.next("a", videos)!!.index)
        history.played("a", videos, 2, "Episode 2", 1_700_000, finished = true)
        assertEquals(Watched("Episode 2", 1_700_000, true, "Episode 3", several = true), history.summary("a"))
        history.forget("a")
        assertEquals(null, history.summary("a"))
    }

    @Test fun showsPlayer() {
        val now = NowPlaying(
            video, info, Tracks(info.audio[0], Subtitles.Embedded(info.subtitles[0])), Phase.PLAYING,
            plan = plan, positionMs = 2_520_000, durationMs = 6_960_000,
        )
        compose.setContent { TorrentCastTheme { PlayerPage(now, tv.copy(now = now), null, TorrentCastActions()) {} } }
        screenshot("player")
    }

    @Test fun showsDetails() {
        val selection = Selection(video, info, plan, Tracks(info.audio[0]), resumeAtMs = 2_520_000)
        compose.setContent {
            TorrentCastTheme { androidx.compose.material3.Surface { SelectionDetails(selection, tv, null, TorrentCastActions()) } }
        }
        screenshot("details")
    }

    @Test fun showsFullDetailsWhenAsked() {
        val converted = Planner.plan(info, video.fileName, DeviceProfile(), atLeast = Mode.CONVERT)
        val now = NowPlaying(video, info, Tracks(info.audio[0]), Phase.PLAYING, plan = converted, durationMs = 6_960_000)
        val actions = TorrentCastActions(
            liveFigures = { LiveFigures(2.4, 8_200_000, Quality.FULL_HD) }, measureSimilarity = { 0.986 },
        )
        compose.setContent { TorrentCastTheme { PlayerPage(now, tv.copy(now = now), null, actions) {} } }
        val shows = { words: String, millis: Long ->
            runCatching {
                compose.waitUntil(millis) { compose.onAllNodesWithText(words, substring = true).fetchSemanticsNodes().isNotEmpty() }
            }.isSuccess
        }
        // A tap can go missing on a busy emulator, so do as a person would and tap again.
        for (attempt in 1..3) {
            compose.onNodeWithContentDescription("Details", useUnmergedTree = true).performScrollTo().performClick()
            if (shows("What you'll see", 10_000)) break
        }
        for (words in listOf("What you'll see", "98.6% like the original", "Living Room TV", "8.2 Mbps", "2.4 times")) {
            assertTrue("never showed “$words”", shows(words, 40_000))
        }
        instrumentation.waitForIdleSync()
        instrumentation.uiAutomation.takeScreenshot()?.let { picture ->
            File(context.getExternalFilesDir(null), "full-details.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test fun offersStreamSettings() {
        val film = info.copy(video = info.video!!.copy(codec = "hevc", profile = 2, width = 2378, height = 1080))
        val now = NowPlaying(
            video, film, Tracks(film.audio[0]), Phase.PLAYING, plan = Planner.plan(film, video.fileName, DeviceProfile()),
            durationMs = 6_960_000,
        )
        var applied: StreamSettings? = null
        compose.setContent {
            TorrentCastTheme { PlayerPage(now, tv.copy(now = now), null, TorrentCastActions(changeSettings = { applied = it })) {} }
        }
        compose.onNodeWithContentDescription("Stream settings").performScrollTo().performClick()
        compose.onNodeWithText("Automatic (H.264)").assertIsSelected()
        compose.onNodeWithText("720p").performScrollTo().performClick()
        compose.onNodeWithText("720p").assertIsSelected()
        compose.onNodeWithText("Keep H.265").performScrollTo().performClick()
        assertTrue(compose.onAllNodesWithText("720p").fetchSemanticsNodes().isEmpty())
        assertEquals(null, applied)
        compose.onNodeWithText("Apply and resume").performClick()
        compose.waitForIdle()
        assertEquals(StreamSettings(keepHevc = true), applied)
    }
}
