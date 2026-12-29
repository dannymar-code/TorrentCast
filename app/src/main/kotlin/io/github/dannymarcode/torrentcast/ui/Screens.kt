@file:OptIn(ExperimentalMaterial3Api::class)

package io.github.dannymarcode.torrentcast.ui

import android.net.Uri
import android.graphics.Bitmap
import android.os.Build
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dannymarcode.torrentcast.Download
import io.github.dannymarcode.torrentcast.Downloaded
import io.github.dannymarcode.torrentcast.LiveFigures
import io.github.dannymarcode.torrentcast.NowPlaying
import io.github.dannymarcode.torrentcast.Phase
import io.github.dannymarcode.torrentcast.PlayerState
import io.github.dannymarcode.torrentcast.R
import io.github.dannymarcode.torrentcast.Save
import io.github.dannymarcode.torrentcast.Saves
import io.github.dannymarcode.torrentcast.Selection
import io.github.dannymarcode.torrentcast.Subtitles
import io.github.dannymarcode.torrentcast.TorrentsState
import io.github.dannymarcode.torrentcast.Tracks
import io.github.dannymarcode.torrentcast.Video
import io.github.dannymarcode.torrentcast.core.MediaInfo
import io.github.dannymarcode.torrentcast.core.Mode
import io.github.dannymarcode.torrentcast.core.Plan
import io.github.dannymarcode.torrentcast.core.StreamSettings
import io.github.dannymarcode.torrentcast.torrentId
import io.github.dannymarcode.torrentcast.torrent.SavedTorrent
import io.github.dannymarcode.torrentcast.torrent.TorrentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class TorrentCastActions(
    val allowVideos: () -> Unit = {},
    val browse: () -> Unit = {},
    val select: (Video) -> Unit = {},
    val dismissSelection: () -> Unit = {},
    val changeSelection: (Tracks) -> Unit = {},
    val changeSelectionSettings: (StreamSettings) -> Unit = {},
    val changeSettings: (StreamSettings) -> Unit = {},
    val play: (fromStart: Boolean) -> Unit = {},
    val pickSubtitles: ((Subtitles.External) -> Unit) -> Unit = {},
    val changeTracks: (Tracks) -> Unit = {},
    val togglePause: () -> Unit = {},
    val seekTo: (Long) -> Unit = {},
    val setVolume: (Float) -> Unit = {},
    val convertInstead: () -> Unit = {},
    val retry: () -> Unit = {},
    val stop: () -> Unit = {},
    val liveFigures: () -> LiveFigures? = { null },
    /** Slow, so not for the main thread. */
    val measureSimilarity: () -> Double? = { null },
    val recentActivity: () -> String = { "" },
    val openLink: (String) -> Unit = {},
    val chooseVideo: (TorrentFile) -> Unit = {},
    val dismissTorrent: () -> Unit = {},
    val openSaved: (SavedTorrent) -> Unit = {},
    val deleteSaved: (SavedTorrent) -> Unit = {},
    val markWatched: (TorrentFile, Boolean) -> Unit = { _, _ -> },
    val tuck: () -> Unit = {},
    val untuck: () -> Unit = {},
    val keep: (Video) -> Unit = {},
    val watchOnMobileData: (Uri) -> Unit = {},
    val useMobileData: (List<Save>) -> Unit = {},
    val pauseSaves: (List<Save>) -> Unit = {},
    val resumeSaves: (List<Save>) -> Unit = {},
    val cancelSaves: (List<Save>) -> Unit = {},
    /** Goes from a video to everything else in its torrent. */
    val openFiles: (Video) -> Unit = {},
    val pickFiles: (Boolean) -> Unit = {},
    val pick: (Set<Int>, Boolean) -> Unit = { _, _ -> },
    val downloadPicked: () -> Unit = {},
    val openDownloaded: (Downloaded) -> Unit = {},
    val shareDownloaded: (List<Downloaded>) -> Unit = {},
    val deleteDownloaded: (List<Downloaded>) -> Unit = {},
    val openFilesApp: () -> Unit = {},
)

