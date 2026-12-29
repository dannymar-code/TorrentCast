package io.github.dannymarcode.torrentcast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import io.github.dannymarcode.torrentcast.core.ActivityLog
import io.github.dannymarcode.torrentcast.core.MediaException
import io.github.dannymarcode.torrentcast.torrent.Figures
import io.github.dannymarcode.torrentcast.torrent.Links
import io.github.dannymarcode.torrentcast.torrent.SavedTorrent
import io.github.dannymarcode.torrentcast.torrent.Series
import io.github.dannymarcode.torrentcast.torrent.Streamer
import io.github.dannymarcode.torrentcast.torrent.TorrentEngine
import io.github.dannymarcode.torrentcast.torrent.TorrentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** A torrent that was just opened, until something in it is chosen. */
data class Browsing(
    val title: String,
    /** Null while they aren't known yet. */
    val videos: List<TorrentFile>? = null,
    /** Short names for them, such as "Episode 2", by file index. Empty if they aren't numbered. */
    val labels: Map<Int, String> = emptyMap(),
    val seen: Map<Int, Seen> = emptyMap(),
    /** File index of the one to watch next. */
    val next: Int? = null,
    /** Everything in it. */
    val files: List<TorrentFile> = emptyList(),
    /** Whether files are being picked to download, rather than a video to watch. */
    val picking: Boolean = false,
    /** File indexes of those picked so far. */
    val picked: Set<Int> = emptySet(),
    val peers: Int = 0,
    /** Set when nobody has answered for a while. */
    val slow: Boolean = false,
    val problem: String? = null,
)

/** How the video being looked at or played is arriving. */
data class Download(
    val torrent: String, val progress: Double, val complete: Boolean, val rate: Long, val peers: Int, val problem: String?,
    /** What is still to come, in bytes. */
    val missing: Long = 0,
    /** Whether it is waiting only because the phone is on mobile data. */
    val needsWifi: Boolean = false,
    val onMobileData: Boolean = false,
)

data class TorrentsState(
    val saved: List<SavedTorrent> = emptyList(),
    val browsing: Browsing? = null,
    val download: Download? = null,
    /** How far each torrent was watched, by its id. */
    val watched: Map<String, Watched> = emptyMap(),
    /** Ids of torrents without any videos. */
    val withoutVideos: Set<String> = emptySet(),
    /** Whether what is being opened is carrying on out of the way, instead of in front of everything. */
    val tucked: Boolean = false,
)

const val WAITING_FOR_WIFI = "Paused until you're back on Wi-Fi"

/** Which torrent a video is in, or null if it's an ordinary file. */
val Video.torrentId: String? get() = uri.torrentId
private val Uri.torrentId: String? get() = host.takeIf { scheme == "torrent" }

/**
 * Opens torrents and hands their videos to the player. Functions are for the main thread unless
 * they say otherwise.
 */
class Torrents(private val context: Context, private val log: ActivityLog, private val saves: SaveList) {
    private val scope = MainScope()

    /** One thing at a time, in order. Closing a torrent can take a few seconds. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val folder = File(context.filesDir, "torrents")
    private val engine by lazy {
        TorrentEngine(folder, log, keepsData = saves::needs)
    }

    private val mutableState = MutableStateFlow(TorrentsState())
    val state: StateFlow<TorrentsState> = mutableState.asStateFlow()

    /** Remembers which torrents have no videos, as their files aren't known until they are opened again. */
    private val kinds = context.getSharedPreferences("kinds", Context.MODE_PRIVATE)
    private val history = History(context.getSharedPreferences("watched", Context.MODE_PRIVATE))

    private lateinit var player: Player
    private var lookup: Job? = null
    @Volatile private var browsingId: String? = null

    /** The videos in use, by address. */
    private val streams = java.util.concurrent.ConcurrentHashMap<Uri, Streamer.StreamedFile>()

    /** Torrents can be huge, so they stay off mobile data unless someone says otherwise. */
    @Volatile var onWifi = true
        private set

