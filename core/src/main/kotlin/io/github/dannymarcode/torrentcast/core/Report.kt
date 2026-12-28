package io.github.dannymarcode.torrentcast.core

import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** One line of the comparison between the file and what the TV gets. */
data class Change(val name: String, val original: String, val onTv: String) {
    val same: Boolean get() = original == onTv
}

/** Puts what happens to a video into words. */
object Report {
    fun changes(plan: Plan, fileSize: Long, quality: Quality, bitrate: Long?): List<Change> {
        val info = plan.info
        val video = info.video ?: return emptyList()
        val converted = plan.mode == Mode.CONVERT
        val output = plan.output(quality)
        val fileRate = if (info.duration > 0) (fileSize * 8 / info.duration).toLong() else 0
        return buildList {
            val size = "${video.width} × ${video.height}"
            add(Change("Picture size", size, if (converted) "${output.width} × ${output.height}" else size))
            add(Change("Frames a second", frames(video.fps), frames(if (converted) output.rate.fps else video.fps)))
            add(Change("Video format", codec(video.codec), if (converted) "H.264" else codec(video.codec)))
            val colour = "${video.bitDepth}-bit" + if (video.hdr) " HDR" else ""
            add(Change("Colour", colour, if (converted) "8-bit" else colour))
            plan.audio?.let {
                val sound = "${codec(it.codec)} ${channels(it.channels)}"
                add(Change("Sound", sound, if (plan.mode == Mode.DIRECT) sound else "AAC stereo"))
            }
            val total = megabits(fileRate)
            add(Change("Data rate", total, if (plan.mode == Mode.DIRECT) total else bitrate?.let(::megabits) ?: "Shown once playing"))
            add(Change("Container", container(info), if (plan.mode == Mode.DIRECT) container(info) else "HLS stream"))
        }
    }

    /** What to expect on screen, in a sentence or three. */
    fun expectation(plan: Plan, quality: Quality): String {
        val video = plan.info.video ?: return ""
        if (plan.mode == Mode.DIRECT) return "Identical to the original. The TV reads your file directly."
        if (plan.mode == Mode.REPACKAGE) {
            return "The picture is identical to the original. Only the wrapper around it changes, and the sound becomes stereo."
        }
        val output = plan.output(quality)
        val shrunk = min(output.width, output.height) < min(video.width, video.height) * 0.95
        return buildList {
            add(
                when {
                    shrunk && plan.settings.maxHeight != null -> "Softer than the original, because you picked a smaller size."
                    quality == Quality.QUICK ->
                        "Close to the original. Your phone is busy, so it's converting a little less carefully to keep up."
                    quality == Quality.LIGHT && shrunk ->
                        "Softer than the original. Your phone couldn't convert at full size quickly enough, so it dropped to 720p."
                    shrunk -> "Sharp, but with less fine detail than the original because it's made smaller for the TV."
                    else -> "Very close to the original. It's saved again at high quality, so most people won't see a difference."
                },
            )
            if (video.fps > output.rate.fps * 1.5) add("Fast movement is a little less fluid, as every second frame is dropped.")
            if (video.hdr) add("Colours look washed out, because this file is HDR.")
        }.joinToString(" ")
    }

    /** Why this video can't be sent as it is, or null if it can. */
    fun reason(plan: Plan): String? {
        val video = plan.info.video ?: return null
        val device = plan.device
        return when (plan.mode) {
            Mode.DIRECT -> null
            Mode.REPACKAGE -> "This TV can show the picture, but not the way it's stored with its sound in this file."
            Mode.CONVERT -> when {
                plan.burnIn != null -> "These subtitles are pictures, so they have to be drawn onto the video."
                video.codec != "h264" -> "Not every Chromecast can play ${codec(video.codec)} video."
                video.bitDepth > 8 -> "Chromecasts can't play ${video.bitDepth}-bit H.264."
                video.interlaced -> "This recording is interlaced, which needs smoothing out first."
                max(video.width, video.height) > device.maxWidth || min(video.width, video.height) > device.maxHeight + 8 ->
                    "The picture is bigger than this TV accepts."
                video.fps > 30.5 -> "This TV can't play ${frames(video.fps)} frames a second at this size."
                video.rotation != 0 -> "The video is stored sideways and has to be turned."
                plan.settings.changesPicture -> "The size or frame rate you picked can only be made by converting."
                else -> "The TV wouldn't play this file as it is."
            }
        }
    }

    /** Film and European TV rates don't divide evenly into the 60 pictures a second most Chromecasts output. */
    fun smoothnessTip(plan: Plan): String? {
        val video = plan.info.video ?: return null
        val fps = if (plan.mode == Mode.CONVERT) plan.output(Quality.FULL_HD).rate.fps else video.fps
        return if (fps in 24.9..25.1 || fps in 49.9..50.1) {
            "This video runs at ${frames(fps)} frames a second. If movement looks uneven, turn on 50Hz HDMI mode for your " +
                "Chromecast in the Google Home app's video settings."
        } else {
            null
        }
    }

    fun similarity(value: Double): String {
        val words = when {
            value >= 0.98 -> "hard to tell apart"
            value >= 0.95 -> "very close"
            value >= 0.90 -> "slightly softer"
            else -> "noticeably softer"
        }
        return "%.1f%% like the original, which is %s".format(Locale.ROOT, value * 100, words)
    }

    fun limits(device: DeviceProfile): String =
        "Up to ${device.maxHeight}p at ${if (device.maxHeight > 720) device.maxFpsFullHd.toInt() else 60} frames a second"

    fun codec(name: String): String = when (name) {
        "h264" -> "H.264"
        "hevc" -> "H.265"
        "mpeg4" -> "MPEG-4"
        "mpeg2video" -> "MPEG-2"
        "aac" -> "AAC"
        "ac3" -> "Dolby Digital"
        "eac3" -> "Dolby Digital Plus"
        "truehd" -> "Dolby TrueHD"
        "opus" -> "Opus"
        "vorbis" -> "Vorbis"
        else -> name.uppercase(Locale.ROOT)
    }

    fun channels(count: Int): String = when (count) {
        1 -> "mono"
        2 -> "stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> "$count channels"
    }

    private fun container(info: MediaInfo) = when {
        info.isMatroska -> "MKV or WebM"
        info.isMp4 -> "MP4"
        info.isTransportStream -> "TS"
        else -> info.format.substringBefore(',').uppercase(Locale.ROOT)
    }

    fun frames(fps: Double) = "%.3f".format(Locale.ROOT, fps).trimEnd('0').trimEnd('.')

    private fun megabits(bits: Long) = "%.1f Mbps".format(Locale.ROOT, bits / 1e6)
}
