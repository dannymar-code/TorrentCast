package io.github.dannymarcode.torrentcast.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** How a video gets to the TV, cheapest first. */
enum class Mode {
    /** The Chromecast reads the original file. */
    DIRECT,

    /** The picture is untouched; it is put in a new wrapper and the sound becomes stereo AAC. */
    REPACKAGE,

    /** The picture is re-encoded to H.264 as it plays. */
    CONVERT,
}

/** What a cast device is known to decode. Unknown devices get the oldest Chromecast's limits. */
data class DeviceProfile(
    val maxWidth: Int = 1920,
    val maxHeight: Int = 1080,
    /** Fastest frame rate accepted above 720p. */
    val maxFpsFullHd: Double = 30.5,
    val vp9: Boolean = false,
    /** Whether Google lists H.265 for it. Null if the device isn't one TorrentCast knows. */
    val hevc: Boolean? = null,
) {
    companion object {
        fun forModel(model: String?): DeviceProfile {
            val name = model.orEmpty().lowercase()
            return when {
                "nest hub" in name && "max" !in name || "home hub" in name ->
                    DeviceProfile(maxWidth = 1280, maxHeight = 720, hevc = false)
                "ultra" in name || "google tv" in name || "chromecast hd" in name ->
                    DeviceProfile(maxFpsFullHd = 60.5, vp9 = true, hevc = true)
                // Generations 1 to 3 all call themselves this.
                name == "chromecast" -> DeviceProfile(hevc = false)
                else -> DeviceProfile()
            }
        }
    }
}

enum class FrameRate { AUTOMATIC, FULL, HALF }

/** What the person watching has chosen. The defaults are Automatic and must stay the safest option. */
data class StreamSettings(
    /** Send H.265 video untouched. Only some TVs can play it. */
    val keepHevc: Boolean = false,
    val maxHeight: Int? = null,
    val frameRate: FrameRate = FrameRate.AUTOMATIC,
    /** Convert with the phone's video chip instead of its processor. */
    val useChip: Boolean = false,
    /** Lower the quality part way if the phone gets too busy to keep up. */
    val easeOff: Boolean = false,
) {
    val isAutomatic: Boolean get() = this == StreamSettings()

    /** Experimental choices about how to convert, which make no difference to anything else. */
    val hasExtras: Boolean get() = useChip || easeOff

    fun withoutExtras() = copy(useChip = false, easeOff = false)

    /** Settings that can only be met by converting. */
    val changesPicture: Boolean get() = maxHeight != null || frameRate != FrameRate.AUTOMATIC

    companion object {
        /** Heights worth offering for [video]: nothing larger than the file or the TV. */
        fun heights(video: VideoTrack, device: DeviceProfile): List<Int> {
            val full = Output.of(video, device, Quality.FULL_HD)
            // Compare by width as well, since a wide film has fewer lines than its nominal size.
            return listOf(1080, 720, 480).filter { it <= full.height || it * 16 / 9 <= full.width }
        }

        /**
         * Rates worth offering. Only the file's own and half of it, because dropping frames
         * unevenly makes movement stutter. Film is already too slow to halve.
         */
        fun frameRates(video: VideoTrack): List<Pair<FrameRate, Rate>> {
            val full = Rate.steady(video.fps, 60.5)
            val half = Rate.steady(video.fps, full.fps / 2 + 0.01)
            return listOfNotNull(FrameRate.FULL to full, (FrameRate.HALF to half).takeIf { half.fps > 20 })
        }
    }
}

/** A frame rate as an exact fraction, because 23.976 is really 24000/1001 and the difference adds up. */
data class Rate(val frames: Int, val per: Int) {
    val fps: Double get() = frames.toDouble() / per
    override fun toString() = "$frames/$per"

    companion object {
        private val standard =
            listOf(24000 to 1001, 24 to 1, 25 to 1, 30000 to 1001, 30 to 1, 48 to 1, 50 to 1, 60000 to 1001, 60 to 1)
                .map { Rate(it.first, it.second) }

        /** The steady rate to convert to. Phones record at a wandering rate, which gets rounded to a normal one. */
        fun steady(fps: Double, limit: Double): Rate {
            val nearest = standard.minBy { abs(it.fps - fps) }
            var rate = when {
                fps <= 0 -> Rate(30, 1)
                abs(nearest.fps - fps) / fps < 0.02 -> nearest
                fps > 23 -> standard.firstOrNull { it.fps >= fps } ?: Rate((fps * 1000).roundToInt(), 1000)
                else -> Rate((fps * 1000).roundToInt(), 1000)
            }
            // Halving drops every second frame, which stays smooth.
            while (rate.fps > limit) rate = if (rate.frames % 2 == 0) rate.copy(frames = rate.frames / 2) else rate.copy(per = rate.per * 2)
            return rate
        }
    }
}

