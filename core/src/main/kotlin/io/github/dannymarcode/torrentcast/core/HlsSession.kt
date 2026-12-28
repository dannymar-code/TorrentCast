package io.github.dannymarcode.torrentcast.core

import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Produces video segments on demand for one playback.
 *
 * An FFmpeg run writes segments in order. When something is wanted that no run
 * will reach soon (a jump), a new run starts there. A run that the TV is still
 * waiting on is kept until it delivers: stopping it early would fail that request,
 * and a TV that retries would then have the two places fighting over one run.
 *
 * Runs are kept only a little ahead of the TV by pausing the reads of the source
 * file, and segments already watched are deleted, so storage use stays small.
 */
class HlsSession(
    val plan: Plan,
    private val tools: Tools,
    private val directory: File,
    private val log: ActivityLog = ActivityLog(),
    /** How long to stay at a lighter quality before trying a better one. Doubles each time it has to drop. */
    private var holdNanos: Long = HOLD_NANOS,
    /** Gives the address a run should read the source from. Reads must go through [awaitDemand]. */
    private val sourceUrl: (run: Int) -> String,
) {
    private class Run(
        val id: Int, val first: Int, val quality: Quality, val directory: File, val job: Tools.Job,
        /** Whether it began at the very beginning, or carries on from one that did. */
        val fromStart: Boolean,
    ) {
        /** Segments below this have been deleted. */
        var keptFrom = first

        /** The segment being written. Everything before it is finished. */
        var writing = first

        /** The furthest segment asked for. */
        var wanted = first

        /** Requests waiting for this run right now. */
        var waiting = 0

        private val begun = System.nanoTime()
        private var paused = 0L
        private var pausedSince: Long? = null

        /** Time spent working when each segment was finished. */
        private val finished = ArrayDeque<Long>()

        /** The run that took over from this one at a different quality. */
        var replacedBy: Run? = null

        fun pause() { if (pausedSince == null) pausedSince = System.nanoTime() }

        fun resume() {
            pausedSince?.let { paused += System.nanoTime() - it }
            pausedSince = null
        }

        fun worked(): Long {
            val now = System.nanoTime()
            return now - begun - paused - (pausedSince?.let { now - it } ?: 0)
        }

        /** How long the current segment has been in the works. */
        fun sinceLast(): Long = worked() - (finished.lastOrNull() ?: 0)

        /** Seconds of video per second of work lately, or null until there's enough to go on. */
        fun pace(segments: List<Segment>): Double? {
            // The first one also includes starting up, so only count from when it was done.
            if (finished.size < 2) return null
            val span = (finished.last() - finished.first()) / 1e9
            val made = (writing - finished.size + 1 until writing).sumOf { segments[it].duration }
            val lately = made / span.coerceAtLeast(0.001)
            // A segment that is overdue says more than those before it.
            val current = segments.getOrNull(writing)?.let { it.duration / (sinceLast() / 1e9).coerceAtLeast(0.001) } ?: lately
            return minOf(lately, current)
        }

        fun file(n: Int) = File(directory, "$n.ts")

        fun refresh() {
            while (file(writing + 1).exists()) {
                writing++
                finished.addLast(worked())
                if (finished.size > 4) finished.removeFirst()
            }
        }

        fun isReady(n: Int): Boolean {
            if (n < keptFrom) return false
            refresh()
            // Android may clear temporary files when storage runs low, so make sure it's still there.
            return (n < writing || n == writing && job.exitCode == 0) && file(n).exists()
        }

        /** Whether waiting on this run will give segment [n] sooner than starting over. */
        fun willReach(n: Int): Boolean =
            isReady(n) || n >= writing && n <= writing + PATIENCE && job.exitCode == null
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val runs = mutableListOf<Run>()
    private var runCount = 0
    private var closed = false

    /** The run getting ready for a jump that the TV hasn't been told about yet. */
    private var ahead: Run? = null

    @Volatile
    var quality = Quality.FULL_HD
        private set

    @Volatile
    var lastError: String? = null
        private set

    /** Called once if the video chip stops working part way, with the reason. */
    var onChipFailed: (String) -> Unit = {}

    private val usesChip = plan.mode == Mode.CONVERT && plan.settings.useChip
    private var chipReported = false

    /** The best quality this phone managed at the start. Never goes above it later. */
    private var best = Quality.FULL_HD
    private var qualityChangedAt = System.nanoTime()

    val playlist: String = Playlist.render(plan.segments, plan.fragmented)

    /**
     * Gets the first segments ready before the TV is told to play. If the phone can't
     * convert at full quality fast enough to keep up, drops to a lighter setting.
     * [checkAgainst] is the address of the original, for checking a video chip's work.
     */
    fun prepare(first: Int, checkAgainst: String? = null, onQualityLowered: () -> Unit = {}) {
        await(first)
        val second = first + 1
        if (plan.mode != Mode.CONVERT || second >= plan.segments.size) {
            if (usesChip && checkAgainst != null) checkChip(first, checkAgainst)
            return
        }
        val begun = System.nanoTime()
        val starvedBefore = starvedNanos.get()
        await(second)
        val elapsed = ((System.nanoTime() - begun - (starvedNanos.get() - starvedBefore)) / 1e9).coerceAtLeast(0.001)
        val speed = plan.segments[second].duration / elapsed
        log.add("converts at %.1fx".format(speed))
        if (usesChip) {
            if (speed < COMFORTABLE_SPEED) throw chipProblem("only managed %.1fx".format(speed))
            if (checkAgainst != null) checkChip(second, checkAgainst)
            return
        }
        // Someone who picked 1080p themselves gets 1080p.
        if (speed < COMFORTABLE_SPEED && quality == Quality.FULL_HD && plan.settings.maxHeight != 1080) {
            quality = Quality.LIGHT
            onQualityLowered()
            lock.withLock {
                runs.toList().forEach(::end)
                if (!closed) start(first)
            }
            await(first)
        }
        best = quality
    }

    /**
     * Video chips differ from phone to phone, so look at what this one made before showing it:
     * it has to start on exactly the right frame, have every frame, and look like the original.
     */
    private fun checkChip(n: Int, source: String) {
        val sample = File(directory, "check.ts")
        val fromStart = lock.withLock { runs.lastOrNull()?.fromStart == true }
        try {
            lock.withLock { (segment(n) ?: throw chipProblem("nothing to check")).copyTo(sample, overwrite = true) }
            val info = tools.probe(sample.path, scan = true)
            val want = plan.segments[n]
            val frames = (want.duration * plan.output(quality).rate.fps).roundToInt()
            val shift = if (fromStart && plan.audio != null) Commands.START_SHIFT else 0.0
            val start = info.scannedStart?.minus(MPEG_TS_OFFSET + shift)
            if (start == null || abs(start - want.start) > 0.004) throw chipProblem("part $n starts at $start, not ${want.start}")
            // The very last segment ends wherever the file does.
            if (n < plan.segments.lastIndex && info.scannedFrames != frames) {
                throw chipProblem("part $n has ${info.scannedFrames} frames, not $frames")
            }
            val alike = tools.similarity(plan, source, n, sample, quality) ?: throw chipProblem("couldn't compare")
            log.add("video chip checked: %.1f%% alike".format(alike * 100))
            if (alike < LOOKS_RIGHT) throw chipProblem("only %.0f%% alike".format(alike * 100))
        } finally {
            sample.delete()
        }
    }

    private fun chipProblem(reason: String): MediaException {
        log.add("video chip: $reason")
        return MediaException("Your phone's video chip didn't manage this video.", Exception(reason))
    }

    /**
     * Gets segment [n] ready for a jump, while the TV carries on with what it has.
     * False if a newer jump took over.
     */
    fun prepareJump(n: Int): Boolean {
        lock.withLock {
            if (closed) return false
            ahead?.takeIf { !it.willReach(n) && it.waiting == 0 }?.let(::end)
            ahead = runs.firstOrNull { it.willReach(n) } ?: start(n)
        }
        return segment(n) != null
    }

    private fun await(n: Int): File =
        segment(n) ?: throw MediaException("This video couldn't be prepared for the TV.", Exception(lastError ?: "no output"))

    /**
     * Waits for segment [n]. Null if it can't be made, or [hasLeft] says that whoever
     * asked has stopped waiting.
     */
    fun segment(n: Int, hasLeft: () -> Boolean = { false }): File? = lock.withLock {
        if (n !in plan.segments.indices || closed) return null
        val begun = System.nanoTime()
        var restarts = 0
        var run = runs.firstOrNull { it.willReach(n) } ?: start(n)
        run.wanted = n
        run.waiting++
        changed.signalAll()

        try {
            while (!closed) {
                if (run !in runs) {
                    val next = run.replacedBy ?: return null
                    run.waiting--
                    run = next
                    run.waiting++
                    continue
                }
                if (run.isReady(n)) {
                    val waited = (System.nanoTime() - begun) / 1e9
                    if (waited > 1) log.add("part $n ready after %.1f s".format(waited))
                    forgetWatched(run, n)
                    if (run === ahead) ahead = null
                    // This is where the TV is now, so other runs are finished with.
                    runs.filter { it !== run && it !== ahead && it.waiting == 0 }.forEach(::end)
                    return adjust(run).file(n)
                }
                val exit = run.job.exitCode
                if (exit != null) {
                    lastError = run.job.errors()
                    log.add("converter stopped with $exit at part ${run.writing}: ${lastError?.takeLast(200)}")
                    if (usesChip && exit != 0) return chipStopped("it stopped with $exit")
                    // A finished run without this segment means the file ended early.
                    if (exit == 0 || restarts++ > 0) return null
                    run.waiting--
                    end(run)
                    run = start(n)
                    run.waiting++
                } else if (usesChip && run.sinceLast() > CHIP_PATIENCE_NANOS) {
                    return chipStopped("it hung")
                } else if (adjust(run) !== run) {
                    continue
                } else if (hasLeft()) {
                    log.add("TV stopped waiting for part $n after %.1f s".format((System.nanoTime() - begun) / 1e9))
                    return null
                }
                changed.awaitNanos(POLL_NANOS)
            }
            null
        } finally {
            run.waiting--
        }
    }

    /**
     * Segment [n] as fragmented MP4, split into the header that every segment shares and the
     * media itself. Null in the same cases as [segment].
     */
    fun fragment(n: Int, hasLeft: () -> Boolean = { false }): Fragment? {
        // Taken while holding the lock, as the segment could be deleted at any time after.
        val copy = File(directory, "fragment-$n-${System.nanoTime()}.ts")
        val made = File(copy.path + ".mp4")
        try {
            lock.withLock {
                val source = segment(n, hasLeft) ?: return null
                source.copyTo(copy)
            }
            if (!tools.fragment(plan, copy, made)) {
                log.add("couldn't wrap part $n")
                return null
            }
            return Fragment.split(made.readBytes())
        } finally {
            copy.delete()
            made.delete()
        }
    }

    /** The header is the same wherever it comes from, so use whichever segment is on hand. */
    fun header(): ByteArray? {
        header?.let { return it }
        val n = lock.withLock { runs.onEach { it.refresh() }.lastOrNull { it.writing > it.keptFrom }?.let { it.writing - 1 } } ?: 0
        return fragment(n)?.header?.also { header = it }
    }

    @Volatile private var header: ByteArray? = null

    private fun chipStopped(reason: String): File? {
        log.add("video chip: $reason")
        if (!chipReported) {
            chipReported = true
            thread(isDaemon = true) { onChipFailed(reason) }
        }
        return null
    }

    /**
     * If asked to, keeps up when the phone gets busy or hot: if it's falling behind and the lead over the TV is
     * running out, carries on from the next segment at a lighter quality. Goes back up once things
     * have been comfortable for a few minutes. Returns the run to use from now on.
     */
    private fun adjust(run: Run): Run {
        if (!plan.settings.easeOff || plan.mode != Mode.CONVERT || run === ahead || run !in runs || run.job.exitCode != null) return run
        val pace = run.pace(plan.segments) ?: return run
        val lead = run.writing - run.wanted
        val order = if (usesChip) listOf(Quality.FULL_HD, Quality.LIGHT) else Quality.entries
        val at = order.indexOf(run.quality)
        val falling = lead <= 4 && pace < 1.0 || lead <= 2 && pace < 1.15
        // Someone who picked 1080p themselves keeps 1080p.
        val lowest = if (plan.settings.maxHeight == 1080) order.lastIndex - 1 else order.lastIndex
        val now = System.nanoTime()
        if (falling && at < lowest) {
            log.add("only %.1fx with %d parts in hand, so easing off to %s".format(pace, lead, order[at + 1]))
            // Each time it happens, wait longer before trying to go back up.
            holdNanos = min(holdNanos * 2, HOLD_NANOS * 16)
            return replace(run, order[at + 1])
        }
        if (at > order.indexOf(best) && lead >= AHEAD - 2 && pace > ROOM_TO_SPARE && now - qualityChangedAt > holdNanos) {
            log.add("%.1fx, so going back up to %s".format(pace, order[at - 1]))
            return replace(run, order[at - 1])
        }
        return run
    }

    /** Carries on from the segment [run] is making, keeping those it has finished. */
    private fun replace(run: Run, quality: Quality): Run {
        run.refresh()
        if (run.writing > plan.segments.lastIndex) return run
        this.quality = quality
        qualityChangedAt = System.nanoTime()
        run.job.stop()
        val next = launch(run.writing, takesOverFromStart = run.fromStart)
        for (n in run.keptFrom until run.writing) run.file(n).renameTo(next.file(n))
        next.keptFrom = run.keptFrom
        next.wanted = run.wanted
        run.replacedBy = next
        end(run)
        return next
    }

    /** Called before each read of the source by run [id]. False means the run is over. */
    fun awaitDemand(id: Int): Boolean = lock.withLock {
        while (!closed) {
            val run = runs.firstOrNull { it.id == id } ?: return false
            run.refresh()
            val jump = ahead
            val limit = when {
                // Give a jump the phone's full attention, unless the TV needs this too.
                jump != null && jump !== run -> if (run.waiting > 0) run.wanted else -1
                else -> run.wanted + AHEAD
            }
            if (run.writing <= limit) {
                run.resume()
                return true
            }
            run.pause()
            changed.awaitNanos(POLL_NANOS)
        }
        false
    }

    /** Time that runs have spent waiting for their source to be downloaded, which says nothing about the phone's speed. */
    private val starvedNanos = AtomicLong()

    /** Does a read of the source by run [id] that has to wait for a download, without counting it as slow work. */
    fun whileStarved(id: Int, read: () -> Int): Int {
        val begun = System.nanoTime()
        lock.withLock { runs.firstOrNull { it.id == id }?.pause() }
        try {
            return read()
        } finally {
            starvedNanos.addAndGet(System.nanoTime() - begun)
            lock.withLock { runs.firstOrNull { it.id == id }?.resume() }
        }
    }

    /** Seconds of video produced per second of work, or null if it's too early to say. */
    fun speed(): Double? = lock.withLock {
        val run = runs.lastOrNull() ?: return null
        run.refresh()
        val made = plan.segments.subList(run.first, run.writing).sumOf { it.duration }
        val worked = run.worked() / 1e9
        if (made < 8 || worked <= 0) null else run.pace(plan.segments) ?: (made / worked)
    }

    /** Average bits per second of the segments on hand. */
    fun bitrate(): Long? = lock.withLock {
        val run = runs.lastOrNull() ?: return null
        run.refresh()
        val made = run.keptFrom until run.writing
        val seconds = made.sumOf { plan.segments[it].duration }
        if (seconds <= 0) null else (made.sumOf { run.file(it).length() } * 8 / seconds).toLong()
    }

    /** Compares a converted segment with the original. Takes a few seconds. */
    fun similarity(url: String): Double? {
        val copy = File(directory, "sample.ts")
        val (index, quality) = lock.withLock {
            val run = runs.onEach { it.refresh() }.lastOrNull { it.writing > it.keptFrom } ?: return null
            val index = run.writing - 1
            run.file(index).copyTo(copy, overwrite = true)
            index to run.quality
        }
        return try {
            tools.similarity(plan, url, index, copy, quality)
        } finally {
            copy.delete()
        }
    }

    fun close() = lock.withLock {
        closed = true
        runs.toList().forEach(::end)
        directory.deleteRecursively()
        changed.signalAll()
    }

    private fun start(first: Int): Run {
        // Two at once is all a phone should be asked to do. Drop unneeded ones, then the oldest.
        runs.filter { it.waiting == 0 && it !== ahead }.forEach(::end)
        while (runs.size > 1) end(runs.first())
        return launch(first)
    }

    private fun launch(first: Int, takesOverFromStart: Boolean = false): Run {
        val id = ++runCount
        val target = File(directory, "run$id").apply { mkdirs() }
        log.add("starting at part $first (${plan.segments[first].start.toInt()} s)")
        val job = tools.start(Commands.segments(plan, sourceUrl(id), first, target.path, quality, takesOverFromStart))
        return Run(id, first, quality, target, job, first == 0 || takesOverFromStart).also { runs += it }
    }

    private fun end(run: Run) {
        runs -= run
        if (ahead === run) ahead = null
        run.job.stop()
        run.directory.deleteRecursively()
        changed.signalAll()
    }

    private fun forgetWatched(run: Run, current: Int) {
        while (run.keptFrom < current - BEHIND) run.file(run.keptFrom++).delete()
    }

    private companion object {
        const val AHEAD = 8
        const val BEHIND = 8
        const val PATIENCE = 3
        const val COMFORTABLE_SPEED = 1.4
        const val POLL_NANOS = 50_000_000L
        const val HOLD_NANOS = 90_000_000_000L
        const val CHIP_PATIENCE_NANOS = 20_000_000_000L

        /** Going up a step roughly doubles the work, so there has to be well over twice the speed needed. */
        const val ROOM_TO_SPARE = 2.8

        /** Even grainy films score well above this. A garbled or misaligned picture is far below. */
        const val LOOKS_RIGHT = 0.8

        /** FFmpeg starts every MPEG-TS stream at 1.4 seconds. */
        const val MPEG_TS_OFFSET = 1.4
    }
}
