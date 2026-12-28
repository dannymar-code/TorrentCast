package io.github.dannymarcode.torrentcast

import android.content.Context
import android.graphics.Color
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.cast.Cast
import com.google.android.gms.cast.HlsSegmentFormat
import com.google.android.gms.cast.HlsVideoSegmentFormat
import com.google.android.gms.cast.MediaError
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.TextTrackStyle
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import java.net.InetAddress

/** A real TV, through Google's Cast SDK. Create on the main thread. */
class CastTv(private val session: CastSession, val client: RemoteMediaClient) : Tv {
    // Read once here because the SDK throws if a session is asked from another thread.
    override val name: String = session.castDevice?.friendlyName ?: "TV"
    override val model: String? = session.castDevice?.modelName
    override val address: InetAddress? = session.castDevice?.inetAddress

    override fun load(media: TvMedia, onResult: (Boolean, String) -> Unit) {
        val info = MediaInfo.Builder(media.url)
            .setContentUrl(media.url)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(media.contentType)
            .setStreamDuration(media.durationMs)
            .setMetadata(MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply { putString(MediaMetadata.KEY_TITLE, media.title) })
        if (media.fragmented) {
            info.setHlsSegmentFormat(HlsSegmentFormat.FMP4).setHlsVideoSegmentFormat(HlsVideoSegmentFormat.FMP4)
        }
        val request = MediaLoadRequestData.Builder().setAutoplay(true).setCurrentTime(media.startMs)

        if (media.subtitlesUrl != null) {
            val track = MediaTrack.Builder(SUBTITLE_TRACK, MediaTrack.TYPE_TEXT)
                .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                .setContentId(media.subtitlesUrl)
                .setContentType("text/vtt")
                .setLanguage(media.subtitlesLanguage)
                .setName("Subtitles")
                .build()
            info.setMediaTracks(listOf(track)).setTextTrackStyle(
                TextTrackStyle().apply {
                    foregroundColor = Color.WHITE
                    backgroundColor = Color.TRANSPARENT
                    edgeType = TextTrackStyle.EDGE_TYPE_OUTLINE
                    edgeColor = Color.BLACK
                },
            )
            request.setActiveTrackIds(longArrayOf(SUBTITLE_TRACK))
        }
        client.load(request.setMediaInfo(info.build()).build()).setResultCallback {
            onResult(it.status.isSuccess, "load status ${it.status.statusCode}")
        }
    }

    override fun play() { client.play() }
    override fun pause() { client.pause() }
    override fun seek(positionMs: Long) { client.seek(MediaSeekOptions.Builder().setPosition(positionMs).build()) }
    override fun stop() { if (client.hasMediaSession()) client.stop() }
    override fun setVolume(volume: Float) { runCatching { session.volume = volume.toDouble() } }

    private companion object {
        const val SUBTITLE_TRACK = 1L
    }
}

/** Tells [player] when a TV connects, what it is doing, and when it goes away. */
class CastConnection(private val context: Context, private val player: Player) {
    private var session: CastSession? = null
    private var tv: CastTv? = null

    fun open() {
        // Older versions of Play services fail unless this runs on the main thread.
        CastContext.getSharedInstance(context, ContextCompat.getMainExecutor(context))
            .addOnSuccessListener { castContext ->
                val manager = castContext.sessionManager
                manager.addSessionManagerListener(sessionListener, CastSession::class.java)
                manager.currentCastSession?.takeIf { it.isConnected }?.let(::connected)
            }
            .addOnFailureListener {
                Log.e(TAG, "cast unavailable", it)
                player.castUnavailable("Casting needs Google Play services, which isn't working on this phone.")
            }
    }

    private fun connected(session: CastSession) {
        release()
        val client = session.remoteMediaClient ?: return
        val tv = CastTv(session, client)
        this.session = session
        this.tv = tv
        client.registerCallback(mediaCallback)
        client.addProgressListener(progressListener, 500)
        session.addCastListener(volumeListener)
        player.connected(tv)
        volumeListener.onVolumeChanged()
    }

    private fun lost(error: Int = 0) {
        release()
        player.disconnected(error)
    }

    private fun release() {
        tv?.client?.unregisterCallback(mediaCallback)
        tv?.client?.removeProgressListener(progressListener)
        session?.removeCastListener(volumeListener)
        tv = null
        session = null
    }

    private val progressListener = RemoteMediaClient.ProgressListener { position, _ ->
        player.progress(tv?.client?.mediaInfo?.contentId, position)
    }

    private val mediaCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val client = tv?.client ?: return
            val status = when (client.playerState) {
                MediaStatus.PLAYER_STATE_PLAYING -> TvStatus.PLAYING
                MediaStatus.PLAYER_STATE_PAUSED -> TvStatus.PAUSED
                MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.PLAYER_STATE_LOADING -> TvStatus.BUFFERING
                MediaStatus.PLAYER_STATE_IDLE -> when (client.idleReason) {
                    MediaStatus.IDLE_REASON_ERROR -> TvStatus.FAILED
                    MediaStatus.IDLE_REASON_FINISHED -> TvStatus.FINISHED
                    MediaStatus.IDLE_REASON_CANCELED -> TvStatus.CANCELLED
                    else -> return
                }
                else -> return
            }
            player.status(client.mediaInfo?.contentId, status)
        }

        override fun onMediaError(error: MediaError) {
            Log.w(TAG, "TV reported ${error.type} ${error.reason} ${error.detailedErrorCode}")
            player.note("TV reported ${error.type} ${error.reason} ${error.detailedErrorCode}")
        }
    }

    private val volumeListener = object : Cast.Listener() {
        override fun onVolumeChanged() {
            runCatching { session?.volume?.toFloat() }.getOrNull()?.let(player::volumeChanged)
        }
    }

    private val sessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) = connected(session)
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = connected(session)
        override fun onSessionEnded(session: CastSession, error: Int) = lost(error)
        override fun onSessionStartFailed(session: CastSession, error: Int) = lost()
        override fun onSessionResumeFailed(session: CastSession, error: Int) = lost(error)
        override fun onSessionStarting(session: CastSession) = Unit
        override fun onSessionEnding(session: CastSession) = Unit
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
        override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
    }

    private companion object {
        const val TAG = "TorrentCast"
    }
}
