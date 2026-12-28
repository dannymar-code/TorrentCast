package io.github.dannymarcode.torrentcast.torrent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinksTest {
    private val hash = "0123456789abcdef0123456789ABCDEF01234567"

    @Test fun `finds a link among other text`() {
        val link = "magnet:?xt=urn:btih:$hash&dn=Big+Buck+Bunny&tr=udp%3A%2F%2Ftracker.example%3A1337"
        assertEquals(link, Links.find("  $link\n"))
        assertEquals(link, Links.find("Watch this: $link thanks"))
        assertEquals(link, Links.find("""<a href="${link.replace("&", "&amp;")}">"""))
        assertEquals("Big Buck Bunny", Links.name(link))
    }

    @Test fun `accepts every kind of hash`() {
        assertEquals("magnet:?xt=urn:btih:$hash", Links.find(hash))
        for (kind in listOf("btih:ABCDEFGHIJKLMNOPQRSTUVWXYZ234567", "btmh:1220" + "ab".repeat(32))) {
            assertEquals("magnet:?dn=x&xt=urn:$kind", Links.find("magnet:?dn=x&xt=urn:$kind"))
        }
    }

    @Test fun `turns away everything else`() {
        for (text in listOf("", "hello", "https://example.com/film.torrent", "magnet:?dn=nothing", "magnet:?xt=urn:btih:123", "${hash}00")) {
            assertNull(text, Links.find(text))
        }
        assertNull(Links.name("magnet:?xt=urn:btih:$hash"))
    }
}
