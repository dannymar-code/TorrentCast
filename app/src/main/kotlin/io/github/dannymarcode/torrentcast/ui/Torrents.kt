package io.github.dannymarcode.torrentcast.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dannymarcode.torrentcast.Browsing
import io.github.dannymarcode.torrentcast.Download
import io.github.dannymarcode.torrentcast.NowPlaying
import io.github.dannymarcode.torrentcast.Phase
import io.github.dannymarcode.torrentcast.R
import io.github.dannymarcode.torrentcast.Save
import io.github.dannymarcode.torrentcast.SaveState
import io.github.dannymarcode.torrentcast.Seen
import io.github.dannymarcode.torrentcast.Watched
import io.github.dannymarcode.torrentcast.torrent.SavedTorrent
import io.github.dannymarcode.torrentcast.torrent.TorrentFile
import java.util.Locale

/** Where a magnet link goes in. Pasting opens it straight away; a typed one waits for Open. */
@Composable
fun LinkBox(onOpen: (String) -> Unit) {
    var link by rememberSaveable { mutableStateOf("") }
    val clipboard = LocalClipboardManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val open = { text: String ->
        keyboard?.hide()
        link = ""
        onOpen(text)
    }
    OutlinedTextField(
        link, { link = it }, Modifier.fillMaxWidth().padding(16.dp, 4.dp, 16.dp, 8.dp),
        placeholder = { Text("Magnet link") }, singleLine = true, shape = RoundedCornerShape(14.dp),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { if (link.isNotBlank()) open(link) }),
        trailingIcon = {
            if (link.isBlank()) {
                TextButton({ open(clipboard.getText()?.text.orEmpty()) }, Modifier.padding(end = 4.dp)) { Text("Paste") }
            } else {
                TextButton({ open(link) }, Modifier.padding(end = 4.dp)) { Text("Open") }
            }
        },
    )
}

