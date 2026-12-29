package io.github.dannymarcode.torrentcast

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import io.github.dannymarcode.torrentcast.core.MediaException
import io.github.dannymarcode.torrentcast.core.MediaSource
import java.io.FileInputStream
import java.nio.ByteBuffer

data class Video(
    val uri: Uri,
    val fileName: String,
    val size: Long,
    /** 0 when Android doesn't know. */
    val durationMs: Long = 0,
    val folder: String = "",
    /** Subtitle files that came along with it in a torrent. */
    val subtitles: List<Subtitles.External> = emptyList(),
    /** How many other files its torrent has. */
    val others: Int = 0,
) {
    val title: String get() = fileName.substringBeforeLast('.')
}

object Library {
    fun videos(context: Context): List<Video> {
        val columns = arrayOf(
            MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION, MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
        )
        val found = mutableListOf<Video>()
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, columns, null, null,
            "${MediaStore.Video.Media.DATE_ADDED} DESC",
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                found += Video(
                    uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cursor.getLong(0)),
                    fileName = cursor.getString(1) ?: continue,
                    size = cursor.getLong(2),
                    durationMs = cursor.getLong(3),
                    folder = cursor.getString(4).orEmpty(),
                )
            }
        }
        return found
    }

    /** Describes a file picked by hand or shared from another app. */
    fun describe(context: Context, uri: Uri): Video {
        var name: String? = null
        var size = 0L
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = cursor.getString(it) }
                    cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = cursor.getLong(it) }
                }
            }
        }
        return Video(uri, name ?: uri.lastPathSegment ?: "Video", size)
    }
}

/** Lets the web server read a video through Android's file permissions. */
class ContentSource(private val context: Context, private val uri: Uri) : MediaSource {
    override val size: Long = openFile().use { it.statSize }.also {
        if (it <= 0) throw MediaException("This file isn't stored on your phone. Download it first, then try again.")
    }

    private fun openFile(): ParcelFileDescriptor = try {
        context.contentResolver.openFileDescriptor(uri, "r")
    } catch (e: Exception) {
        throw MediaException("TorrentCast can't open this file. It may have been moved or deleted.", e)
    } ?: throw MediaException("TorrentCast can't open this file.")

    override fun open(): MediaSource.Reader {
        val file = openFile()
        val channel = FileInputStream(file.fileDescriptor).channel
        return object : MediaSource.Reader {
            override fun read(position: Long, buffer: ByteArray, length: Int) =
                channel.read(ByteBuffer.wrap(buffer, 0, length), position)

            override fun close() {
                channel.close()
                file.close()
            }
        }
    }
}
