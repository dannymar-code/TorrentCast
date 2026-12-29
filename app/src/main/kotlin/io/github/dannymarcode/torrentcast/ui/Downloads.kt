package io.github.dannymarcode.torrentcast.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dannymarcode.torrentcast.Downloaded
import io.github.dannymarcode.torrentcast.DownloadedGroup
import io.github.dannymarcode.torrentcast.R
import io.github.dannymarcode.torrentcast.Save
import io.github.dannymarcode.torrentcast.SaveGroup
import io.github.dannymarcode.torrentcast.SaveState
import io.github.dannymarcode.torrentcast.torrent.Kind

/** What is being downloaded to keep, and everything that already was. */
@Composable
fun DownloadsPage(saves: List<Save>, downloads: List<Downloaded>?, actions: TorrentCastActions) {
    val groups = remember(saves) { SaveGroup.of(saves) }
    val done = remember(downloads) { DownloadedGroup.of(downloads.orEmpty()) }
    // By torrent or folder name.
    var opened by rememberSaveable { mutableStateOf(listOf<String>()) }
    val toggle = { key: String -> opened = if (key in opened) opened - key else opened + key }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 12.dp, bottom = 16.dp)) {
        if (groups.isNotEmpty()) item { SectionTitle("Downloading") }
        groups.forEach { group ->
            val key = "saving ${group.torrentId}"
            val several = group.files.size > 1
            item(key = key) { SaveGroupRow(group, open = key in opened, if (several) ({ toggle(key) }) else null, actions) }
            if (several && key in opened) items(group.files, key = { "saving ${it.uri}" }) { SaveRow(it, actions) }
        }
        if (groups.isNotEmpty() && done.isNotEmpty()) item { SectionTitle("On this phone") }
        done.forEach { group ->
            val alone = group.files.singleOrNull()
            if (alone != null) {
                item(key = group.key) { DownloadedRow(alone, actions) }
            } else {
                item(key = group.key) { DownloadedGroupRow(group, group.key in opened, { toggle(group.key) }, actions) }
                if (group.key in opened) items(group.files, key = { it.uri.toString() }) { DownloadedRow(it, actions, inside = true) }
            }
        }
        if (groups.isEmpty() && downloads?.isEmpty() == true) item {
            EmptyList("Nothing here yet. Open a torrent and tap “Choose files to download”, or “Download to this phone” on a video.")
        }
    }
}

/** Files from one torrent on their way, as one line until it is tapped. */
@Composable
private fun SaveGroupRow(group: SaveGroup, open: Boolean, onToggle: (() -> Unit)?, actions: TorrentCastActions) {
    var asking by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().then(if (onToggle != null) Modifier.clickable(onClick = onToggle) else Modifier).heightIn(min = 56.dp)
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    group.title, Modifier.weight(1f, fill = false), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (onToggle != null) Arrow(open)
            }
            if (group.files.size == 1 && group.current?.state == SaveState.COPYING) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(end = 12.dp))
            } else {
                LinearProgressIndicator({ group.progress.toFloat() }, Modifier.fillMaxWidth().padding(end = 12.dp), drawStopIndicator = {})
            }
            Text(
                describe(group), style = MaterialTheme.typography.bodyMedium,
                color = if (group.failed > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (group.needsWifi) {
                MobileDataButton(group.missing, if (group.files.size == 1) "this file" else "these ${group.files.size - group.done} files") {
                    actions.useMobileData(group.files.filter { !it.isDone })
                }
            }
        }
        if (group.isActive) {
            IconButton({ actions.pauseSaves(group.files) }) { Icon(painterResource(R.drawable.ic_pause), "Pause downloading ${group.title}") }
        } else {
            IconButton({ actions.resumeSaves(group.files) }) { Icon(painterResource(R.drawable.ic_play), "Carry on downloading ${group.title}") }
        }
        IconButton({ if (group.files.size == 1) actions.cancelSaves(group.files) else asking = true }) {
            Icon(painterResource(R.drawable.ic_close), "Cancel downloading ${group.title}")
        }
    }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Stop downloading?") },
        text = {
            Text(
                "The other ${group.files.size - group.done} files from “${group.title}” won't be downloaded." +
                    if (group.done > 0) " Those that are done stay on your phone." else "",
            )
        },
        confirmButton = { TextButton({ asking = false; actions.cancelSaves(group.files) }) { Text("Stop") } },
        dismissButton = { TextButton({ asking = false }) { Text("Keep going") } },
    )
}

/** One file of several on their way. */
@Composable
private fun SaveRow(save: Save, actions: TorrentCastActions) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 32.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(save.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                describe(save), style = MaterialTheme.typography.bodyMedium,
                color = if (save.state == SaveState.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (save.isDone) return@Row
        if (save.isActive) {
            IconButton({ actions.pauseSaves(listOf(save)) }) { Icon(painterResource(R.drawable.ic_pause), "Pause downloading ${save.title}") }
        } else {
            IconButton({ actions.resumeSaves(listOf(save)) }) { Icon(painterResource(R.drawable.ic_play), "Carry on downloading ${save.title}") }
        }
        IconButton({ actions.cancelSaves(listOf(save)) }) { Icon(painterResource(R.drawable.ic_close), "Cancel downloading ${save.title}") }
    }
}

fun describe(save: Save): String {
    val percent = "${(save.progress * 100).toInt()}%"
    return when (save.state) {
        SaveState.WAITING -> "Waiting its turn"
        SaveState.COPYING -> "Putting it on your phone"
        SaveState.PAUSED -> "Paused at $percent"
        SaveState.FAILED -> save.message ?: "Something went wrong"
        SaveState.DONE -> "Done"
        SaveState.DOWNLOADING ->
            save.message?.let { "$percent · $it" }
                ?: listOfNotNull("$percent of ${formatSize(save.size)}", speed(save.rate), timeLeft(save.missing, save.rate)).joinToString(" · ")
    }
}

