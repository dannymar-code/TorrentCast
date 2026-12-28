package io.github.dannymarcode.torrentcast.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Automatic settings are what everyone relies on, so what they do is written down in
 * automatic.txt and may only change on purpose.
 * To accept a change, run with TORRENTCAST_ACCEPT set to that file's path.
 */
class AutomaticTest {
    private val mkv = "matroska,webm"
    private val mp4 = "mov,mp4,m4a,3gp,3g2,mj2"
    private val h264 = VideoTrack(0, "h264", 100, 40, 1920, 1080, "yuv420p", 23.976024, false, false, 0)
    private val hevc = VideoTrack(0, "hevc", 2, 120, 2378, 1080, "yuv420p10le", 23.976024, false, false, 0)
    private val videos = mapOf(
        "film.mkv" to (mkv to h264),
        "film.mp4" to (mp4 to h264),
        "hevc.mkv" to (mkv to hevc),
        "hevc.mp4" to (mp4 to hevc.copy(width = 3840, height = 2160)),
        "sport60.mkv" to (mkv to h264.copy(fps = 59.94006)),
        "sport50.ts" to ("mpegts" to h264.copy(fps = 50.0, width = 1280, height = 720)),
        "dvd.mkv" to (mkv to h264.copy(codec = "mpeg2video", width = 720, height = 576, fps = 25.0, interlaced = true, pixelShape = 1.422222)),
        "phone.mp4" to (mp4 to hevc.copy(width = 1920, height = 1080, fps = 29.87, rotation = 90)),
        "web.webm" to (mkv to h264.copy(codec = "vp8", profile = 0, width = 1280, height = 720, fps = 30.0)),
        "old.avi" to ("avi" to h264.copy(codec = "mpeg4", profile = 0, width = 640, height = 480, fps = 25.0)),
    )

    private fun describe() = buildString {
        for (model in listOf("Chromecast", "Chromecast Ultra", "Google Nest Hub", "Some TV")) for ((name, file) in videos) {
            for (sound in listOf(AudioTrack(1, "aac", 1, 2, 48000, true, "", ""), AudioTrack(1, "ac3", 0, 6, 48000, true, "", ""))) {
                val info = MediaInfo(file.first, 25.0, file.second, listOf(sound), emptyList(), (0..12).map { it * 2.0 })
                val device = DeviceProfile.forModel(model)
                val plan = Planner.plan(info, name, device)
                appendLine("== $model, $name, ${sound.codec}: ${plan.mode} ${plan.contentType} scan=${Planner.needsScan(info, device)}")
                if (plan.mode == Mode.DIRECT) continue
                for (quality in Quality.entries) for (first in listOf(0, 2)) {
                    appendLine("$quality $first: ${Commands.segments(plan, "IN", first, "OUT", quality).joinToString(" ")}")
                }
                appendLine(Playlist.render(plan.segments))
            }
        }
    }

    @Test fun automaticIsUnchanged() {
        val now = describe()
        System.getenv("TORRENTCAST_ACCEPT")?.let { File(it).writeText(now) }
        assertEquals(javaClass.getResource("/automatic.txt")!!.readText(), now)
    }
}