@Composable
fun SavedTorrentRow(
    torrent: SavedTorrent, watched: Watched?, download: Download?, playing: NowPlaying?, actions: TorrentCastActions, onOpen: () -> Unit,
) {
    var asking by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onOpen).heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(torrent.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            Text(
                if (download != null) describe(download) else describe(watched, torrent.name), maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                color = if (download != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (playing != null) {
            if (playing.phase == Phase.PLAYING || playing.phase == Phase.PAUSED) PlayPause(playing.phase, actions.togglePause)
            IconButton(actions.stop) { Icon(painterResource(R.drawable.ic_stop), "Stop ${torrent.name}") }
        } else {
            IconButton({ asking = true }) {
                Icon(painterResource(R.drawable.ic_delete), "Remove ${torrent.name}", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Remove from the list?") },
        text = { Text("You'll need the link to open “${torrent.name}” again.") },
        confirmButton = { TextButton({ asking = false; actions.deleteSaved(torrent) }) { Text("Remove") } },
        dismissButton = { TextButton({ asking = false }) { Text("Keep") } },
    )
}

/** Where someone got up to, naming the video only when there are others. */
fun describe(watched: Watched?, torrent: String): String {
    if (watched == null) return "Not played yet"
    // Until it has been opened again, entries from older versions don't say whether there are others.
    val named = watched.several || watched.title != torrent.substringBeforeLast('.') && watched.title != torrent
    return when {
        watched.finished && watched.next != null -> "Next: ${watched.next}"
        watched.finished -> if (watched.several) "All watched" else "Finished"
        else -> (if (watched.positionMs > 30_000) "Stopped at ${formatTime(watched.positionMs)}" else "Just started") +
            if (named) " · ${watched.title}" else ""
    }
}

@Composable
fun SectionTitle(text: String) = Text(
    text, Modifier.padding(16.dp, 12.dp, 16.dp, 4.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
)

/** A video being downloaded to keep. */
@Composable
fun SaveRow(save: Save, actions: TorrentCastActions) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(save.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            if (save.state == SaveState.COPYING) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(end = 12.dp))
            } else {
                LinearProgressIndicator({ save.progress.toFloat() }, Modifier.fillMaxWidth().padding(end = 12.dp), drawStopIndicator = {})
            }
            Text(
                describe(save), style = MaterialTheme.typography.bodyMedium,
                color = if (save.state == SaveState.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (save.needsWifi) MobileDataButton(save.missing) { actions.useMobileData(save.uri) }
        }
        if (save.isActive) {
            IconButton({ actions.pauseSave(save) }) { Icon(painterResource(R.drawable.ic_pause), "Pause downloading ${save.title}") }
        } else {
            IconButton({ actions.resumeSave(save) }) { Icon(painterResource(R.drawable.ic_play), "Carry on downloading ${save.title}") }
        }
        IconButton({ actions.cancelSave(save) }) { Icon(painterResource(R.drawable.ic_close), "Cancel downloading ${save.title}") }
    }
}

fun describe(save: Save): String {
    val percent = "${(save.progress * 100).toInt()}%"
    return when (save.state) {
        SaveState.WAITING -> "Waiting its turn"
        SaveState.COPYING -> "Adding it to your videos"
        SaveState.PAUSED -> "Paused at $percent"
        SaveState.FAILED -> save.message ?: "Something went wrong"
        SaveState.DOWNLOADING -> {
            val minutes = if (save.rate > 10_000) (save.size * (1 - save.progress) / save.rate / 60).toLong() + 1 else null
            val left = when {
                minutes == null -> null
                minutes < 90 -> "$minutes min left"
                else -> "${(minutes + 30) / 60} hours left"
            }
            save.message?.let { "$percent · $it" } ?: listOfNotNull("$percent of ${formatSize(save.size)}", speed(save.rate), left).joinToString(" · ")
        }
    }
}

/** What a torrent that was just opened contains, or how finding that out is going. */
@Composable
fun BrowsingDetails(browsing: Browsing, onChoose: (TorrentFile) -> Unit, onMark: (TorrentFile, Boolean) -> Unit, onCancel: () -> Unit) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            browsing.title, Modifier.padding(horizontal = 24.dp),
            style = MaterialTheme.typography.titleLarge, maxLines = 3, overflow = TextOverflow.Ellipsis,
        )
        val videos = browsing.videos
        when {
            browsing.problem != null ->
                Text(browsing.problem, Modifier.padding(horizontal = 24.dp), color = MaterialTheme.colorScheme.error)
            videos == null -> {
                Row(
                    Modifier.padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    Text(if (browsing.peers == 0) "Looking for peers" else "Getting the list of files from ${peers(browsing.peers)}")
                }
                if (browsing.slow) Text(
                    "This is taking a while. It may be that nobody is sharing it right now. You can keep waiting or try another link.",
                    Modifier.padding(horizontal = 24.dp), color = quiet,
                )
                TextButton(onCancel, Modifier.padding(horizontal = 12.dp)) { Text("Cancel") }
            }
            else -> {
                // Opens at the one to watch next, with the one before it in view.
                val list = rememberLazyListState(maxOf(0, videos.indexOfFirst { it.index == browsing.next } - 1))
                LazyColumn(state = list) {
                    items(videos, key = { it.index }) { file ->
                        Episode(
                            file, browsing.labels[file.index], browsing.seen[file.index], isNext = file.index == browsing.next,
                            onChoose = { onChoose(file) }, onMark = { onMark(file, it) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Episode(
    file: TorrentFile, label: String?, seen: Seen?, isNext: Boolean, onChoose: () -> Unit, onMark: (Boolean) -> Unit,
) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val watched = seen?.finished == true
    val name = file.name.substringBeforeLast('.')
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onChoose).heightIn(min = 56.dp).padding(start = 24.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                label ?: name, maxLines = 3, overflow = TextOverflow.Ellipsis, color = if (watched && !isNext) quiet else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (isNext) FontWeight.SemiBold else null,
            )
            if (label != null) Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = quiet)
            val started = seen != null && !watched && seen.positionMs > 30_000
            val facts = listOfNotNull(
                "Up next".takeIf { isNext && !started }, "Watched".takeIf { watched },
                if (started) "Stopped at ${formatTime(seen!!.positionMs)}" else null, formatSize(file.size),
            )
            Text(
                facts.joinToString(" · "), style = MaterialTheme.typography.bodyMedium,
                color = if (isNext) MaterialTheme.colorScheme.primary else quiet,
            )
        }
        IconButton({ onMark(!watched) }) {
            Icon(
                painterResource(if (watched) R.drawable.ic_watched else R.drawable.ic_unwatched),
                "Mark ${label ?: name} as ${if (watched) "not watched" else "watched"}",
                tint = if (watched) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
            )
        }
    }
}

/** One line on how the download is going. */
@Composable
fun DownloadLine(download: Download?, onUseMobileData: () -> Unit) {
    if (download == null) return
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column {
        Text(
            describe(download), style = MaterialTheme.typography.bodyMedium,
            color = if (download.problem == null) quiet else MaterialTheme.colorScheme.error,
        )
        if (download.needsWifi) MobileDataButton(download.missing, onUseMobileData)
    }
}

/** Offers to carry on without Wi-Fi, once someone has seen what it may cost them. */
@Composable
private fun MobileDataButton(missing: Long, onConfirm: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    TextButton({ asking = true }, contentPadding = PaddingValues(0.dp)) { Text("Use mobile data") }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Use mobile data?") },
        text = {
            Text(
                "There is ${formatSize(missing)} left to download, and all of it could count towards your mobile plan. " +
                    "This is only for this video.",
            )
        },
        confirmButton = { TextButton({ asking = false; onConfirm() }) { Text("Use mobile data") } },
        dismissButton = { TextButton({ asking = false }) { Text("Wait for Wi-Fi") } },
    )
}

fun describe(download: Download): String = when {
    download.problem != null -> download.problem
    download.complete -> "All downloaded"
    else -> "%d%% downloaded · %s · %s".format(Locale.ROOT, (download.progress * 100).toInt(), speed(download.rate), peers(download.peers)) +
        if (download.onMobileData) " · mobile data" else ""
}

private fun speed(rate: Long) = if (rate < 100_000) "${rate / 1000} KB/s" else "%.1f MB/s".format(Locale.ROOT, rate / 1e6)

private fun peers(count: Int) = if (count == 1) "1 peer" else "$count peers"
