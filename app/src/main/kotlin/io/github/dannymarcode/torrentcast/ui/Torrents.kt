package io.github.dannymarcode.torrentcast.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dannymarcode.torrentcast.Browsing
import io.github.dannymarcode.torrentcast.Download
import io.github.dannymarcode.torrentcast.R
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
fun SavedTorrentRow(torrent: SavedTorrent, watched: Watched?, download: Download?, onOpen: () -> Unit, onRemove: () -> Unit) {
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
        IconButton({ asking = true }) {
            Icon(painterResource(R.drawable.ic_delete), "Remove ${torrent.name}", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Remove from the list?") },
        text = { Text("You'll need the link to open “${torrent.name}” again.") },
        confirmButton = { TextButton({ asking = false; onRemove() }) { Text("Remove") } },
        dismissButton = { TextButton({ asking = false }) { Text("Keep") } },
    )
}

/** Where someone got up to. Names the video only if the torrent's own name doesn't say it. */
fun describe(watched: Watched?, torrent: String): String {
    if (watched == null) return "Not played yet"
    val progress = when {
        watched.finished -> "Finished"
        watched.positionMs > 30_000 -> "Stopped at ${formatTime(watched.positionMs)}"
        else -> "Stopped near the start"
    }
    return if (watched.title == torrent.substringBeforeLast('.') || watched.title == torrent) progress else "$progress · ${watched.title}"
}

/** What a torrent that was just opened contains, or how finding that out is going. */
@Composable
fun BrowsingDetails(browsing: Browsing, onChoose: (TorrentFile) -> Unit) {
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
            }
            else -> LazyColumn {
                items(videos, key = { it.index }) { file ->
                    Column(
                        Modifier.fillMaxWidth().clickable { onChoose(file) }.heightIn(min = 56.dp).padding(24.dp, 10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(file.name.substringBeforeLast('.'), maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Text(formatSize(file.size), style = MaterialTheme.typography.bodyMedium, color = quiet)
                    }
                }
            }
        }
    }
}

/** One line on how the download is going. */
@Composable
fun DownloadLine(download: Download?) {
    if (download == null) return
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Text(
        describe(download), style = MaterialTheme.typography.bodyMedium,
        color = if (download.problem == null) quiet else MaterialTheme.colorScheme.error,
    )
}

fun describe(download: Download): String = when {
    download.problem != null -> download.problem
    download.complete -> "All downloaded"
    else -> "%d%% downloaded · %s · %s".format(Locale.ROOT, (download.progress * 100).toInt(), speed(download.rate), peers(download.peers))
}

private fun speed(rate: Long) = if (rate < 100_000) "${rate / 1000} KB/s" else "%.1f MB/s".format(Locale.ROOT, rate / 1e6)

private fun peers(count: Int) = if (count == 1) "1 peer" else "$count peers"
