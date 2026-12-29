package io.github.dannymarcode.torrentcast

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.annotation.RequiresApi
import io.github.dannymarcode.torrentcast.core.ActivityLog
import io.github.dannymarcode.torrentcast.core.MediaException
import io.github.dannymarcode.torrentcast.core.MediaSource
import io.github.dannymarcode.torrentcast.torrent.Kind
import io.github.dannymarcode.torrentcast.torrent.TorrentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

enum class SaveState { WAITING, DOWNLOADING, COPYING, PAUSED, FAILED, DONE }

/** A file in a torrent that is being downloaded to keep. */
data class Save(
    val uri: Uri, val fileName: String, val size: Long, val state: SaveState = SaveState.WAITING,
    /** The torrent's name. */
    val torrent: String = "",
    /** Where it goes inside this app's own folder, such as "Album/CD 1". */
    val folder: String = "",
    val progress: Double = 0.0, val rate: Long = 0, val peers: Int = 0, val message: String? = null,
    /** Whether it is waiting only because the phone is on mobile data. */
    val needsWifi: Boolean = false,
) {
    val kind: Kind get() = TorrentFile.kindOf(fileName)

    /** Endings such as ".pdf" tell people something, unlike a video's. */
    val title: String get() = if (kind == Kind.VIDEO) fileName.substringBeforeLast('.') else fileName
    val missing: Long get() = (size * (1 - progress)).toLong()
    val torrentId: String get() = uri.host.orEmpty()
    val isActive: Boolean get() = state == SaveState.WAITING || state == SaveState.DOWNLOADING || state == SaveState.COPYING
    val isDone: Boolean get() = state == SaveState.DONE
}

/** Files from one torrent that are being downloaded together. */
class SaveGroup(val files: List<Save>) {
    val torrentId = files.first().torrentId
    val title = files.singleOrNull()?.title ?: files.first().torrent.ifEmpty { files.first().title }
    val size = files.sumOf { it.size }
    val missing = files.sumOf { it.missing }
    val progress = if (size > 0) 1 - missing.toDouble() / size else files.count { it.isDone } / files.size.toDouble()
    val done = files.count { it.isDone }
    val failed = files.count { it.state == SaveState.FAILED }
    val isActive = files.any { it.isActive }

    /** The one being worked on, or else the next. */
    val current = files.firstOrNull { it.state == SaveState.DOWNLOADING || it.state == SaveState.COPYING } ?: files.firstOrNull { it.isActive }
    val needsWifi = current?.needsWifi == true

    companion object {
        fun of(saves: List<Save>) = saves.groupBy { it.torrentId }.values.map(::SaveGroup)
    }
}

/** The list of files to keep, which outlives the app being closed. Their torrents' data has to outlive it too. */
class SaveList(context: Context) {
    private val store = context.getSharedPreferences("saves", Context.MODE_PRIVATE)
    private val mutableState = MutableStateFlow(read())
    val state: StateFlow<List<Save>> = mutableState.asStateFlow()

    /** The torrent being downloaded from right now. */
    @Volatile var runningId: String? = null

    /** Whether a torrent's data is still wanted. Can be called from anywhere. */
    fun needs(torrentId: String) = state.value.any { it.torrentId == torrentId && !it.isDone }

    fun change(how: (List<Save>) -> List<Save>) {
        val before = mutableState.value
        // What is done stays listed only as part of what isn't.
        mutableState.update { list ->
            val now = how(list)
            val unfinished = now.filter { !it.isDone }.mapTo(HashSet()) { it.torrentId }
            now.filter { it.torrentId in unfinished }
        }
        // Progress changes every second and isn't kept.
        if (before.map { it.uri to it.state } != mutableState.value.map { it.uri to it.state }) write(mutableState.value)
    }

    fun change(uri: Uri, how: (Save) -> Save) = change { list -> list.map { if (it.uri == uri) how(it) else it } }

    private fun write(list: List<Save>) {
        val all = JSONArray()
        for (it in list) all.put(
            JSONObject().put("uri", it.uri.toString()).put("fileName", it.fileName).put("size", it.size).put("torrent", it.torrent)
                .put("folder", it.folder).put("paused", !it.isActive).put("done", it.isDone).put("progress", it.progress),
        )
        store.edit().putString("list", all.toString()).apply()
    }

