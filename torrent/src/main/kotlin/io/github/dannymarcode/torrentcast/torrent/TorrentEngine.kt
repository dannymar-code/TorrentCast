package io.github.dannymarcode.torrentcast.torrent

import io.github.dannymarcode.torrentcast.core.ActivityLog
import io.github.dannymarcode.torrentcast.core.MediaException
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.Operation
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.Vectors
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.FileErrorAlert
import org.libtorrent4j.alerts.PieceFinishedAlert
import org.libtorrent4j.alerts.ReadPieceAlert
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.alerts.TorrentAlert
import org.libtorrent4j.alerts.TorrentErrorAlert
import org.libtorrent4j.swig.add_torrent_params
import org.libtorrent4j.swig.bitfield
import org.libtorrent4j.swig.byte_vector
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.int_bitfield_map
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.settings_pack
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.max

/** How a download is going. [rate] is in bytes a second. */
data class Figures(val peers: Int, val rate: Long)

/** A torrent that was opened before. What it is gets remembered, but nothing that was downloaded. */
data class SavedTorrent(val id: String, val name: String)

/**
 * The torrent client. Only what has been opened is active: closing a torrent stops it completely,
 * and the client itself shuts down a minute after the last one.
 *
 * Each torrent gets a folder of its own inside [folder]. Unless [keepsData] says otherwise, what it has downloaded
 * is deleted when it is closed, leaving just enough to open it again without the link.
 * Everything here can take a while and belongs off the main thread, unless it says otherwise.
 */
