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

/** A torrent that was just opened, until one of its videos is chosen. */
data class Browsing(
    val title: String,
    /** Null while they aren't known yet. */
    val videos: List<TorrentFile>? = null,
    val peers: Int = 0,
    /** Set when nobody has answered for a while. */
    val slow: Boolean = false,
    val problem: String? = null,
)

/** How the video being looked at or played is arriving. */
data class Download(val torrent: String, val progress: Double, val complete: Boolean, val rate: Long, val peers: Int, val problem: String?)

data class TorrentsState(
    val saved: List<SavedTorrent> = emptyList(),
    val browsing: Browsing? = null,
    val download: Download? = null,
    /** How far each torrent was watched, by its id. */
    val watched: Map<String, Watched> = emptyMap(),
)

/** What was last played from a torrent. */
data class Watched(val title: String, val positionMs: Long, val finished: Boolean)

/** Which torrent a video is in, or null if it's an ordinary file. */
val Video.torrentId: String? get() = uri.torrentId
private val Uri.torrentId: String? get() = host.takeIf { scheme == "torrent" }

/**
 * Opens torrents and hands their videos to the player. Functions are for the main thread unless
 * they say otherwise.
 */
class Torrents(private val context: Context, private val log: ActivityLog) {
    private val scope = MainScope()

    /** One thing at a time, in order. Closing a torrent can take a few seconds. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val folder = File(context.filesDir, "torrents")
    private val engine by lazy {
        TorrentEngine(folder, log)
    }

    private val mutableState = MutableStateFlow(TorrentsState())
    val state: StateFlow<TorrentsState> = mutableState.asStateFlow()

    private val history = context.getSharedPreferences("watched", Context.MODE_PRIVATE)

    private lateinit var player: Player
    private var lookup: Job? = null
    @Volatile private var browsingId: String? = null

    /** The stream made last for each torrent in use. */
    private val streams = java.util.concurrent.ConcurrentHashMap<String, Streamer.StreamedFile>()

