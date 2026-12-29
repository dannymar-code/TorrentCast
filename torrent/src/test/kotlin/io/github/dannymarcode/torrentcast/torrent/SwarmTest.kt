package io.github.dannymarcode.torrentcast.torrent

import io.github.dannymarcode.torrentcast.core.ActivityLog
import io.github.dannymarcode.torrentcast.core.DeviceProfile
import io.github.dannymarcode.torrentcast.core.HlsSession
import io.github.dannymarcode.torrentcast.core.MediaException
import io.github.dannymarcode.torrentcast.core.MediaServer
import io.github.dannymarcode.torrentcast.core.Planner
import io.github.dannymarcode.torrentcast.core.Tools
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.swig.settings_pack
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.io.SequenceInputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.security.MessageDigest
import java.util.Collections
import kotlin.random.Random

/**
 * The real torrent client downloading from a second one on this same machine. Nothing here
 * touches the internet.
 */
class SwarmTest {
    private val work = File.createTempFile("swarm", "").apply { delete(); mkdirs() }
    private val shared = File(work, "shared/Night Harbour").apply { mkdirs() }
    private val seeder = SessionManager()
    private val log = ActivityLog()
    private val engines = mutableListOf<TorrentEngine>()

    init {
        // Native mistakes tend to show up only when Java tidies up at a bad moment, so CI also runs this with lots of that.
        if (System.getenv("TORRENTCAST_STRESS") != null) kotlin.concurrent.thread(isDaemon = true) {
            while (true) {
                System.gc()
                Thread.sleep(30)
            }
        }
    }

    @Before fun nativePresent() = assumeTrue(
        "needs the torrent client's native part",
        System.getProperty("java.library.path").split(':').any { File(it, "libtorrent4j.so").exists() },
    )

    @After fun tidy() {
        println(log)
        engines.forEach { it.close() }
        seeder.stop()
        work.deleteRecursively()
    }

