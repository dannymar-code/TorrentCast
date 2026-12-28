package io.github.dannymarcode.torrentcast.core

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.min

/** A video file that can be read from any position. */
interface MediaSource {
    val size: Long
    fun open(): Reader

    /** For sources that may have to wait: gives up once [stillWanted] says nobody needs it any more. */
    fun open(stillWanted: () -> Boolean): Reader = open()

    interface Reader : Closeable {
        /** Reads up to [length] bytes at [position]. Returns the count, or -1 at the end. */
        fun read(position: Long, buffer: ByteArray, length: Int): Int

        /** False if reading at [position] would have to wait, because that part is still being downloaded. */
        fun isReady(position: Long): Boolean = true
    }
}

/**
 * The small web server the TV (and the converter) read from.
 *
 * Addresses contain a random token that changes for every video, so other
 * devices on the Wi-Fi can't guess their way to your files. The raw source
 * used by the converter is only served to the phone itself.
 */
class MediaServer : Closeable {
    /** One video being served. Withdraw it when it is no longer needed. */
    inner class Entry internal constructor(internal val source: MediaSource, internal val token: String) {
        @Volatile internal var directType: String? = null
        @Volatile internal var session: HlsSession? = null
        @Volatile internal var subtitles: File? = null

        /** Whether another device has asked for this. If not, the TV can't reach the phone. */
        @Volatile var contacted = false
            internal set

        /** Told about the TV's requests and how they were answered. */
        @Volatile var onRequest: (what: String, status: Int) -> Unit = { _, _ -> }

        fun serveDirect(contentType: String) { session = null; directType = contentType }
        fun serveSession(session: HlsSession) { directType = null; this.session = session }
        fun serveSubtitles(file: File?) { subtitles = file }

        fun directUrl(host: String) = "http://$host:$port/$token/video"
        fun playlistUrl(host: String) = "http://$host:$port/$token/index.m3u8"
        fun subtitlesUrl(host: String) = "http://$host:$port/$token/subtitles.vtt"
        fun sourceUrl() = "http://127.0.0.1:$port/$token/source"
        fun sourceUrl(run: Int) = "${sourceUrl()}/$run"

        fun withdraw() { entries.remove(token) }
    }

    private val socket = ServerSocket(0, 50)
    private val workers = Executors.newCachedThreadPool { Thread(it, "media-server").apply { isDaemon = true } }
    private val random = SecureRandom()

    private val entries = ConcurrentHashMap<String, Entry>()

    val port: Int get() = socket.localPort

