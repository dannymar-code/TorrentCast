package io.github.dannymarcode.torrentcast.torrent

/** A file listed in a torrent. */
data class TorrentFile(val index: Int, val path: String, val size: Long) {
    val name: String get() = path.substringAfterLast('/')
    val isVideo: Boolean get() = extension in VIDEOS
    val isSubtitle: Boolean get() = extension in SUBTITLES
    private val extension get() = name.substringAfterLast('.', "").lowercase()

    companion object {
        private val VIDEOS = setOf(
            "mkv", "mp4", "m4v", "avi", "mov", "webm", "ts", "m2ts", "mts", "mpg", "mpeg", "wmv", "flv", "ogv", "divx", "vob", "3gp",
        )
        private val SUBTITLES = setOf("srt", "ass", "ssa", "vtt")

        /** Videos worth offering, in the order someone would list them. Leaves out short previews. */
        fun videos(files: List<TorrentFile>): List<TorrentFile> {
            val all = files.filter { it.isVideo }
            return all.filterNot { "sample" in it.path.lowercase() && it.size < 150_000_000 }.ifEmpty { all }
                .sortedWith { a, b -> compareNaturally(a.path, b.path) }
        }

        /** The one that will probably be chosen: the film rather than its extras, or the first episode. */
        fun likeliest(files: List<TorrentFile>): TorrentFile? {
            val videos = videos(files)
            val largest = videos.maxByOrNull { it.size } ?: return files.maxByOrNull { it.size }
            return if (videos.count { it.size > largest.size / 2 } > 1) videos.first { it.size > largest.size / 2 } else largest
        }

        /** Puts "Episode 2" before "Episode 10". */
        internal fun compareNaturally(a: String, b: String): Int {
            val parts = Regex("\\d+|\\D+")
            val left = parts.findAll(a.lowercase()).map { it.value }.toList()
            val right = parts.findAll(b.lowercase()).map { it.value }.toList()
            for ((x, y) in left.zip(right)) {
                val numbers = x[0].isDigit() && y[0].isDigit()
                val order = if (numbers) x.toBigInteger().compareTo(y.toBigInteger()) else x.compareTo(y)
                if (order != 0) return order
            }
            return left.size - right.size
        }
    }
}