    private fun stayHome(settings: SettingsPack, port: Int = 0) {
        settings.listenInterfaces("127.0.0.1:$port")
        settings.setEnableDht(false)
        settings.setEnableLsd(false)
        settings.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false)
        settings.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false)
    }

    private fun engine(name: String = "phone") = TorrentEngine(File(work, name), log, { stayHome(it) }).also { engines += it }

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

    /** Shares the folder and gives the link to it. */
    private fun share(bytesPerSecond: Int, pieceSize: Int = 256 * 1024): Pair<String, ByteArray> {
        val (contents, hash) = describe(shared, pieceSize)
        val port = ServerSocket(0).use { it.localPort }
        seeder.start(SessionParams(SettingsPack().also { stayHome(it, port) }).apply { setPosixDiskIO() })
        val info = TorrentInfo(contents)
        seeder.download(info, shared.parentFile)
        val handle = generateSequence { Thread.sleep(50); seeder.find(info.infoHash()) }.first { it != null }
        handle!!.uploadLimit = bytesPerSecond
        waitFor("seeding") { handle.status(true).isSeeding }
        return "magnet:?xt=urn:btih:$hash&dn=Night+Harbour&x.pe=127.0.0.1:$port" to contents
    }

    private fun waitFor(what: String, seconds: Int = 30, condition: () -> Boolean) {
        val until = System.nanoTime() + seconds * 1_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < until) { "gave up waiting for $what\n$log" }
            Thread.sleep(50)
        }
    }

    private fun Streamer.StreamedFile.bytes(position: Long, length: Int): ByteArray = open().use { reader ->
        val result = ByteArray(length)
        val some = ByteArray(64 * 1024)
        var done = 0
        while (done < length) {
            val count = reader.read(position + done, some, minOf(some.size, length - done))
            some.copyInto(result, done, 0, count)
            done += count
        }
        result
    }

    private fun original(file: File, position: Long, length: Int) =
        RandomAccessFile(file, "r").use { it.seek(position); ByteArray(length).also(it::readFully) }

    private fun makeFiles(): File {
        File(shared, "about.txt").writeText("hello")
        File(shared, "Night Harbour.srt").writeText("1\n00:00:01,000 --> 00:00:02,000\nHello\n".repeat(50))
        File(shared, "extras").mkdirs()
        File(shared, "extras/bonus.mkv").writeBytes(Random(2).nextBytes(9_000_001))
        return File(shared, "Night Harbour.mkv").apply { writeBytes(Random(1).nextBytes(80_000_123)) }
    }

    @Test fun `streams from a magnet link while it downloads`() {
        val original = makeFiles()
        val (link, _) = share(bytesPerSecond = 16_000_000)
        val torrent = engine().openLink(link)
        assertEquals("Night Harbour", torrent.name)
        waitFor("the list of files") { torrent.files != null }
        assertEquals(setOf("about.txt", "Night Harbour.srt", "Night Harbour.mkv", "bonus.mkv"), torrent.files!!.map { it.name }.toSet())
        val video = torrent.files!!.filter { it.isVideo }.maxBy { it.size }
        assertEquals("Night Harbour.mkv", video.name)

        val stream = torrent.stream(video)
        assertEquals(original.length(), stream.size)
        assertArrayEquals(original(original, 0, 300_000), stream.bytes(0, 300_000))
        println("beginning after %.0f%%".format(stream.progress * 100))
        assertTrue("the beginning came first: ${stream.progress}", stream.progress < 0.5)
        assertArrayEquals(original(original, original.length() - 5000, 5000), stream.bytes(original.length() - 5000, 5000))
        assertTrue("the end came early too: ${stream.progress}", stream.progress < 0.6)

        val subtitles = torrent.stream(torrent.files!!.single { it.isSubtitle }, main = false)
        assertArrayEquals(File(shared, "Night Harbour.srt").readBytes(), subtitles.bytes(0, subtitles.size.toInt()))

        waitFor("speed") { torrent.figures().rate > 0 }
        assertEquals(1, torrent.figures().peers)

        waitFor("the whole film") { stream.isComplete }
        assertArrayEquals(original(original, 40_000_000, 3_000_000), stream.bytes(40_000_000, 3_000_000))
        assertFalse("a film that wasn't chosen is left alone", File(work, "phone").walk().any { it.name == "bonus.mkv" && it.length() > 1_000_000 })
    }

    @Test fun `starts quickly and arrives in order`() {
        makeFiles()
        val (link, _) = share(bytesPerSecond = 8_000_000)
        val begun = System.nanoTime()
        val seconds = { (System.nanoTime() - begun) / 1e9 }
        val torrent = engine().openLink(link)
        waitFor("the list of files") { torrent.files != null }
        println("files known after %.1f s".format(seconds()))
        // Someone takes a moment to choose.
        Thread.sleep(2000)
        val stream = torrent.stream(torrent.files!!.single { it.name == "Night Harbour.mkv" })
        stream.bytes(0, 100_000)
        val first = seconds()
        println("first bytes after %.1f s".format(first))
        var worst = 0.0
        while (!stream.isComplete) {
            val here = stream.progress
            val unbroken = stream.readyFrom(0).toDouble() / stream.size
            println("%.1f s: %.0f%% here, %.0f%% without a gap, %.1f MB/s".format(seconds(), here * 100, unbroken * 100, torrent.figures().rate / 1e6))
            if (here < 0.95) worst = maxOf(worst, here - unbroken)
            check(seconds() < 60) { "far too slow" }
            Thread.sleep(500)
        }
        println("all here after %.1f s, at worst %.0f%% out of order".format(seconds(), worst * 100))
        assertTrue("first bytes took $first s", first < 12)
        assertTrue("$worst was out of order", worst < 0.25)
    }

    @Test fun `a jump is served before what lies between`() {
        val original = makeFiles()
        val (link, _) = share(bytesPerSecond = 6_000_000)
        val torrent = engine().openLink(link)
        waitFor("the list of files") { torrent.files != null }
        val stream = torrent.stream(torrent.files!!.single { it.name == "Night Harbour.mkv" })
        stream.bytes(0, 1_000_000)
        val begun = System.nanoTime()
        assertArrayEquals(original(original, 60_000_000, 2_000_000), stream.bytes(60_000_000, 2_000_000))
        val took = (System.nanoTime() - begun) / 1e9
        println("jump took %.1f s at %.0f%%".format(took, stream.progress * 100))
        assertTrue("jumped with ${stream.progress} here", stream.progress < 0.5)
        waitFor("carrying on from there") { stream.readyFrom(60_000_000) > 8_000_000 }
        assertTrue("the part jumped over waits", stream.readyFrom(0) < 45_000_000)
        waitFor("the rest") { stream.isComplete }
    }

    @Test fun `forgets the download when closed but can still open it again`() {
        val original = makeFiles()
        val (link, contents) = share(bytesPerSecond = 20_000_000)
        val first = engine()
        val torrent = first.openLink(link)
        waitFor("the list of files") { torrent.files != null }
        val stream = torrent.stream(torrent.files!!.single { it.name == "Night Harbour.mkv" })
        stream.bytes(0, 5_000_000)
        val data = File(work, "phone/${torrent.id}/data")
        assertTrue(data.walk().any { it.isFile })
        val waiting = kotlin.concurrent.thread { runCatching { stream.bytes(79_000_000, 1000) } }
        first.close(torrent.id)
        waiting.join(3000)
        assertFalse("closing lets go of readers", waiting.isAlive)
        assertFalse("nothing downloaded is kept", data.exists())
        assertEquals("Night Harbour", first.saved().single().name)
        first.close()

        // As if the app had been ended while playing.
        data.mkdirs()
        File(data, "leftover.mkv").writeBytes(ByteArray(1000))
        val second = engine()
        assertFalse("leftovers are cleared", data.exists())
        val again = second.openSaved(second.saved().single().id)
        assertEquals("known without asking anyone", 4, again.files?.size)
        val resumed = again.stream(again.files!!.single { it.name == "Night Harbour.mkv" })
        assertTrue("starts from nothing: ${resumed.progress}", resumed.progress < 0.1)
        resumed.prepareFor(50_000_000)
        assertArrayEquals(original(original, 50_000_000, 1_000_000), resumed.bytes(50_000_000, 1_000_000))
        assertTrue("only from there on: ${resumed.progress}", resumed.progress < 0.6)
        assertEquals("a torrent file for the same thing is recognised", again.id, second.openFile(contents).id)
        second.delete(again.id)
        assertEquals(emptyList<SavedTorrent>(), second.saved())
        assertFalse(File(work, "phone/${again.id}").exists())
    }

    @Test fun `opens again straight after being closed`() {
        val original = makeFiles()
        val (link, _) = share(bytesPerSecond = 40_000_000)
        val engine = engine()
        val id = engine.openLink(link).id
        for (untilComplete in listOf(false, true, false)) {
            val torrent = engine.openSaved(id)
            waitFor("the list of files") { torrent.files != null }
            val stream = torrent.stream(torrent.files!!.single { it.name == "Night Harbour.mkv" })
            waitFor("the download to begin again", 25) { stream.readyFrom(0) > 2_000_000 }
            if (untilComplete) waitFor("all of it") { stream.isComplete }
            assertArrayEquals(original(original, 0, 1_000_000), stream.bytes(0, 1_000_000))
            engine.close(id)
        }
    }

    @Test fun `keeps a download that is still wanted, even if the app is ended`() {
        val original = makeFiles()
        val (link, _) = share(bytesPerSecond = 20_000_000)
        var wanted = true
        fun engine() = TorrentEngine(File(work, "phone"), log, { stayHome(it) }, { wanted }).also { engines += it }
        val first = engine()
        val torrent = first.openLink(link)
        waitFor("the list of files") { torrent.files != null }
        val stream = torrent.stream(torrent.files!!.single { it.name == "Night Harbour.mkv" })
        stream.bytes(0, 20_000_000)
        first.close(torrent.id)
        val again = first.openSaved(torrent.id)
        val resumed = again.stream(again.files!!.single { it.name == "Night Harbour.mkv" })
        assertTrue("${resumed.readyFrom(0)} bytes kept", resumed.readyFrom(0) >= 20_000_000)
        first.close()

        val second = engine()
        val later = second.openSaved(torrent.id)
        val after = later.stream(later.files!!.single { it.name == "Night Harbour.mkv" })
        assertTrue("${after.readyFrom(0)} bytes kept", after.readyFrom(0) >= 20_000_000)
        assertArrayEquals(original(original, 10_000_000, 1_000_000), after.bytes(10_000_000, 1_000_000))
        second.hold(torrent.id, true)
        Thread.sleep(1500)
        val held = after.progress
        Thread.sleep(1500)
        assertEquals("waits when told to", held, after.progress, 0.02)
        second.hold(torrent.id, false)
        waitFor("all of it") { after.isComplete }
        wanted = false
        second.close(torrent.id)
        assertFalse(File(work, "phone/${torrent.id}/data").exists())
    }

    @Test fun `gets more soon after everything asked for has arrived`() {
        val originals = (1..5).map { n -> File(shared, "$n.mp3").apply { writeBytes(Random(n).nextBytes(100_000)) } }
        val (link, _) = share(bytesPerSecond = 20_000_000, pieceSize = 64 * 1024)
        val torrent = engine().openLink(link)
        waitFor("the list of files") { torrent.files != null }
        TorrentFile.inOrder(torrent.files!!).forEachIndexed { n, file ->
            // Whoever shares it often hangs up when there is nothing more to send, as when someone takes their time choosing.
            Thread.sleep(700L * n)
            val alone = torrent.figures().peers == 0
            val begun = System.nanoTime()
            assertArrayEquals(originals[n].readBytes(), torrent.stream(file).let { it.bytes(0, it.size.toInt()) })
            val took = (System.nanoTime() - begun) / 1e9
            println("more took %.1f s%s".format(took, if (alone) " after they hung up" else ""))
            assertTrue("$took s", took < 7)
        }
    }

    @Test fun `can want a file while a piece it shares with another has half arrived`() {
        val originals = (1..12).map { n -> File(shared, "%02d.txt".format(n)).apply { writeBytes(Random(n).nextBytes(200_000)) } }
        val (link, _) = share(bytesPerSecond = 400_000, pieceSize = 1024 * 1024)
        val torrent = engine().openLink(link)
        waitFor("the list of files") { torrent.files != null }
        kotlin.concurrent.thread(isDaemon = true) { while (true) { Thread.sleep(1500); runCatching { val st = torrent.handle.status(true); val sd = seeder.swig().get_torrents().first().status(); println("DBG ${torrent.problem} err=${st.errorCode().message} state=${st.state()} flags=${st.flags().to_int()} fin=${st.isFinished} peers=${st.numPeers()} wantedDone=${st.totalWantedDone()}/${st.totalWanted()} seederpeers=${sd.num_peers} last=$log") }.onFailure { println("DBG $it") } } }
        val streams = TorrentFile.inOrder(torrent.files!!).map { file -> torrent.stream(file).also { Thread.sleep(400) } }
        streams.zip(originals).forEach { (stream, original) ->
            assertArrayEquals(original.name, original.readBytes(), stream.bytes(0, stream.size.toInt()))
        }
    }

    @Test fun `finishes files one after another when it is slow`() {
        for (n in 1..8) File(shared, "$n.flac").writeBytes(Random(n).nextBytes(700_000 + n))
        val (link, _) = share(bytesPerSecond = 500_000, pieceSize = 128 * 1024)
        val torrent = engine().openLink(link)
        waitFor("the list of files") { torrent.files != null }
        val files = TorrentFile.inOrder(torrent.files!!)
        val stream = torrent.stream(files[0])
        torrent.queue(files.drop(1))
        waitFor("the first") { stream.isComplete }
        val others = files.drop(1).map { torrent.stream(it, main = false).progress }
        println("the others took ${others.map { "%.2f".format(it) }}")
        assertTrue("$others", others.average() < 0.6)
        waitFor("the rest") { files.all { torrent.stream(it, main = false).isComplete } }
    }

    @Test fun `fetches many small files without pausing between them`() {
        val originals = (1..60).associate { n ->
            val file = File(shared, "Disc ${n % 3}/$n.mp3").apply { parentFile.mkdirs() }
            file.writeBytes(Random(n).nextBytes(150_000 + n))
            file.name to file
        }
        val (link, _) = share(bytesPerSecond = 20_000_000, pieceSize = 64 * 1024)
        val torrent = engine().openLink(link)
        waitFor("the list of files") { torrent.files != null }
        val files = TorrentFile.inOrder(torrent.files!!)
        kotlin.concurrent.thread(isDaemon = true) { while (true) { Thread.sleep(1500); runCatching { val st = torrent.handle.status(true); val sd = seeder.swig().get_torrents().first().status(); println("DBG ${torrent.problem} err=${st.errorCode().message} state=${st.state()} flags=${st.flags().to_int()} fin=${st.isFinished} peers=${st.numPeers()} wantedDone=${st.totalWantedDone()}/${st.totalWanted()} seederpeers=${sd.num_peers} last=$log") }.onFailure { println("DBG $it") } } }
        val begun = System.nanoTime()
        files.forEachIndexed { n, file ->
            val stream = torrent.stream(file)
            torrent.queue(files.drop(n + 1).take(40))
            assertArrayEquals(file.name, originals.getValue(file.name).readBytes(), stream.bytes(0, stream.size.toInt()))
        }
        val took = (System.nanoTime() - begun) / 1e9
        println("60 files took %.1f s".format(took))
        assertTrue("$took s for 9 MB", took < 12)
    }

    @Test fun `pauses away from Wi-Fi and says when a link is bad`() {
        makeFiles()
        val (link, contents) = share(bytesPerSecond = 3_000_000)
        val engine = engine()
        assertThrows(MediaException::class.java) { engine.openLink("magnet:?xt=urn:btih:zzz") }
        assertThrows(MediaException::class.java) { engine.openFile("not a torrent".toByteArray()) }
        engine.allowDownloading(false)
        engine.openFile(contents).let { known ->
            val stream = known.stream(known.files!!.single { it.name == "Night Harbour.mkv" })
            Thread.sleep(1000)
            assertEquals(0.0, stream.progress, 0.0)
            engine.close(known.id)
            File(work, "phone/${known.id}").deleteRecursively()
        }

        // Only finding out what is inside goes ahead.
        val torrent = engine.openLink(link)
        waitFor("the list of files") { torrent.files != null }
        val stream = torrent.stream(torrent.files!!.single { it.name == "Night Harbour.mkv" })
        Thread.sleep(2000)
        val before = stream.progress
        assertTrue("$before got through", before < 0.05)
        engine.makeException(torrent.id, true)
        waitFor("the one that was let through") { stream.progress > before + 0.02 }
        engine.makeException(torrent.id, false)
        Thread.sleep(1500)
        val stopped = stream.progress
        Thread.sleep(1500)
        assertEquals("stops again", stopped, stream.progress, 0.02)
        engine.networkChanged()
        engine.allowDownloading(true)
        assertEquals(torrent.id, engine.openLink(link).id)
        waitFor("the download") { stream.progress > stopped + 0.05 }
        engine.close(torrent.id)
        engine.openLink(link).let { again ->
            waitFor("files") { again.files != null }
            val video = again.stream(again.files!!.single { it.name == "Night Harbour.mkv" })
            waitFor("the download") { video.progress > 0 }
        }
    }

    /** A film that is still arriving goes all the way to what a Chromecast would fetch. */
    @Test fun `converts for the TV while it downloads`() {
        val ffmpeg = System.getenv("TORRENTCAST_FFMPEG").orEmpty()
        val probe = System.getenv("TORRENTCAST_PROBE").orEmpty()
        assumeTrue(ffmpeg.isNotEmpty() && probe.isNotEmpty())
        val film = File(shared, "film.mkv")
        val made = ProcessBuilder(
            ffmpeg, "-y", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc2=s=1280x720:r=24:d=120", "-f", "lavfi", "-i", "sine=duration=120",
            "-vf", "noise=alls=20:allf=t", "-c:v", "libx264", "-preset", "ultrafast", "-b:v", "4M", "-g", "48", "-c:a", "ac3", "-ac", "6", film.path,
        ).inheritIO().start().waitFor()
        assertEquals(0, made)
        println("film is ${film.length() / 1_000_000} MB")
        val (link, _) = share(bytesPerSecond = 2_000_000)
        val torrent = engine().openLink(link)
        waitFor("the list of files") { torrent.files != null }
        val stream = torrent.stream(torrent.files!!.single())

        val tools = Tools(ffmpeg, probe)
        MediaServer().use { server ->
            val entry = server.publish(stream)
            val begun = System.nanoTime()
            val plan = Planner.plan(tools.probe(entry.sourceUrl()), "film.mkv", DeviceProfile())
            val known = (System.nanoTime() - begun) / 1e9
            println("known after %.1f s and %.0f%%".format(known, stream.progress * 100))
            assertTrue("it took $known s to look inside", known < 20)
            val session = HlsSession(plan, tools, File(work, "hls"), log, sourceUrl = entry::sourceUrl)
            try {
                entry.serveSession(session)
                session.prepare(0)
                println("ready to play after %.1f s and %.0f%%".format((System.nanoTime() - begun) / 1e9, stream.progress * 100))
                assertTrue("only needs the beginning: ${stream.progress}", stream.progress < 0.6)
                val last = plan.segments.lastIndex
                for (n in listOf(0, 1, last - 1, last, 2, 3)) {
                    val connection = URI(entry.playlistUrl("127.0.0.1").replace("index.m3u8", "$n.ts")).toURL().openConnection() as HttpURLConnection
                    assertEquals("part $n: ${session.lastError}", 200, connection.responseCode)
                    val size = connection.inputStream.use { it.readBytes() }.size
                    println("part $n is ${size / 1000} kB, ${"%.0f".format(stream.progress * 100)}% downloaded")
                    assertTrue(size > 100_000 && size % 188 == 0)
                }
            } finally {
                session.close()
            }
        }
    }
}
