package io.github.dannymarcode.torrentcast.torrent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SeriesTest {
    private fun files(vararg names: String) = names.mapIndexed { i, name -> TorrentFile(i, "Show/$name", 500_000_000) }

    @Test fun `gives episodes short names`() {
        assertEquals(
            mapOf(0 to "Episode 1", 1 to "Episode 2"),
            Series.labels(files("Pioneer.One.S01E01.720p.x264-VODO.mkv", "Pioneer.One.S01E02.REDUX.720p.x264-VODO.mkv")),
        )
        assertEquals(mapOf(0 to "Episode 9", 1 to "Episode 10"), Series.labels(files("show 1x09 1920x1080.mkv", "show 1x10 1920x1080.mkv")))
        assertEquals(mapOf(0 to "Episode 3", 1 to "Episode 4"), Series.labels(files("Episode 3 - Dawn.mp4", "Ep.4.mp4")))
        assertEquals(mapOf(0 to "Season 1, episode 6", 1 to "Season 2, episode 1"), Series.labels(files("a.s01e06.mkv", "a.S02.E01.mkv")))
    }

    @Test fun `leaves other names alone`() {
        assertEquals(emptyMap<Int, String>(), Series.labels(files("Part one 1920x1080.mkv", "Part two 1920x1080.mkv")))
        assertEquals("one that isn't numbered", emptyMap<Int, String>(), Series.labels(files("a.s01e01.mkv", "a.special.mkv")))
        assertEquals("the same number twice", emptyMap<Int, String>(), Series.labels(files("a.s01e01.720p.mkv", "a.s01e01.1080p.mkv")))
        assertEquals("a film", emptyMap<Int, String>(), Series.labels(files("a.s01e01.mkv")))
    }

    @Test fun `knows what to watch next`() {
        val season = files("e1", "e2", "e3", "e4")
        fun next(watched: Set<Int>, last: Int?, finished: Boolean) = Series.next(season, watched, last, finished)?.name
        assertNull("nothing yet", next(emptySet(), null, false))
        assertEquals("part way", "e2", next(setOf(0), 1, false))
        assertEquals("watching one again", "e1", next(setOf(0, 1), 0, false))
        assertEquals("after the last", "e3", next(setOf(0, 1), 1, true))
        assertEquals("skips what was marked", "e4", next(setOf(0, 1, 2), 1, true))
        assertEquals("back to one that was skipped", "e2", next(setOf(0, 2, 3), 3, true))
        assertEquals("only marked by hand", "e3", next(setOf(0, 1), null, false))
        assertNull("all done", next(setOf(0, 1, 2, 3), 3, true))
    }
}