/** What the converter produces. */
data class Output(val width: Int, val height: Int, val rate: Rate) {
    companion object {
        fun of(video: VideoTrack, device: DeviceProfile, quality: Quality, settings: StreamSettings = StreamSettings()): Output {
            val height = minOf(quality.maxHeight, device.maxHeight, settings.maxHeight ?: Int.MAX_VALUE)
            val rate = when (settings.frameRate) {
                FrameRate.AUTOMATIC -> rate(video, device)
                else -> StreamSettings.frameRates(video).lastOrNull { it.first == settings.frameRate }?.second ?: rate(video, device)
            }
            return fit(video, height * 16.0 / 9, height.toDouble(), rate)
        }

        fun unscaled(video: VideoTrack, rate: Rate) = fit(video, Double.MAX_VALUE, Double.MAX_VALUE, rate)

        private fun fit(video: VideoTrack, maxWidth: Double, maxHeight: Double, rate: Rate): Output {
            val sideways = video.rotation % 180 != 0
            val width = if (sideways) video.height.toDouble() else video.width * video.pixelShape
            val height = if (sideways) video.width * video.pixelShape else video.height.toDouble()
            val scale = min(1.0, min(maxWidth / width, maxHeight / height))
            // H.264 needs even sizes.
            val even = { size: Double -> max(2, (size * scale / 2 + 0.001).toInt() * 2) }
            return Output(even(width), even(height), rate)
        }

        /** Doesn't depend on the quality: dropping to 720p part way mustn't move the segment boundaries. */
        private fun rate(video: VideoTrack, device: DeviceProfile): Rate {
            val large = min(video.width, video.height) > 720 && min(Quality.FULL_HD.maxHeight, device.maxHeight) > 720
            return Rate.steady(video.fps, if (large) device.maxFpsFullHd else 60.5)
        }
    }
}

data class Segment(val start: Double, val duration: Double)

data class Plan(
    val mode: Mode,
    val info: MediaInfo,
    val audio: AudioTrack?,
    /** Picture-based subtitles to draw onto the video. */
    val burnIn: SubtitleTrack?,
    val device: DeviceProfile,
    val contentType: String,
    val segments: List<Segment>,
    val settings: StreamSettings = StreamSettings(),
) {
    /** H.265 has to be sent as fragmented MP4. Everything else goes as MPEG-TS, which all models take. */
    val fragmented: Boolean get() = mode == Mode.REPACKAGE && info.video?.codec == "hevc"

    fun output(quality: Quality): Output = Output.of(info.video!!, device, quality, settings)

    fun segmentAt(position: Double): Int =
        segments.indexOfLast { it.start <= position + 0.05 }.coerceAtLeast(0)
}

object Planner {
    private const val SEGMENT_SECONDS = 4.0
    private const val MAX_KEYFRAME_GAP = 20.0
    private const val PROFILE_AAC_LC = 1
    private val h264Profiles = setOf(66, 578, 77, 100)

    /** True when knowing the keyframes would avoid a conversion but the container has no usable index. */
    fun needsScan(info: MediaInfo, device: DeviceProfile, settings: StreamSettings = StreamSettings()): Boolean {
        val video = info.video ?: return false
        if (settings.changesPicture || !canCopyVideo(video, device) && !canKeepHevc(video, settings)) return false
        return info.isTransportStream ||
            info.isMatroska && copySegments(info.keyframes, info.duration) == null
    }

