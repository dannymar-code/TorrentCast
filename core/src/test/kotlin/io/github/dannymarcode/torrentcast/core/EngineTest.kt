package io.github.dannymarcode.torrentcast.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.CompletableFuture
import kotlin.math.abs

/**
 * Plays generated files the way a Chromecast would: over HTTP, in order, then
 * after seeks. Needs TORRENTCAST_FFMPEG and TORRENTCAST_PROBE; skipped without them.
 */
class EngineTest {
    private val ffmpeg = System.getenv("TORRENTCAST_FFMPEG").orEmpty()
    private val probe = System.getenv("TORRENTCAST_PROBE").orEmpty()
    private val work = File.createTempFile("torrentcast", "").apply { delete(); mkdirs() }
    private val server = MediaServer()
    private var session: HlsSession? = null
    private lateinit var entry: MediaServer.Entry

    @Before fun toolsPresent() = assumeTrue(ffmpeg.isNotEmpty() && probe.isNotEmpty())

    @After fun tidy() {
        session?.close()
        server.close()
        work.deleteRecursively()
    }

    /** [delayMs] stands in for a phone that is busy with something else. */
    private class FileSource(private val file: File, @Volatile var delayMs: Long = 0) : MediaSource {
        override val size = file.length()
        override fun open() = object : MediaSource.Reader {
            private val raf = RandomAccessFile(file, "r")
            override fun read(position: Long, buffer: ByteArray, length: Int): Int {
                if (delayMs > 0) Thread.sleep(delayMs)
                raf.seek(position)
                return raf.read(buffer, 0, if (delayMs > 0) minOf(length, 16 * 1024) else length)
            }
            override fun close() = raf.close()
        }
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "${command.joinToString(" ")}\n$output" }
        return output
    }

    private fun sample(name: String, seconds: Int, video: String, vararg codecs: String): File {
        val file = File(work, name)
        run(
            ffmpeg, "-y", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc2=$video:d=$seconds",
            "-f", "lavfi", "-i", "sine=frequency=440:duration=$seconds", *codecs, file.path,
        )
        return file
    }

    private fun fetch(url: String, range: String? = null): Pair<Int, ByteArray> {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        range?.let { connection.setRequestProperty("Range", it) }
        val status = connection.responseCode
        return status to if (status < 300) connection.inputStream.use { it.readBytes() } else ByteArray(0)
    }

    private class Times(val start: Double, val end: Double)

    /** First and last timestamp per stream type in a segment, minus the muxer's fixed 1.4 s. */
    private fun times(segment: ByteArray): Map<String, Times> {
        val file = File(work, "check.ts").apply { writeBytes(segment) }
        val ffprobe = File(ffmpeg).resolveSibling("ffprobe").path
        return run(ffprobe, "-v", "error", "-show_entries", "packet=codec_type,pts_time", "-of", "csv=p=0", file.path)
            .lines().map { it.split(',') }.filter { it.size >= 2 && it[1].toDoubleOrNull() != null }
            .groupBy({ it[0] }, { it[1].toDouble() - 1.4 })
            .mapValues { (_, t) -> Times(t.min(), t.max()) }
    }

    private fun checkPlayback(file: File, expected: Mode, plan: (MediaInfo) -> Plan) {
        entry = server.publish(FileSource(file))
        val made = plan(Tools(ffmpeg, probe).probe(entry.sourceUrl()))
        assertEquals(expected, made.mode)
        val active = HlsSession(made, Tools(ffmpeg, probe), File(work, "hls"), sourceUrl = entry::sourceUrl)
        session = active
        entry.serveSession(active)

        val base = entry.playlistUrl("127.0.0.1")
        val playlist = String(fetch(base).second)
        assertTrue(playlist.trim().endsWith("#EXT-X-ENDLIST"))
        assertEquals(made.segments.size, playlist.lines().count { it.endsWith(".ts") })

        val last = made.segments.lastIndex
        // Straight through, back to the start, jump to the end, then the middle.
        for (n in (0..last) + 0 + last + last / 2) {
            val (status, body) = fetch(base.replace("index.m3u8", "$n.ts"))
            assertEquals("segment $n: ${active.lastError}", 200, status)
            val times = times(body)
            val want = made.segments[n]
            for (kind in listOf("video", "audio")) {
                val got = times[kind] ?: error("segment $n has no $kind")
                assertTrue("$kind $n starts ${got.start}, wanted ${want.start}", abs(got.start - want.start) < 0.15)
                assertTrue("$kind $n ends ${got.end}", abs(got.end - want.start - want.duration) < 0.2)
            }
        }
    }

    private fun simplePlan(name: String) = { info: MediaInfo -> Planner.plan(info, name, DeviceProfile()) }

    @Test fun repackagesMkv() {
        val file = sample(
            "a.mkv", 30, "s=640x360:r=24", "-c:v", "libx264", "-preset", "ultrafast", "-bf", "3", "-b_strategy", "0",
            "-g", "50", "-c:a", "ac3", "-ac", "6",
        )
        checkPlayback(file, Mode.REPACKAGE, simplePlan(file.name))
    }

    @Test fun repackagesMp4WithSurround() {
        val file = sample(
            "a.mp4", 30, "s=640x360:r=25", "-c:v", "libx264", "-preset", "veryfast", "-g", "60", "-c:a", "ac3", "-ac", "6",
        )
        checkPlayback(file, Mode.REPACKAGE, simplePlan(file.name))
    }

    @Test fun repackagesTransportStreamAfterScan() {
        val file = sample(
            "a.ts", 30, "s=640x360:r=25", "-c:v", "libx264", "-preset", "veryfast", "-g", "60", "-c:a", "mp2",
            "-output_ts_offset", "1000",
        )
        checkPlayback(file, Mode.REPACKAGE) { info ->
            assertTrue(Planner.needsScan(info, DeviceProfile()))
            simplePlan(file.name)(Tools(ffmpeg, probe).probe(entry.sourceUrl(), scan = true))
        }
    }

    /** Films normally have B-frames and keyframes ten seconds apart, which is what makes jumps go astray. */
    @Test fun jumpsLandExactlyInFilms() {
        val film = arrayOf("-c:v", "libx264", "-preset", "veryfast", "-bf", "4", "-g", "250", "-c:a", "ac3", "-ac", "6")
        val open = arrayOf("-c:v", "libx264", "-preset", "veryfast", "-x264-params", "open-gop=1:keyint=120", "-c:a", "aac")
        for ((name, codecs) in listOf("film.mkv" to film, "film.mp4" to film, "film.ts" to film, "open.mkv" to open)) {
            val file = sample(name, 45, "s=640x360:r=24000/1001", *codecs)
            entry = server.publish(FileSource(file))
            val tools = Tools(ffmpeg, probe)
            var info = tools.probe(entry.sourceUrl())
            if (Planner.needsScan(info, DeviceProfile())) info = tools.probe(entry.sourceUrl(), scan = true)
            val made = Planner.plan(info, name, DeviceProfile(), atLeast = Mode.REPACKAGE)
            assertEquals(Mode.REPACKAGE, made.mode)
            for (n in made.segments.lastIndex downTo 1) {
                // A new session each time, so that every one of these is a jump.
                val active = HlsSession(made, tools, File(work, "jump$n"), sourceUrl = entry::sourceUrl)
                session = active
                entry.serveSession(active)
                val times = times(active.segment(n)!!.readBytes())
                val want = made.segments[n]
                for (kind in listOf("video", "audio")) {
                    val got = times.getValue(kind)
                    assertTrue("$name $kind $n starts ${got.start}, wanted ${want.start}", abs(got.start - want.start) < 0.1)
                    assertTrue("$name $kind $n ends ${got.end}", abs(got.end - want.start - want.duration) < 0.2)
                }
                active.close()
            }
        }
    }

    @Test fun keepsHevcUntouchedWhenAsked() {
        val file = sample(
            "keep.mkv", 45, "s=640x360:r=24000/1001", "-c:v", "libx265", "-preset", "ultrafast", "-x265-params",
            "log-level=none:keyint=100", "-pix_fmt", "yuv420p10le", "-c:a", "eac3", "-ac", "6",
        )
        entry = server.publish(FileSource(file))
        val tools = Tools(ffmpeg, probe)
        val info = tools.probe(entry.sourceUrl())
        val made = Planner.plan(info, file.name, DeviceProfile(), settings = StreamSettings(keepHevc = true))
        assertEquals(Mode.REPACKAGE, made.mode)
        val active = HlsSession(made, tools, File(work, "hls"), sourceUrl = entry::sourceUrl)
        session = active
        entry.serveSession(active)
        active.prepare(0)

        val url = { name: String -> entry.playlistUrl("127.0.0.1").replace("index.m3u8", name) }
        val master = String(fetch(url("index.m3u8")).second)
        assertTrue(master, "hvc1.2.4.L" in master && "video.m3u8" in master)
        val playlist = String(fetch(url("video.m3u8")).second)
        assertTrue("init.mp4" in playlist && "0.m4s" in playlist)
        val header = fetch(url("init.mp4")).second
        val described = File(work, "header.mp4").apply { writeBytes(header) }
        val ffprobe = File(ffmpeg).resolveSibling("ffprobe").path
        val streams = run(ffprobe, "-v", "error", "-show_entries", "stream=codec_name,codec_tag_string,profile,channels", "-of", "csv=p=0", described.path)
        assertTrue(streams, "hevc,Main 10,hvc1" in streams && "mp4a,2" in streams)
        // The two bytes that say "AAC-LC, 48 kHz, stereo". Players refuse the sound without them.
        assertTrue("the header doesn't describe the sound", "0580808002\\w*?1190|05808080\\w{2}1190".toRegex().containsMatchIn(header.joinToString("") { "%02x".format(it) }))
        val last = made.segments.lastIndex
        for (n in (0..last) + 1 + last) {
            val (status, body) = fetch(url("$n.m4s"))
            assertEquals("segment $n: ${active.lastError}", 200, status)
            val times = times(header + body)
            for (kind in listOf("video", "audio")) {
                // Sound is stored slightly ahead of H.265's reordered frames. Its timestamps are still right.
                val off = times.getValue(kind).start - made.segments[n].start
                assertTrue("$kind $n is off by $off", abs(off) < 0.2)
            }
        }
        // Really untouched: every frame has to decode to exactly the same picture.
        val whole = File(work, "whole.mp4").apply { writeBytes(header + (0..last).map { fetch(url("$it.m4s")).second }.reduce(ByteArray::plus)) }
        val hash = { path: String -> run(ffmpeg, "-v", "error", "-i", path, "-map", "0:v", "-fps_mode", "passthrough", "-f", "md5", "-") }
        assertEquals(hash(file.path), hash(whole.path))
    }

    @Test fun convertsToTheChosenSizeAndRate() {
        val file = sample("c.mkv", 17, "s=1920x1080:r=60", "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "ac3")
        for ((settings, expected) in listOf(
            StreamSettings(maxHeight = 480) to "852,480,30/1",
            StreamSettings(maxHeight = 720, frameRate = FrameRate.HALF) to "1280,720,30/1",
            StreamSettings(frameRate = FrameRate.FULL, maxHeight = 720) to "1280,720,60/1",
        )) {
            checkPlayback(file, Mode.CONVERT) { Planner.plan(it, file.name, DeviceProfile(), settings = settings) }
            val segment = File(work, "shape.ts").apply { writeBytes(session!!.segment(1)!!.readBytes()) }
            val ffprobe = File(ffmpeg).resolveSibling("ffprobe").path
            val shape = run(ffprobe, "-v", "error", "-select_streams", "v", "-show_entries", "stream=width,height,r_frame_rate", "-of", "csv=p=0", segment.path)
            assertTrue("$settings gave $shape", shape.trim().startsWith(expected))
            session!!.close()
        }
    }

    @Test fun convertsHevc() {
        val file = sample(
            "h.mkv", 22, "s=640x360:r=24", "-c:v", "libx265", "-preset", "ultrafast", "-x265-params", "log-level=none",
            "-pix_fmt", "yuv420p10le", "-c:a", "flac",
        )
        checkPlayback(file, Mode.CONVERT, simplePlan(file.name))
    }

    @Test fun convertsOldAvi() {
        val file = sample("a.avi", 22, "s=720x576:r=25", "-c:v", "mpeg4", "-c:a", "libmp3lame")
        checkPlayback(file, Mode.CONVERT, simplePlan(file.name))
    }

    @Test fun convertsFullHd60() {
        val file = sample(
            "s.mkv", 13, "s=1920x1080:r=60", "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "libopus",
        )
        checkPlayback(file, Mode.CONVERT, simplePlan(file.name))
    }

    /** Some TVs keep asking for the old place for a moment after a jump. Both requests must be answered. */
    @Test fun jumpingDoesNotFailRequestsAlreadyWaiting() {
        val file = sample(
            "j.mkv", 80, "s=1280x720:r=24", "-c:v", "libx265", "-preset", "ultrafast", "-x265-params", "log-level=none", "-c:a", "ac3",
        )
        entry = server.publish(FileSource(file))
        val made = simplePlan(file.name)(Tools(ffmpeg, probe).probe(entry.sourceUrl()))
        val active = HlsSession(made, Tools(ffmpeg, probe), File(work, "hls"), sourceUrl = entry::sourceUrl)
        session = active
        entry.serveSession(active)
        val url = { n: Int -> entry.playlistUrl("127.0.0.1").replace("index.m3u8", "$n.ts") }
        active.prepare(0)

        val near = CompletableFuture.supplyAsync { fetch(url(3)).first }
        Thread.sleep(50)
        val far = CompletableFuture.supplyAsync { fetch(url(15)).first }
        assertEquals(200, near.get())
        assertEquals(200, far.get())

        assertTrue(active.prepareJump(9))
        val begun = System.nanoTime()
        assertEquals(200, fetch(url(9)).first)
        assertTrue("a prepared jump should be instant", System.nanoTime() - begun < 500_000_000)

        val alike = active.similarity(entry.sourceUrl())!!
        assertTrue("similarity $alike", alike > 0.9)

        // Android can clear temporary files at any time.
        File(work, "hls").walk().filter { it.name == "9.ts" }.toList().forEach { it.delete() }
        assertEquals(200, fetch(url(9)).first)

        // Someone who hangs up shouldn't be waited for.
        assertEquals(null, active.segment(18) { true })
    }

    @Test fun easesOffWhenBusyAndRecoversAfterwards() {
        val file = sample(
            "busy.mkv", 140, "s=1344x756:r=24", "-c:v", "libx265", "-preset", "ultrafast", "-x265-params",
            "log-level=none:keyint=48", "-b:v", "3M", "-c:a", "ac3",
        )
        val source = FileSource(file)
        entry = server.publish(source)
        val tools = Tools(ffmpeg, probe)
        val made = Planner.plan(tools.probe(entry.sourceUrl()), file.name, DeviceProfile(), settings = StreamSettings(easeOff = true))
        val log = ActivityLog()
        val active = HlsSession(made, tools, File(work, "hls"), log, holdNanos = 1_000_000_000L, sourceUrl = entry::sourceUrl)
        session = active
        entry.serveSession(active)
        active.prepare(0)

        val ffprobe = File(ffmpeg).resolveSibling("ffprobe").path
        val heights = mutableListOf<Int>()
        var lastVideo = -1.0
        for (n in made.segments.indices) {
            source.delayMs = if (n in 6..17) 110 else 0
            val body = fetch(entry.playlistUrl("127.0.0.1").replace("index.m3u8", "$n.ts")).let { assertEquals(200, it.first); it.second }
            val times = times(body)
            for (kind in listOf("video", "audio")) {
                val got = times.getValue(kind)
                assertTrue("$kind $n starts ${got.start}", abs(got.start - made.segments[n].start) < 0.05)
            }
            // No frame missing or repeated where one run hands over to the next.
            if (n > 0) assertEquals("join before $n", 1.0 / 24, times.getValue("video").start - lastVideo, 0.002)
            lastVideo = times.getValue("video").end
            val shape = File(work, "shape.ts").apply { writeBytes(body) }
            heights += run(ffprobe, "-v", "error", "-select_streams", "v", "-show_entries", "stream=height", "-of", "csv=p=0", shape.path)
                .trim().lines().first().trim(',').toInt()
            // Hurried while busy, to use up the lead. Then slow enough to build one again.
            Thread.sleep(if (n < 18) 300 else 1700)
        }
        val story = "$log\n$heights"
        assertTrue(story, "easing off to QUICK" in story)
        assertTrue(story, "easing off to LIGHT" in story)
        assertTrue(story, "going back up to" in story)
        assertTrue(story, 720 in heights && heights.first() == 756)
    }

    @Test fun refusesToStartWithoutAWorkingVideoChip() {
        val file = sample("chip.mkv", 13, "s=640x360:r=24", "-c:v", "libx265", "-preset", "ultrafast", "-x265-params", "log-level=none", "-c:a", "ac3")
        entry = server.publish(FileSource(file))
        val tools = Tools(ffmpeg, probe)
        val made = Planner.plan(tools.probe(entry.sourceUrl()), file.name, DeviceProfile(), settings = StreamSettings(useChip = true))
        val active = HlsSession(made, tools, File(work, "hls"), sourceUrl = entry::sourceUrl)
        session = active
        val error = runCatching { active.prepare(0, entry.sourceUrl()) }.exceptionOrNull()
        assertTrue("$error", error is MediaException)
    }

    @Test fun servesPlainMp4WithRanges() {
        val file = sample("p.mp4", 5, "s=320x240:r=25", "-c:v", "libx264", "-c:a", "aac", "-ac", "2")
        entry = server.publish(FileSource(file))
        val plan = simplePlan(file.name)(Tools(ffmpeg, probe).probe(entry.sourceUrl()))
        assertEquals(Mode.DIRECT, plan.mode)
        entry.serveDirect(plan.contentType)
        val url = entry.directUrl("127.0.0.1")
        assertTrue(fetch(url).second.contentEquals(file.readBytes()))
        val (status, part) = fetch(url, "bytes=100-199")
        assertEquals(206, status)
        assertTrue(part.contentEquals(file.readBytes().copyOfRange(100, 200)))
        assertEquals(404, fetch(url.replace("/video", "/other")).first)
        entry.withdraw()
        assertEquals(404, fetch(url).first)
    }

    @Test fun extractsTextSubtitles() {
        val srt = File(work, "s.srt").apply { writeText("1\n00:00:02,000 --> 00:00:04,000\nHello there\n") }
        val file = File(work, "sub.mkv")
        run(
            ffmpeg, "-y", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc2=s=320x240:r=25:d=6", "-i", srt.path,
            "-c:v", "libx264", "-c:s", "srt", "-metadata:s:s:0", "language=eng", file.path,
        )
        entry = server.publish(FileSource(file))
        val tools = Tools(ffmpeg, probe)
        val track = tools.probe(entry.sourceUrl()).subtitles.single()
        assertTrue(track.isText)
        assertEquals("eng", track.language)
        val vtt = File(work, "s.vtt")
        tools.extractSubtitles(entry.sourceUrl(), track.index, vtt)
        assertTrue(vtt.readText().startsWith("WEBVTT"))
        assertTrue("00:02.000 --> 00:04.000" in vtt.readText())
    }
}
