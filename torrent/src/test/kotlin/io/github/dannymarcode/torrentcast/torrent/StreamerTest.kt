package io.github.dannymarcode.torrentcast.torrent

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/** A pretend torrent client that delivers a piece only when told to. */
private class PretendPieces(override val pieceLength: Int, private val data: ByteArray) : Pieces {
    @Volatile var soonest = emptyList<Int>()
    @Volatile var onwards = IntRange.EMPTY
    val arrived = mutableSetOf<Int>()
    var reads = 0
    val count = (data.size + pieceLength - 1) / pieceLength

    override fun fetch(soonest: List<Int>, onwards: IntRange) {
        this.soonest = soonest
        this.onwards = onwards
    }

    override fun read(piece: Int): ByteArray {
        check(piece in arrived) { "read piece $piece before it was here" }
        reads++
        return data.copyOfRange(piece * pieceLength, minOf(data.size, (piece + 1) * pieceLength))
    }

    override fun hasArrived(piece: Int) = piece in arrived

    /** What a client would download next. */
    fun next(): Int? = soonest.firstOrNull() ?: onwards.firstOrNull { it !in arrived }
}

class StreamerTest {
    private val mega = 1024 * 1024
    private val data = Random(1).nextBytes(200 * mega)

    /** The video starts part way into a piece, as files in a torrent usually do. */
    private val offset = 3L * mega + 12345
    private val size = 180L * mega + 77
    private val client = PretendPieces(mega, data)
    private val streamer = Streamer(client)
    private val file = streamer.file(offset, size, isMain = true)

    private fun deliver(piece: Int) {
        client.arrived += piece
        streamer.arrived(piece)
    }

    private fun deliverUntil(done: () -> Boolean): Int {
        var delivered = 0
        while (!done()) {
            deliver(client.next() ?: error("nothing left to ask for"))
            check(++delivered < 1000)
        }
        return delivered
    }

    private fun read(position: Long, length: Int): ByteArray = file.open().use { reader ->
        val buffer = ByteArray(length)
        val into = ByteArray(100_000)
        var done = 0
        while (done < length) {
            val count = reader.read(position + done, into, minOf(into.size, length - done))
            check(count > 0)
            into.copyInto(buffer, done, 0, count)
            done += count
        }
        buffer
    }

    private fun expected(position: Long, length: Int) =
        data.copyOfRange((offset + position).toInt(), (offset + position).toInt() + length)

    @Test fun `asks for the beginning and the end first, then everything in order`() {
        assertEquals(3, client.soonest.first())
        assertTrue("the last piece is asked for early: ${client.soonest}", 183 in client.soonest.take(2))
        assertEquals(3..183, client.onwards)
        val order = generateSequence { client.next()?.also(::deliver) }.toList()
        assertEquals("each piece once", (3..183).toSet(), order.toSet())
        assertEquals(181, order.size)
        val middle = order.filter { it in 4..180 }
        assertEquals("the rest is in order", middle.sorted(), middle)
        assertTrue(file.isComplete)
        assertEquals(1.0, file.progress, 0.0)
        assertEquals(0, file.missingBytes)
    }

    @Test fun `gives exactly the bytes of the file`() {
        deliverUntil { file.isComplete }
        for ((position, length) in listOf(0L to 10, 0L to 3_000_000, mega - 12345L - 5 to 10, 100L * mega + 3 to 2_500_000, size - 500 to 500)) {
            assertArrayEquals("$length at $position", expected(position, length), read(position, length))
        }
        file.open().use { assertEquals(-1, it.read(size, ByteArray(10), 10)) }
    }

    @Test fun `a reader waits for what isn't here and gets it first`() {
        val result = CompletableFuture<ByteArray>()
        thread { runCatching { read(120L * mega, 100) }.fold(result::complete, result::completeExceptionally) }
        val wanted = ((offset + 120L * mega) / mega).toInt()
        waitFor { client.soonest.firstOrNull() == wanted }
        assertFalse(result.isDone)
        deliver(wanted)
        assertArrayEquals(expected(120L * mega, 100), result.get(5, TimeUnit.SECONDS))
    }

