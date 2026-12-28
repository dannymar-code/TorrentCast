package io.github.dannymarcode.torrentcast.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerTest {
    private val old = DeviceProfile.forModel("Chromecast")
    private val googleTv = DeviceProfile.forModel("Chromecast with Google TV")

    private fun info(
        format: String = "matroska,webm", codec: String = "h264", profile: Int = 100, pixels: String = "yuv420p",
        width: Int = 1920, height: Int = 1080, fps: Double = 23.976, interlaced: Boolean = false, rotation: Int = 0,
        audio: List<Triple<String, Int, Int>> = listOf(Triple("aac", 1, 2)),
        keyframes: List<Double> = (0..59).map { it * 2.0 },
    ) = MediaInfo(
        format, 120.0,
        VideoTrack(0, codec, profile, 40, width, height, pixels, fps, interlaced, false, rotation),
        audio.mapIndexed { i, a -> AudioTrack(i + 1, a.first, a.second, a.third, 48000, i == 0, "eng", "") },
        emptyList(), keyframes,
    )

    private val mp4 = "mov,mp4,m4a,3gp,3g2,mj2"

    private fun mode(info: MediaInfo, name: String = "a.mkv", device: DeviceProfile = old) =
        Planner.plan(info, name, device).mode

    @Test fun plainMp4PlaysAsIs() = assertEquals(Mode.DIRECT, mode(info(mp4), "a.mp4"))

    @Test fun mkvIsRepackaged() = assertEquals(Mode.REPACKAGE, mode(info()))

    @Test fun mp4WithSurroundIsRepackaged() =
        assertEquals(Mode.REPACKAGE, mode(info(mp4, audio = listOf(Triple("ac3", -99, 6))), "a.mp4"))

    @Test fun formatsOldChromecastsLackAreConverted() {
        assertEquals(Mode.CONVERT, mode(info(codec = "hevc", profile = 1)))
        assertEquals(Mode.CONVERT, mode(info(profile = 110, pixels = "yuv420p10le")))
        assertEquals(Mode.CONVERT, mode(info(interlaced = true)))
        assertEquals(Mode.CONVERT, mode(info(rotation = 90)))
        assertEquals(Mode.CONVERT, mode(info("avi")))
    }

    @Test fun fullHd60DependsOnTheDevice() {
        assertEquals(Mode.CONVERT, mode(info(fps = 60.0), device = old))
        assertEquals(Mode.REPACKAGE, mode(info(fps = 60.0), device = googleTv))
        assertEquals(Mode.REPACKAGE, mode(info(width = 1280, height = 720, fps = 60.0), device = old))
    }

    @Test fun secondAudioTrackCannotPlayDirectly() {
        val file = info(mp4, audio = listOf(Triple("aac", 1, 2), Triple("aac", 1, 2)))
        assertEquals(Mode.DIRECT, Planner.plan(file, "a.mp4", old, file.audio[0]).mode)
        assertEquals(Mode.REPACKAGE, Planner.plan(file, "a.mp4", old, file.audio[1]).mode)
    }

    @Test fun missingIndexIsScannedOnlyWhenItHelps() {
        assertTrue(Planner.needsScan(info(keyframes = emptyList()), old))
        assertTrue(!Planner.needsScan(info(codec = "hevc", keyframes = emptyList()), old))
        assertTrue(!Planner.needsScan(info(), old))
        assertEquals(Mode.CONVERT, mode(info(keyframes = emptyList())))
    }

    @Test fun segmentsCoverTheWholeVideo() {
        for (segments in listOf(Planner.evenSegments(61.5, Rate(24000, 1001)), Planner.copySegments(listOf(0.0, 3.0, 9.0, 20.0, 38.0, 55.0, 61.2), 61.5)!!)) {
            assertEquals(61.5, segments.sumOf { it.duration }, 1e-6)
            segments.zipWithNext { a, b -> assertEquals(a.start + a.duration, b.start, 1e-6) }
            assertTrue(segments.all { it.duration >= 1.0 })
        }
        assertNull(Planner.copySegments(listOf(0.0, 50.0), 61.5))
    }

    @Test fun keepingHevcOnlyAppliesWhereItCan() {
        val keep = StreamSettings(keepHevc = true)
        fun mode(info: MediaInfo, settings: StreamSettings = keep) = Planner.plan(info, "a.mkv", old, settings = settings).mode
        assertEquals(Mode.REPACKAGE, mode(info(codec = "hevc", profile = 2, width = 3840, height = 2160)))
        assertEquals(Mode.CONVERT, mode(info(codec = "hevc", profile = 4)))
        assertEquals(Mode.CONVERT, mode(info(codec = "hevc", profile = 2, rotation = 90)))
        assertEquals(Mode.CONVERT, mode(info(codec = "hevc", profile = 2), keep.copy(maxHeight = 720)))
        assertEquals(Mode.CONVERT, mode(info(codec = "mpeg4", profile = 0)))
        assertEquals(Mode.REPACKAGE, mode(info()))
    }

    @Test fun onlySensibleChoicesAreOffered() {
        val film = info(codec = "hevc", width = 2378, height = 1080).video!!
        assertEquals(listOf(1080, 720, 480), StreamSettings.heights(film, old))
        assertEquals(listOf(720, 480), StreamSettings.heights(film.copy(width = 1280, height = 536), old))
        assertEquals(listOf(720, 480), StreamSettings.heights(film, DeviceProfile.forModel("Google Nest Hub")))
        assertEquals(listOf(FrameRate.FULL to Rate(24000, 1001)), StreamSettings.frameRates(film))
        assertEquals(
            listOf(FrameRate.FULL to Rate(50, 1), FrameRate.HALF to Rate(25, 1)), StreamSettings.frameRates(film.copy(fps = 50.0)),
        )
    }

    @Test fun picturesAreRefusedClearly() {
        val error = runCatching { mode(info("jpeg_pipe", codec = "mjpeg")) }.exceptionOrNull()
        assertTrue(error is MediaException && "picture" in error.message!!)
    }

    @Test fun convertedSegmentsAreWholeFrames() {
        for (rate in listOf(Rate(24000, 1001), Rate(25, 1), Rate(30000, 1001), Rate(60, 1))) {
            for (segment in Planner.evenSegments(3600.0, rate)) {
                val frame = segment.start * rate.frames / rate.per
                assertEquals(Math.rint(frame), frame, 1e-6)
            }
        }
    }

    @Test fun frameRatesAreTidied() {
        assertEquals(Rate(24000, 1001), Rate.steady(23.976, 30.5))
        assertEquals(Rate(25, 1), Rate.steady(50.0, 30.5))
        assertEquals(Rate(30000, 1001), Rate.steady(59.94, 30.5))
        assertEquals(Rate(30000, 1001), Rate.steady(28.7, 30.5))
        assertEquals(Rate(30, 1), Rate.steady(0.0, 30.5))
        assertEquals(15.0, Rate.steady(15.0, 30.5).fps, 1e-9)
    }

    @Test fun outputSizes() {
        fun size(width: Int, height: Int, rotation: Int = 0, shape: Double = 1.0, quality: Quality = Quality.FULL_HD) =
            Output.of(info(width = width, height = height).video!!.copy(rotation = rotation, pixelShape = shape), old, quality)
                .let { it.width to it.height }
        assertEquals(1920 to 1080, size(3840, 2160))
        assertEquals(1920 to 804, size(1920, 804))
        assertEquals(1280 to 536, size(1920, 804, quality = Quality.LIGHT))
        assertEquals(606 to 1080, size(1920, 1080, rotation = 90))
        assertEquals(1024 to 576, size(720, 576, shape = 64.0 / 45))
        assertEquals(640 to 360, size(640, 360))
    }

    @Test fun ranges() {
        assertEquals(0L..99L, MediaServer.parseRange("bytes=0-", 100))
        assertEquals(10L..19L, MediaServer.parseRange("bytes=10-19", 100))
        assertEquals(90L..99L, MediaServer.parseRange("bytes=-10", 100))
        assertNull(MediaServer.parseRange("bytes=100-", 100))
    }
}
