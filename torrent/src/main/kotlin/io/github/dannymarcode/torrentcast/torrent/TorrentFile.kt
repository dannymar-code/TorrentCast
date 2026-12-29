package io.github.dannymarcode.torrentcast.torrent

enum class Kind { VIDEO, AUDIO, SUBTITLE, PROGRAM, OTHER }

/** A file listed in a torrent. */
data class TorrentFile(val index: Int, val path: String, val size: Long) {
    val name: String get() = path.substringAfterLast('/')
    val kind: Kind get() = kindOf(name)
    val isVideo: Boolean get() = kind == Kind.VIDEO
    val isSubtitle: Boolean get() = kind == Kind.SUBTITLE

    /** The folder it is in, such as "CD 1", leaving out the one that holds the whole torrent. */
    val folder: String get() = path.substringBeforeLast('/', "").substringAfter('/', "")

    companion object {
        private val VIDEOS = setOf(
            "mkv", "mp4", "m4v", "avi", "mov", "webm", "ts", "m2ts", "mts", "mpg", "mpeg", "wmv", "flv", "ogv", "divx", "vob", "3gp",
        )
        private val SUBTITLES = setOf("srt", "ass", "ssa", "vtt")
        private val AUDIO = setOf(
            "mp3", "flac", "m4a", "m4b", "aac", "ogg", "oga", "opus", "wav", "wma", "aif", "aiff", "alac", "ape", "mka", "ac3", "dts", "mid",
        )

        /** Things that run. These are what harmful torrents carry. */
        private val PROGRAMS = setOf(
            "apk", "apks", "apkm", "xapk", "aab", "exe", "msi", "bat", "cmd", "com", "scr", "pif", "ps1", "vbs", "js", "jar", "lnk", "hta",
            "sh", "run", "deb", "rpm", "appimage", "dmg", "pkg", "app", "reg", "dll",
        )

        fun kindOf(name: String): Kind = when (name.substringAfterLast('.', "").lowercase()) {
            in VIDEOS -> Kind.VIDEO
            in AUDIO -> Kind.AUDIO
            in SUBTITLES -> Kind.SUBTITLE
            in PROGRAMS -> Kind.PROGRAM
            else -> Kind.OTHER
        }

        /** Everything, in the order someone would list it: folder by folder. */
        fun inOrder(files: List<TorrentFile>): List<TorrentFile> =
            files.sortedWith { a, b -> compareNaturally(a.folder, b.folder).takeIf { it != 0 } ?: compareNaturally(a.name, b.name) }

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
        fun compareNaturally(a: String, b: String): Int {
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
