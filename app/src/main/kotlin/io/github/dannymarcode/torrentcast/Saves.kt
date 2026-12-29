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

enum class SaveState { WAITING, DOWNLOADING, COPYING, PAUSED, FAILED }

/** A video in a torrent that is being downloaded to keep. */
data class Save(
    val uri: Uri, val fileName: String, val title: String, val size: Long, val state: SaveState,
    val progress: Double = 0.0, val rate: Long = 0, val peers: Int = 0, val message: String? = null,
    /** Whether it is waiting only because the phone is on mobile data. */
    val needsWifi: Boolean = false,
) {
    val missing: Long get() = (size * (1 - progress)).toLong()
    val torrentId: String get() = uri.host.orEmpty()
    val isActive: Boolean get() = state == SaveState.WAITING || state == SaveState.DOWNLOADING || state == SaveState.COPYING
}

/** The list of videos to keep, which outlives the app being closed. Their torrents' data has to outlive it too. */
class SaveList(context: Context) {
    private val store = context.getSharedPreferences("saves", Context.MODE_PRIVATE)
    private val mutableState = MutableStateFlow(read())
    val state: StateFlow<List<Save>> = mutableState.asStateFlow()

    /** The torrent being downloaded from right now. */
    @Volatile var runningId: String? = null

    /** Whether a torrent's data is still wanted. Can be called from anywhere. */
    fun needs(torrentId: String) = state.value.any { it.torrentId == torrentId }

    fun change(how: (List<Save>) -> List<Save>) {
        val before = mutableState.value
        mutableState.update(how)
        // Progress changes every second and isn't kept.
        if (before.map { it.uri to it.state } != mutableState.value.map { it.uri to it.state }) write(mutableState.value)
    }

    fun change(uri: Uri, how: (Save) -> Save) = change { list -> list.map { if (it.uri == uri) how(it) else it } }

    private fun write(list: List<Save>) {
        val all = JSONArray()
        for (it in list) all.put(
            JSONObject().put("uri", it.uri.toString()).put("fileName", it.fileName).put("title", it.title).put("size", it.size)
                .put("paused", !it.isActive).put("progress", it.progress),
        )
        store.edit().putString("list", all.toString()).apply()
    }

    private fun read(): List<Save> = runCatching {
        val all = JSONArray(store.getString("list", "[]"))
        (0 until all.length()).map(all::getJSONObject).map {
            Save(
                Uri.parse(it.getString("uri")), it.getString("fileName"), it.getString("title"), it.getLong("size"),
                if (it.getBoolean("paused")) SaveState.PAUSED else SaveState.WAITING, it.optDouble("progress", 0.0),
            )
        }
    }.getOrDefault(emptyList())
}

/**
 * Downloads videos from torrents to keep, one after another, and puts them with the phone's other
 * videos. For the main thread.
 */
class Saves(private val context: Context, private val list: SaveList, private val torrents: Torrents, private val log: ActivityLog) {
    private val scope = MainScope()
    private var running: Job? = null
    val state: StateFlow<List<Save>> get() = list.state

    fun add(video: Video) {
        if (video.torrentId == null || Build.VERSION.SDK_INT < 29) return
        val existing = state.value.firstOrNull { it.uri == video.uri }
        if (existing != null) return if (existing.isActive) Unit else resume(existing)
        list.change { it + Save(video.uri, video.fileName, video.title, video.size, SaveState.WAITING) }
        log.add("keeping ${video.fileName}")
        toast("Downloading to this phone. See the Torrents page.")
        carryOn()
    }

    fun pause(save: Save) {
        list.change(save.uri) { it.copy(state = SaveState.PAUSED, rate = 0, message = null, needsWifi = false) }
        stopIfRunning(save)
    }

    fun resume(save: Save) {
        list.change(save.uri) { it.copy(state = SaveState.WAITING, message = null) }
        carryOn()
    }

    fun cancel(save: Save) {
        list.change { all -> all.filter { it.uri != save.uri } }
        stopIfRunning(save)
        torrents.tidy()
        torrents.clearLeftovers(save.torrentId)
    }

    /** For when a torrent is taken off the list. */
    fun cancelAll(torrentId: String) = state.value.filter { it.torrentId == torrentId }.forEach(::cancel)

    private var current: Uri? = null

    private fun stopIfRunning(save: Save) {
        if (current == save.uri) running?.cancel()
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
                Log.e("TorrentCast", "couldn't keep a video", e)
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

    private suspend fun fetch(save: Save) {
        val uri = save.uri
        list.change(uri) { it.copy(state = SaveState.DOWNLOADING, message = null) }
        val stream = withContext(Dispatchers.IO) { torrents.source(uri, copies = 2, first = !torrents.isWatchingSomethingElse(uri)) }
        while (!stream.isComplete) {
            torrents.problem(uri)?.let { throw MediaException(it) }
            // What someone is watching right now comes first.
            val giveWay = torrents.isWatchingSomethingElse(uri)
            torrents.hold(save.torrentId, giveWay && !torrents.isWatching(save.torrentId))
            if (!giveWay) withContext(Dispatchers.IO) { torrents.source(uri, copies = 2) }
            val figures = withContext(Dispatchers.IO) { torrents.figures(uri) }
            val needsWifi = torrents.needsWifi(uri)
            val message = when {
                needsWifi -> WAITING_FOR_WIFI
                giveWay -> "Waiting for the video you're watching"
                figures.peers == 0 -> "Looking for peers"
                torrents.usesMobileData(uri) -> "%.1f MB/s on mobile data".format(figures.rate / 1e6)
                else -> null
            }
            list.change(uri) { it.copy(progress = stream.progress, rate = figures.rate, peers = figures.peers, message = message, needsWifi = needsWifi) }
            delay(1000)
        }
        list.change(uri) { it.copy(state = SaveState.COPYING, progress = 1.0, rate = 0, message = null, needsWifi = false) }
        if (Build.VERSION.SDK_INT >= 29) withContext(Dispatchers.IO) { copy(stream, save.fileName) }
        log.add("kept ${save.fileName}")
        list.change { all -> all.filter { it.uri != uri } }
        torrents.endMobileData(uri)
        SaveService.announce(context, save)
        // Others from the same torrent may be waiting, but this one's data isn't needed any more.
        if (state.value.none { it.torrentId == save.torrentId && it.progress > 0 }) torrents.clearIfUnused(save.torrentId)
    }

    /** Puts it in Movies/TorrentCast, where it stays even if this app is removed. */
    @RequiresApi(29)
    private suspend fun copy(source: MediaSource, name: String) {
        val resolver = context.contentResolver
        val details = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.RELATIVE_PATH, FOLDER)
            // Hidden from everything else until it is whole.
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val target = runCatching { resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), details) }
            .getOrElse { throw MediaException("Android won't accept this kind of video among your files.", it) }
            ?: throw MediaException("Android wouldn't make room for the video.")
        try {
            (resolver.openOutputStream(target, "w") ?: throw MediaException("Android wouldn't let the video be saved.")).use { out ->
                source.open().use { reader ->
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
            resolver.update(target, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Throwable) {
            resolver.delete(target, null, null)
            throw e
        }
    }

    private fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    companion object {
        const val FOLDER = "Movies/TorrentCast"

        /** Android 9 has no way to add to the phone's videos without asking for access to every file. */
        val isPossible = Build.VERSION.SDK_INT >= 29
    }
}
