package io.github.dannymarcode.torrentcast.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportTest {
    private fun plan(mode: Mode, video: VideoTrack) = Plan(
        mode, MediaInfo("matroska,webm", 3600.0, video, emptyList(), emptyList(), emptyList()),
        AudioTrack(1, "ac3", 0, 6, 48000, true, "", ""), null, DeviceProfile(), "", emptyList(),
    )

    private val film = VideoTrack(0, "hevc", 2, 120, 1920, 1080, "yuv420p10le", 23.976, false, false, 0)

    @Test fun showsWhatConvertingChanges() {
        val changes = Report.changes(plan(Mode.CONVERT, film), 4_500_000_000, Quality.FULL_HD, 9_000_000).associateBy { it.name }
        assertEquals("H.265" to "H.264", changes["Video format"]!!.let { it.original to it.onTv })
        assertEquals("10-bit" to "8-bit", changes["Colour"]!!.let { it.original to it.onTv })
        assertEquals("10.0 Mbps" to "9.0 Mbps", changes["Data rate"]!!.let { it.original to it.onTv })
        assertEquals("Dolby Digital 5.1" to "AAC stereo", changes["Sound"]!!.let { it.original to it.onTv })
        assertTrue(changes["Picture size"]!!.same && changes["Frames a second"]!!.same)
    }

    @Test fun leavesOriginalsAlone() {
        val changes = Report.changes(plan(Mode.DIRECT, film.copy(codec = "h264")), 1_000_000_000, Quality.FULL_HD, null)
        assertTrue(changes.all { it.same })
        assertNull(Report.reason(plan(Mode.DIRECT, film)))
    }

    @Test fun mentions50HzOnlyWhenItHelps() {
        assertNull(Report.smoothnessTip(plan(Mode.CONVERT, film)))
        assertNotNull(Report.smoothnessTip(plan(Mode.CONVERT, film.copy(fps = 50.0))))
    }

    @Test fun isHonestAboutLosses() {
        assertTrue("720p" in Report.expectation(plan(Mode.CONVERT, film), Quality.LIGHT))
        assertTrue("washed out" in Report.expectation(plan(Mode.CONVERT, film.copy(hdr = true)), Quality.FULL_HD))
        assertTrue("identical" in Report.expectation(plan(Mode.REPACKAGE, film), Quality.FULL_HD))
    }
}