class TorrentEngine(
    private val folder: File,
    private val log: ActivityLog = ActivityLog(),
    /** For tests, which keep to this machine. */
    private val adjustSettings: (SettingsPack) -> Unit = {},
    /** Whether what a torrent has downloaded is still wanted after it is closed. */
    private val keepsData: (id: String) -> Boolean = { false },
) : Closeable {
    private val session = SessionManager()
    private val open = ConcurrentHashMap<String, Torrent>()
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "torrents").apply { isDaemon = true } }
    private var shutdown: ScheduledFuture<*>? = null
    private val stateFile = File(folder, "client.state")
    @Volatile private var mayDownload = true

    init {
        folder.mkdirs()
        // Left over from being closed at a bad moment.
        folder.listFiles().orEmpty().filter { it.isDirectory && !File(it, PROGRESS).exists() }.forEach { it.deleteRecursively() }
        folder.listFiles().orEmpty().filterNot { keepsData(it.name) }.forEach { File(it, DATA).deleteRecursively() }
        session.addListener(object : AlertListener {
            override fun types() = LISTENING_FOR
            override fun alert(alert: Alert<*>) {
                val handle = (alert as? TorrentAlert<*>)?.handle() ?: return
                open.values.firstOrNull { it.handle == handle }?.heard(alert)
            }
        })
    }

    /** Opens a magnet link. */
    fun openLink(link: String): Torrent {
        val params = try {
            AddTorrentParams.parseMagnetUri(link)
        } catch (e: IllegalArgumentException) {
            throw MediaException("That magnet link isn't valid. It may have been cut off when it was copied.", e)
        }
        return add(params, Links.name(link)).also { File(File(folder, it.id), LINK).writeText(link) }
    }

    /** Opens the contents of a .torrent file. */
    fun openFile(contents: ByteArray): Torrent {
        val error = error_code()
        val params = add_torrent_params.load_torrent_buffer(Vectors.bytes2byte_vector(contents), error)
        if (error.value() != 0) throw MediaException("That torrent file couldn't be read. It may be damaged.", Exception(error.message()))
        return add(AddTorrentParams(params), null)
    }

    /** The torrent with this [id] if it is open. Can be called from anywhere. */
    fun current(id: String): Torrent? = open[id]

    /** Opens one that was used before. */
    @Synchronized fun openSaved(id: String): Torrent {
        open[id]?.let { return it }
        val params = readProgress(id) ?: throw MediaException("That torrent isn't in your list any more.")
        // The link names places to look, which may be all there is to go on if it was closed before meeting many others.
        val link = File(File(folder, id), LINK).takeIf { it.exists() }?.readText()
        val fromLink = link?.let { runCatching { AddTorrentParams.parseMagnetUri(it) }.getOrNull() }
        return add(fromLink ?: params, null)
    }

    /** Whether to use the network at all. Reading what has already arrived goes on working. */
    @Synchronized fun allowDownloading(allowed: Boolean) {
        if (allowed == mayDownload) return
        mayDownload = allowed
        log.add(if (allowed) "torrents may download" else "torrents paused, not on Wi-Fi")
        if (allowed) excepted.clear()
        open.values.forEach { it.settle() }
    }

    /** Torrents that are waiting for another. */
    private val held = ConcurrentHashMap.newKeySet<String>()

    /** Torrents that may download even when others may not. */
    private val excepted = ConcurrentHashMap.newKeySet<String>()

    private fun mayRun(id: String) = (mayDownload || id in excepted) && id !in held

    /** Finding out what is in a torrent takes next to nothing, so that is always allowed. */
    private fun shouldRun(id: String, filesKnown: Boolean) = mayRun(id) || !filesKnown && id !in held

    /** Makes one torrent wait, to leave the network to another. */
    @Synchronized fun hold(id: String, hold: Boolean) {
        if (if (hold) held.add(id) else held.remove(id)) open[id]?.settle()
    }

    /** Lets one torrent download although [allowDownloading] says no. Forgotten once it says yes, or the torrent is closed. */
    @Synchronized fun makeException(id: String, allowed: Boolean) {
        if (if (allowed) !mayDownload && excepted.add(id) else excepted.remove(id)) open[id]?.settle()
    }

    /** To be called when the phone moves to another network, because connections belong to the one they were made on. */
    @Synchronized fun networkChanged() {
        if (session.isRunning) session.reopenNetworkSockets()
    }

    @Synchronized private fun add(asked: AddTorrentParams, name: String?): Torrent {
        // A magnet link for a torrent of both kinds only has the older kind of hash, so prefer that.
        val hashes = asked.infoHashes
        val id = (if (hashes.hasV1()) hashes.v1 else hashes.best).toHex()
        open[id]?.let { return it }
        start()

        val home = File(folder, id)
        val params = readProgress(id)?.also { saved ->
            // The new link may know of more places to look.
            saved.trackers = (saved.trackers + asked.trackers).distinct()
            saved.peers(saved.peers() + asked.peers())
        } ?: asked
        params.savePath = File(home, DATA).apply { mkdirs() }.path
        params.torrentInfo?.let { info -> params.filePriorities(only(info.numFiles(), setOfNotNull(TorrentFile.likeliest(list(info))?.index))) }
        params.swig().set_piece_priorities(byte_vector())
        params.flags = params.flags
            .or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            .and_(TorrentFlags.AUTO_MANAGED.inv())
            .let { if (shouldRun(id, filesKnown = params.torrentInfo != null)) it.and_(TorrentFlags.PAUSED.inv()) else it.or_(TorrentFlags.PAUSED) }

        val error = error_code()
        val handle = session.swig().add_torrent(params.swig(), error)
        if (error.value() != 0) throw MediaException("That torrent couldn't be opened.", Exception(error.message()))
        log.add("opened torrent $id")
        val known = File(home, NAME).takeIf { it.exists() }?.readText()
        return Torrent(id, home, TorrentHandle(handle), known ?: name ?: "Torrent").also {
            open[id] = it
            it.settle()
            it.lookForFiles()
        }
    }

    private fun list(info: TorrentInfo): List<TorrentFile> {
        val files = info.files()
        return (0 until info.numFiles()).filterNot(files::padFileAt).map { TorrentFile(it, files.filePath(it), files.fileSize(it)) }
    }

    /** Priorities that leave out every file except [wanted]. */
    private fun only(count: Int, wanted: Set<Int>) = Array(count) { if (it in wanted) Priority.DEFAULT else Priority.IGNORE }

    private fun readProgress(id: String): AddTorrentParams? {
        val saved = File(File(folder, id), PROGRESS).takeIf { it.exists() } ?: return null
        val error = error_code()
        val params = libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(saved.readBytes()), error)
        if (error.value() != 0) return null
        if (File(File(folder, id), DATA).list().orEmpty().none { !it.endsWith(PARTS) }) {
            // It was saved while it still had its data.
            params.set_have_pieces(bitfield())
            params.set_verified_pieces(bitfield())
            params.set_unfinished_pieces(int_bitfield_map())
        }
        return AddTorrentParams(params)
    }

    private fun start() {
        shutdown?.cancel(false)
        if (session.isRunning) return
        // Remembers who it met last time, which finds others much sooner than starting from nothing.
        val params = stateFile.takeIf { it.exists() }?.let { runCatching { SessionParams(it.readBytes()) }.getOrNull() } ?: SessionParams()
        params.settings = params.settings.apply {
            connectionsLimit(150)
            // Enough to be a good neighbour without getting in the way of the TV.
            uploadRateLimit(500 * 1024)
            stopTrackerTimeout(1)
            alertQueueSize(10_000)
            setInteger(settings_pack.int_types.min_reconnect_time.swigValue(), RECONNECT_SECONDS)
            // It can't read Android's list of certificates, so checking would shut out every secure tracker. They only
            // suggest who to ask, and what arrives is always checked against the torrent itself.
            setBoolean(settings_pack.bool_types.validate_https_trackers.swigValue(), false)
            setBoolean(settings_pack.bool_types.close_redundant_connections.swigValue(), false)
            adjustSettings(this)
        }
        // The default maps files into memory and catches the faults that can cause. That takes over the signals which
        // Java relies on for its own purposes, and ends the whole app at random.
        params.setPosixDiskIO()
        session.start(params)
        log.add("torrent client started")
    }

    private var calledBackAt: Long? = null

    /**
     * Whoever shares a torrent hangs up once everything asked for has arrived, and is normally left alone for a while
     * after that. When more is wanted it's fine to call straight back, for a moment.
     */
    private fun callBack() = synchronized(timer) {
        val now = System.nanoTime()
        if (timer.isShutdown || calledBackAt?.let { now - it < 20_000_000_000 } == true) return@synchronized
        calledBackAt = now
        val wait = { seconds: Int ->
            if (session.isRunning) {
                session.applySettings(SettingsPack().setInteger(settings_pack.int_types.min_reconnect_time.swigValue(), seconds))
            }
        }
        wait(1)
        timer.schedule({ runCatching { wait(RECONNECT_SECONDS) } }, 10, TimeUnit.SECONDS)
    }

    /** Stops every torrent except those in [ids]. */
    fun keepOnly(ids: Set<String>) = open.keys.filter { it !in ids }.forEach(::close)

    @Synchronized fun close(id: String) {
        val torrent = open[id] ?: return
        torrent.finish()
        open.remove(id)
        excepted.remove(id)
        session.remove(torrent.handle)
        // The client may still be putting its last few pieces away.
        Thread.sleep(300)
        val clear = !keepsData(id)
        if (clear) clear(id)
        log.add("closed torrent $id" + if (clear) " and cleared its download" else "")
        if (open.isEmpty()) {
            shutdown?.cancel(false)
            shutdown = timer.schedule(::stop, 60, TimeUnit.SECONDS)
        }
    }

    /** Deletes what a closed torrent has downloaded. */
    @Synchronized fun clear(id: String) {
        if (!open.containsKey(id)) File(File(folder, id), DATA).deleteRecursively()
    }

    @Synchronized private fun stop() {
        if (open.isNotEmpty() || !session.isRunning) return
        runCatching { stateFile.writeBytes(session.saveState()) }
        session.stop()
        log.add("torrent client stopped")
    }

    fun saved(): List<SavedTorrent> = folder.listFiles().orEmpty()
        .filter { File(it, PROGRESS).exists() }
        .sortedByDescending { File(it, NAME).lastModified() }
        .map { home ->
            val name = runCatching { File(home, NAME).readText() }.getOrDefault("Torrent")
            SavedTorrent(home.name, name)
        }

    fun delete(id: String) {
        close(id)
        File(folder, id).deleteRecursively()
    }

    override fun close() {
        open.keys.toList().forEach(::close)
        shutdown?.cancel(false)
        stop()
        timer.shutdownNow()
    }

    inner class Torrent internal constructor(val id: String, private val home: File, internal val handle: TorrentHandle, name: String) : Pieces {
        @Volatile var name: String = name
            private set

        /** Null until they are known, which for a magnet link means finding someone who has them. */
        @Volatile var files: List<TorrentFile>? = null
            private set

        /** Something that stops it for good, such as a full phone. */
        @Volatile var problem: String? = null
            private set

        @Volatile override var pieceLength = 0
            private set

        private var offsets = emptyList<Long>()
        private val streamer by lazy { Streamer(this) }
        private val streams = mutableMapOf<Int, Streamer.StreamedFile>()
        private val reading = ConcurrentHashMap<Int, CompletableFuture<ByteArray>>()
        private val hurried = mutableSetOf<Int>()

        /**
         * Held for every call on [handle], which must not be used once the torrent has [ended]. Taken last: holding
         * it, nothing here waits for the streamer or for this object.
         */
        private val gate = Any()
        @Volatile private var ended = false
        private var savedAt = System.nanoTime()
        @Volatile private var saving: CountDownLatch? = null

        // Holds the gate throughout, as the details belong to the client and go when the torrent does.
        internal fun lookForFiles() = synchronized(gate) {
            if (files != null || ended) return@synchronized
            val info = handle.torrentFile()?.takeIf { it.isValid } ?: return@synchronized
            if (!mayRun(id)) handle.pause()
            val listed = info.files()
            pieceLength = info.pieceLength()
            offsets = (0 until info.numFiles()).map(listed::fileOffset)
            val found = list(info)
            // Begin with the likeliest file while someone chooses. Wanting nothing at all, even for a moment, makes the
            // client think it has finished, so it hangs up on everyone and doesn't call them back for a while.
            stretchPartFile()
            TorrentFile.likeliest(found)?.let { handle.prioritizeFiles(only(info.numFiles(), setOf(it.index))) }
            name = info.name()
            home.mkdirs()
            File(home, NAME).writeText(name)
            files = found
            save()
        }

        /**
         * Starts downloading [file] and lets it be read meanwhile. The [main] one is downloaded in
         * order from wherever it is being watched.
         */
        fun stream(file: TorrentFile, main: Boolean = true): Streamer.StreamedFile {
            waitUntilChecked()
            synchronized(this) {
                streams[file.index]?.let {
                    if (main) streamer.watch(it)
                    return it
                }
                return streams.getOrPut(file.index) {
                    val chosen = streams.keys + file.index
                    val first = streams.isEmpty()
                    val already = synchronized(gate) {
                        if (ended) throw MediaException("That torrent was closed.")
                        want(chosen)
                        if (first) whatIsHere() else emptyList()
                    }
                    if (first) streamer.arrived(already)
                    streamer.file(offsets[file.index], file.size, main).also { stayInTouch() }
                }
            }
        }

        /** Makes sure there is someone to ask, now that more is wanted. They may be about to hang up. */
        private fun stayInTouch() {
            // Fails only if the app is closing.
            runCatching { for (seconds in longArrayOf(0, 1, 3)) timer.schedule({ runCatching(::callIfAlone) }, seconds, TimeUnit.SECONDS) }
        }

        private fun callIfAlone() = synchronized(gate) {
            if (ended || !shouldRun(id, filesKnown = files != null)) return@synchronized
            val status = handle.status(true)
            if (status.numPeers() == 0 && !status.isFinished) callBack()
        }

        /** Has these [files] downloaded alongside and after the main one. Empty ones have nothing to download. */
        fun queue(files: List<TorrentFile>) {
            waitUntilChecked()
            synchronized(this) {
                val wanted = files.filter { it.size > 0 }
                val new = wanted.filter { it.index !in streams }
                if (new.isNotEmpty()) {
                    synchronized(gate) {
                        if (ended) return
                        want(streams.keys + new.map { it.index })
                    }
                    new.forEach { streams[it.index] = streamer.file(offsets[it.index], it.size, isMain = false) }
                    stayInTouch()
                }
                streamer.queue(wanted.mapNotNull { streams[it.index] })
            }
        }

        /** Files being downloaded, by index. */
        private var wanted = emptySet<Int>()

        private fun want(files: Set<Int>) {
            wanted = files
            stretchPartFile()
            handle.prioritizeFiles(only(offsets.size, files))
        }

        /**
         * Pieces that also hold a bit of a file nobody wants are kept in a "part file". Once that file is wanted after all,
         * its bit is moved out, and the client gives up on the whole torrent if the part file ends before the bit does. It
         * does whenever the piece has only half arrived. So it is made as long as it could ever be. The rest of it is
         * empty, which takes up no space, and what is still to come is written straight to the right place.
         */
        private fun stretchPartFile() {
            val count = offsets.size.takeIf { it > 0 }?.let { handle.torrentFile()?.numPieces() } ?: return
            val header = ((2 + count) * 4L + 1023) / 1024 * 1024
            val name = ".${handle.swig().info_hashes()._best.to_hex()}$PARTS"
            runCatching {
                RandomAccessFile(File(File(home, DATA).apply { mkdirs() }, name), "rw").use {
                    val full = header + count.toLong() * pieceLength
                    if (it.length() < full) it.setLength(full)
                }
            }.onFailure { log.add("couldn't prepare the part file: $it") }
        }

        @Volatile private var retries = 0

        /** For when that went wrong regardless. True if it's worth another try. */
        private fun tryAgain(): Boolean {
            if (home.usableSpace < 20_000_000 || retries >= 20) return false
            retries++
            val again = {
                synchronized(gate) {
                    if (!ended) {
                        handle.swig().clear_error()
                        want(wanted)
                        settle()
                        stayInTouch()
                    }
                }
            }
            return runCatching { timer.schedule({ runCatching(again) }, 300, TimeUnit.MILLISECONDS) }.isSuccess
        }

        /** After opening, the client looks at what is already on the phone. */
        private fun waitUntilChecked() {
            while (true) {
                val state = synchronized(gate) { if (ended) null else handle.status(true).state() }
                    ?: throw MediaException("That torrent was closed.")
                if (state in BUSY) Thread.sleep(100) else return
            }
        }

        private fun whatIsHere(): List<Int> {
            val status = handle.status(TorrentHandle.QUERY_PIECES)
            val count = handle.torrentFile().numPieces()
            if (status.isSeeding) return (0 until count).toList()
            val pieces = status.pieces()
            return (0 until minOf(count, pieces.size())).filter(pieces::getBit)
        }

        fun figures(): Figures = synchronized(gate) {
            if (ended) return@synchronized Figures(0, 0)
            val status = handle.status(true)
            Figures(status.numPeers(), status.downloadPayloadRate().toLong())
        }

        /** Runs or pauses, whichever it should be doing now. */
        internal fun settle() = synchronized(gate) {
            if (ended) return@synchronized
            // Someone paying for their data wants next to none of it spent on sharing.
            handle.uploadLimit = if (mayDownload) -1 else 20_000
            if (shouldRun(id, filesKnown = files != null)) handle.resume() else handle.pause()
        }

        // ---- For the streamer ----

        override fun fetch(soonest: List<Int>, onwards: IntRange) = synchronized(gate) {
            if (ended) return@synchronized
            (hurried - soonest.toSet()).forEach(handle::resetPieceDeadline)
            hurried.clear()
            hurried += soonest
            soonest.forEachIndexed { i, piece -> handle.setPieceDeadline(piece, i * max(200, pieceLength / 2600)) }
            if (!onwards.isEmpty()) handle.setSequentialRange(onwards.first, onwards.last)
        }

        override fun hasArrived(piece: Int): Boolean = synchronized(gate) { !ended && handle.havePiece(piece) }

        override fun read(piece: Int): ByteArray {
            var trouble: Throwable? = null
            repeat(4) {
                val answer = CompletableFuture<ByteArray>()
                synchronized(gate) {
                    if (ended) throw IOException("the torrent was closed")
                    reading[piece] = answer
                    handle.readPiece(piece)
                }
                runCatching { answer.get(15, TimeUnit.SECONDS) }.onSuccess { return it }.onFailure { trouble = it }
                Thread.sleep(200)
            }
            throw IOException("piece $piece couldn't be read back", trouble)
        }

        // ---- What the client tells us. This is its own thread and must not be held up. ----

        private var retrying = false

        internal fun heard(alert: Alert<*>) {
            when (alert) {
                is PieceFinishedAlert -> {
                    if (pieceLength > 0) streamer.arrived(alert.pieceIndex())
                    if (System.nanoTime() - savedAt > SAVE_EVERY_NANOS) save()
                }
                is ReadPieceAlert -> {
                    val waiting = reading.remove(alert.piece()) ?: return
                    if (alert.error().isError || alert.size() <= 0) {
                        waiting.completeExceptionally(IOException(alert.error().message))
                    } else {
                        // The memory is only valid until this returns.
                        waiting.complete(ByteArray(alert.size()).also { PieceMemory.copy(alert.bufferPtr(), it) })
                    }
                }
                is SaveResumeDataAlert -> {
                    runCatching {
                        val partial = File(home, "$PROGRESS.part")
                        partial.writeBytes(AddTorrentParams.writeResumeDataBuf(alert.params()))
                        partial.renameTo(File(home, PROGRESS))
                    }.onFailure { log.add("couldn't save torrent progress: $it") }
                    saving?.countDown()
                }
                is FileErrorAlert -> {
                    log.add("file trouble: ${alert.operation()} ${alert.filename().substringAfterLast('/')}")
                    retrying = alert.operation() == Operation.PARTFILE_WRITE && tryAgain()
                    if (!retrying) failed(alert.error().message)
                }
                // Follows the one above, about the same thing.
                is TorrentErrorAlert -> if (retrying) retrying = false else failed(alert.error().message)
                else -> when (alert.type()) {
                    AlertType.METADATA_RECEIVED -> lookForFiles()
                    AlertType.SAVE_RESUME_DATA_FAILED -> saving?.countDown()
                    else -> Unit
                }
            }
        }

        private fun failed(reason: String) {
            log.add("torrent stopped: $reason")
            val full = home.usableSpace < 20_000_000
            problem = if (full) "Your phone is full. Delete something and try again." else "The download stopped: $reason"
            streamer.fail(problem!!)
        }

        /** Remembers what this torrent is and who has it, so that it can be opened again without the link. */
        private fun save() = synchronized(gate) {
            if (ended || files == null) return@synchronized
            savedAt = System.nanoTime()
            handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
        }

        internal fun finish() {
            val done = CountDownLatch(1)
            if (files == null) done.countDown() else saving = done
            streamer.fail("the torrent was closed")
            // Before pausing, which hangs up on everyone it should remember.
            save()
            done.await(5, TimeUnit.SECONDS)
            synchronized(gate) {
                handle.pause()
                ended = true
            }
            reading.values.forEach { it.completeExceptionally(IOException("the torrent was closed")) }
            // Opened but never found out what it is, so there's nothing to come back to.
            if (files == null) home.deleteRecursively()
        }
    }

    private companion object {
        const val RECONNECT_SECONDS = 10
        const val PROGRESS = "progress"
        const val NAME = "name"
        const val DATA = "data"
        const val PARTS = ".parts"
        const val LINK = "link"
        const val SAVE_EVERY_NANOS = 20_000_000_000L
        val BUSY = setOf(
            org.libtorrent4j.TorrentStatus.State.CHECKING_FILES, org.libtorrent4j.TorrentStatus.State.CHECKING_RESUME_DATA,
        )
        val LISTENING_FOR = intArrayOf(
            AlertType.METADATA_RECEIVED.swig(), AlertType.PIECE_FINISHED.swig(), AlertType.READ_PIECE.swig(),
            AlertType.SAVE_RESUME_DATA.swig(), AlertType.SAVE_RESUME_DATA_FAILED.swig(),
            AlertType.FILE_ERROR.swig(), AlertType.TORRENT_ERROR.swig(),
        )
    }
}