    private fun read(): List<Save> = runCatching {
        val all = JSONArray(store.getString("list", "[]"))
        (0 until all.length()).map(all::getJSONObject).map {
            val state = when {
                it.optBoolean("done") -> SaveState.DONE
                it.getBoolean("paused") -> SaveState.PAUSED
                else -> SaveState.WAITING
            }
            Save(
                Uri.parse(it.getString("uri")), it.getString("fileName"), it.getLong("size"), state,
                it.optString("torrent"), it.optString("folder"), it.optDouble("progress", 0.0),
            )
        }
    }.getOrDefault(emptyList())
}

/**
 * Downloads files from torrents to keep, one after another, and puts them where the phone's other
 * apps look for them. For the main thread.
 */
class Saves(private val context: Context, private val list: SaveList, private val torrents: Torrents, private val log: ActivityLog) {
    private val scope = MainScope()
    private var running: Job? = null
    val state: StateFlow<List<Save>> get() = list.state

    fun add(video: Video) {
        if (video.torrentId != null) add(listOf(Save(video.uri, video.fileName, video.size, torrent = video.folder)))
    }

    fun add(files: List<Save>) {
        if (files.isEmpty() || !isPossible) return
        val wanted = files.associateBy { it.uri }
        list.change { existing ->
            // One that failed or was paused carries on. One that is done was asked for again.
            val kept = existing.filter { it.uri !in wanted || !it.isDone }.map {
                if (it.uri in wanted && !it.isActive) it.copy(state = SaveState.WAITING, message = null) else it
            }
            val known = kept.mapTo(HashSet()) { it.uri }
            kept + files.filter { it.uri !in known }
        }
        log.add(if (files.size == 1) "keeping ${files[0].fileName}" else "keeping ${files.size} files")
        toast("Downloading to this phone. See Downloads.")
        carryOn()
    }

    fun pause(saves: List<Save>) {
        val uris = saves.filter { !it.isDone }.mapTo(HashSet()) { it.uri }
        list.change { all ->
            all.map { if (it.uri in uris) it.copy(state = SaveState.PAUSED, rate = 0, message = null, needsWifi = false) else it }
        }
        stopIfRunning(uris)
    }

    fun resume(saves: List<Save>) {
        val uris = saves.filter { !it.isActive && !it.isDone }.mapTo(HashSet()) { it.uri }
        list.change { all -> all.map { if (it.uri in uris) it.copy(state = SaveState.WAITING, message = null) else it } }
        carryOn()
    }

    /** Files that are already done stay on the phone. */
    fun cancel(saves: List<Save>) {
        val uris = saves.mapTo(HashSet()) { it.uri }
        list.change { all -> all.filter { it.uri !in uris } }
        stopIfRunning(uris)
        torrents.tidy()
        saves.map { it.torrentId }.distinct().forEach(torrents::clearLeftovers)
    }

    /** For when a torrent is taken off the list. */
    fun cancelAll(torrentId: String) = cancel(state.value.filter { it.torrentId == torrentId })

    private var current: Uri? = null

    private fun stopIfRunning(uris: Set<Uri>) {
        if (current in uris) running?.cancel()
    }

    /** Starts on the next one if nothing is being downloaded. Also picks up what was left when the app last closed. */
    fun carryOn() {
        if (running != null) return
        val next = state.value.firstOrNull { it.state == SaveState.WAITING } ?: return
        current = next.uri
        list.runningId = next.torrentId
        SaveService.start(context)
        running = scope.launch {
            try {
                fetch(next)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e("TorrentCast", "couldn't keep a file", e)
                log.add("couldn't keep ${next.fileName}: $e ${e.cause?.message.orEmpty()}")
                val message = (e as? MediaException)?.message ?: torrents.problem(next.uri) ?: "Something went wrong: ${e.message}"
                list.change(next.uri) { it.copy(state = SaveState.FAILED, rate = 0, message = message, needsWifi = false) }
            }
        }.also { job ->
            job.invokeOnCompletion {
                // On the main thread again, whatever ended it.
                scope.launch {
                    running = null
                    current = null
                    list.runningId = null
                    torrents.hold(next.torrentId, false)
                    torrents.tidy()
                    carryOn()
                }
            }
        }
    }

    /** Small files that come next in the same torrent. They're fetched together, as waiting for one at a time is slow. */
    private fun alongside(save: Save): List<Uri> {
        var total = 0L
        return state.value.asSequence().filter { it.torrentId == save.torrentId && it.state == SaveState.WAITING && it.uri != save.uri }
            .takeWhile { total += it.size; total <= ALONGSIDE }.take(40).map { it.uri }.toList()
    }

