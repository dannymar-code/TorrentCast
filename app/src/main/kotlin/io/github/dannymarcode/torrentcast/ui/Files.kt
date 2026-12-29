package io.github.dannymarcode.torrentcast.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dannymarcode.torrentcast.Browsing
import io.github.dannymarcode.torrentcast.torrent.Kind

/** Everything in a torrent, to tick what should be downloaded. */
@Composable
fun ColumnScope.FilePicker(browsing: Browsing, actions: TorrentCastActions) {
    val files = browsing.files
    val picked = browsing.picked
    val folders = remember(files) { files.groupBy { it.folder } }
    // Ticking everything leaves out what could do harm. That takes a tick of its own.
    val harmless = remember(files) { files.filter { it.kind != Kind.PROGRAM } }
    val toggle = { indexes: Set<Int> -> actions.pick(indexes, !picked.containsAll(indexes)) }
    LazyColumn(Modifier.weight(1f, fill = false)) {
        if (harmless.size > 1) item {
            val all = harmless.mapTo(HashSet()) { it.index }
            Tick(
                if (harmless.size == files.size) "Everything" else "Everything except programs",
                "${harmless.size} files · ${formatSize(harmless.sumOf { it.size })}", state(all, picked), bold = true,
            ) { toggle(all) }
        }
        folders.forEach { (folder, inside) ->
            if (folder.isNotEmpty()) item(key = "folder $folder") {
                val all = inside.filter { it.kind != Kind.PROGRAM }.ifEmpty { inside }.mapTo(HashSet()) { it.index }
                Tick(folder, "${inside.size} ${if (inside.size == 1) "file" else "files"}", state(all, picked), bold = true) { toggle(all) }
            }
            items(inside, key = { it.index }) { file ->
                val risky = file.kind == Kind.PROGRAM
                Tick(
                    file.name, formatSize(file.size) + if (risky) " · Program, could be harmful" else "",
                    state(setOf(file.index), picked), risky = risky, indent = folder.isNotEmpty(),
                ) { toggle(setOf(file.index)) }
            }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val chosen = files.filter { it.index in picked }
        Button(actions.downloadPicked, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled = chosen.isNotEmpty()) {
            Text(
                when (chosen.size) {
                    0 -> "Tick what you want"
                    1 -> "Download 1 file (${formatSize(chosen[0].size)})"
                    else -> "Download ${chosen.size} files (${formatSize(chosen.sumOf { it.size })})"
                },
            )
        }
        if (!browsing.videos.isNullOrEmpty()) TextButton({ actions.pickFiles(false) }) { Text("Choose a video to watch instead") }
    }
}

private fun state(indexes: Set<Int>, picked: Set<Int>) = when {
    picked.containsAll(indexes) -> ToggleableState.On
    indexes.any { it in picked } -> ToggleableState.Indeterminate
    else -> ToggleableState.Off
}

@Composable
private fun Tick(
    name: String, facts: String, state: ToggleableState, bold: Boolean = false, risky: Boolean = false, indent: Boolean = false, onToggle: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().triStateToggleable(state, role = Role.Checkbox, onClick = onToggle).heightIn(min = 56.dp)
            .padding(start = if (indent) 40.dp else 24.dp, end = 24.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        TriStateCheckbox(state, onClick = null)
        Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = if (bold) FontWeight.SemiBold else null)
            Text(
                facts, style = MaterialTheme.typography.bodyMedium,
                color = if (risky) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
