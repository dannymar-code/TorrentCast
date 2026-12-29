package io.github.dannymarcode.torrentcast.ui

import io.github.dannymarcode.torrentcast.Subtitles
import io.github.dannymarcode.torrentcast.core.AudioTrack
import io.github.dannymarcode.torrentcast.core.Mode
import io.github.dannymarcode.torrentcast.core.Report
import io.github.dannymarcode.torrentcast.core.SubtitleTrack
import io.github.dannymarcode.torrentcast.core.VideoTrack
import java.util.Locale

fun formatTime(ms: Long): String {
    val total = ms / 1000
    val (h, m, s) = Triple(total / 3600, total / 60 % 60, total % 60)
    return if (h > 0) "%d:%02d:%02d".format(Locale.ROOT, h, m, s) else "%d:%02d".format(Locale.ROOT, m, s)
}

fun formatSize(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> "%.1f GB".format(Locale.ROOT, bytes / 1e9)
    bytes >= 1_000_000 -> "${bytes / 1_000_000} MB"
    else -> "${(bytes + 999) / 1000} KB"
}

private fun language(code: String): String? {
    if (code.isBlank() || code == "und") return null
    val locale = Locale.forLanguageTag(code)
    return locale.getDisplayLanguage(Locale.ENGLISH).takeIf { it.isNotBlank() } ?: code
}

fun label(track: AudioTrack, position: Int): String =
    listOfNotNull(language(track.language) ?: "Track ${position + 1}", track.title.ifBlank { null }, Report.channels(track.channels))
        .joinToString(" · ")

fun label(track: SubtitleTrack, position: Int): String = listOfNotNull(
    language(track.language) ?: "Track ${position + 1}",
    track.title.ifBlank { null },
    "forced".takeIf { track.isForced && "forced" !in track.title.lowercase() },
).joinToString(" · ")

fun label(subtitles: Subtitles, all: List<SubtitleTrack>): String = when (subtitles) {
    Subtitles.Off -> "Off"
    is Subtitles.Embedded -> label(subtitles.track, all.indexOf(subtitles.track))
    is Subtitles.External -> subtitles.name
}

fun describe(video: VideoTrack): String {
    val lines = minOf(video.width, video.height)
    val size = when {
        // Widescreen films have fewer lines than their nominal size.
        maxOf(video.width, video.height) >= 3800 || lines >= 2000 -> "4K"
        maxOf(video.width, video.height) >= 1900 || lines >= 1000 -> "1080p"
        maxOf(video.width, video.height) >= 1260 || lines >= 700 -> "720p"
        else -> "${lines}p"
    }
    return "$size ${Report.codec(video.codec)}"
}

fun explain(mode: Mode): String = when (mode) {
    Mode.DIRECT -> "Plays as it is"
    Mode.REPACKAGE -> "Repackaged for the TV with the picture untouched"
    Mode.CONVERT -> "Converted on your phone as it plays, which uses more battery"
}