@Composable
fun TorrentCastScreen(
    state: PlayerState,
    torrents: TorrentsState,
    saves: List<Save>,
    videos: List<Video>?,
    downloads: List<Downloaded>?,
    canReadVideos: Boolean,
    actions: TorrentCastActions,
    castButton: @Composable () -> Unit,
) {
    var playerOpen by rememberSaveable { mutableStateOf(false) }
    val now = state.now
    // Show the controls as soon as something starts, but let people go back to the list.
    LaunchedEffect(now?.video) { playerOpen = now != null }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("TorrentCast", fontWeight = FontWeight.SemiBold) },
                actions = {
                    IconButton(onClick = actions.browse) {
                        Icon(painterResource(R.drawable.ic_folder), contentDescription = "Browse files")
                    }
                    castButton()
                    MoreMenu(actions.recentActivity)
                },
            )
        },
        bottomBar = {
            Column {
                if (torrents.tucked) OpeningBar(torrents, state.selection, actions, atBottom = now == null)
                if (now != null) MiniPlayer(now, state.device, actions) { playerOpen = true }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            state.castProblem?.let {
                Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
            }
            Home(torrents, saves, now, videos, downloads, canReadVideos, actions) { playerOpen = true }
        }
    }

    torrents.browsing?.takeIf { !torrents.tucked }?.let { browsing ->
        ModalBottomSheet(
            onDismissRequest = if (browsing.problem == null) actions.tuck else actions.dismissTorrent,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ) { BrowsingDetails(browsing, actions) }
    }

    state.selection?.takeIf { it.video.torrentId == null || !torrents.tucked }?.let { selection ->
        ModalBottomSheet(
            // Getting this far with a torrent can take a while, so a stray tap mustn't throw it away.
            onDismissRequest = if (selection.video.torrentId != null && selection.error == null) actions.tuck else actions.dismissSelection,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            val saving = saves.any { it.uri == selection.video.uri && !it.isDone }
            SelectionDetails(selection, state, torrents.download?.takeIf { it.torrent == selection.video.torrentId }, actions, saving)
        }
    }

    AnimatedVisibility(playerOpen && now != null, enter = slideInVertically { it }, exit = slideOutVertically { it }) {
        BackHandler { playerOpen = false }
        // Keeps the last contents on screen while sliding away.
        var shown by remember { mutableStateOf(now) }
        if (now != null) shown = now
        shown?.let { playing ->
            val saving = saves.any { it.uri == playing.video.uri && !it.isDone }
            PlayerPage(playing, state, torrents.download?.takeIf { it.torrent == playing.video.torrentId }, actions, saving) { playerOpen = false }
        }
    }
}

@Composable
fun EmptyList(message: String, vararg buttons: Pair<String, () -> Unit>) {
    Column(
        Modifier.fillMaxWidth().padding(32.dp, 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(message, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        buttons.forEachIndexed { i, (label, action) ->
            if (i == 0) Button(action) { Text(label) } else OutlinedButton(action) { Text(label) }
        }
    }
}

/** Torrents, what was downloaded from them, and the phone's own videos each have a page. Tapping a tab or swiping changes between them. */
@Composable
private fun Home(
    torrents: TorrentsState, saves: List<Save>, now: NowPlaying?, videos: List<Video>?, downloads: List<Downloaded>?,
    canReadVideos: Boolean, actions: TorrentCastActions, openPlayer: () -> Unit,
) {
    val titles = listOfNotNull("Torrents", "Downloads".takeIf { Saves.isPossible }, "On this phone")
    val pages = rememberPagerState { titles.size }
    val scope = rememberCoroutineScope()
    PrimaryTabRow(pages.currentPage, containerColor = MaterialTheme.colorScheme.background) {
        titles.forEachIndexed { i, title ->
            Tab(pages.currentPage == i, { scope.launch { pages.animateScrollToPage(i) } }, text = { Text(title, maxLines = 1) })
        }
    }
    // Shows where a new download went.
    var known by remember { mutableIntStateOf(saves.count { !it.isDone }) }
    val unfinished = saves.count { !it.isDone }
    LaunchedEffect(unfinished) {
        val more = unfinished > known
        known = unfinished
        if (more && Saves.isPossible) pages.animateScrollToPage(1)
    }
    HorizontalPager(pages, Modifier.fillMaxSize(), verticalAlignment = Alignment.Top) { page ->
        when (titles[page]) {
            "Torrents" -> TorrentsPage(torrents, now, actions, openPlayer)
            "Downloads" -> DownloadsPage(saves, downloads, actions)
            else -> PhonePage(videos, canReadVideos, actions)
        }
    }
}

@Composable
private fun TorrentsPage(torrents: TorrentsState, now: NowPlaying?, actions: TorrentCastActions, openPlayer: () -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 12.dp, bottom = 16.dp)) {
        item { LinkBox(actions.openLink) }
        items(torrents.saved, key = { it.id }) { torrent ->
            val watched = torrents.watched[torrent.id]
            val playing = now?.takeIf { it.video.torrentId == torrent.id }
            SavedTorrentRow(
                torrent, watched, torrents.download?.takeIf { it.torrent == torrent.id }, playing, actions, torrent.id in torrents.withoutVideos,
                // While a series plays, this is the way to its other episodes.
                onOpen = { if (playing != null && watched?.several != true) openPlayer() else actions.openSaved(torrent) },
            )
        }
        if (torrents.saved.isEmpty()) item {
            EmptyList("Paste a magnet link here, or tap one in your browser. Videos play while they download, and anything can be saved to your phone.")
        }
    }
}

