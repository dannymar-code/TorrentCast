package io.github.dannymarcode.torrentcast.core

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The two native programs shipped with the app. */
class Tools(private val ffmpeg: String, private val probe: String) {

    fun probe(url: String, scan: Boolean = false): MediaInfo {
        val command = if (scan) listOf(probe, "--scan", url) else listOf(probe, url)
        val process = ProcessBuilder(command).start()
        val errors = LastLines(process)
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (process.waitFor() != 0) {
            throw MediaException("This file couldn't be opened. It may be damaged, or not a video.", Exception(errors.text()))
        }
        return MediaInfo.parse(output)
    }

    /** Pulls a text subtitle track out as WebVTT, the format cast devices understand. */
    fun extractSubtitles(url: String, streamIndex: Int, output: File) {
        val partial = File(output.path + ".part")
        val job = start(Commands.textSubtitles(url, streamIndex, partial.path))
        val finished = job.process.waitFor(5, TimeUnit.MINUTES)
        if (!finished) job.stop()
        if (!finished || job.process.exitValue() != 0 || !partial.renameTo(output)) {
            partial.delete()
            throw MediaException("Those subtitles couldn't be read.", Exception(job.errors()))
        }
    }

    /** Rewraps one segment for H.265. Quick, as nothing is encoded. */
    fun fragment(plan: Plan, segment: File, output: File): Boolean {
        val job = start(Commands.fragment(plan, segment.path, output.path))
        if (!job.process.waitFor(30, TimeUnit.SECONDS)) job.stop()
        return job.exitCode == 0
    }

    /** How alike a converted segment is to the original, from 0 to 1. Null if it couldn't be measured. */
    fun similarity(plan: Plan, url: String, index: Int, segment: File, quality: Quality): Double? {
        val job = start(Commands.similarity(plan, url, index, segment.path, quality))
        if (!job.process.waitFor(1, TimeUnit.MINUTES)) job.stop()
        return Regex("SSIM.*All:([0-9.]+)").find(job.errors())?.groupValues?.get(1)?.toDoubleOrNull()
    }

    fun start(arguments: List<String>): Job {
        val process = ProcessBuilder(listOf(ffmpeg) + arguments).start()
        process.outputStream.close()
        thread(isDaemon = true, name = "ffmpeg-out") { runCatching { process.inputStream.use { it.readBytes() } } }
        return Job(process, LastLines(process))
    }

    class Job(val process: Process, private val lastLines: LastLines) {
        fun errors() = lastLines.text()

        val exitCode: Int? get() = try {
            process.exitValue()
        } catch (_: IllegalThreadStateException) {
            null
        }

        /**
         * Ends the program at once. On Android even destroyForcibly only asks (SIGTERM), so FFmpeg is
         * patched to take that as final. Never waits for long, as others may be waiting for the caller.
         */
        fun stop() {
            repeat(5) {
                process.destroyForcibly()
                if (runCatching { process.waitFor(400, TimeUnit.MILLISECONDS) }.getOrDefault(true)) return
            }
        }
    }

    /** Drains stderr so the program never blocks on it, keeping the end for error reports. */
    class LastLines(process: Process) {
        private val lines = ArrayDeque<String>()
        private val reader = thread(isDaemon = true, name = "ffmpeg-err") {
            runCatching {
                process.errorStream.bufferedReader().forEachLine {
                    synchronized(lines) {
                        lines.addLast(it)
                        if (lines.size > 30) lines.removeFirst()
                    }
                }
            }
        }

        fun text(): String {
            reader.join(500)
            return synchronized(lines) { lines.joinToString("\n") }
        }
    }
}
