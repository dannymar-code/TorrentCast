package io.github.dannymarcode.torrentcast

import android.app.DownloadManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import io.github.dannymarcode.torrentcast.torrent.Kind
import io.github.dannymarcode.torrentcast.torrent.TorrentFile

/** A file this app has put on the phone to stay. */
data class Downloaded(
    val uri: Uri, val fileName: String, val size: Long,
    /** Inside this app's own folder, such as "Album/CD 1". Empty for one that came alone. */
    val folder: String,
    /** In seconds. */
    val added: Long, val durationMs: Long = 0,
) {
    val kind: Kind get() = TorrentFile.kindOf(fileName)
    val title: String get() = if (kind == Kind.VIDEO) fileName.substringBeforeLast('.') else fileName
    val asVideo get() = Video(uri, fileName, size, durationMs, FOLDER)

    companion object {
        const val FOLDER = "TorrentCast"
    }
}

/** What came from one torrent, or a single file. */
data class DownloadedGroup(val title: String, val files: List<Downloaded>) {
    val size: Long get() = files.sumOf { it.size }

    /** Stays the same while other things come and go. */
    val key: String get() = files.first().folder.substringBefore('/').ifEmpty { files.first().uri.toString() }

    companion object {
        /** Newest first, with an album's tracks in their own order. */
        fun of(files: List<Downloaded>): List<DownloadedGroup> =
            files.groupBy { it.folder.substringBefore('/').ifEmpty { it.uri.toString() } }.values
                .sortedByDescending { group -> group.maxOf { it.added } }
                .map { group ->
                    val sorted = group.sortedWith { a, b ->
                        TorrentFile.compareNaturally(a.folder, b.folder).takeIf { it != 0 } ?: TorrentFile.compareNaturally(a.fileName, b.fileName)
                    }
                    DownloadedGroup(sorted.first().folder.substringBefore('/').ifEmpty { sorted.first().title }, sorted)
                }
    }
}

/** Finds, shares and deletes what has been downloaded to keep. */
object Downloads {
    private const val HOME = Downloaded.FOLDER

    /** Where a file belongs, best first. */
    @RequiresApi(29)
    fun places(save: Save): List<Pair<Uri, String>> {
        val inside = clean(save.folder).let { if (it.isEmpty()) "" else "/$it" }
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val best = when (save.kind) {
            Kind.VIDEO -> MediaStore.Video.Media.getContentUri(volume) to "Movies/$HOME"
            Kind.AUDIO -> MediaStore.Audio.Media.getContentUri(volume) to "Music/$HOME$inside"
            // Beside the videos, where players look for them.
            Kind.SUBTITLE -> if (Build.VERSION.SDK_INT >= 30) MediaStore.Files.getContentUri(volume) to "Movies/$HOME" else null
            else -> null
        }
        return listOfNotNull(best, MediaStore.Downloads.getContentUri(volume) to "Download/$HOME$inside")
    }

    /** Torrents can call folders anything, but not everything works as a name on a phone. */
    fun clean(folder: String): String = folder.split('/').map { part ->
        part.map { if (it.code < 32 || it in "\"*:<>?\\|") '_' else it }.joinToString("").trim().trimEnd('.').take(80).trim()
    }.filter { it.isNotEmpty() && it != "." && it != ".." }.joinToString("/")

    /** Everything this app has saved. Without asking for permission, Android shows an app only the files it made. */
    fun list(context: Context): List<Downloaded> {
        if (Build.VERSION.SDK_INT < 29) return emptyList()
        val volume = MediaStore.VOLUME_EXTERNAL
        // The first to know a file decides how it is addressed. The last one is for subtitles beside videos.
        val collections = listOfNotNull(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Downloads.EXTERNAL_CONTENT_URI, MediaStore.Files.getContentUri(volume).takeIf { Build.VERSION.SDK_INT >= 30 },
        )
        val found = LinkedHashMap<Long, Downloaded>()
        for (collection in collections) {
            val timed = collection == MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val columns = listOfNotNull(
                MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.DURATION.takeIf { timed },
            )
            // Folders are listed among the files too, but without a type.
            context.contentResolver.query(
                collection, columns.toTypedArray(),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.MIME_TYPE} IS NOT NULL", arrayOf("%/$HOME/%"), null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val path = cursor.getString(3).orEmpty().trim('/')
                    if (id in found || path.split('/').getOrNull(1) != HOME) continue
                    found[id] = Downloaded(
                        ContentUris.withAppendedId(collection, id), cursor.getString(1) ?: continue, cursor.getLong(2),
                        path.split('/').drop(2).joinToString("/"), cursor.getLong(4), if (timed) cursor.getLong(5) else 0,
                    )
                }
            }
        }
        return found.values.toList()
    }

    /**
     * Deletes files for good. Android wants to ask first about any that it no longer considers this app's, such as after
     * reinstalling. That question is returned to be shown.
     */
    fun delete(context: Context, files: List<Downloaded>): PendingIntent? {
        val refused = files.filter { file ->
            try {
                context.contentResolver.delete(file.uri, null, null)
                false
            } catch (e: SecurityException) {
                true
            }
        }
        return if (refused.isEmpty() || Build.VERSION.SDK_INT < 30) null
        else MediaStore.createDeleteRequest(context.contentResolver, refused.map { it.uri })
    }

    /** Opens a file in whichever app is for that. */
    fun openIntent(context: Context, file: Downloaded): Intent {
        val open = Intent(Intent.ACTION_VIEW).setDataAndType(file.uri, context.contentResolver.getType(file.uri) ?: "*/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // This app takes videos as well, which isn't what someone here is after.
        return if (file.kind != Kind.VIDEO) open else Intent.createChooser(open, null)
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
    }

    fun shareIntent(context: Context, files: List<Downloaded>): Intent {
        val uris = files.map { it.uri }
        val types = files.map { context.contentResolver.getType(it.uri) ?: "*/*" }.distinct()
        val type = types.singleOrNull() ?: types.map { it.substringBefore('/') }.distinct().singleOrNull()?.let { "$it/*" } ?: "*/*"
        val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        send.setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newUri(context.contentResolver, files[0].fileName, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        return Intent.createChooser(send, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
    }

    /** The phone's own list of downloads. */
    val filesApp: Intent get() = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
}