@Composable
private fun PhonePage(onPhone: List<Video>?, canReadVideos: Boolean, actions: TorrentCastActions) {
    val videos = onPhone.orEmpty()
    var search by rememberSaveable { mutableStateOf("") }
    val shown = remember(videos, search) {
        videos.filter { search.isBlank() || it.fileName.contains(search.trim(), true) || it.folder.contains(search.trim(), true) }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 12.dp, bottom = 16.dp)) {
        if (!canReadVideos) item {
            EmptyList(
                "Let TorrentCast see your videos to list them here. You can also open a single file instead.",
                "Allow access" to actions.allowVideos, "Browse files" to actions.browse,
            )
        }
        if (canReadVideos && onPhone?.isEmpty() == true) item {
            EmptyList("No videos found on this phone. If yours is somewhere unusual, browse to it.", "Browse files" to actions.browse)
        }
        if (videos.isEmpty()) return@LazyColumn
        item {
            OutlinedTextField(
                search, { search = it }, Modifier.fillMaxWidth().padding(16.dp, 4.dp, 16.dp, 8.dp),
                placeholder = { Text("Search videos") }, singleLine = true, shape = RoundedCornerShape(14.dp),
                trailingIcon = {
                    if (search.isNotEmpty()) IconButton({ search = "" }) {
                        Icon(painterResource(R.drawable.ic_close), "Clear search")
                    }
                },
            )
        }
        items(shown, key = { it.uri.toString() }) { video ->
            Row(
                Modifier.fillMaxWidth().clickable { actions.select(video) }.padding(16.dp, 8.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Thumbnail(video, Modifier.width(112.dp).aspectRatio(16f / 9))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(video.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                    val facts = listOfNotNull(
                        formatTime(video.durationMs).takeIf { video.durationMs > 0 },
                        formatSize(video.size), video.folder.ifBlank { null },
                    )
                    Text(
                        facts.joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (shown.isEmpty()) item {
            Text("Nothing matches “$search”.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Thumbnail(video: Video, modifier: Modifier) {
    val resolver = LocalContext.current.contentResolver
    val picture by produceState<Bitmap?>(null, video.uri) {
        if (Build.VERSION.SDK_INT >= 29) value = withContext(Dispatchers.IO) {
            runCatching { resolver.loadThumbnail(video.uri, Size(640, 360), null) }.getOrNull()
        }
    }
    Box(
        modifier.clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center,
    ) {
        picture?.let {
            Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } ?: Icon(painterResource(R.drawable.ic_film), null, tint = MaterialTheme.colorScheme.outline)
    }
}

@Composable
fun SelectionDetails(selection: Selection, state: PlayerState, download: Download?, actions: TorrentCastActions, saving: Boolean = false) {
    val device = state.device
    val info = selection.info
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp, 0.dp, 24.dp, 24.dp).navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(selection.video.title, style = MaterialTheme.typography.titleLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
        when {
            selection.error != null -> Text(selection.error, color = MaterialTheme.colorScheme.error)
            info == null -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    Text(
                        when {
                            selection.video.torrentId == null -> "Checking the file"
                            download?.needsWifi == true -> "Waiting to download the beginning"
                            else -> "Downloading the beginning"
                        },
                    )
                }
                DownloadLine(download) { actions.watchOnMobileData(selection.video.uri) }
                if (selection.video.torrentId != null) {
                    KeepButton(selection.video, saving, actions)
                    OtherFilesButton(selection.video, actions)
                    TextButton(actions.dismissSelection, contentPadding = PaddingValues(0.dp)) { Text("Cancel") }
                }
            }
            else -> {
                val facts = listOfNotNull(
                    info.video?.let(::describe), formatTime((info.duration * 1000).toLong()), formatSize(selection.video.size),
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(facts.joinToString(" · "), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    DownloadLine(download) { actions.watchOnMobileData(selection.video.uri) }
                    selection.plan?.let { HowItPlays(it, selection.video, state, null, actions) }
                }
                TrackPickers(info, selection.video, download, selection.tracks, actions.changeSelection, actions.pickSubtitles)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val where = if (device == null) "Choose a TV and play" else "Play on $device"
                    if (selection.resumeAtMs > 0) {
                        Button({ actions.play(false) }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                            Text("Resume at ${formatTime(selection.resumeAtMs)}")
                        }
                        OutlinedButton({ actions.play(true) }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                            Text("Play from the start")
                        }
                    } else {
                        Button({ actions.play(true) }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(where) }
                    }
                    KeepButton(selection.video, saving, actions)
                    OtherFilesButton(selection.video, actions)
                }
            }
        }
    }
}

@Composable
private fun TrackPickers(
    info: MediaInfo, video: Video, download: Download?, tracks: Tracks, onChange: (Tracks) -> Unit, pickFile: ((Subtitles.External) -> Unit) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (info.audio.size > 1) {
            Picker(
                "Sound", tracks.audio?.let { label(it, info.audio.indexOf(it)) } ?: "None",
                info.audio.mapIndexed { i, track -> label(track, i) to { onChange(tracks.copy(audio = track)) } },
            )
        }
        // They are spread through the whole file, so they can't be read until all of it is here.
        val stillComing = video.torrentId != null && download?.complete != true
        val choices = buildList {
            add("Off" to { onChange(tracks.copy(subtitles = Subtitles.Off)) })
            video.subtitles.forEach { add(it.name to { onChange(tracks.copy(subtitles = it)) }) }
            info.subtitles.forEachIndexed { i, track ->
                if (!track.isText || !stillComing) add(label(track, i) to { onChange(tracks.copy(subtitles = Subtitles.Embedded(track))) })
            }
            add("Choose a subtitle file" to { pickFile { onChange(tracks.copy(subtitles = it)) } })
        }
        Picker("Subtitles", label(tracks.subtitles, info.subtitles), choices)
        if (stillComing && info.subtitles.any { it.isText }) Text(
            "The subtitles inside this video can be chosen once it has finished downloading.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Picker(name: String, value: String, choices: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.secondaryContainer)
                .clickable { open = true }.heightIn(min = 52.dp).padding(16.dp, 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(name, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                value, Modifier.weight(1f), textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Icon(painterResource(R.drawable.ic_down), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(open, { open = false }, Modifier.widthIn(min = 240.dp)) {
            choices.forEach { (label, action) ->
                DropdownMenuItem(text = { Text(label) }, onClick = { open = false; action() })
            }
        }
    }
}

@Composable
private fun MiniPlayer(now: NowPlaying, device: String?, actions: TorrentCastActions, onOpen: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.clickable(onClick = onOpen).navigationBarsPadding()) {
            if (now.durationMs > 0) {
                LinearProgressIndicator({ now.positionMs.toFloat() / now.durationMs }, Modifier.fillMaxWidth().height(3.dp), gapSize = 0.dp, drawStopIndicator = {})
            }
            Row(Modifier.padding(16.dp, 8.dp, 4.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(now.video.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        status(now, device), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (now.phase == Phase.PLAYING || now.phase == Phase.PAUSED) PlayPause(now.phase, actions.togglePause)
                IconButton(actions.stop) { Icon(painterResource(R.drawable.ic_stop), "Stop") }
            }
        }
    }
}

private fun status(now: NowPlaying, device: String?): String = if (now.message.isNotEmpty()) now.message else when (now.phase) {
    Phase.PREPARING, Phase.FAILED -> ""
    Phase.BUFFERING -> "Loading on ${device ?: "TV"}"
    Phase.PLAYING -> "Playing on ${device ?: "TV"}"
    Phase.PAUSED -> "Paused on ${device ?: "TV"}"
}

/** What is being opened while it is out of the way. Tapping brings it back. */
@Composable
private fun OpeningBar(torrents: TorrentsState, selection: Selection?, actions: TorrentCastActions, atBottom: Boolean) {
    val browsing = torrents.browsing
    val chosen = selection?.takeIf { it.video.torrentId != null }
    if (browsing == null && chosen == null) return
    val title = browsing?.title ?: chosen!!.video.title
    val doing = when {
        browsing != null -> browsing.problem ?: when {
            browsing.videos == null -> "Getting the list of files"
            browsing.picking -> "Tap to choose files"
            else -> "Tap to choose a video"
        }
        chosen!!.error != null -> chosen.error
        chosen.info != null -> "Ready to play"
        else -> torrents.download?.problem ?: "Downloading the beginning"
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(
            Modifier.clickable(onClickLabel = "Show", onClick = actions.untuck).then(if (atBottom) Modifier.navigationBarsPadding() else Modifier)
                .padding(16.dp, 8.dp, 4.dp, 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val busy = if (browsing != null) browsing.videos == null && browsing.problem == null else chosen!!.info == null && chosen.error == null
            if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Column(Modifier.weight(1f)) {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    doing, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(if (browsing != null) actions.dismissTorrent else actions.dismissSelection) {
                Icon(painterResource(R.drawable.ic_close), "Cancel")
            }
        }
    }
}

@Composable
internal fun PlayPause(phase: Phase, onClick: () -> Unit) = IconButton(onClick) {
    val paused = phase == Phase.PAUSED
    Icon(painterResource(if (paused) R.drawable.ic_play else R.drawable.ic_pause), if (paused) "Play" else "Pause")
}

@Composable
fun PlayerPage(
    now: NowPlaying, state: PlayerState, download: Download?, actions: TorrentCastActions, saving: Boolean = false, onClose: () -> Unit,
) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                IconButton(onClose) { Icon(painterResource(R.drawable.ic_down), "Back to videos") }
                TextButton(actions.stop) { Text("Stop") }
            }
            Thumbnail(now.video, Modifier.fillMaxWidth().aspectRatio(16f / 9))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(now.video.title, style = MaterialTheme.typography.titleLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(
                    status(now, state.device),
                    color = if (now.phase == Phase.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (now.phase != Phase.FAILED) DownloadLine(download) { actions.watchOnMobileData(now.video.uri) }
            }

            if (now.phase == Phase.FAILED) {
                Button(actions.retry, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Try again") }
                return@Column
            }
            if (now.phase == Phase.PREPARING) LinearProgressIndicator(Modifier.fillMaxWidth())

            val ready = now.phase != Phase.PREPARING
            SeekBar(now, ready, actions.seekTo)
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                TextButton({ actions.seekTo(now.positionMs - 10_000) }, enabled = ready) {
                    Text("−10 s", Modifier.semantics { contentDescription = "Back 10 seconds" }, style = MaterialTheme.typography.titleMedium)
                }
                FilledIconButton(actions.togglePause, Modifier.size(72.dp), enabled = now.phase == Phase.PLAYING || now.phase == Phase.PAUSED) {
                    if (now.phase == Phase.PLAYING || now.phase == Phase.PAUSED) {
                        val paused = now.phase == Phase.PAUSED
                        Icon(
                            painterResource(if (paused) R.drawable.ic_play else R.drawable.ic_pause),
                            if (paused) "Play" else "Pause", Modifier.size(36.dp),
                        )
                    } else {
                        CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                    }
                }
                TextButton({ actions.seekTo(now.positionMs + 30_000) }, enabled = ready) {
                    Text("+30 s", Modifier.semantics { contentDescription = "Forward 30 seconds" }, style = MaterialTheme.typography.titleMedium)
                }
            }
            if (state.device != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(painterResource(R.drawable.ic_volume), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Slider(state.volume, actions.setVolume, Modifier.weight(1f).semantics { contentDescription = "TV volume" })
                }
            }
            now.info?.let { TrackPickers(it, now.video, download, now.tracks, actions.changeTracks, actions.pickSubtitles) }
            now.plan?.let { plan ->
                Column {
                    HowItPlays(plan, now.video, state, now, actions)
                    if (plan.mode != Mode.CONVERT && ready) {
                        TextButton(actions.convertInstead, contentPadding = PaddingValues(0.dp)) {
                            Text("Picture or sound not right? Convert it")
                        }
                    }
                }
            }
            KeepButton(now.video, saving, actions)
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** For videos in torrents, which otherwise disappear once they've been watched. */
/** For what else came with a video, such as music or subtitles. */
@Composable
private fun OtherFilesButton(video: Video, actions: TorrentCastActions) {
    if (video.others == 0 || !Saves.isPossible) return
    TextButton({ actions.openFiles(video) }, Modifier.fillMaxWidth()) { Text("Choose files to download") }
}

@Composable
private fun KeepButton(video: Video, saving: Boolean, actions: TorrentCastActions) {
    if (video.torrentId == null || !Saves.isPossible) return
    OutlinedButton({ actions.keep(video) }, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled = !saving) {
        Text(if (saving) "Downloading to this phone" else "Download to this phone")
    }
}

/** One line on how the video gets to the TV, which opens the full story when tapped, and a way to change it. */
@Composable
private fun HowItPlays(plan: Plan, video: Video, state: PlayerState, now: NowPlaying?, actions: TorrentCastActions) {
    var open by rememberSaveable { mutableStateOf(false) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).clip(RoundedCornerShape(8.dp))
                .clickable(onClickLabel = "Show details") { open = true }.heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(explain(plan.mode), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = quiet)
            Icon(painterResource(R.drawable.ic_info), "Details", Modifier.size(20.dp), tint = quiet)
        }
        IconButton({ settingsOpen = true }) {
            Icon(
                painterResource(R.drawable.ic_tune), "Stream settings", Modifier.size(20.dp),
                tint = if (plan.settings.isAutomatic) quiet else MaterialTheme.colorScheme.primary,
            )
        }
    }
    if (settingsOpen) StreamSettingsDialog(
        plan, onApply = if (now == null) actions.changeSelectionSettings else actions.changeSettings, playing = now != null,
    ) { settingsOpen = false }
    if (open) DetailsDialog(plan, video, state, now, actions) { open = false }
}

@Composable
private fun SeekBar(now: NowPlaying, enabled: Boolean, onSeek: (Long) -> Unit) {
    // While a finger is down, follow the finger rather than the TV.
    var dragging by remember { mutableStateOf(false) }
    var dragged by remember { mutableFloatStateOf(0f) }
    val length = now.durationMs.coerceAtLeast(1).toFloat()
    val position = if (dragging) dragged else (now.positionMs / length).coerceIn(0f, 1f)
    Column {
        Slider(
            value = position,
            onValueChange = { dragging = true; dragged = it },
            onValueChangeFinished = { onSeek((dragged * length).toLong()); dragging = false },
            enabled = enabled,
            modifier = Modifier.semantics { contentDescription = "Position" },
        )
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
            Text(formatTime((position * length).toLong()), style = MaterialTheme.typography.bodyMedium)
            Text(formatTime(now.durationMs), style = MaterialTheme.typography.bodyMedium)
        }
    }
}