    /** Torrents can be huge, so they stay off mobile data. */
    @Volatile private var onWifi = true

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
                val id = player.state.value.let { it.now?.video?.torrentId ?: it.selection?.video?.torrentId }
                if (id != null) {
                    val download = withContext(Dispatchers.IO) { describe(id) }
                    mutableState.update { it.copy(download = download) }
                }
                delay(1000)
            }
        }
    }

    private fun describe(id: String): Download? {
        val stream = streams[id] ?: return null
        val torrent = engine.current(id) ?: return null
        val figures = runCatching { torrent.figures() }.getOrDefault(Figures(0, 0))
        val problem = torrent.problem ?: "Paused until you're back on Wi-Fi".takeIf { !onWifi && !stream.isComplete }
        return Download(id, stream.progress, stream.isComplete, figures.rate, figures.peers, problem)
    }

    private fun inUse(): Set<String> = with(player.state.value) {
        setOfNotNull(browsingId, selection?.video?.torrentId, now?.video?.torrentId)
    }

    private fun tidy() {
        scope.launch {
            withContext(worker) {
                // Decided here rather than before queueing, or a torrent opened meanwhile would be closed again.
                val keep = inUse()
                engine.keepOnly(keep)
                streams.keys.retainAll(keep)
            }
            refreshSaved()
        }
    }

    private fun refreshSaved() {
        scope.launch {
            val saved = withContext(worker) { engine.saved() }
            val watched = saved.mapNotNull { torrent -> readWatched(torrent.id)?.let { torrent.id to it } }.toMap()
            mutableState.update { it.copy(saved = saved, watched = watched) }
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

    fun openSaved(torrent: SavedTorrent) = open(torrent.name, needsNetwork = false) { engine.openSaved(torrent.id) }

    private fun complain(problem: String) = mutableState.update { it.copy(browsing = Browsing("Can't open that", problem = problem)) }

    private fun open(title: String, needsNetwork: Boolean = true, opening: () -> TorrentEngine.Torrent) {
        lookup?.cancel()
        if (needsNetwork && !onWifi) return complain("Join your Wi-Fi first. TorrentCast doesn't download over mobile data.")
        mutableState.update { it.copy(browsing = Browsing(title)) }
        lookup = scope.launch {
            try {
                val torrent = withContext(worker) { opening().also { if (isActive) browsingId = it.id } }
                val begun = System.nanoTime()
                while (torrent.files == null) {
                    val peers = withContext(Dispatchers.IO) { torrent.figures().peers }
                    update { it.copy(title = torrent.name, peers = peers, slow = System.nanoTime() - begun > 45_000_000_000) }
                    delay(300)
                }
                show(torrent)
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

    private fun show(torrent: TorrentEngine.Torrent) {
        val videos = TorrentFile.videos(torrent.files.orEmpty())
        when (videos.size) {
            0 -> update { it.copy(title = torrent.name, problem = "There are no videos in this torrent.") }
            1 -> choose(torrent, videos.single())
            else -> update { it.copy(title = torrent.name, videos = videos) }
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
        player.select(
            Video(
                address(file), file.name, file.size, folder = torrent.name,
                subtitles = subtitles.map { Subtitles.External(address(it), it.name) },
            ),
        )
        // After selecting, so that the torrent is never without a use in between.
        mutableState.update { it.copy(browsing = null) }
        browsingId = null
    }

    fun dismiss() {
        lookup?.cancel()
        browsingId = null
        mutableState.update { it.copy(browsing = null) }
        tidy()
    }

    /** Notes how far a video in a torrent has been watched, to show in the list. */
    fun noteWatched(video: Video, positionMs: Long, finished: Boolean = false) {
        val id = video.torrentId ?: return
        history.edit().putString(id, "$finished/$positionMs/${video.title}").apply()
        mutableState.update { it.copy(watched = it.watched + (id to Watched(video.title, positionMs, finished))) }
    }

    private fun readWatched(id: String): Watched? {
        val (finished, position, title) = history.getString(id, null)?.split('/', limit = 3)?.takeIf { it.size == 3 } ?: return null
        return Watched(title, position.toLongOrNull() ?: 0, finished == "true")
    }

    /** Takes a torrent off the list. */
    fun delete(torrent: SavedTorrent) {
        if (player.state.value.now?.video?.torrentId == torrent.id) player.stop()
        mutableState.update { state -> state.copy(saved = state.saved - torrent) }
        history.edit().remove(torrent.id).apply()
        scope.launch {
            withContext(worker) { engine.delete(torrent.id) }
            refreshSaved()
        }
    }

    private fun update(change: (Browsing) -> Browsing) = mutableState.update { it.copy(browsing = it.browsing?.let(change)) }

    // ---- For the player, off the main thread ----

    /** Lets a video or subtitle file inside a torrent be read. What isn't here yet is waited for. */
    fun source(uri: Uri): Streamer.StreamedFile {
        val id = uri.torrentId ?: throw MediaException("That video isn't in a torrent.")
        val torrent = engine.openSaved(id)
        val index = uri.lastPathSegment?.toIntOrNull()
        val file = torrent.files?.firstOrNull { it.index == index } ?: throw MediaException("That video isn't in the torrent any more.")
        val stream = torrent.stream(file, main = file.isVideo)
        if (file.isVideo) {
            streams[id] = stream
            val needed = stream.missingBytes + ROOM_TO_SPARE - folder.usableSpace
            if (needed > 0) throw MediaException("Your phone needs another ${maxOf(1, needed / 1_000_000)} MB free for this video.")
        }
        return stream
    }

    fun figures(video: Video): Figures = video.torrentId?.let(engine::current)?.figures() ?: Figures(0, 0)

    /** Why a video can't be downloaded any further, if that's so. */
    fun problem(video: Video): String? = video.torrentId?.let(engine::current)?.problem

    // ---- Network ----

    private fun watchNetwork() {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        runCatching {
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, now: NetworkCapabilities) {
                    // A VPN reports what it runs over as well as itself.
                    val mobileOnly = now.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                        !now.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    if (onWifi != mobileOnly) return
                    onWifi = !mobileOnly
                    scope.launch { withContext(worker) { engine.allowDownloading(onWifi) } }
                }
            })
        }.onFailure { log.add("couldn't watch the network: $it") }
    }

    private companion object {
        const val ROOM_TO_SPARE = 300_000_000L
    }
}
