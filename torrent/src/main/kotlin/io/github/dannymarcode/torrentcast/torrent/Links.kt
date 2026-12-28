package io.github.dannymarcode.torrentcast.torrent

/** Finds torrent links in whatever was pasted or shared. */
object Links {
    private val magnet = Regex("""magnet:\?[^\s"'<>]+""", RegexOption.IGNORE_CASE)
    private val hash = Regex("""xt(?:\.\d+)?=urn:(?:btih:(?:[0-9a-f]{40}|[a-z2-7]{32})|btmh:1220[0-9a-f]{64})(?![0-9a-z])""", RegexOption.IGNORE_CASE)
    private val bareHash = Regex("[0-9a-fA-F]{40}")

    /** A magnet link that can be opened, or null if there's none in [text]. */
    fun find(text: String): String? {
        val trimmed = text.trim()
        if (bareHash.matches(trimmed)) return "magnet:?xt=urn:btih:$trimmed"
        // Links copied out of a web page's source have their ampersands written out.
        return magnet.findAll(trimmed).map { it.value.replace("&amp;", "&") }.firstOrNull { hash.containsMatchIn(it) }
    }

    /** What the link calls itself, to show until the real name arrives. */
    fun name(link: String): String? =
        Regex("[?&]dn=([^&]+)").find(link)?.groupValues?.get(1)
            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }?.trim()?.ifEmpty { null }
}