    /** Videos that may use mobile data until the phone is back on Wi-Fi. */
    private val onMobileData = java.util.concurrent.ConcurrentHashMap.newKeySet<Uri>()

    fun usesMobileData(uri: Uri) = !onWifi && uri in onMobileData

    fun needsWifi(uri: Uri) = !onWifi && uri !in onMobileData

    /** Lets one video use mobile data. Only after asking, as it can be expensive. */
    fun allowMobileData(uri: Uri) {
        val id = uri.torrentId ?: return
        if (onWifi) return
        onMobileData += uri
        log.add("mobile data allowed for a video")
        scope.launch { withContext(worker) { engine.makeException(id, true) } }
    }

    fun endMobileData(uri: Uri) {
        val id = uri.torrentId ?: return
        if (onMobileData.remove(uri) && onMobileData.none { it.torrentId == id }) {
            scope.launch { withContext(worker) { engine.makeException(id, false) } }
        }
    }

    fun attach(player: Player) {
        this.player = player
        watchNetwork()
        refreshSaved()
        // Stop whatever is no longer being looked at or played.
        scope.launch {
            player.state.map { setOfNotNull(it.selection?.video?.torrentId, it.now?.video?.torrentId) }.distinctUntilChanged().collect { ids ->
                tidy()
                if (ids.isEmpty()) mutableState.update { it.copy(download = null) }
            }
        }
        scope.launch {
            while (true) {
                val uri = watching().firstOrNull()
                if (uri != null) {
                    val download = withContext(Dispatchers.IO) { describe(uri) }
                    mutableState.update { it.copy(download = download) }
                }
                delay(1000)
            }
        }
    }

    /** Addresses of the videos in torrents that are playing or about to. */
    private fun watching(): List<Uri> =
        player.state.value.let { listOfNotNull(it.now?.video, it.selection?.video) }.filter { it.torrentId != null }.map { it.uri }

    /** Whether someone is watching a different video that is still arriving. */
    fun isWatchingSomethingElse(uri: Uri) = watching().any { it != uri && streams[it]?.isComplete != true }

    fun isWatching(id: String) = watching().any { it.torrentId == id }

    /** Makes a torrent wait, to leave the network to another. */
    fun hold(id: String, hold: Boolean) {
        scope.launch { withContext(worker) { engine.hold(id, hold) } }
    }

    /** Deletes a torrent's data, now that it isn't needed, even if more from it is wanted later. */
    suspend fun clearIfUnused(id: String) = withContext(worker) {
        if (isWatching(id) || browsingId == id) return@withContext
        streams.keys.removeAll { it.torrentId == id }
        engine.close(id)
        engine.clear(id)
    }

    /** Deletes what a torrent left behind, unless it is open or still wanted. */
    fun clearLeftovers(id: String) {
        scope.launch { withContext(worker) { if (!saves.needs(id)) engine.clear(id) } }
    }

    private fun describe(uri: Uri): Download? {
        val id = uri.torrentId ?: return null
        val stream = streams[uri] ?: return null
        val torrent = engine.current(id) ?: return null
        val figures = runCatching { torrent.figures() }.getOrDefault(Figures(0, 0))
        val needsWifi = needsWifi(uri) && !stream.isComplete
        val problem = torrent.problem ?: WAITING_FOR_WIFI.takeIf { needsWifi }
        return Download(
            id, stream.progress, stream.isComplete, figures.rate, figures.peers, problem,
            stream.missingBytes, needsWifi && torrent.problem == null, usesMobileData(uri),
        )
    }

    private fun inUse(): Set<String> = with(player.state.value) {
        setOfNotNull(browsingId, selection?.video?.torrentId, now?.video?.torrentId, saves.runningId)
    }

    /** Closes whatever is no longer in use. */
    fun tidy() {
        scope.launch {
            withContext(worker) {
                // Decided here rather than before queueing, or a torrent opened meanwhile would be closed again.
                val keep = inUse()
                engine.keepOnly(keep)
                streams.keys.removeAll { it.torrentId !in keep }
                onMobileData.removeAll { it.torrentId !in keep }
            }
            refreshSaved()
        }
    }

