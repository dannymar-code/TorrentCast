package io.github.dannymarcode.torrentcast

import android.net.Uri
import io.github.dannymarcode.torrentcast.core.AudioTrack
import io.github.dannymarcode.torrentcast.core.MediaInfo
import io.github.dannymarcode.torrentcast.core.Mode
import io.github.dannymarcode.torrentcast.core.Plan
import io.github.dannymarcode.torrentcast.core.Quality
import io.github.dannymarcode.torrentcast.core.StreamSettings
import io.github.dannymarcode.torrentcast.core.SubtitleTrack

sealed interface Subtitles {
    data object Off : Subtitles
    data class Embedded(val track: SubtitleTrack) : Subtitles
    data class External(val uri: Uri, val name: String) : Subtitles
}

data class Tracks(val audio: AudioTrack? = null, val subtitles: Subtitles = Subtitles.Off)

/** The video opened from the list, before it is sent to the TV. */
data class Selection(
    val video: Video,
    val info: MediaInfo? = null,
    val plan: Plan? = null,
    val tracks: Tracks = Tracks(),
    val settings: StreamSettings = StreamSettings(),
    val resumeAtMs: Long = 0,
    val error: String? = null,
)

enum class Phase { PREPARING, BUFFERING, PLAYING, PAUSED, FAILED }

data class NowPlaying(
    val video: Video,
    val info: MediaInfo?,
    val tracks: Tracks,
    val phase: Phase,
    val message: String = "",
    val plan: Plan? = null,
    val settings: StreamSettings = StreamSettings(),
    val positionMs: Long = 0,
    val durationMs: Long = 0,
) {
    val mode: Mode? get() = plan?.mode
}

data class PlayerState(
    /** Name of the connected TV. */
    val device: String? = null,
    /** What kind of TV it is, such as "Chromecast". */
    val deviceModel: String? = null,
    val castProblem: String? = null,
    val selection: Selection? = null,
    val now: NowPlaying? = null,
    val volume: Float = 0f,
)

/** Measured while playing. Null means there's nothing to go on yet. */
data class LiveFigures(val speed: Double?, val bitrate: Long?, val quality: Quality)