    fun plan(
        info: MediaInfo,
        fileName: String,
        device: DeviceProfile,
        audio: AudioTrack? = info.defaultAudio,
        burnIn: SubtitleTrack? = null,
        atLeast: Mode = Mode.DIRECT,
        settings: StreamSettings = StreamSettings(),
    ): Plan {
        if (info.isPicture) throw MediaException("That's a picture. TorrentCast only casts videos.")
        val video = info.video ?: throw MediaException("There's no video in this file.")
        if (info.duration <= 0) throw MediaException("This file couldn't be read. It may be damaged or incomplete.")

        fun result(mode: Mode, type: String, segments: List<Segment>) =
            Plan(mode, info, audio, burnIn, device, type, segments, settings)

        if (burnIn == null && atLeast == Mode.DIRECT && !settings.changesPicture) {
            directType(info, video, audio, fileName, device)?.let { return result(Mode.DIRECT, it, emptyList()) }
        }
        if (burnIn == null && atLeast <= Mode.REPACKAGE && !settings.changesPicture && video.rotation == 0 &&
            (canCopyVideo(video, device) || canKeepHevc(video, settings)) && (info.isMatroska || info.isMp4 || info.isTransportStream)
        ) {
            copySegments(info.keyframes, info.duration)?.let { return result(Mode.REPACKAGE, HLS_TYPE, it) }
        }
        return result(Mode.CONVERT, HLS_TYPE, evenSegments(info.duration, Output.of(video, device, Quality.FULL_HD, settings).rate))
    }

    private fun fits(video: VideoTrack, device: DeviceProfile): Boolean {
        val long = max(video.width, video.height)
        val short = min(video.width, video.height)
        val fpsLimit = if (short > 720) device.maxFpsFullHd else 60.5
        // Some encoders store 1080p as 1088 lines.
        return long <= device.maxWidth && short <= device.maxHeight + 8 && video.fps <= fpsLimit
    }

    private fun canCopyVideo(video: VideoTrack, device: DeviceProfile) =
        video.codec == "h264" && video.profile in h264Profiles &&
            video.pixelFormat in setOf("yuv420p", "yuvj420p") && !video.interlaced && fits(video, device)

    /** Main and Main 10 are the only kinds Google lists. */
    fun canKeepHevc(video: VideoTrack): Boolean =
        video.codec == "hevc" && video.profile in 1..2 && !video.interlaced && video.rotation == 0

    private fun canKeepHevc(video: VideoTrack, settings: StreamSettings) = settings.keepHevc && canKeepHevc(video)

    private fun directType(
        info: MediaInfo, video: VideoTrack, audio: AudioTrack?, fileName: String, device: DeviceProfile,
    ): String? {
        // The TV always plays the first audio track of a plain file.
        if (audio != null && audio != info.audio.first()) return null
        val stereo = audio == null || audio.channels <= 2
        if (info.isMp4 && canCopyVideo(video, device) && stereo &&
            (audio == null || audio.codec == "aac" && audio.profile == PROFILE_AAC_LC || audio.codec == "mp3")
        ) return "video/mp4"

        val webVideo = video.codec == "vp8" || video.codec == "vp9" && device.vp9 && video.profile == 0
        if (info.isMatroska && fileName.endsWith(".webm", ignoreCase = true) && webVideo && stereo &&
            fits(video, device) && (audio == null || audio.codec in setOf("vorbis", "opus"))
        ) return "video/webm"
        return null
    }

    /** Copied video can only be cut at its own keyframes. Null if they are missing or too far apart. */
    internal fun copySegments(keyframes: List<Double>, duration: Double): List<Segment>? {
        val usable = keyframes.filter { it < duration }
        if (usable.isEmpty() || usable.first() > 1.0) return null
        val starts = mutableListOf(0.0)
        for (t in usable.drop(1)) if (t - starts.last() >= SEGMENT_SECONDS) starts += t
        return toSegments(starts, duration).takeIf { all -> all.all { it.duration <= MAX_KEYFRAME_GAP } }
    }

    /**
     * Converted video is cut after a whole number of frames. Players place each segment at the time
     * the playlist gives, so if that were even slightly off there would be a stutter at every join.
     */
    internal fun evenSegments(duration: Double, rate: Rate): List<Segment> {
        val frames = max(1, (SEGMENT_SECONDS * rate.fps).roundToInt())
        val length = frames.toDouble() * rate.per / rate.frames
        val count = max(1, (duration / length).toInt())
        return toSegments((0 until count).map { it.toDouble() * frames * rate.per / rate.frames }.toMutableList(), duration)
    }

    private fun toSegments(starts: MutableList<Double>, duration: Double): List<Segment> {
        // A sliver at the end may turn out to contain nothing, so join it to the segment before.
        if (starts.size > 1 && duration - starts.last() < 1.0) starts.removeAt(starts.lastIndex)
        return starts.mapIndexed { i, start -> Segment(start, (starts.getOrNull(i + 1) ?: duration) - start) }
    }

    private const val HLS_TYPE = "application/x-mpegURL"
}