    @Test fun `after a jump it carries on from there and fills in the rest later`() {
        repeat(20) { deliver(client.next()!!) }
        file.prepareFor(100L * mega)
        val from = ((offset + 100L * mega) / mega).toInt()
        assertTrue("${client.soonest}", from in client.soonest)
        assertEquals(from, client.onwards.first)
        deliverUntil { file.readyFrom(100L * mega) > 40L * mega }
        assertFalse("the skipped part can wait", 60 in client.arrived)
        deliverUntil { file.isComplete }
    }

    @Test fun `looking at the index doesn't move the download to the end`() {
        repeat(8) { deliver(client.next()!!) }
        assertTrue(183 in client.arrived)
        read(size - 1000, 1000)
        assertTrue("${client.onwards}", client.onwards.first < 20)
    }

    @Test fun `knows how much is ready without a gap`() {
        assertEquals(0, file.readyFrom(0))
        listOf(3, 4, 6).forEach(::deliver)
        assertEquals(2L * mega - 12345, file.readyFrom(0))
        assertEquals(1, file.readyFrom(2L * mega - 12345 - 1))
        assertEquals(0, file.readyFrom(2L * mega - 12345))
        assertEquals(0, file.readyFrom(size))
    }

    @Test fun `small bites don't fetch the same piece again and again`() {
        deliverUntil { file.readyFrom(0) > 5L * mega }
        client.reads = 0
        file.open().use { reader -> for (i in 0 until 400) reader.read(i * 10_000L, ByteArray(10_000), 10_000) }
        assertTrue("${client.reads} reads", client.reads <= 5)
    }

    @Test fun `waiting ends when nobody wants it or the torrent fails`() {
        for (failing in listOf(false, true)) {
            var wanted = true
            val result = CompletableFuture<Throwable?>()
            thread { result.complete(runCatching { file.open { wanted }.use { it.read(90L * mega, ByteArray(10), 10) } }.exceptionOrNull()) }
            Thread.sleep(300)
            assertFalse(result.isDone)
            if (failing) streamer.fail("disk full") else wanted = false
            val error = result.get(3, TimeUnit.SECONDS)
            assertTrue("$error", error is IOException)
            if (failing) assertEquals("disk full", error!!.message)
        }
    }

    @Test fun `notices a piece even if the news of it got lost`() {
        val result = CompletableFuture<ByteArray>()
        thread { result.complete(read(50L * mega, 10)) }
        client.arrived += ((offset + 50L * mega) / mega).toInt()
        assertArrayEquals(expected(50L * mega, 10), result.get(6, TimeUnit.SECONDS))
    }

    @Test fun `a small file beside the video is fetched only when it is read`() {
        val subtitles = streamer.file(190L * mega, 5000, isMain = false)
        assertFalse(190 in client.soonest)
        val result = CompletableFuture<Int>()
        thread { subtitles.open().use { result.complete(it.read(0, ByteArray(9000), 9000)) } }
        waitFor { client.soonest.firstOrNull() == 190 }
        deliver(190)
        assertEquals(5000, result.get(5, TimeUnit.SECONDS))
        assertEquals(3..183, client.onwards)
    }

    @Test fun `files in the queue come along with the main one and carry on after it`() {
        val small = Streamer(client)
        val first = small.file(0, 3L * mega, isMain = true)
        val others = (1..5).map { small.file(it * 10L * mega, 2L * mega, isMain = false) }
        assertFalse("not before they're queued", 10 in client.soonest)
        small.queue(others)
        assertEquals("the main one first", listOf(0, 2, 1), client.soonest.take(3))
        assertEquals(listOf(10, 11, 20, 21, 30, 31, 40, 41, 50, 51), client.soonest.drop(3))
        assertEquals("in order to the last of them", 0..51, client.onwards)
        repeat(13) { client.next()!!.let { client.arrived += it; small.arrived(it) } }
        assertTrue(first.isComplete && others.all { it.isComplete })

        // Something being watched doesn't share.
        val watched = small.file(100L * mega, 50L * mega, isMain = true)
        small.queue(listOf(watched))
        val later = small.file(180L * mega, 5L * mega, isMain = false)
        small.queue(listOf(later))
        assertTrue(180 in client.soonest)
        small.watch(first)
        assertFalse(180 in client.soonest)
    }

    private fun waitFor(condition: () -> Boolean) {
        val until = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            check(System.nanoTime() < until) { "gave up waiting. soonest ${client.soonest}, onwards ${client.onwards}" }
            Thread.sleep(10)
        }
    }
}
