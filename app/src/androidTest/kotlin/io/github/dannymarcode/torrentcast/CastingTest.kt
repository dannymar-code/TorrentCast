package io.github.dannymarcode.torrentcast

import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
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
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentInfo
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.SequenceInputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URL
import java.security.MessageDigest
import java.util.Collections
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
        // Leave nothing downloaded for the next test to trip over.
        onMain { context.torrents.dismiss() }
        onMain { context.saves.cancel(context.saves.state.value) }
        assertNull(Downloads.delete(context, Downloads.list(context)))
        waitForTorrents("everything to be closed") { it.download == null && it.browsing == null }
        val end = System.currentTimeMillis() + 20_000
        while (File(context.filesDir, "torrents").listFiles().orEmpty().any { it.isDirectory } && System.currentTimeMillis() < end) {
            onMain { context.torrents.state.value.saved.forEach(context.torrents::delete) }
            Thread.sleep(500)
        }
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

    // ---- Torrents ----

    /**
     * Describes a folder as a torrent, and gives its hash. Done by hand because the torrent library's own way maps files
     * into memory, which takes over signals that Java needs. The app itself never makes torrents.
     */
    private fun describe(folder: File, pieceSize: Int): Pair<ByteArray, String> {
        val files = folder.walk().filter { it.isFile }.sortedBy { it.path }.toList()
        val hashes = ByteArrayOutputStream()
        SequenceInputStream(Collections.enumeration(files.map { it.inputStream() })).buffered(pieceSize).use { all ->
            while (true) {
                val piece = ByteArray(pieceSize)
                var size = 0
                while (size < pieceSize) {
                    val count = all.read(piece, size, pieceSize - size)
                    if (count < 0) break
                    size += count
                }
                if (size == 0) break
                hashes.write(MessageDigest.getInstance("SHA-1").digest(piece.copyOf(size)))
                if (size < pieceSize) break
            }
        }
        val info = ByteArrayOutputStream().apply {
            val text = { it: String -> it.toByteArray().let { bytes -> write("${bytes.size}:".toByteArray()); write(bytes) } }
            write("d5:filesl".toByteArray())
            for (file in files) {
                write("d6:lengthi${file.length()}e4:pathl".toByteArray())
                file.relativeTo(folder).path.split('/').forEach(text)
                write("ee".toByteArray())
            }
            write("e4:name".toByteArray())
            text(folder.name)
            write("12:piece lengthi${pieceSize}e6:pieces${hashes.size()}:".toByteArray())
            write(hashes.toByteArray())
            write("e".toByteArray())
        }.toByteArray()
        val hash = MessageDigest.getInstance("SHA-1").digest(info).joinToString("") { "%02x".format(it) }
        return "d4:info".toByteArray() + info + "e".toByteArray() to hash
    }

    /** How the sharing is going, for when a test fails. */
    private var sharing: () -> String = { "not sharing" }

    /** Shares some of the test videos from inside this app, and gives the magnet link to them. Nothing leaves the phone. */
    private fun share(bytesPerSecond: Int, vararg assets: String, use: (String) -> Unit) {
        val home = File(context.cacheDir, "shared/Harbour Nights").apply { deleteRecursively(); mkdirs() }
        for (asset in assets) {
            // "asset=name" shares it under another name.
            val name = asset.substringAfter('=')
            instrumentation.context.assets.open(asset.substringBefore('=')).use { input -> File(home, name).apply { parentFile!!.mkdirs() }.outputStream().use { input.copyTo(it) } }
        }
        File(home, "h264_ac3.srt").writeText("1\n00:00:01,000 --> 00:00:04,000\nHello from beside the film\n")
        val asked = ServerSocket(0).use { it.localPort }
        val seeder = SessionManager()
        val settings = SettingsPack().listenInterfaces("127.0.0.1:$asked")
        settings.setEnableDht(false)
        settings.setEnableLsd(false)
        seeder.start(SessionParams(settings).apply { setPosixDiskIO() })
        try {
            val (contents, hash) = describe(home, 128 * 1024)
            val info = TorrentInfo(contents)
            seeder.download(info, home.parentFile)
            var handle = seeder.find(info.infoHash())
            while (handle == null || !handle.status(true).isSeeding) {
                Thread.sleep(100)
                handle = seeder.find(info.infoHash())
            }
            handle.uploadLimit = bytesPerSecond
            // It takes another port if that one was snapped up in the meantime.
            val port = seeder.swig().listen_port()
            sharing = { "sharing on port $port, ${handle.status(true).numPeers()} connected" }
            use("magnet:?xt=urn:btih:$hash&dn=Harbour+Nights&x.pe=127.0.0.1:$port")
        } finally {
            sharing = { "not sharing" }
            seeder.stop()
        }
    }

    private fun waitForTorrents(what: String, condition: (TorrentsState) -> Boolean): TorrentsState {
        val end = System.currentTimeMillis() + 40_000
        while (true) {
            val state = context.torrents.state.value
            if (condition(state)) return state
            check(state.browsing?.problem == null) { "Failed waiting for $what: ${state.browsing?.problem}\n${player.recentActivity()}" }
            check(System.currentTimeMillis() < end) { "Gave up waiting for $what, ${sharing()}. State: $state\n${player.recentActivity()}" }
            Thread.sleep(100)
        }
    }

    private fun waitUntilCleared(id: String) {
        val data = File(context.filesDir, "torrents/$id/data")
        val end = System.currentTimeMillis() + 20_000
        while (data.exists()) {
            check(System.currentTimeMillis() < end) { "Still there: ${data.walk().toList()}" }
            Thread.sleep(100)
        }
    }

    private fun screenshot(name: String) {
        Thread.sleep(1000)
        instrumentation.uiAutomation.takeScreenshot()?.let { picture ->
            File(context.getExternalFilesDir(null), "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test fun castsFromAMagnetLinkWhileItDownloads() = share(1_500_000, "h264_ac3.mkv", "hevc_dts.mkv", "plain.mp4") { link ->
        val torrents = context.torrents
        val begun = System.currentTimeMillis()
        onMain { torrents.openText("Have a look at $link") }
        val found = waitForTorrents("the list of videos") { it.browsing?.videos != null }.browsing!!
        screenshot("torrent-files")
        assertEquals("Harbour Nights", found.title)
        assertEquals(listOf("h264_ac3.mkv", "hevc_dts.mkv", "plain.mp4"), found.videos!!.map { it.name })

        onMain { torrents.choose(found.videos!!.first()) }
        waitFor("the film to be checked") { it.selection?.info != null || it.selection?.error != null }
        val selection = player.state.value.selection!!
        assertNull(selection.error)
        screenshot("torrent-details")
        onMain { player.changeSelection(selection.tracks.copy(subtitles = selection.video.subtitles.single())) }
        onMain { player.playSelection(fromStart = true) }
        waitFor("the film to play") { it.now?.phase == Phase.PLAYING }
        assertNull(tv.problem)
        val download = waitForTorrents("download figures") { it.download != null }.download!!
        Log.i("TorrentCastTest", "magnet link to TV in ${System.currentTimeMillis() - begun} ms as ${mode()}, $download")
        assertEquals(Mode.REPACKAGE, mode())
        assertTrue(tv.subtitles!!, "Hello from beside the film" in tv.subtitles!!)
        screenshot("torrent-playing")

        onMain { player.seekTo(15_000) }
        waitFor("a jump") { tv.seeks == 1 && it.now?.phase == Phase.PLAYING }
        assertNull(tv.problem)
        waitForTorrents("the whole film") { it.download?.complete == true }

        onMain { player.stop() }
        val saved = waitForTorrents("the torrent to be listed") { it.saved.isNotEmpty() }.saved.single()
        assertEquals("Harbour Nights", saved.name)
        waitUntilCleared(saved.id)
        assertEquals("h264_ac3", torrents.state.value.watched[saved.id]!!.title)
        screenshot("torrent-saved")

        // Playing it again doesn't need the link.
        onMain { torrents.openSaved(saved) }
        waitForTorrents("the list again") { it.browsing?.videos != null }
        onMain { torrents.choose(found.videos!!.first()) }
        waitFor("the film to be checked again") { it.selection?.info != null || it.selection?.error != null }
        assertNull(player.state.value.selection!!.error)
        onMain {
            player.dismissSelection()
            torrents.delete(saved)
        }
        waitForTorrents("the torrent to be gone") { it.saved.isEmpty() }
        Log.i("TorrentCastTest", "activity:\n${player.recentActivity()}")
    }

    /** Half an hour long and shared slowly, so most of it is still missing the whole time. */
    @Test fun playsAndJumpsWithMostOfTheFilmStillToCome() = share(1_000_000, "long_hevc.mkv") { link ->
        onMain { context.torrents.openText(link) }
        // The only video there is, so there's nothing to choose.
        waitFor("the film to be checked") { it.selection?.info != null || it.selection?.error != null }
        assertNull(player.state.value.selection!!.error)
        onMain { player.playSelection(fromStart = true) }
        waitFor("the film to play") { it.now?.phase == Phase.PLAYING }
        assertNull(tv.problem)
        assertEquals(Mode.CONVERT, mode())
        val file = player.state.value.now!!.video
        val stream = context.torrents.source(file.uri)
        val atStart = stream.progress
        val begun = System.currentTimeMillis()
        onMain { player.seekTo(1_500_000) }
        waitFor("a jump into what isn't here yet") { tv.seeks == 1 && it.now?.phase == Phase.PLAYING }
        assertNull(tv.problem)
        Log.i("TorrentCastTest", "playing at %.0f%% of ${file.size / 1_000_000} MB, jumped in ${System.currentTimeMillis() - begun} ms, now %.0f%%".format(atStart * 100, stream.progress * 100))
        assertTrue("$atStart was already here", atStart < 0.5)
        assertTrue("${stream.progress} was here after the jump", stream.progress < 0.9)

        // Playing something else stops this one and forgets its download, but keeps it in the list.
        val id = file.torrentId!!
        play("plain.mp4")
        waitUntilCleared(id)
        assertEquals(listOf(id), context.torrents.state.value.saved.map { it.id })
        assertEquals(1_500_000L, context.torrents.state.value.watched[id]!!.positionMs)
        onMain { context.torrents.openSaved(context.torrents.state.value.saved.single()) }
        waitFor("the film to be checked again") { it.selection?.info != null || it.selection?.error != null }
        assertNull(player.state.value.selection!!.error)
        assertEquals("offers to carry on from there", 1_500_000L, player.state.value.selection!!.resumeAtMs)
        onMain { player.dismissSelection() }
        onMain { player.stop() }
    }

    /** What this app has put among the phone's videos. */
    private fun kept() = Library.videos(context).filter { it.folder == "TorrentCast" }

    private fun waitForSaves(what: String, condition: (List<Save>) -> Boolean) {
        val end = System.currentTimeMillis() + 60_000
        while (!condition(context.saves.state.value)) {
            check(context.saves.state.value.none { it.state == SaveState.FAILED }) { "Failed waiting for $what: ${context.saves.state.value}" }
            check(System.currentTimeMillis() < end) { "Gave up waiting for $what: ${context.saves.state.value}\n${player.recentActivity()}" }
            Thread.sleep(100)
        }
    }

    @Test fun downloadsAVideoToKeep() = share(1_500_000, "h264_ac3.mkv=Show.S01E01.mkv", "plain.mp4=Show.S01E02.mp4") { link ->
        val torrents = context.torrents
        val saves = context.saves
        onMain { torrents.openText(link) }
        val found = waitForTorrents("the list of videos") { it.browsing?.videos != null }.browsing!!
        onMain { torrents.choose(found.videos!![0]) }
        val video = player.state.value.selection!!.video
        Thread.sleep(500)
        screenshot("series-choice")
        onMain {
            saves.add(video)
            player.dismissSelection()
        }
        waitForSaves("some of it") { list -> list.single().progress > 0.15 }
        screenshot("series-saving")

        // Stopping and carrying on keeps what has arrived.
        onMain { saves.pause(saves.state.value) }
        val id = video.torrentId!!
        Thread.sleep(3000)
        assertNull("closed while paused", torrents.figures(video.uri).takeIf { it.peers > 0 })
        assertTrue("still there", File(context.filesDir, "torrents/$id/data").walk().any { it.isFile })
        val before = saves.state.value.single().progress
        onMain { saves.resume(saves.state.value) }
        waitForSaves("it to start again") { it.isEmpty() || it.single().state == SaveState.DOWNLOADING && it.single().peers > 0 }
        assertTrue("went on from $before", (saves.state.value.singleOrNull()?.progress ?: 1.0) >= before - 0.05)

        waitForSaves("all of it") { it.isEmpty() }
        waitUntilCleared(id)
        val file = kept().single()
        assertEquals("Show.S01E01.mkv", file.fileName)
        val original = instrumentation.context.assets.open("h264_ac3.mkv").use { it.readBytes() }
        assertTrue("the same file", original.contentEquals(context.contentResolver.openInputStream(file.uri)!!.use { it.readBytes() }))

        onMain { player.select(file) }
        waitFor("the kept file to be checked") { it.selection?.info != null || it.selection?.error != null }
        onMain { player.playSelection(fromStart = true) }
        waitFor("the kept file to play") { it.now?.phase == Phase.PLAYING }
        assertNull(tv.problem)
        onMain { player.stop() }
    }

    /** Turns the emulator's Wi-Fi off, which leaves it on its pretend mobile network. */
    @Test fun usesMobileDataOnlyWhenAllowed() = share(1_000_000, "h264_ac3.mkv=Show.S01E01.mkv", "plain.mp4=Show.S01E02.mp4") { link ->
        val torrents = context.torrents
        val waitForNetwork = { wifi: Boolean ->
            val end = System.currentTimeMillis() + 60_000
            while (torrents.onWifi != wifi) {
                check(System.currentTimeMillis() < end) { "Wi-Fi didn't go ${if (wifi) "on" else "off"}" }
                Thread.sleep(200)
            }
        }
        // The emulator's home screen likes to freeze and say so on top of everything. If this app did, the test would fail anyway.
        instrumentation.uiAutomation.executeShellCommand("settings put global hide_error_dialogs 1").close()
        instrumentation.uiAutomation.executeShellCommand("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS").close()
        try {
            instrumentation.uiAutomation.executeShellCommand("svc wifi disable").close()
            waitForNetwork(false)
            // Seeing what's inside is allowed.
            onMain { torrents.openText(link) }
            val videos = waitForTorrents("the list of videos") { it.browsing?.videos != null }.browsing!!.videos!!
            onMain { torrents.choose(videos[0]) }
            waitForTorrents("it to stop for Wi-Fi") { it.download?.needsWifi == true }
            screenshot("series-mobile")
            val video = player.state.value.selection!!.video
            onMain {
                context.saves.add(video)
                player.dismissSelection()
            }
            waitForSaves("it to stop for Wi-Fi") { it.single().needsWifi }
            Thread.sleep(3000)
            assertTrue("${context.saves.state.value}", context.saves.state.value.single().progress < 0.1)
            screenshot("series-mobilesave")

            tapOn("Use mobile data")
            screenshot("series-mobileask")
            assertTrue("asking isn't a yes", context.saves.state.value.single().needsWifi)
            tapOn("Use mobile data")
            waitForSaves("mobile data") { it.isEmpty() || it.single().message?.contains("mobile data") == true && it.single().progress > 0.2 }
            waitForSaves("all of it") { it.isEmpty() }
            assertEquals(listOf("Show.S01E01.mkv"), kept().map { it.fileName })

            // The next one has to ask for itself.
            onMain { context.saves.add(video.copy(uri = Uri.parse("torrent://${video.torrentId}/${videos[1].index}"), fileName = videos[1].name, size = videos[1].size)) }
            waitForSaves("the next to stop for Wi-Fi") { it.single().needsWifi }
            instrumentation.uiAutomation.executeShellCommand("svc wifi enable").close()
            waitForNetwork(true)
            waitForSaves("the next to go on by itself") { it.isEmpty() }
        } finally {
            instrumentation.uiAutomation.executeShellCommand("settings delete global hide_error_dialogs").close()
            instrumentation.uiAutomation.executeShellCommand("svc wifi enable").close()
            waitForNetwork(true)
        }
    }

    @Test fun downloadsWaitForWhatIsBeingWatched() = share(1_500_000, "long_hevc.mkv=Show.S01E01.mkv", "plain.mp4=Show.S01E02.mp4") { link ->
        val torrents = context.torrents
        onMain { torrents.openText(link) }
        val videos = waitForTorrents("the list of videos") { it.browsing?.videos != null }.browsing!!.videos!!
        onMain { torrents.choose(videos[0]) }
        waitFor("the film to be checked") { it.selection?.info != null || it.selection?.error != null }
        val first = player.state.value.selection!!.video
        onMain { player.playSelection(fromStart = true) }
        waitFor("the film to play") { it.now?.phase == Phase.PLAYING }
        val second = first.copy(uri = Uri.parse("torrent://${first.torrentId}/${videos[1].index}"), fileName = videos[1].name, size = videos[1].size)
        onMain { context.saves.add(second) }
        waitForSaves("it to give way") { it.single().message?.contains("watching") == true }
        val stream = torrents.source(first.uri, first = false)
        val before = stream.progress
        Thread.sleep(6000)
        assertTrue("what is being watched went on arriving", stream.progress > before)
        assertTrue("the other waited", context.saves.state.value.single().progress < 0.7)
        onMain { player.stop() }
        waitForSaves("its turn") { it.isEmpty() }
        assertEquals(listOf("Show.S01E02.mp4"), kept().map { it.fileName })
    }

    private fun original(asset: String) = instrumentation.context.assets.open(asset).use { it.readBytes() }

    private fun saved(file: Downloaded) = context.contentResolver.openInputStream(file.uri)!!.use { it.readBytes() }

    @Test fun downloadsAnyKindOfFile() {
        val songs = (1..9).map { "song.mp3=CD 1/0$it Song.mp3" } + (1..9).map { "song.flac=CD 2/0$it Song.flac" }
        val others = arrayOf("picture.jpg=cover.jpg", "picture.jpg=notes.pdf", "picture.jpg=README", "picture.jpg=player.apk", "picture.jpg=odd.xyz")
        share(3_000_000, *songs.toTypedArray(), *others) { link ->
            val torrents = context.torrents
            onMain { torrents.openText(link) }
            val found = waitForTorrents("the list of files") { it.browsing?.files?.isNotEmpty() == true }.browsing!!
            assertTrue("straight to the files, as there are no videos", found.picking)
            assertEquals(24, found.files.size)
            Thread.sleep(1500)
            screenshot("series-files")
            tapOn("Everything except programs")
            assertEquals(23, torrents.state.value.browsing!!.picked.size)
            tapOn("odd.xyz")
            assertEquals(22, torrents.state.value.browsing!!.picked.size)
            screenshot("series-filesticked")
            tapWhatStartsWith("Download 22 files")
            assertNull(torrents.state.value.browsing)
            waitForSaves("some of it") { list -> list.isEmpty() || list.any { it.isDone } }
            screenshot("series-filessaving")
            val begun = System.currentTimeMillis()
            waitForSaves("all of it") { it.isEmpty() }
            Log.i("TorrentCastTest", "the rest of 22 files took ${System.currentTimeMillis() - begun} ms")

            val files = Downloads.list(context)
            assertEquals(files.toString(), 22, files.size)
            val byName = files.associateBy { "${it.folder}/${it.fileName}" }
            val song = byName.getValue("Harbour Nights/CD 1/03 Song.mp3")
            assertTrue("$song", "/audio/" in song.uri.toString())
            assertTrue(original("song.mp3").contentEquals(saved(song)))
            assertTrue(original("song.flac").contentEquals(saved(byName.getValue("Harbour Nights/CD 2/09 Song.flac"))))
            for (name in listOf("cover.jpg", "notes.pdf", "README")) {
                assertTrue(name, original("picture.jpg").contentEquals(saved(byName.getValue("Harbour Nights/$name"))))
            }
            val subtitles = files.single { it.fileName == "h264_ac3.srt" }
            assertTrue("Hello from beside" in String(saved(subtitles)))
            assertEquals("application/pdf", Downloads.openIntent(context, byName.getValue("Harbour Nights/notes.pdf")).type)
            assertEquals("audio/*", Downloads.shareIntent(context, files.filter { it.fileName.endsWith("Song.mp3") || it.fileName.endsWith(".flac") })
                .getParcelableExtra<android.content.Intent>(android.content.Intent.EXTRA_INTENT)!!.type)
            waitUntilCleared(torrents.state.value.saved.single().id)
            assertTrue(torrents.state.value.saved.single().id in torrents.state.value.withoutVideos)

            // On the screen, tapped as a person would.
            Thread.sleep(1500)
            screenshot("series-downloads")
            tapOn("Harbour Nights")
            screenshot("series-album")
            tapOn("Options for 01 Song.mp3")
            screenshot("series-menu")
            tapOn("Delete")
            screenshot("series-delete")
            tapOn("Delete")
            waitForDownloads(21)
            tapOn("Options for Harbour Nights")
            tapOn("Delete all")
            tapOn("Delete")
            // The subtitles went with the videos, on their own.
            waitForDownloads(if (Build.VERSION.SDK_INT >= 30) 1 else 0)
        }
    }

    private fun waitForDownloads(count: Int) {
        val end = System.currentTimeMillis() + 15_000
        while (Downloads.list(context).size != count) {
            check(System.currentTimeMillis() < end) { "Not $count but ${Downloads.list(context)}" }
            Thread.sleep(200)
        }
        Thread.sleep(1500)
    }

    @Test fun downloadsOtherFilesBesideAVideoAndWarnsAboutPrograms() =
        share(2_000_000, "plain.mp4=Film.mp4", "song.mp3=Extras/Theme.mp3", "picture.jpg=setup.exe") { link ->
            val torrents = context.torrents
            onMain { torrents.openText(link) }
            // A single video is opened by itself.
            waitFor("the film to be checked") { it.selection?.info != null || it.selection?.error != null }
            Thread.sleep(1000)
            screenshot("series-otherfiles")
            tapOn("Choose files to download")
            val found = waitForTorrents("the files") { it.browsing?.files?.isNotEmpty() == true }.browsing!!
            assertTrue(found.picking)
            assertNull(player.state.value.selection)
            assertEquals(listOf("Film.mp4", "h264_ac3.srt", "setup.exe", "Theme.mp3"), found.files.map { it.name })
            onMain { torrents.pick(found.files.mapTo(HashSet()) { it.index }, true) }
            Thread.sleep(500)
            tapWhatStartsWith("Download 4 files")
            waitForSaves("all of it") { it.isEmpty() }
            assertEquals(setOf("Film.mp4", "h264_ac3.srt", "setup.exe", "Theme.mp3"), Downloads.list(context).map { it.fileName }.toSet())
            assertEquals(listOf("Film.mp4"), kept().map { it.fileName })
            Thread.sleep(1500)
            screenshot("series-mixed")
            tapOn("Harbour Nights")
            tapOn("setup.exe")
            screenshot("series-warning")
            tapOn("Leave it")
            tapOn("Film")
            waitFor("the downloaded film to be checked") { it.selection?.info != null || it.selection?.error != null }
            assertNull(player.state.value.selection!!.error)
            onMain { player.dismissSelection() }
        }

    @Test fun pausesAndCancelsSeveralFilesTogether() {
        val songs = (1..20).map { "song.flac=0$it Song.flac" }.toTypedArray()
        share(400_000, *songs) { link ->
            val torrents = context.torrents
            val saves = context.saves
            onMain { torrents.openText(link) }
            val found = waitForTorrents("the list of files") { it.browsing?.files?.isNotEmpty() == true }.browsing!!
            onMain {
                torrents.pick(found.files.mapTo(HashSet()) { it.index }, true)
                saves.add(torrents.picked())
                torrents.dismiss()
            }
            waitForSaves("a few") { list -> list.count { it.isDone } >= 2 }
            onMain { saves.pause(saves.state.value) }
            Thread.sleep(2500)
            val done = saves.state.value.count { it.isDone }
            assertTrue("${saves.state.value}", saves.state.value.all { it.isDone || it.state == SaveState.PAUSED })
            assertEquals(21, saves.state.value.size)
            screenshot("series-paused")

            // As after closing the app.
            val again = SaveList(context).state.value
            assertEquals(saves.state.value.map { Triple(it.uri, it.state, it.folder) }, again.map { Triple(it.uri, it.state, it.folder) })

            onMain { saves.resume(saves.state.value) }
            waitForSaves("one more") { list -> list.count { it.isDone } > done }
            onMain { saves.cancel(saves.state.value) }
            assertTrue(saves.state.value.isEmpty())
            Log.i("TorrentCastTest", player.recentActivity().lines().filter { "kept" in it || "keeping" in it }.joinToString("\n"))
            Thread.sleep(2000)
            val kept = Downloads.list(context).size
            assertTrue("$kept were kept", kept in done + 1..15)
        }
    }

    @Test fun understandsDownloadsFromOlderVersions() {
        val store = context.getSharedPreferences("saves", android.content.Context.MODE_PRIVATE)
        val before = store.getString("list", null)
        try {
            store.edit().putString("list", """[{"uri":"torrent://abc/3","fileName":"Show.mkv","title":"Show","size":1000,"paused":true,"progress":0.5}]""").commit()
            assertEquals(Save(Uri.parse("torrent://abc/3"), "Show.mkv", 1000, SaveState.PAUSED, progress = 0.5), SaveList(context).state.value.single())
        } finally {
            store.edit().putString("list", before).commit()
        }
        assertEquals("a_b/CD 1", Downloads.clean("a:b/ CD 1./../."))
    }

    private fun everythingIn(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> =
        listOf(node) + (0 until node.childCount).mapNotNull(node::getChild).flatMap(::everythingIn)

    /** Presses whatever says exactly this, in whichever window is in front. */
    private fun tapOn(text: String) = tapWhere(text) { it.text?.toString() == text || it.contentDescription?.toString() == text }

    private fun tapWhatStartsWith(text: String) = tapWhere(text) { it.text?.startsWith(text) == true }

    private fun tapWhere(text: String, matches: (AccessibilityNodeInfo) -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (true) {
            // Every match, as a title or another window's copy may say the same without being a button.
            val node = instrumentation.uiAutomation.rootInActiveWindow?.let(::everythingIn)?.filter(matches)
                ?.mapNotNull { found -> generateSequence(found) { it.parent }.take(3).firstOrNull { it.isClickable } }?.firstOrNull()
            if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return Thread.sleep(1500)
            // Android can go on handing out how things looked before.
            if (Build.VERSION.SDK_INT >= 34) instrumentation.uiAutomation.clearCache()
            check(System.currentTimeMillis() < end) {
                "Nothing on screen says $text, only " +
                    instrumentation.uiAutomation.rootInActiveWindow?.let(::everythingIn)?.mapNotNull { it.text ?: it.contentDescription }
            }
            Thread.sleep(300)
        }
    }

    private fun onScreen(command: String) {
        instrumentation.uiAutomation.executeShellCommand("input $command").close()
        Thread.sleep(1500)
    }

    @Test fun keepsTrackOfASeriesAndCarriesOnWhenTappedAway() =
        share(700_000, "plain.mp4=Show.S01E01.mp4", "plain.mp4=Show.S01E02.mp4", "h264_ac3.mkv=Show.S01E03.mkv") { link ->
            val torrents = context.torrents
            onMain { torrents.openText(link) }
            val found = waitForTorrents("the list of videos") { it.browsing?.videos != null }.browsing!!
            assertEquals(listOf("Episode 1", "Episode 2", "Episode 3"), found.videos!!.map { found.labels[it.index] })
            assertNull(found.next)

            onMain { torrents.choose(found.videos!![0]) }
            Thread.sleep(1500)
            assertTrue("a sheet in front", !torrents.state.value.tucked && player.state.value.selection != null)
            onScreen("tap 500 250")
            assertTrue("tapping outside moves it away", torrents.state.value.tucked)
            screenshot("series-tucked")
            waitFor("it to carry on by itself") { it.selection?.info != null }
            onMain { torrents.untuck() }
            onMain { player.playSelection(fromStart = true) }
            waitFor("the first episode to play") { it.now?.phase == Phase.PLAYING }
            onScreen("keyevent BACK")
            screenshot("series-playing")

            onMain {
                player.progress(tv.media!!.url, 11_500)
                player.status(tv.media!!.url, TvStatus.FINISHED)
            }
            assertNull(player.state.value.now)
            val saved = waitForTorrents("the list") { it.saved.isNotEmpty() }.saved.single()
            val watched = torrents.state.value.watched[saved.id]!!
            assertEquals(listOf("Episode 1", true, "Episode 2"), listOf(watched.title, watched.finished, watched.next))
            screenshot("series-next")

            onMain { torrents.openSaved(saved) }
            val again = waitForTorrents("the episodes again") { it.browsing?.videos != null }.browsing!!
            val (first, second, third) = again.videos!!
            assertTrue(again.seen[first.index]!!.finished)
            assertEquals(second.index, again.next)
            screenshot("series-list")
            onMain { torrents.mark(second, true) }
            assertEquals(third.index, torrents.state.value.browsing!!.next)
            onMain { torrents.mark(second, false) }
            assertEquals(second.index, torrents.state.value.browsing!!.next)
            onMain { torrents.dismiss() }
        }

    @Test fun explainsWhatIsWrongWithALink() {
        onMain { context.torrents.openText("https://example.com/film") }
        assertTrue("magnet" in context.torrents.state.value.browsing!!.problem!!)
        onMain { context.torrents.dismiss() }
        assertNull(context.torrents.state.value.browsing)
    }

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
