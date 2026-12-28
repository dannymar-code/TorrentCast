package io.github.dannymarcode.torrentcast.core

import java.util.Locale

/** How hard the phone works when converting. */
enum class Quality(val maxHeight: Int, val preset: String, val maxRate: Int) {
    FULL_HD(1080, "superfast", 12000),

    /** The same size for about 40% less work, at the cost of a little sharpness and more data. */
    QUICK(1080, "ultrafast", 12000),
    LIGHT(720, "ultrafast", 6000),
}

/** Builds FFmpeg command lines. Kept free of Android so it can be tested on a desktop. */
object Commands {
    /** Room FFmpeg makes at the very beginning for the run-in of AAC sound, which is 1024 samples. */
    const val START_SHIFT = 1024.0 / 48000

    /** Replaced by tests to see what happens when a phone doesn't have one. */
    var chipEncoder = "h264_mediacodec"

    /**
     * Writes segments [first]..end as `N.ts` files into [outputDir].
     *
     * Timestamps stay those of the original file (-copyts), so segments made by
     * separate runs, before and after a seek, still line up on the TV.
     */
    fun segments(plan: Plan, input: String, first: Int, outputDir: String, quality: Quality, takesOverFromStart: Boolean = false): List<String> = buildList {
        val origin = plan.segments[first].start
        val video = plan.info.video!!
        val copy = plan.mode == Mode.REPACKAGE
        val chip = !copy && plan.settings.useChip
        val output = plan.output(quality)
        val halfFrame = 0.5 / output.rate.fps
        // MKV jumps aim 0.13 s early for video with B-frames, so allow for that or they land one keyframe short.
        val mkvJump = copy && first > 0 && plan.info.isMatroska

        add("-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-copyts", "-start_at_zero")
        if (mkvJump) add("-noaccurate_seek")
        // Copying: land just past the keyframe so rounding can't select the one before.
        // Converting: land just before the frame so rounding can't drop it.
        if (first > 0) add("-ss", seconds(if (mkvJump) origin + 0.15 else if (copy) origin + 0.02 else origin - halfFrame))
        add("-i", input)

        val burnIn = plan.burnIn
        if (burnIn != null && !copy) {
            val overlay = "[0:${burnIn.index}]scale=${video.width}:-2[sub];" +
                "[0:${video.index}][sub]overlay=0:H-h:eof_action=pass,${videoFilter(plan, quality)}[v]"
            add("-filter_complex", overlay, "-map", "[v]")
        } else {
            add("-map", "0:${video.index}")
            if (!copy) add("-vf", videoFilter(plan, quality))
        }
        plan.audio?.let { add("-map", "0:${it.index}") }
        add("-sn", "-dn", "-map_metadata", "-1", "-map_chapters", "-1")

        val laterStarts = plan.segments.drop(first + 1).map { it.start }
        if (copy) {
            add("-c:v", "copy")
        } else if (chip) {
            // Chips aim for a data rate rather than a quality, so give them plenty.
            val bitrate = (output.width * output.height * output.rate.fps * 0.18 / 1000).toInt().coerceIn(2000, 14000)
            add(
                "-c:v", chipEncoder, "-b:v", "${bitrate}k", "-bitrate_mode", "vbr", "-profile:v", "high",
                "-level", if (output.rate.fps <= 30.5) "4.1" else "4.2", "-g", "600", "-bf", "0", "-restart_on_forced", "1",
            )
            if (laterStarts.isNotEmpty()) add("-force_key_frames", laterStarts.joinToString(",") { seconds(it - halfFrame) })
        } else {
            add(
                "-c:v", "libx264", "-preset", quality.preset, "-crf", "20",
                "-maxrate", "${quality.maxRate}k", "-bufsize", "${quality.maxRate * 3 / 2}k",
                "-profile:v", "high", "-level", if (plan.settings.isAutomatic || output.rate.fps <= 30.5) "4.1" else "4.2", "-sc_threshold", "0", "-g", "600",
                // Without B-frames, picture and sound start together in every segment. Otherwise players
                // need the segment before the one they want, which doubles the wait after a jump.
                "-bf", "0",
            )
            if (laterStarts.isNotEmpty()) add("-force_key_frames", laterStarts.joinToString(",") { seconds(it - halfFrame) })
        }
        if (plan.audio != null) {
            // An inaccurate jump leaves some earlier sound to trim.
            val trim = if (mkvJump) "atrim=start=${seconds(origin)}," else ""
            add("-af", "${trim}aresample=async=1000", "-c:a", "aac", "-ac", "2", "-ar", "48000", "-b:a", "192k")
        }

        add("-max_muxing_queue_size", "4096", "-f", "segment", "-segment_format", "mpegts")
        // One continuous stream cut into files, rather than a new stream in each, which players can trip over.
        add("-individual_header_trailer", "0")
        // FFmpeg shifts a run from the very beginning by a little, so one that takes over from it has to match
        // or there would be an uneven frame at the join.
        if (takesOverFromStart && plan.audio != null) add("-output_ts_offset", seconds(START_SHIFT))
        if (laterStarts.isEmpty()) {
            add("-segment_time", "1000000")
        } else {
            // Split times count from the first packet. Aim slightly early: the split waits for a keyframe.
            add("-segment_times", laterStarts.joinToString(",") { seconds(it - origin - 0.1) })
        }
        add("-segment_start_number", first.toString(), "$outputDir/%d.ts")
    }