    private fun refreshSaved() {
        scope.launch {
            val saved = withContext(worker) { engine.saved() }
            val watched = saved.mapNotNull { torrent -> history.summary(torrent.id)?.let { torrent.id to it } }.toMap()
            val without = saved.map { it.id }.filterTo(HashSet()) { kinds.getBoolean(it, false) }
            mutableState.update { it.copy(saved = saved, watched = watched, withoutVideos = without) }
        }
    }

    // ---- Opening ----

    fun openText(text: String) {
        val link = Links.find(text) ?: return complain(
            if (text.isBlank()) "Copy a magnet link first, then paste it here." else "That isn't a magnet link. They start with “magnet:?”.",
        )
        open(Links.name(link) ?: "Torrent") { engine.openLink(link) }
    }

    fun openFile(uri: Uri) = open("Torrent") {
        val contents = context.contentResolver.openInputStream(uri)?.use { input ->
            // Real ones are at most a few megabytes.
            input.readBytes().takeIf { it.size < 20_000_000 }
        } ?: throw MediaException("That torrent file couldn't be opened.")
        engine.openFile(contents)
    }

    fun openSaved(torrent: SavedTorrent) {
        // Already on its way, just out of sight.
        if (state.value.tucked && torrent.id in setOf(browsingId, player.state.value.selection?.video?.torrentId)) return untuck()
        open(torrent.name) { engine.openSaved(torrent.id) }
    }

    /** Moves what is being opened out of the way. It carries on. */
    fun tuck() = mutableState.update { it.copy(tucked = true) }

    fun untuck() = mutableState.update { it.copy(tucked = false) }

    private fun complain(problem: String) = mutableState.update { it.copy(browsing = Browsing("Can't open that", problem = problem), tucked = false) }

    /** Goes from one of a torrent's videos to all of its files. */
    fun openFiles(video: Video) {
        val id = video.torrentId ?: return
        // Said straight away, so that it isn't closed in between.
        browsingId = id
        if (player.state.value.selection?.video?.torrentId == id) player.dismissSelection()
        open(video.folder, picking = true) { engine.openSaved(id) }
    }

    private fun open(title: String, picking: Boolean = false, opening: () -> TorrentEngine.Torrent) {
        lookup?.cancel()
        mutableState.update { it.copy(browsing = Browsing(title), tucked = false) }
        lookup = scope.launch {
            try {
                val torrent = withContext(worker) { opening().also { if (isActive) browsingId = it.id } }
                val begun = System.nanoTime()
                while (torrent.files == null) {
                    val peers = withContext(Dispatchers.IO) { torrent.figures().peers }
                    update { it.copy(title = torrent.name, peers = peers, slow = System.nanoTime() - begun > 45_000_000_000) }
                    delay(300)
                }
                show(torrent, picking)
                tidy()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Includes the native part not loading, which isn't an Exception.
                Log.e("TorrentCast", "couldn't open a torrent", e)
                log.add("couldn't open a torrent: $e ${e.cause?.message.orEmpty()}")
                update { it.copy(problem = (e as? MediaException)?.message ?: "Something went wrong opening that: ${e.message}") }
            }
        }
    }

    private fun show(torrent: TorrentEngine.Torrent, picking: Boolean) {
        val files = TorrentFile.inOrder(torrent.files.orEmpty())
        val videos = TorrentFile.videos(files)
        if (videos.isEmpty()) kinds.edit().putBoolean(torrent.id, true).apply()
        when {
            videos.isEmpty() && !Saves.isPossible -> update {
                it.copy(title = torrent.name, problem = "There are no videos in this torrent. Downloading other files needs Android 10 or later.")
            }
            videos.size == 1 && !picking -> choose(torrent, videos.single())
            else -> update {
                it.copy(
                    title = torrent.name, files = files, picking = picking || videos.isEmpty(),
                    // The only file there is must be the one.
                    picked = files.singleOrNull()?.let { only -> setOf(only.index) }.orEmpty(),
                    videos = videos, labels = Series.labels(videos),
                    seen = history.seen(torrent.id, videos), next = history.next(torrent.id, videos)?.index,
                )
            }
        }
    }

