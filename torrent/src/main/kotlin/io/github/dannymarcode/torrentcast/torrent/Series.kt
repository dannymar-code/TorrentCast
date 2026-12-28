package io.github.dannymarcode.torrentcast.torrent

/** Makes sense of a torrent with several episodes in it. */
object Series {
    private val seasonAndEpisode = listOf(
        Regex("""(?<![a-z0-9])s(\d{1,2})[ ._-]*e(\d{1,3})(?!\d)""", RegexOption.IGNORE_CASE),
        Regex("""(?<![a-z0-9])(\d{1,2})x(\d{2,3})(?![a-z0-9])""", RegexOption.IGNORE_CASE),
    )
    private val episodeOnly = Regex("""(?<![a-z])(?:episode|ep)[ ._-]*(\d{1,3})(?!\d)""", RegexOption.IGNORE_CASE)

    /**
     * Short names such as "Episode 2", by file index. The season is included only when there's more than
     * one. Empty if the files aren't clearly numbered, as a wrong number is worse than a long name.
     */
    fun labels(videos: List<TorrentFile>): Map<Int, String> {
        if (videos.size < 2) return emptyMap()
        val numbers = videos.associate { it.index to (number(it.name) ?: return emptyMap()) }
        if (numbers.values.toSet().size < videos.size) return emptyMap()
        val seasons = numbers.values.map { it.first }.toSet().size > 1
        return numbers.mapValues { (_, n) -> if (seasons && n.first != null) "Season ${n.first}, episode ${n.second}" else "Episode ${n.second}" }
    }

    private fun number(name: String): Pair<Int?, Int>? {
        for (pattern in seasonAndEpisode) pattern.find(name)?.let { return it.groupValues[1].toInt() to it.groupValues[2].toInt() }
        return episodeOnly.find(name)?.let { null to it.groupValues[1].toInt() }
    }

    /**
     * The one to watch next: whatever was left part way, or else the first unwatched one after the last
     * one played. Null before anything has been watched, and when everything has.
     */
    fun next(videos: List<TorrentFile>, watched: Set<Int>, last: Int?, lastFinished: Boolean): TorrentFile? {
        val at = videos.indexOfFirst { it.index == last }
        if (at >= 0 && !lastFinished) return videos[at]
        if (at < 0 && watched.isEmpty()) return null
        return (videos.drop(at + 1) + videos).firstOrNull { it.index !in watched }
    }
}