fun describe(group: SaveGroup): String {
    val all = group.files.size
    if (all == 1) return describe(group.files[0])
    val done = "${group.done} of $all files"
    val current = group.current
    val problem = group.files.firstOrNull { it.state == SaveState.FAILED }?.message
    return when {
        current == null && group.failed > 0 -> "$done done. $problem"
        current == null -> "Paused with $done done"
        current.state == SaveState.WAITING -> "$done · Waiting its turn"
        current.message != null -> "$done · ${current.message}"
        else -> listOfNotNull(done, "${(group.progress * 100).toInt()}% of ${formatSize(group.size)}", speed(current.rate).takeIf { current.rate > 0 }, timeLeft(group.missing, current.rate))
            .joinToString(" · ")
    } + if (current != null && group.failed > 0) " · ${group.failed} couldn't be downloaded" else ""
}

private fun timeLeft(missing: Long, rate: Long): String? {
    val minutes = if (rate > 10_000) missing / rate / 60 + 1 else return null
    return if (minutes < 90) "$minutes min left" else "${(minutes + 30) / 60} hours left"
}

/** An album or anything else that came as several files. */
@Composable
private fun DownloadedGroupRow(group: DownloadedGroup, open: Boolean, onToggle: () -> Unit, actions: TorrentCastActions) {
    val kind = group.files.map { it.kind }.let { kinds -> if (kinds.count { it == Kind.AUDIO } * 2 >= kinds.size) Kind.AUDIO else null }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onToggle).heightIn(min = 64.dp).padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Badge(if (kind == Kind.AUDIO) R.drawable.ic_music else R.drawable.ic_folder)
        Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    group.title, Modifier.weight(1f, fill = false), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyLarge,
                )
                Arrow(open)
            }
            Text(
                "${group.files.size} files · ${formatSize(group.size)}",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FileMenu(group.title, group.files, actions)
    }
}

@Composable
private fun DownloadedRow(file: Downloaded, actions: TorrentCastActions, inside: Boolean = false) {
    var warning by remember { mutableStateOf(false) }
    val risky = file.kind == Kind.PROGRAM
    Row(
        Modifier.fillMaxWidth().clickable {
            when (file.kind) {
                Kind.VIDEO -> actions.select(file.asVideo)
                Kind.PROGRAM -> warning = true
                else -> actions.openDownloaded(file)
            }
        }.heightIn(min = if (inside) 52.dp else 64.dp).padding(start = if (inside) 32.dp else 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (!inside) Badge(
            when (file.kind) {
                Kind.VIDEO -> R.drawable.ic_film
                Kind.AUDIO -> R.drawable.ic_music
                Kind.PROGRAM -> R.drawable.ic_warning
                else -> R.drawable.ic_file
            },
        )
        Column(Modifier.weight(1f).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                file.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = if (inside) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
            )
            val within = file.folder.substringAfter('/', "").takeIf { inside && it.isNotEmpty() }
            Text(
                listOfNotNull(formatSize(file.size), within, "Program, could be harmful".takeIf { risky }).joinToString(" · "),
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                color = if (risky) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FileMenu(file.title, listOf(file), actions)
    }
    if (warning) AlertDialog(
        onDismissRequest = { warning = false },
        title = { Text("Be careful with this one") },
        text = {
            Text(
                "“${file.fileName}” is a program. Programs from torrents are a common way to spread viruses, so TorrentCast doesn't open them. " +
                    "If you're sure about it, you can open it from your phone's own files.",
            )
        },
        confirmButton = { TextButton({ warning = false }) { Text("Leave it") } },
        dismissButton = { TextButton({ warning = false; actions.openFilesApp() }) { Text("Show my files") } },
    )
}

@Composable
private fun FileMenu(title: String, files: List<Downloaded>, actions: TorrentCastActions) {
    var open by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) {
            Icon(painterResource(R.drawable.ic_more), "Options for $title", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(open, { open = false }) {
            files.singleOrNull()?.takeIf { it.kind == Kind.VIDEO }?.let { video ->
                DropdownMenuItem({ Text("Cast") }, { open = false; actions.select(video.asVideo) })
                DropdownMenuItem({ Text("Open in another app") }, { open = false; actions.openDownloaded(video) })
            }
            DropdownMenuItem({ Text(if (files.size == 1) "Share" else "Share all") }, { open = false; actions.shareDownloaded(files) })
            DropdownMenuItem({ Text(if (files.size == 1) "Delete" else "Delete all") }, { open = false; asking = true })
        }
    }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Delete from this phone?") },
        text = {
            Text(
                if (files.size == 1) "“$title” will be gone for good." else "All ${files.size} files in “$title” will be gone for good.",
            )
        },
        confirmButton = { TextButton({ asking = false; actions.deleteDownloaded(files) }) { Text("Delete") } },
        dismissButton = { TextButton({ asking = false }) { Text("Keep") } },
    )
}

@Composable
private fun Badge(icon: Int) = Box(
    Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center,
) { Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.onSurfaceVariant) }

@Composable
private fun Arrow(open: Boolean) = Icon(
    painterResource(R.drawable.ic_down), if (open) "Show less" else "Show each file",
    Modifier.padding(horizontal = 4.dp).size(20.dp).rotate(if (open) 180f else 0f), tint = MaterialTheme.colorScheme.onSurfaceVariant,
)