    init {
        thread(isDaemon = true, name = "media-server-accept") {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: IOException) { continue }
                workers.execute { client.use { runCatching { handle(it) } } }
            }
        }
    }

    /** Starts serving a video at a fresh, unguessable address. */
    fun publish(source: MediaSource): Entry {
        val token = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        return Entry(source, token).also { entries[token] = it }
    }

    override fun close() {
        entries.clear()
        socket.close()
        workers.shutdownNow()
    }

    private class Request(val method: String, val path: List<String>, val range: String?, val local: Boolean)

    private fun handle(client: Socket) {
        client.soTimeout = 30_000
        client.tcpNoDelay = true
        val request = readRequest(client) ?: return
        val out = client.getOutputStream()
        val item = request.path.firstOrNull()?.let { entries[it] }
        if (request.method == "OPTIONS") return respond(out, 204, "text/plain", 0)
        if (request.method != "GET" && request.method != "HEAD") return respond(out, 405, "text/plain", 0)
        if (item == null) return notFound(out)
        if (!request.local) item.contacted = true
        val reply = { status: Int -> if (!request.local) item.onRequest(request.path.getOrNull(1).orEmpty(), status) }

        val name = request.path.getOrNull(1).orEmpty()
        if (!name.endsWith(".ts")) reply(200)
        val session = item.session
        val segment = name.removeSuffix(".ts").toIntOrNull()
        when {
            name == "source" && request.local -> {
                val run = request.path.getOrNull(2)?.toIntOrNull()
                val mayRead = { run == null || item.session?.awaitDemand(run) ?: true }
                val whileWaiting = { wait: () -> Int -> run?.let { item.session?.whileStarved(it, wait) } ?: wait() }
                sendFile(out, request, item.source, "application/octet-stream", { isWanted(item, client) }, mayRead, whileWaiting)
            }
            name == "video" ->
                item.directType?.let { sendFile(out, request, item.source, it, { isWanted(item, client) }) } ?: notFound(out)
            name == "index.m3u8" && session != null && session.plan.fragmented ->
                sendBytes(out, request, "application/x-mpegURL", Playlist.renderHevcMaster(session.plan, item.source.size).toByteArray())
            (name == "index.m3u8" || name == "video.m3u8") && session != null ->
                sendBytes(out, request, "application/x-mpegURL", session.playlist.toByteArray())
            name == "init.mp4" && session != null ->
                session.header()?.let { sendBytes(out, request, "video/mp4", it) } ?: notFound(out)
            name.endsWith(".m4s") && session != null -> {
                val part = name.removeSuffix(".m4s").toIntOrNull()?.let { session.fragment(it) { hasLeft(client) } }
                part?.let { sendBytes(out, request, "video/mp4", it.media) } ?: notFound(out)
            }
            name == "subtitles.vtt" ->
                item.subtitles?.let { sendBytes(out, request, "text/vtt; charset=utf-8", it.readBytes()) } ?: notFound(out)
            name.endsWith(".ts") && segment != null && session != null -> {
                // Open before anything can delete it; the data stays readable afterwards.
                val file = session.segment(segment) { hasLeft(client) }
                val stream = file?.let { runCatching { it.inputStream() }.getOrNull() }
                reply(if (stream == null) 404 else 200)
                if (stream == null) return notFound(out)
                stream.use {
                    respond(out, 200, "video/mp2t", it.channel.size())
                    if (request.method == "GET") it.copyTo(out, BUFFER)
                }
            }
            else -> notFound(out)
        }
    }

    /** Whether it is worth waiting for a part of the video that hasn't been downloaded yet. */
    private fun isWanted(item: Entry, client: Socket) = entries[item.token] === item && !hasLeft(client)

    /** Whether the other end gave up waiting, which players do when jumping elsewhere. */
    private fun hasLeft(client: Socket): Boolean = try {
        client.soTimeout = 1
        client.getInputStream().read() < 0
    } catch (_: SocketTimeoutException) {
        false
    } catch (_: IOException) {
        true
    }

    private fun readRequest(client: Socket): Request? {
        val input = BufferedInputStream(client.getInputStream())
        val first = readLine(input)?.split(' ') ?: return null
        if (first.size < 2) return null
        var range: String? = null
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            if (line.startsWith("range:", ignoreCase = true)) range = line.substringAfter(':').trim()
        }
        val path = first[1].substringBefore('?').trim('/').split('/')
        return Request(first[0], path, range, client.inetAddress.isLoopbackAddress)
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0 || line.length > 8192) return null
            if (c == '\n'.code) return line.toString().trimEnd('\r')
            line.append(c.toChar())
        }
    }

    private fun sendFile(
        out: OutputStream, request: Request, source: MediaSource, type: String, stillWanted: () -> Boolean,
        mayRead: () -> Boolean = { true }, whileWaiting: (() -> Int) -> Int = { it() },
    ) {
        val size = source.size
        val range = request.range?.let { parseRange(it, size) }
        if (request.range != null && range == null) {
            return respond(out, 416, type, 0, "Content-Range: bytes */$size")
        }
        val start = range?.first ?: 0L
        val end = range?.last ?: (size - 1)
        val length = end - start + 1
        if (range != null) respond(out, 206, type, length, "Content-Range: bytes $start-$end/$size")
        else respond(out, 200, type, length)
        if (request.method == "HEAD") return

        val buffer = ByteArray(BUFFER)
        source.open(stillWanted).use { reader ->
            var position = start
            while (position <= end && mayRead()) {
                val length = min(buffer.size.toLong(), end - position + 1).toInt()
                val read = { reader.read(position, buffer, length) }
                val count = if (reader.isReady(position)) read() else whileWaiting(read)
                if (count <= 0) break
                out.write(buffer, 0, count)
                position += count
            }
        }
    }

    private fun sendBytes(out: OutputStream, request: Request, type: String, body: ByteArray) {
        respond(out, 200, type, body.size.toLong())
        if (request.method == "GET") out.write(body)
        out.flush()
    }

    private fun notFound(out: OutputStream) = respond(out, 404, "text/plain", 0)

    private fun respond(out: OutputStream, status: Int, type: String, length: Long, vararg extra: String) {
        val headers = listOf(
            "HTTP/1.1 $status ${REASONS[status]}",
            "Content-Type: $type",
            "Content-Length: $length",
            "Accept-Ranges: bytes",
            "Cache-Control: no-store",
            // The player on the Chromecast is a web page, so it needs permission to read from here.
            "Access-Control-Allow-Origin: *",
            "Access-Control-Allow-Headers: Content-Type, Accept-Encoding, Range",
            "Access-Control-Expose-Headers: Content-Length, Content-Range",
            "Connection: close",
        ) + extra
        out.write((headers.joinToString("\r\n") + "\r\n\r\n").toByteArray())
        out.flush()
    }

    companion object {
        private const val BUFFER = 256 * 1024
        private val REASONS = mapOf(
            200 to "OK", 204 to "No Content", 206 to "Partial Content", 404 to "Not Found",
            405 to "Method Not Allowed", 416 to "Range Not Satisfiable",
        )

        internal fun parseRange(header: String, size: Long): LongRange? {
            val spec = header.removePrefix("bytes=").substringBefore(',').trim()
            val from = spec.substringBefore('-').toLongOrNull()
            val to = spec.substringAfter('-', "").toLongOrNull()
            val range = when {
                from != null -> from..min(to ?: (size - 1), size - 1)
                to != null -> maxOf(0, size - to) until size
                else -> return null
            }
            return range.takeIf { !it.isEmpty() && it.first < size }
        }

        /** The phone's address on the same network as [device]. */
        fun addressFacing(device: InetAddress): String? {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            for (network in interfaces) for (address in network.interfaceAddresses) {
                val mine = address.address
                if (mine.address.size == 4 && device.address.size == 4 &&
                    samePrefix(mine.address, device.address, address.networkPrefixLength.toInt())
                ) return mine.hostAddress
            }
            // Different subnets can still be routed to each other.
            return runCatching {
                java.net.DatagramSocket().use { it.connect(device, 9); it.localAddress.hostAddress }
            }.getOrNull()?.takeIf { it != "0.0.0.0" }
        }

        internal fun samePrefix(a: ByteArray, b: ByteArray, bits: Int): Boolean =
            (0 until bits).all { i -> (a[i / 8].toInt() xor b[i / 8].toInt()) shr (7 - i % 8) and 1 == 0 }
    }
}
