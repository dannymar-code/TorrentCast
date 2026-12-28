package io.github.dannymarcode.torrentcast.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.dannymarcode.torrentcast.core.DeviceProfile
import io.github.dannymarcode.torrentcast.core.FrameRate
import io.github.dannymarcode.torrentcast.core.Output
import io.github.dannymarcode.torrentcast.core.Plan
import io.github.dannymarcode.torrentcast.core.Planner
import io.github.dannymarcode.torrentcast.core.Quality
import io.github.dannymarcode.torrentcast.core.Report
import io.github.dannymarcode.torrentcast.core.StreamSettings

private class Choice(val title: String, val note: String?, val chosen: Boolean, val choose: () -> Unit)

/** Nothing changes until Apply is pressed. */
@Composable
fun StreamSettingsDialog(plan: Plan, onApply: (StreamSettings) -> Unit, playing: Boolean, onClose: () -> Unit) {
    val video = plan.info.video ?: return
    var draft by remember { mutableStateOf(plan.settings) }
    val canKeepHevc = Planner.canKeepHevc(video)

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Stream settings") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(16.dp)) {
                Text(
                    "Automatic is the safest choice. If other settings don't work on your TV, TorrentCast goes back to it by itself.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (canKeepHevc) Group(
                    "Video format",
                    listOf(
                        Choice("Automatic (H.264)", "Plays on every Chromecast", !draft.keepHevc) { draft = draft.copy(keepHevc = false) },
                        Choice("Keep H.265", hevcNote(plan.device), draft.keepHevc) { draft = StreamSettings(keepHevc = true, useChip = draft.useChip, easeOff = draft.easeOff) },
                    ),
                )
                if (draft.keepHevc) {
                    Text(
                        "Size and frame rate stay as they are in the file, because nothing is converted.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Group("Picture size", sizes(plan, draft) { draft = it })
                    Group("Frames a second", rates(plan, draft) { draft = it })
                    Group(
                        "Converting with",
                        listOf(
                            Choice("Processor", "The proven way", !draft.useChip) { draft = draft.copy(useChip = false) },
                            Choice(
                                "Video chip (experimental)",
                                "Should use less battery. TorrentCast checks the chip's work first, and goes back if it isn't right. Remembered for next time",
                                draft.useChip,
                            ) { draft = draft.copy(useChip = true) },
                        ),
                    )
                    Group(
                        "If your phone gets too busy",
                        listOf(
                            Choice("Keep the quality", "The TV may pause to catch up. The proven way", !draft.easeOff) { draft = draft.copy(easeOff = false) },
                            Choice(
                                "Ease off (experimental)", "Lowers the quality part way to avoid pauses. Older TVs may not like the change. Remembered for next time",
                                draft.easeOff,
                            ) { draft = draft.copy(easeOff = true) },
                        ),
                    )
                }
            }
        },
        confirmButton = {
            TextButton({
                if (draft != plan.settings) onApply(draft)
                onClose()
            }) { Text(if (playing && draft != plan.settings) "Apply and resume" else "Apply") }
        },
        dismissButton = {
            Row {
                if (!draft.isAutomatic) TextButton({ draft = StreamSettings() }) { Text("Reset") }
                TextButton(onClose) { Text("Cancel") }
            }
        },
    )
}

private fun hevcNote(device: DeviceProfile) = "Original picture with nothing converted. " + when (device.hevc) {
    true -> "Your TV should support it."
    false -> "Google doesn't list it for your TV, so expect it not to work."
    null -> "Only newer Chromecasts can play it."
}

private fun sizes(plan: Plan, draft: StreamSettings, change: (StreamSettings) -> Unit): List<Choice> {
    val video = plan.info.video!!
    return listOf(
        Choice("Automatic", "As large as your TV and phone can manage", draft.maxHeight == null) { change(draft.copy(maxHeight = null)) },
    ) + StreamSettings.heights(video, plan.device).map { height ->
        val output = Output.of(video, plan.device, Quality.FULL_HD, StreamSettings(maxHeight = height))
        val warning = if (height == 1080) ". May pause if your phone can't keep up" else ""
        Choice("${height}p", "${output.width} × ${output.height}$warning", draft.maxHeight == height) { change(draft.copy(maxHeight = height)) }
    }
}

private fun rates(plan: Plan, draft: StreamSettings, change: (StreamSettings) -> Unit): List<Choice> {
    val video = plan.info.video!!
    val automatic = Output.of(video, plan.device, Quality.FULL_HD).rate
    val offered = StreamSettings.frameRates(video)
    val note = if (offered.size == 1) "The file's own rate. Changing it would make movement stutter" else Report.frames(automatic.fps)
    return listOf(
        Choice("Automatic", note, draft.frameRate == FrameRate.AUTOMATIC) { change(draft.copy(frameRate = FrameRate.AUTOMATIC)) },
    ) + if (offered.size == 1) emptyList() else offered.map { (choice, rate) ->
        val risky = choice == FrameRate.FULL && rate.fps > automatic.fps + 0.1
        Choice(Report.frames(rate.fps), if (risky) "May be too much for your TV at 1080p" else null, draft.frameRate == choice) {
            change(draft.copy(frameRate = choice))
        }
    }
}

@Composable
private fun Group(title: String, choices: List<Choice>) {
    Column(Modifier.selectableGroup()) {
        Text(title, color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold)
        choices.forEach {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(it.chosen, role = Role.RadioButton, onClick = it.choose)
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                RadioButton(it.chosen, onClick = null)
                Column {
                    Text(it.title, color = MaterialTheme.colorScheme.onSurface)
                    if (it.note != null) Text(it.note, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
