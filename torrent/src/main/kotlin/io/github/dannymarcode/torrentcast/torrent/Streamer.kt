package io.github.dannymarcode.torrentcast.torrent

import io.github.dannymarcode.torrentcast.core.MediaSource
import java.io.IOException
import java.util.BitSet
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.min

/** What [Streamer] needs from a torrent client. */
interface Pieces {
    val pieceLength: Int

    /**
     * Replaces any earlier wishes: get [soonest] first, in that order, and after those
     * everything in [onwards] from its beginning to its end.
     */
    fun fetch(soonest: List<Int>, onwards: IntRange)

    /** The contents of a piece that has arrived. Can take a moment. */
    fun read(piece: Int): ByteArray

    /** Asks the client directly, in case the news that a piece arrived was lost. */
    fun hasArrived(piece: Int): Boolean
}

/**
 * Lets files inside a torrent be read as if they were already here.
 *
 * Torrents normally arrive in a jumbled order. This keeps track of where each reader is, asks for
 * the pieces they need next, and makes a reader wait when it gets to something that isn't here yet.
 */
class Streamer(private val pieces: Pieces) {
    private inner class Cursor(val file: StreamedFile, var at: Long, val stillWanted: () -> Boolean) {
        var piece = -1
        var usedAt = ++clock
        var waitingSince: Long? = null
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val here = BitSet()
    private val cursors = mutableListOf<Cursor>()
    private var clock = 0L
    private var lastAsked: Pair<List<Int>, IntRange>? = null
    private var failure: String? = null

    /** The video. Everything else, such as a subtitle file, is only fetched when it is read. */
    private var main: StreamedFile? = null

    /** What to get along with, or after, a certain main file. */
    private var queue: Pair<StreamedFile, List<StreamedFile>>? = null

    /** The most recently used pieces, because one reader takes many small bites out of each. */
    private val recent = LinkedHashMap<Int, ByteArray>(16, 0.75f, true)
    private val loading = Any()

    /** [offset] is where the file begins within the torrent. */
    fun file(offset: Long, size: Long, isMain: Boolean): StreamedFile = lock.withLock {
        StreamedFile(offset, size).also {
            if (isMain) main = it
            plan()
        }
    }

    /** Makes an earlier file the one being watched again. */
    fun watch(file: StreamedFile) = lock.withLock {
        if (main === file) return
        main = file
        plan()
    }

    /**
     * Files that are wanted after the main one. Getting them ready early matters when they are small,
     * as asking for one at a time would leave the connection idle in between.
     */
    fun queue(files: List<StreamedFile>) = lock.withLock {
        queue = main?.let { it to files }
        plan()
    }

    fun arrived(piece: Int) = arrived(listOf(piece))

    fun arrived(some: Iterable<Int>) = lock.withLock {
        some.forEach(here::set)
        plan()
        changed.signalAll()
    }

    /** Ends every wait. Reading fails from now on, with [reason]. */
    fun fail(reason: String) = lock.withLock {
        failure = reason
        changed.signalAll()
    }

    /** Works out what is needed next and passes it on if that has changed. Call while holding the lock. */
    private fun plan() {
        val soonest = LinkedHashSet<Int>()
        val newestFirst = cursors.sortedByDescending { it.usedAt }
        // Whoever is stuck comes first.
        newestFirst.filter { it.waitingSince != null }.forEach { soonest += it.piece }
        val video = main
        if (video != null) {
            // Players read the very beginning and then the very end, where many files keep their index.
            soonest += video.firstPiece
            soonest += video.lastPiece
            if (video.size > INDEX_BYTES) soonest += piece(video.offset + video.size - INDEX_BYTES)..video.lastPiece
            video.focus?.let { soonest += window(video, it) }
        }
        newestFirst.forEach { soonest += window(it.file, it.at) }
        soonest.removeAll { here[it] }
        // Only while the same file is the main one. Something being watched shouldn't have to share.
        val after = queue?.takeIf { it.first === video }?.second.orEmpty().filter { here.nextClearBit(it.firstPiece) <= it.lastPiece }
        after.forEach { file ->
            var next = here.nextClearBit(file.firstPiece)
            while (next <= file.lastPiece && soonest.size < MOST_AT_ONCE) {
                soonest += next
                next = here.nextClearBit(next + 1)
            }
        }

        val onwards = if (video == null) {
            IntRange.EMPTY
        } else {
            val playhead = piece(video.offset + video.playhead)
            val next = here.nextClearBit(playhead)
            val skipped = here.nextClearBit(video.firstPiece)
            when {
                // One after another, or they would all be nearly done for a long time.
                next <= video.lastPiece -> next..max(video.lastPiece, after.maxOfOrNull { it.lastPiece } ?: 0)
                // Everything from here to the end has arrived, so fill in what was jumped over.
                skipped <= video.lastPiece -> skipped..video.lastPiece
                after.isNotEmpty() -> after.minOf { here.nextClearBit(it.firstPiece) }..after.maxOf { it.lastPiece }
                else -> IntRange.EMPTY
            }
        }
        val asking = soonest.take(MOST_AT_ONCE) to onwards
        if (asking != lastAsked) {
            lastAsked = asking
            pieces.fetch(asking.first, asking.second)
        }
    }

    private fun piece(at: Long) = (at / pieces.pieceLength).toInt()

    private fun window(file: StreamedFile, at: Long): IntRange {
        val first = piece(at)
        val count = (WINDOW_BYTES / pieces.pieceLength).toInt().coerceIn(2, 24)
        return first..min(first + count, file.lastPiece)
    }

    /** Waits for [piece] if need be. */
    private fun contents(cursor: Cursor, piece: Int): ByteArray {
        try {
            var rounds = 0
            while (true) {
                lock.withLock {
                    failure?.let { throw IOException(it) }
                    if (cursor.piece != piece) {
                        cursor.piece = piece
                        cursor.usedAt = ++clock
                        cursor.file.passed(cursor.at)
                        plan()
                    }
                    if (here[piece]) return@withLock true
                    if (cursor.waitingSince == null) {
                        cursor.waitingSince = System.nanoTime()
                        plan()
                    }
                    changed.awaitNanos(WAIT_NANOS)
                    here[piece]
                }.let { if (it) return load(piece) }
                if (!cursor.stillWanted()) throw IOException("nobody is waiting for this any more")
                if (++rounds % 8 == 0 && pieces.hasArrived(piece)) arrived(piece)
            }
        } finally {
            lock.withLock { cursor.waitingSince = null }
        }
    }

    private fun load(piece: Int): ByteArray = synchronized(loading) {
        recent[piece] ?: pieces.read(piece).also { data ->
            recent[piece] = data
            while (recent.size > 2 && recent.values.sumOf { it.size.toLong() } > MEMORY_BYTES) recent.remove(recent.keys.first())
        }
    }

    /** One file inside the torrent. */
    inner class StreamedFile internal constructor(internal val offset: Long, override val size: Long) : MediaSource {
        internal val firstPiece = piece(offset)
        internal val lastPiece = piece(offset + max(size, 1) - 1)

        /** Where in the file the watching is happening, which is where the rest gets downloaded from. */
        internal var playhead = 0L

        /** Somewhere that is about to be needed but isn't being read yet. */
        internal var focus: Long? = null

        /** A quick look at the index near the end is not where the watching is. */
        internal fun passed(at: Long) {
            val position = at - offset
            if (this !== main || position >= size - max(INDEX_BYTES, size / 50)) return
            // A reader starting over from the beginning to look something up shouldn't undo a jump that is being prepared.
            if (focus?.let { position < it - WINDOW_BYTES } == true) return
            playhead = position
            focus = null
        }

        /** Gets ready for reading at [position], ahead of anything else. */
        fun prepareFor(position: Long) = lock.withLock {
            focus = position.coerceIn(0, size - 1)
            playhead = focus!!
            plan()
        }

        /** How many bytes from [position] on have arrived without a gap. */
        fun readyFrom(position: Long): Long = lock.withLock {
            val start = offset + position.coerceIn(0, size)
            if (position >= size) return 0
            val gap = here.nextClearBit(piece(start))
            val end = if (gap > lastPiece) offset + size else gap.toLong() * pieces.pieceLength
            (end - start).coerceAtLeast(0)
        }

        val isComplete: Boolean get() = lock.withLock { here.nextClearBit(firstPiece) > lastPiece }

        /** From 0 to 1. */
        val progress: Double
            get() = lock.withLock { here.get(firstPiece, lastPiece + 1).cardinality().toDouble() / (lastPiece - firstPiece + 1) }

        val missingBytes: Long get() = (size * (1 - progress)).toLong()

        override fun open(): MediaSource.Reader = open { true }

        override fun open(stillWanted: () -> Boolean): MediaSource.Reader {
            val cursor = lock.withLock { Cursor(this, offset, stillWanted) }
            return object : MediaSource.Reader {
                private var listed = false

                override fun isReady(position: Long) = position >= size || lock.withLock { here[piece(offset + position)] }

                override fun read(position: Long, buffer: ByteArray, length: Int): Int {
                    if (position >= size) return -1
                    val at = offset + position
                    lock.withLock {
                        cursor.at = at
                        if (!listed) cursors += cursor
                        listed = true
                    }
                    val data = contents(cursor, piece(at))
                    val within = (at % pieces.pieceLength).toInt()
                    val count = minOf(length.toLong(), (data.size - within).toLong(), size - position).toInt()
                    if (count <= 0) throw IOException("piece ${piece(at)} is only ${data.size} bytes")
                    System.arraycopy(data, within, buffer, 0, count)
                    return count
                }

                override fun close() = lock.withLock {
                    cursors -= cursor
                    // Nothing new to fetch, but what it wanted soonest may no longer matter.
                    if (failure == null) plan()
                }
            }
        }
    }

    private companion object {
        /** How far ahead of a reader to hurry things along. */
        const val WINDOW_BYTES = 24L * 1024 * 1024
        const val INDEX_BYTES = 2L * 1024 * 1024
        const val MEMORY_BYTES = 40L * 1024 * 1024
        const val MOST_AT_ONCE = 40
        const val WAIT_NANOS = 250_000_000L
    }
}
