package io.github.dannymarcode.torrentcast.torrent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TorrentFileTest {
    private fun files(vararg listed: Pair<String, Long>) = listed.mapIndexed { i, (path, size) -> TorrentFile(i, path, size) }

    @Test fun `lists episodes in order without previews`() {
        val season = files(
            "Show/Episode 10.mkv" to 900_000_000, "Show/Episode 2.mkv" to 950_000_000, "Show/Episode 1.mkv" to 800_000_000,
            "Show/Sample/sample.mkv" to 20_000_000, "Show/info.nfo" to 100, "Show/Episode 1.srt" to 50_000,
        )
        assertEquals(listOf("Episode 1.mkv", "Episode 2.mkv", "Episode 10.mkv"), TorrentFile.videos(season).map { it.name })
        assertEquals("Episode 1.mkv", TorrentFile.likeliest(season)!!.name)
    }

    @Test fun `guesses the film rather than its extras`() {
        val film = files("Film/Extras/A making of.MKV" to 300_000_000, "Film/The Film.mp4" to 4_000_000_000, "Film/cover.jpg" to 1_000)
        assertEquals("The Film.mp4", TorrentFile.likeliest(film)!!.name)
    }

    @Test fun `copes with nothing to watch`() {
        assertEquals("a.zip", TorrentFile.likeliest(files("a.zip" to 5, "b.txt" to 1))!!.name)
        assertNull(TorrentFile.likeliest(emptyList()))
        assertEquals(listOf("sample.mkv"), TorrentFile.videos(files("sample.mkv" to 1_000)).map { it.name })
    }
}
