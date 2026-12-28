package io.github.dannymarcode.torrentcast.ui

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import io.github.dannymarcode.torrentcast.LiveFigures
import io.github.dannymarcode.torrentcast.NowPlaying
import io.github.dannymarcode.torrentcast.Phase
import io.github.dannymarcode.torrentcast.PlayerState
import io.github.dannymarcode.torrentcast.R
import io.github.dannymarcode.torrentcast.Video
import io.github.dannymarcode.torrentcast.core.Change
import io.github.dannymarcode.torrentcast.core.Mode
import io.github.dannymarcode.torrentcast.core.Plan
import io.github.dannymarcode.torrentcast.core.Quality
import io.github.dannymarcode.torrentcast.core.Report
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

private const val RELEASES = "https://github.com/dannymar-code/TorrentCast/releases/latest"

/** Everything about the file, the TV and what happens in between. [now] is null before it is playing. */
@Composable
fun DetailsDialog(plan: Plan, video: Video, state: PlayerState, now: NowPlaying?, actions: TorrentCastActions, onClose: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val playing = now?.phase == Phase.PLAYING || now?.phase == Phase.PAUSED
    var live by remember { mutableStateOf<LiveFigures?>(null) }
    var similarity by remember { mutableStateOf<String?>(null) }

    if (now != null) LaunchedEffect(plan) {
        while (true) {
            live = actions.liveFigures()
            delay(1000)
        }
    }
    if (plan.mode == Mode.CONVERT && playing) LaunchedEffect(plan) {
        similarity = "Measuring a one second sample"
        similarity = withContext(Dispatchers.IO) { actions.measureSimilarity() }?.let(Report::similarity)
    }

    val quality = live?.quality ?: Quality.FULL_HD
    val changes = Report.changes(plan, video.size, quality, live?.bitrate)
    val tv = buildList {
        add("Name" to (state.device ?: "Not connected yet"))
        state.deviceModel?.let { add("Model" to if (it == "Chromecast") "Chromecast (1st to 3rd generation)" else it) }
        add("Sending it" to Report.limits(plan.device))
    }
    val work = buildList {
        add("Method" to when (plan.mode) { Mode.DIRECT -> "Original file"; Mode.REPACKAGE -> "Repackaged"; Mode.CONVERT -> if (plan.settings.useChip) "Converted by the video chip" else "Converted by the processor" })
        if (now != null && plan.mode != Mode.DIRECT) {
            add("Phone's pace" to (live?.speed?.let { "%.1f times playing speed".format(Locale.ROOT, it) } ?: "Still measuring"))
        }
    }

    Dialog(onClose) {
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.padding(top = 24.dp, bottom = 8.dp)) {
                SelectionContainer(Modifier.weight(1f, fill = false)) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        Section("What you'll see") {
                            Text(Report.expectation(plan, quality))
                            similarity?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            Report.smoothnessTip(plan)?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                        Section("File and TV compared") { Comparison(changes) }
                        Section("Why") {
                            Text(Report.reason(plan) ?: "This TV can play the file as it is, so nothing needs changing.")
                            Facts(work)
                        }
                        Section("TV") { Facts(tv) }
                        Section("File") { Text(video.fileName); Facts(listOf("Size" to formatSize(video.size), "Length" to formatTime((plan.info.duration * 1000).toLong()))) }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(16.dp, 8.dp, 16.dp, 0.dp), Arrangement.SpaceBetween) {
                    TextButton({
                        val text = buildString {
                            appendLine("TorrentCast ${versionName(context)}, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
                            appendLine("File: ${video.fileName}, ${formatSize(video.size)}, ${formatTime((plan.info.duration * 1000).toLong())}")
                            (tv + work).forEach { (name, value) -> appendLine("$name: $value") }
                            changes.forEach { appendLine("${it.name}: ${it.original} -> ${it.onTv}") }
                            similarity?.let(::appendLine)
                            appendLine()
                            append(actions.recentActivity())
                        }
                        clipboard.setText(AnnotatedString(text))
                    }) { Text("Copy all") }
                    TextButton(onClose) { Text("Close") }
                }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        content()
    }
}

@Composable
private fun Facts(facts: List<Pair<String, String>>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        facts.forEach { (name, value) ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(name, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                Text(value, Modifier.weight(1.6f), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/** Each line shows the file's value, then the TV's. Changed ones stand out. */
@Composable
private fun Comparison(changes: List<Change>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val quiet = MaterialTheme.colorScheme.onSurfaceVariant
        val small = MaterialTheme.typography.bodyMedium
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("", Modifier.weight(1f))
            Text("File", Modifier.weight(1f), color = quiet, style = small)
            Text("TV", Modifier.weight(1f), color = quiet, style = small)
        }
        HorizontalDivider()
        changes.forEach {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(it.name, Modifier.weight(1f), color = quiet, style = small)
                Text(it.original, Modifier.weight(1f), style = small)
                if (it.same) {
                    Text("Same", Modifier.weight(1f), color = quiet, style = small)
                } else {
                    Text(it.onTv, Modifier.weight(1f), fontWeight = FontWeight.SemiBold, style = small)
                }
            }
        }
    }
}

@Composable
fun MoreMenu(recentActivity: () -> String) {
    var open by remember { mutableStateOf(false) }
    var about by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more), "More") }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem(text = { Text("About TorrentCast") }, onClick = { open = false; about = true })
        }
    }
    if (about) AboutDialog(recentActivity) { about = false }
}

@Composable
private fun AboutDialog(recentActivity: () -> String, onClose: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    val links = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("TorrentCast") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                SelectionContainer { Text("Version ${versionName(LocalContext.current)}") }
                Text("Something not working? Copy a report right after it happens and paste it to whoever is helping you. It includes the names of videos you've played.")
                TextButton({
                    clipboard.setText(
                        AnnotatedString("TorrentCast ${versionName(context)}, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n${recentActivity()}"),
                    )
                    copied = true
                }) { Text(if (copied) "Copied" else "Copy report") }
                Text(
                    "Includes FFmpeg and x264, under the GNU General Public License version 2 or later, and dav1d, under the " +
                        "BSD 2-Clause licence. How they are built is in the project on GitHub. Torrents are handled by libtorrent, under the " +
                        "BSD 3-Clause licence, and libtorrent4j, under the MIT licence.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClose) { Text("Close") } },
        dismissButton = { TextButton({ runCatching { links.openUri(RELEASES) } }) { Text("Get the latest version") } },
    )
}

private fun versionName(context: Context): String =
    runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "unknown"
