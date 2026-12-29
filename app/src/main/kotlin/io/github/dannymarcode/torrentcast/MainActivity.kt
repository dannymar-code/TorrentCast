package io.github.dannymarcode.torrentcast

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.framework.CastButtonFactory
import io.github.dannymarcode.torrentcast.ui.TorrentCastActions
import io.github.dannymarcode.torrentcast.ui.TorrentCastScreen
import io.github.dannymarcode.torrentcast.ui.TorrentCastTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private var videos by mutableStateOf<List<Video>?>(null)
    private var downloads by mutableStateOf<List<Downloaded>?>(null)
    private var canReadVideos by mutableStateOf(false)
    private var castButton: MediaRouteButton? = null
    private var onSubtitlesPicked: ((Subtitles.External) -> Unit)? = null

    private var refreshJob: Job? = null

    /** Shows new downloads without having to leave the app and come back. */
    private val libraryObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refreshLibrary(waitMs = 500)
    }
    private var afterNotificationQuestion: (() -> Unit)? = null

    private val askForVideos = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        refreshLibrary()
        // Android stops showing the question after two refusals, so go to the settings page instead.
        if (!allowed && !hasVideoPermission() && !shouldShowRequestPermissionRationale(videoPermission)) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
    }
    private val askForNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        afterNotificationQuestion?.invoke()
        afterNotificationQuestion = null
    }
    private val askToDelete = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { refreshLibrary() }
    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(::openVideo)
    }
    private val pickSubtitles = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { onSubtitlesPicked?.invoke(Subtitles.External(it, Library.describe(this, it).fileName)) }
        onSubtitlesPicked = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val player = player

        val actions = TorrentCastActions(
            allowVideos = { askForVideos.launch(videoPermission) },
            // MKV files are labelled in many ways, so don't filter by type.
            browse = { pickVideo.launch(arrayOf("*/*")) },
            select = player::select,
            dismissSelection = player::dismissSelection,
            changeSelection = player::changeSelection,
            changeSelectionSettings = player::changeSelectionSettings,
            changeSettings = player::changeSettings,
            play = { fromStart -> askAboutNotificationsOnce { player.playSelection(fromStart) } },
            pickSubtitles = { picked ->
                onSubtitlesPicked = picked
                pickSubtitles.launch(arrayOf("*/*"))
            },
            changeTracks = player::changeTracks,
            togglePause = player::togglePause,
            seekTo = player::seekTo,
            setVolume = player::setVolume,
            convertInstead = player::convertInstead,
            retry = player::retry,
            stop = player::stop,
            liveFigures = player::liveFigures,
            measureSimilarity = player::measureSimilarity,
            recentActivity = player::recentActivity,
            openLink = torrents::openText,
            chooseVideo = torrents::choose,
            dismissTorrent = torrents::dismiss,
            openSaved = torrents::openSaved,
            deleteSaved = {
                saves.cancelAll(it.id)
                torrents.delete(it)
            },
            keep = { video ->
                askAboutNotificationsOnce {
                    saves.add(video)
                    if (player.state.value.selection?.video == video) player.dismissSelection()
                }
            },
            watchOnMobileData = torrents::allowMobileData,
            useMobileData = { files -> files.forEach { torrents.allowMobileData(it.uri) } },
            pauseSaves = saves::pause,
            resumeSaves = saves::resume,
            cancelSaves = saves::cancel,
            openFiles = torrents::openFiles,
            pickFiles = torrents::pickFiles,
            pick = torrents::pick,
            downloadPicked = {
                val files = torrents.picked()
                askAboutNotificationsOnce {
                    saves.add(files)
                    torrents.dismiss()
                }
            },
            openDownloaded = { start(Downloads.openIntent(this, it), "None of your apps can open this kind of file.") },
            shareDownloaded = { start(Downloads.shareIntent(this, it), "That couldn't be shared. Try fewer files at once.") },
            deleteDownloaded = ::deleteDownloaded,
            openFilesApp = { start(Downloads.filesApp, "There is no app for looking at your files.") },
            markWatched = torrents::mark,
            tuck = torrents::tuck,
            untuck = torrents::untuck,
        )

        setContent {
            val state by player.state.collectAsStateWithLifecycle()
            val torrentsState by torrents.state.collectAsStateWithLifecycle()
            val kept by saves.state.collectAsStateWithLifecycle()
            TorrentCastTheme {
                TorrentCastScreen(state, torrentsState, kept, videos, downloads, canReadVideos, actions) {
                    AndroidView(factory = { context ->
                        MediaRouteButton(context).also {
                            runCatching { CastButtonFactory.setUpMediaRouteButton(applicationContext, it) }
                            it.setAlwaysVisible(true)
                            castButton = it
                        }
                    })
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { player.chooseDevice.collect { castButton?.performClick() } }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                saves.state.map { all -> all.count { !it.isDone } }.distinctUntilChanged().collect { refreshLibrary(waitMs = 300) }
            }
        }
        if (savedInstanceState == null) handle(intent)
    }

    override fun onStart() {
        super.onStart()
        contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, libraryObserver)
        // Notices when another app deletes something.
        contentResolver.registerContentObserver(MediaStore.Files.getContentUri("external"), true, libraryObserver)
        refreshLibrary()
        // Picks up downloads that were cut off. The player has to exist first, as it says what is being watched.
        player
        saves.carryOn()
    }

    override fun onStop() {
        contentResolver.unregisterContentObserver(libraryObserver)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        val text = if (intent.action == Intent.ACTION_SEND) intent.getStringExtra(Intent.EXTRA_TEXT) else intent.dataString
        if (intent.scheme == "magnet" || intent.action == Intent.ACTION_SEND && !intent.hasExtra(Intent.EXTRA_STREAM) && text != null) {
            return torrents.openText(text.orEmpty())
        }
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }?.let(::openVideo)
    }

    private fun openVideo(uri: Uri) {
        val file = Library.describe(this, uri)
        val isTorrent = file.fileName.endsWith(".torrent", true) || contentResolver.getType(uri) == "application/x-bittorrent"
        if (isTorrent) torrents.openFile(uri) else player.select(file)
    }

    /** Changes tend to come in bursts, so [waitMs] lets them settle into one refresh. */
    private fun refreshLibrary(waitMs: Long = 0) {
        canReadVideos = hasVideoPermission()
        // Without permission, Android still shows an app the videos it added itself.
        if (!canReadVideos && !Saves.isPossible) return
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            delay(waitMs)
            // If Android is too busy to answer, what was there a moment ago is better than nothing.
            videos = withContext(Dispatchers.IO) { runCatching { Library.videos(this@MainActivity) }.getOrNull() } ?: videos.orEmpty()
            downloads = withContext(Dispatchers.IO) { runCatching { Downloads.list(this@MainActivity) }.getOrNull() } ?: downloads.orEmpty()
        }
    }

    private fun start(intent: Intent, otherwise: String) {
        runCatching { startActivity(intent) }.onFailure { Toast.makeText(this, otherwise, Toast.LENGTH_LONG).show() }
    }

    private fun deleteDownloaded(files: List<Downloaded>) {
        val uris = files.map { it.uri }
        if (player.state.value.now?.video?.uri in uris) player.stop()
        if (player.state.value.selection?.video?.uri in uris) player.dismissSelection()
        lifecycleScope.launch {
            val question = withContext(Dispatchers.IO) { runCatching { Downloads.delete(this@MainActivity, files) } }
            question.onSuccess { if (it != null) askToDelete.launch(IntentSenderRequest.Builder(it).build()) }
                .onFailure { Toast.makeText(this@MainActivity, "That couldn't be deleted.", Toast.LENGTH_LONG).show() }
            refreshLibrary()
        }
    }

    private val videoPermission =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun hasVideoPermission() = isGranted(videoPermission)

    private fun isGranted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    /** The controls in the notification are handy but optional, so ask at the first cast and never again. */
    private fun askAboutNotificationsOnce(then: () -> Unit) {
        val asked = getPreferences(MODE_PRIVATE)
        if (Build.VERSION.SDK_INT < 33 || isGranted(Manifest.permission.POST_NOTIFICATIONS) || asked.getBoolean("notifications", false)) {
            return then()
        }
        asked.edit().putBoolean("notifications", true).apply()
        afterNotificationQuestion = then
        askForNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
