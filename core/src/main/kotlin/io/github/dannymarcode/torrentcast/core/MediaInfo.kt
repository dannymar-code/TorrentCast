package io.github.dannymarcode.torrentcast.core

data class VideoTrack(
    val index: Int,
    val codec: String,
    val profile: Int,
    val level: Int,
    val width: Int,
    val height: Int,
    val pixelFormat: String,
    val fps: Double,
    val interlaced: Boolean,
    val hdr: Boolean,
    val rotation: Int,
    /** Width of one pixel relative to its height. DVDs and old TV recordings don't use square ones. */
    val pixelShape: Double = 1.0,
) {
    val bitDepth: Int get() = Regex("p(\\d+)[lb]e$").find(pixelFormat)?.groupValues?.get(1)?.toInt() ?: 8
}

data class AudioTrack(
    val index: Int,
    val codec: String,
    val profile: Int,
    val channels: Int,
    val sampleRate: Int,
    val isDefault: Boolean,
    val language: String,
    val title: String,
)

data class SubtitleTrack(
    val index: Int,
    val codec: String,
    /** Text subtitles can be sent to the TV as-is; picture ones must be drawn onto the video. */
    val isText: Boolean,
    val isDefault: Boolean,
    val isForced: Boolean,
    val language: String,
    val title: String,
)

/** What mediaprobe found inside a file. */
data class MediaInfo(
    val format: String,
    val duration: Double,
    val video: VideoTrack?,
    val audio: List<AudioTrack>,
    val subtitles: List<SubtitleTrack>,
    val keyframes: List<Double>,
    /** Only known after a scan: how many frames there are, and when the first one is shown if it is a keyframe. */
    val scannedFrames: Int = 0,
    val scannedStart: Double? = null,
) {
    val isTransportStream get() = format == "mpegts"
    val isMp4 get() = "mp4" in format.split(',')
    val isMatroska get() = "matroska" in format.split(',')

    /** FFmpeg opens pictures as one-frame videos, through formats like "jpeg_pipe". */
    val isPicture get() = format.endsWith("_pipe") || format == "image2"

    val defaultAudio get() = audio.firstOrNull { it.isDefault } ?: audio.firstOrNull()

    companion object {
        fun parse(output: String): MediaInfo {
            var format = ""
            var duration = 0.0
            var video: VideoTrack? = null
            val audio = mutableListOf<AudioTrack>()
            val subtitles = mutableListOf<SubtitleTrack>()
            var keyframes = emptyList<Double>()
            var complete = false
            var frames = 0
            var start: Double? = null

            for (line in output.lineSequence()) {
                val f = line.split('\t')
                when (f[0]) {
                    "format" -> format = f[1]
                    "duration" -> duration = f[1].toDouble()
                    "video" -> video = VideoTrack(
                        index = f[1].toInt(), codec = f[2], profile = f[3].toInt(), level = f[4].toInt(),
                        width = f[5].toInt(), height = f[6].toInt(), pixelFormat = f[7], fps = f[8].toDouble(),
                        interlaced = f[9] == "1", hdr = f[10] == "1", rotation = f[11].toInt(),
                        pixelShape = f.getOrNull(12)?.toDoubleOrNull()?.takeIf { it > 0 } ?: 1.0,
                    )
                    "audio" -> audio += AudioTrack(
                        index = f[1].toInt(), codec = f[2], profile = f[3].toInt(), channels = f[4].toInt(),
                        sampleRate = f[5].toInt(), isDefault = f[6] == "1", language = f[7], title = f[8],
                    )
                    "subtitle" -> subtitles += SubtitleTrack(
                        index = f[1].toInt(), codec = f[2], isText = f[3] == "1", isDefault = f[4] == "1",
                        isForced = f[5] == "1", language = f[6], title = f[7],
                    )
                    "keyframes" -> keyframes = f.drop(1).map { it.toDouble() }.sorted()
                    "scanned" -> {
                        frames = f[1].toInt()
                        start = f[2].toDouble().takeIf { it >= 0 }
                    }
                    "end" -> complete = true
                }
            }
            if (!complete) throw MediaException("This file couldn't be read. It may be damaged or incomplete.")
            return MediaInfo(format, duration, video, audio, subtitles, keyframes, frames, start)
        }
    }
}

/** An error whose message is written for the person using the app. */
class MediaException(message: String, cause: Throwable? = null) : Exception(message, cause)
