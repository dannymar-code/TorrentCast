package io.github.dannymarcode.torrentcast

import android.content.SharedPreferences
import io.github.dannymarcode.torrentcast.torrent.Series
import io.github.dannymarcode.torrentcast.torrent.TorrentFile
import org.json.JSONObject

/** Where someone is with a torrent as a whole. */
data class Watched(
    /** What was played last, such as "Episode 2". */
    val title: String,
    val positionMs: Long,
    val finished: Boolean,
    /** What to watch after it. */
    val next: String? = null,
    /** Whether there are other videos in the torrent. */
    val several: Boolean = false,
)

/** How far one video in a torrent was watched. Once finished it stays that way, even if it is started again. */
data class Seen(val positionMs: Long, val finished: Boolean)

/** Remembers what has been watched in each torrent, long after its download is gone. */
class History(private val store: SharedPreferences) {
    private fun read(id: String): JSONObject {
        val text = store.getString(id, null) ?: return JSONObject()
        if (text.startsWith("{")) return runCatching { JSONObject(text) }.getOrDefault(JSONObject())
        // Version 0.1.8 kept only the last video, as "finished/position/title".
        val (finished, position, title) = text.split('/', limit = 3).takeIf { it.size == 3 } ?: return JSONObject()
        val last = JSONObject().put("title", title).put("position", position.toLongOrNull() ?: 0).put("finished", finished == "true")
        return JSONObject().put("last", last)
    }

    private fun write(id: String, entry: JSONObject) = store.edit().putString(id, entry.toString()).apply()

    fun forget(id: String) = store.edit().remove(id).apply()

    fun summary(id: String): Watched? {
        val entry = read(id)
        val last = entry.optJSONObject("last")
        val next = entry.optString("next").ifEmpty { null }
        if (last == null) return next?.let { Watched("", 0, true, it, true) }
        return Watched(last.optString("title"), last.optLong("position"), last.optBoolean("finished"), next, entry.optBoolean("several"))
    }

    /** By file index. */
    fun seen(id: String, videos: List<TorrentFile>): Map<Int, Seen> = seen(read(id), videos)

    private fun seen(entry: JSONObject, videos: List<TorrentFile>): Map<Int, Seen> = buildMap {
        val stored = entry.optJSONObject("seen")
        stored?.keys()?.forEach { key ->
            val one = stored.getJSONObject(key)
            key.toIntOrNull()?.let { put(it, Seen(one.optLong("position"), one.optBoolean("finished"))) }
        }
        val last = entry.optJSONObject("last") ?: return@buildMap
        val index = lastIndex(last, videos)
        if (index != null && index !in this) put(index, Seen(last.optLong("position"), last.optBoolean("finished")))
    }

    private fun lastIndex(last: JSONObject, videos: List<TorrentFile>): Int? =
        if (last.has("index")) last.getInt("index")
        else videos.firstOrNull { it.name.substringBeforeLast('.') == last.optString("title") }?.index

    fun next(id: String, videos: List<TorrentFile>): TorrentFile? = next(read(id), videos)

    private fun next(entry: JSONObject, videos: List<TorrentFile>): TorrentFile? {
        val last = entry.optJSONObject("last")
        val finished = seen(entry, videos).filterValues { it.finished }.keys
        return Series.next(videos, finished, last?.let { lastIndex(it, videos) }, last?.optBoolean("finished") == true)
    }

    /** Notes that the file at [index] was played up to [positionMs]. */
    fun played(id: String, videos: List<TorrentFile>, index: Int, title: String, positionMs: Long, finished: Boolean) =
        change(id, videos) { entry, seen ->
            entry.put("last", JSONObject().put("index", index).put("title", title).put("position", positionMs).put("finished", finished))
            seen[index] = Seen(positionMs, finished || seen[index]?.finished == true)
        }

    /** For setting it by hand. */
    fun mark(id: String, videos: List<TorrentFile>, index: Int, finished: Boolean) = change(id, videos) { entry, seen ->
        seen[index] = Seen(seen[index]?.positionMs ?: 0, finished)
        entry.optJSONObject("last")?.let { if (lastIndex(it, videos) == index) it.put("index", index).put("finished", finished) }
    }

    private fun change(id: String, videos: List<TorrentFile>, how: (JSONObject, MutableMap<Int, Seen>) -> Unit) {
        val entry = read(id)
        val seen = seen(entry, videos).toMutableMap()
        how(entry, seen)
        val stored = JSONObject()
        seen.forEach { (index, it) -> stored.put(index.toString(), JSONObject().put("position", it.positionMs).put("finished", it.finished)) }
        entry.put("seen", stored)
        // Without the list of files there's no telling, so what was known before stays.
        if (videos.isNotEmpty()) {
            entry.put("several", videos.size > 1)
            entry.remove("next")
            next(entry, videos)?.let { entry.put("next", title(it, videos)) }
        }
        write(id, entry)
    }

    companion object {
        fun title(file: TorrentFile, videos: List<TorrentFile>) = Series.labels(videos)[file.index] ?: file.name.substringBeforeLast('.')
    }
}