    /** Turns one MPEG-TS segment into fragmented MP4 without touching picture, sound or timing. */
    fun fragment(plan: Plan, segment: String, output: String): List<String> = buildList {
        add("-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-copyts", "-i", segment, "-map", "0:v:0")
        if (plan.audio != null) add("-map", "0:a:0", "-bsf:a", "aac_adtstoasc")
        add("-c", "copy", "-tag:v", "hvc1", "-avoid_negative_ts", "disabled", "-f", "mp4", "-use_editlist", "0")
        // The header has to wait (delay_moov) for the first sound, or it lacks what players need to decode it.
        add("-movflags", "+frag_custom+delay_moov+default_base_moof+frag_discont+skip_trailer", output)
    }

    fun textSubtitles(input: String, streamIndex: Int, output: String): List<String> = listOf(
        "-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-i", input,
        "-map", "0:$streamIndex", "-c:s", "webvtt", "-f", "webvtt", output,
    )

    private fun videoFilter(plan: Plan, quality: Quality): String {
        val video = plan.info.video!!
        val output = plan.output(quality)
        return listOfNotNull(
            "yadif".takeIf { video.interlaced },
            "fps=${output.rate}",
            "scale=${output.width}:${output.height}",
            "setsar=1",
            // The layout that video chips are most likely to accept.
            if (plan.settings.useChip) "format=nv12" else "format=yuv420p",
        ).joinToString(",")
    }

    /**
     * Compares one second of a converted [segment] with the original and prints how alike they are.
     * Both are shown at the original's size, so detail lost by shrinking counts too.
     */
    fun similarity(plan: Plan, input: String, index: Int, segment: String, quality: Quality): List<String> {
        val video = plan.info.video!!
        val rate = plan.output(quality).rate
        val size = Output.unscaled(video, rate)
        val same = "scale=${size.width}:${size.height},setsar=1,format=yuv420p,setpts=PTS-STARTPTS"
        val start = plan.segments[index].start
        return buildList {
            add("-hide_banner", "-nostdin", "-copyts", "-start_at_zero")
            if (index > 0) add("-ss", seconds(start - 0.5 / rate.fps))
            add("-i", input, "-i", segment, "-filter_complex")
            val deinterlace = if (video.interlaced) "yadif," else ""
            add("[0:${video.index}]${deinterlace}fps=$rate,$same[a];[1:v]$same[b];[b][a]ssim=shortest=1")
            add("-frames:v", rate.fps.toInt().coerceAtLeast(1).toString(), "-an", "-f", "null", "-")
        }
    }

    private fun MutableList<String>.add(vararg args: String) {
        addAll(args)
    }

    private fun seconds(value: Double) = String.format(Locale.ROOT, "%.6f", value)
}