    /** Changes between the list of videos to watch and all the files, to download. */
    fun pickFiles(picking: Boolean) = update { it.copy(picking = picking) }

    fun pick(indexes: Set<Int>, wanted: Boolean) = update { it.copy(picked = if (wanted) it.picked + indexes else it.picked - indexes) }

    /** The files that were picked, ready to be downloaded. */
    fun picked(): List<Save> {
        val torrent = browsingId?.let(engine::current) ?: return emptyList()
        val browsing = state.value.browsing ?: return emptyList()
        return browsing.files.filter { it.index in browsing.picked }.map {
            // Files that come alone don't need a folder of their own.
            val folder = if (browsing.files.size == 1) "" else "${torrent.name.replace('/', '_')}/${it.folder}".trim('/')
            Save(Uri.parse("torrent://${torrent.id}/${it.index}"), it.name, it.size, torrent = torrent.name, folder = folder)
        }
    }

    /** Picks one of the videos on offer. */
    fun choose(file: TorrentFile) {
        val torrent = browsingId?.let(engine::current) ?: return dismiss()
        choose(torrent, file)
    }

    private fun choose(torrent: TorrentEngine.Torrent, file: TorrentFile) {
        val everything = torrent.files.orEmpty()
        val alone = everything.count { it.isVideo } == 1
        val base = file.name.substringBeforeLast('.')
        val subtitles = everything.filter { it.isSubtitle && (alone || base in it.path) }.take(30)
        val address = { it: TorrentFile -> Uri.parse("torrent://${torrent.id}/${it.index}") }
        // A yes to mobile data was for one video, not for everything beside it.
        onMobileData.filter { it.torrentId == torrent.id && it != address(file) }.forEach(::endMobileData)
        player.select(
            Video(
                address(file), file.name, file.size, folder = torrent.name,
                subtitles = subtitles.map { Subtitles.External(address(it), it.name) }, others = everything.size - 1,
            ),
        )
        // After selecting, so that the torrent is never without a use in between.
        mutableState.update { it.copy(browsing = null) }
        browsingId = null
    }

    fun dismiss() {
        lookup?.cancel()
        browsingId = null
        mutableState.update { it.copy(browsing = null, tucked = false) }
        tidy()
    }

    /** Notes how far a video in a torrent has been watched, to show in the lists. */
    fun noteWatched(video: Video, positionMs: Long, durationMs: Long, finished: Boolean = false) {
        val id = video.torrentId ?: return
        val index = video.uri.lastPathSegment?.toIntOrNull() ?: return
        val videos = videosIn(id)
        val title = videos.firstOrNull { it.index == index }?.let { History.title(it, videos) } ?: video.title
        // Few people sit through all of the credits.
        val done = finished || durationMs > 0 && positionMs > durationMs * 9 / 10
        history.played(id, videos, index, title, positionMs, done)
        refreshWatched(id)
    }

    /** For setting by hand whether one of the videos on offer has been watched. */
    fun mark(file: TorrentFile, watched: Boolean) {
        val id = browsingId ?: return
        history.mark(id, videosIn(id), file.index, watched)
        refreshWatched(id)
    }

    private fun videosIn(id: String) = TorrentFile.videos(engine.current(id)?.files.orEmpty())

    private fun refreshWatched(id: String) = mutableState.update { state ->
        val summary = history.summary(id) ?: return@update state
        val videos = state.browsing?.videos?.ifEmpty { null }
        val browsing = if (id != browsingId || videos == null) state.browsing else {
            state.browsing.copy(seen = history.seen(id, videos), next = history.next(id, videos)?.index)
        }
        state.copy(watched = state.watched + (id to summary), browsing = browsing)
    }

