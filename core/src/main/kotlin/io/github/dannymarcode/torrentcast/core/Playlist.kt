package io.github.dannymarcode.torrentcast.core

import java.util.Locale
import kotlin.math.ceil

object Playlist {
    /** A complete playlist up front, so the TV knows the length and can seek anywhere. */
    fun render(segments: List<Segment>, fragmented: Boolean = false): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:${if (fragmented) 7 else 3}")
        appendLine("#EXT-X-TARGETDURATION:${ceil(segments.maxOf { it.duration }).toInt()}")
        appendLine("#EXT-X-MEDIA-SEQUENCE:0")
        appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
        if (fragmented) appendLine("#EXT-X-MAP:URI=\"init.mp4\"")
        segments.forEachIndexed { i, segment ->
            appendLine("#EXTINF:${String.format(Locale.ROOT, "%.6f", segment.duration)},")
            appendLine(if (fragmented) "$i.m4s" else "$i.ts")
        }
        appendLine("#EXT-X-ENDLIST")
    }

    /** Names the formats up front, so a TV that can't play them says so at once. */
    fun renderHevcMaster(plan: Plan, fileSize: Long): String {
        val video = plan.info.video!!
        val profile = if (video.profile == 2) "2.4" else "1.6"
        val level = if (video.level > 0) video.level else 120
        val codecs = listOfNotNull("hvc1.$profile.L$level.B0", "mp4a.40.2".takeIf { plan.audio != null }).joinToString(",")
        val bitrate = (fileSize * 8 / plan.info.duration).toLong().coerceAtLeast(1)
        return buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:7")
            append("#EXT-X-STREAM-INF:BANDWIDTH=$bitrate,CODECS=\"$codecs\",RESOLUTION=${video.width}x${video.height}")
            appendLine(",FRAME-RATE=${String.format(Locale.ROOT, "%.3f", video.fps)}")
            appendLine("video.m3u8")
        }
    }
}
