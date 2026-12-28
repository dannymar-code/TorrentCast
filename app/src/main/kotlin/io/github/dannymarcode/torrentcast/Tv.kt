package io.github.dannymarcode.torrentcast

import java.net.InetAddress

/**
 * A connected TV, as far as [Player] is concerned. [CastTv] is the real one and
 * the tests use a pretend one. The functions are for the main thread only, which
 * the Cast SDK insists on; the plain values can be read from anywhere.
 */
interface Tv {
    val name: String
    val model: String?
    val address: InetAddress?

    fun load(media: TvMedia, onResult: (accepted: Boolean, detail: String) -> Unit)
    fun play()
    fun pause()
    fun seek(positionMs: Long)
    fun stop()
    fun setVolume(volume: Float)
}

data class TvMedia(
    val url: String,
    val contentType: String,
    val title: String,
    val durationMs: Long,
    val startMs: Long,
    val subtitlesUrl: String? = null,
    val subtitlesLanguage: String = "en",
    /** Sent in pieces of MP4 rather than MPEG-TS. */
    val fragmented: Boolean = false,
)

enum class TvStatus { BUFFERING, PLAYING, PAUSED, FINISHED, FAILED, CANCELLED }