    /** Takes a torrent off the list. */
    fun delete(torrent: SavedTorrent) {
        if (player.state.value.now?.video?.torrentId == torrent.id) player.stop()
        mutableState.update { state -> state.copy(saved = state.saved - torrent) }
        history.forget(torrent.id)
        kinds.edit().remove(torrent.id).apply()
        scope.launch {
            withContext(worker) { engine.delete(torrent.id) }
            refreshSaved()
        }
    }

    private fun update(change: (Browsing) -> Browsing) = mutableState.update { it.copy(browsing = it.browsing?.let(change)) }

    // ---- For the player, off the main thread ----

    /**
     * Lets a file inside a torrent be read. What isn't here yet is waited for. If it is [toKeep], there
     * has to be room for a copy as well. If it isn't to come [first], it leaves alone whichever other
     * file in the torrent is being downloaded. Subtitles for a video always do.
     */
    fun source(uri: Uri, toKeep: Boolean = false, first: Boolean = true): Streamer.StreamedFile {
        val id = uri.torrentId ?: throw MediaException("That file isn't in a torrent.")
        val torrent = engine.openSaved(id)
        val index = uri.lastPathSegment?.toIntOrNull()
        val file = torrent.files?.firstOrNull { it.index == index } ?: throw MediaException("That file isn't in the torrent any more.")
        val stream = torrent.stream(file, main = first && (file.isVideo || toKeep))
        if (file.isVideo || toKeep) {
            streams[uri] = stream
            val needed = stream.missingBytes + (if (toKeep) stream.size else 0) + ROOM_TO_SPARE - folder.usableSpace
            if (needed > 0) throw MediaException("Your phone needs another ${maxOf(1, needed / 1_000_000)} MB free for this ${if (file.isVideo) "video" else "file"}.")
        }
        return stream
    }

    /** Has other files from the same torrent come along with the one at [uri]. Gives how much of each is here. */
    fun queue(uri: Uri, others: List<Uri>): Map<Uri, Double> {
        val torrent = uri.torrentId?.let(engine::current) ?: return emptyMap()
        val files = torrent.files.orEmpty().associateBy { it.index }
        val wanted = others.mapNotNull { other -> other.lastPathSegment?.toIntOrNull()?.let(files::get)?.takeIf { it.size > 0 }?.let { other to it } }
        torrent.queue(wanted.map { it.second })
        return wanted.associate { (other, file) -> other to torrent.stream(file, main = false).progress }
    }

    fun figures(uri: Uri): Figures = uri.torrentId?.let(engine::current)?.figures() ?: Figures(0, 0)

    /** Why a video can't be downloaded any further, if that's so. */
    fun problem(uri: Uri): String? = uri.torrentId?.let(engine::current)?.problem

    // ---- Network ----

    private fun watchNetwork() {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        runCatching {
            manager.getNetworkCapabilities(manager.activeNetwork)?.let { if (isMobileOnly(it)) switchNetwork(wifi = false) }
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                private var latest: Network? = null

                override fun onCapabilitiesChanged(network: Network, now: NetworkCapabilities) {
                    val moved = latest != null && latest != network
                    latest = network
                    val wifi = !isMobileOnly(now)
                    if (wifi != onWifi) switchNetwork(wifi)
                    if (moved) scope.launch { withContext(worker) { engine.networkChanged() } }
                }
            })
        }.onFailure { log.add("couldn't watch the network: $it") }
    }

    /** A VPN reports what it runs over as well as itself. */
    private fun isMobileOnly(now: NetworkCapabilities) =
        now.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !now.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)

    private fun switchNetwork(wifi: Boolean) {
        onWifi = wifi
        if (wifi) onMobileData.clear()
        scope.launch { withContext(worker) { engine.allowDownloading(wifi) } }
    }

    private companion object {
        const val ROOM_TO_SPARE = 300_000_000L
    }
}