    private suspend fun fetch(save: Save) {
        val uri = save.uri
        list.change(uri) { it.copy(state = SaveState.DOWNLOADING, message = null) }
        // There is nothing to download for an empty file.
        val stream = if (save.size == 0L) null else {
            withContext(Dispatchers.IO) { torrents.source(uri, toKeep = true, first = !torrents.isWatchingSomethingElse(uri)) }
        }
        while (stream != null && !stream.isComplete) {
            torrents.problem(uri)?.let { throw MediaException(it) }
            // What someone is watching right now comes first.
            val giveWay = torrents.isWatchingSomethingElse(uri)
            torrents.hold(save.torrentId, giveWay && !torrents.isWatching(save.torrentId))
            val nextOnes = alongside(save)
            val arriving = if (giveWay) emptyMap() else withContext(Dispatchers.IO) {
                torrents.source(uri, toKeep = true)
                torrents.queue(uri, nextOnes)
            }
            val figures = withContext(Dispatchers.IO) { torrents.figures(uri) }
            val needsWifi = torrents.needsWifi(uri)
            val message = when {
                needsWifi -> WAITING_FOR_WIFI
                giveWay -> "Waiting for the video you're watching"
                figures.peers == 0 -> "Looking for peers"
                torrents.usesMobileData(uri) -> "%.1f MB/s on mobile data".format(figures.rate / 1e6)
                else -> null
            }
            list.change { all ->
                all.map {
                    when (it.uri) {
                        uri -> it.copy(progress = stream.progress, rate = figures.rate, peers = figures.peers, message = message, needsWifi = needsWifi)
                        in arriving -> it.copy(progress = arriving.getValue(it.uri))
                        else -> it
                    }
                }
            }
            // Little ones come thick and fast.
            delay(if (save.size < 20_000_000) 150 else 1000)
        }
        list.change(uri) { it.copy(state = SaveState.COPYING, progress = 1.0, rate = 0, message = null, needsWifi = false) }
        if (Build.VERSION.SDK_INT >= 29) withContext(Dispatchers.IO) { copy(stream, save) }
        log.add("kept ${save.fileName}")
        torrents.endMobileData(uri)
        val together = state.value.filter { it.torrentId == save.torrentId }
        list.change(uri) { it.copy(state = SaveState.DONE) }
        val left = together.filter { it.uri != uri && !it.isDone }
        if (left.isEmpty()) SaveService.announce(context, SaveGroup(together))
        // Others from the same torrent may be waiting, but this one's data isn't needed any more. For small ones it isn't
        // worth starting over.
        if (left.none { it.progress > 0 || it.size <= ALONGSIDE }) torrents.clearIfUnused(save.torrentId)
    }

    /** Puts it where it stays even if this app is removed. */
    @RequiresApi(29)
    private suspend fun copy(source: MediaSource?, save: Save) {
        val resolver = context.contentResolver
        val target = Downloads.places(save).firstNotNullOfOrNull { (collection, folder) ->
            val details = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, save.fileName)
                put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                // Hidden from everything else until it is whole.
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            // Android turns down kinds of music and video it doesn't know, but takes anything among the downloads.
            runCatching { resolver.insert(collection, details) }.onFailure { log.add("${save.fileName} isn't allowed in $folder: $it") }.getOrNull()
        } ?: throw MediaException("Android wouldn't make room for the file.")
        try {
            (resolver.openOutputStream(target, "w") ?: throw MediaException("Android wouldn't let the file be saved.")).use { out ->
                source?.open()?.use { reader ->
                    val some = ByteArray(1024 * 1024)
                    var done = 0L
                    while (done < source.size) {
                        currentCoroutineContext().ensureActive()
                        val count = reader.read(done, some, some.size)
                        check(count > 0) { "it ended early" }
                        out.write(some, 0, count)
                        done += count
                    }
                }
            }
            resolver.update(target, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Throwable) {
            resolver.delete(target, null, null)
            throw e
        }
    }

    private fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    companion object {
        private const val ALONGSIDE = 100_000_000L

        /** Android 9 has no way to add to the phone's files without asking for access to every one of them. */
        val isPossible = Build.VERSION.SDK_INT >= 29
    }
}
