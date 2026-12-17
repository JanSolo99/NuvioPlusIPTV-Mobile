package com.nuvio.app.features.livetv.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogOption
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.core.ui.NuvioInputField
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.livetv.model.ChannelPlacement
import com.nuvio.app.features.livetv.model.LiveChannel
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_cancel
import nuvio.composeapp.generated.resources.action_save
import nuvio.composeapp.generated.resources.livetv_action_renumber
import nuvio.composeapp.generated.resources.livetv_channel_number_hint
import nuvio.composeapp.generated.resources.livetv_action_copy_to_group
import nuvio.composeapp.generated.resources.livetv_copy_group_empty
import org.jetbrains.compose.resources.stringResource

/** A copied row never exposes hidden, locked, custom or synthetic groups as provider destinations. */
internal fun channelCopyDestinations(channel: LiveChannel, state: LiveTvListState): List<LiveGroupSection> =
    state.sections.filter { section ->
        val group = section.group
        group.sourceId != null && !group.special && !group.locked && group.id != channel.groupId &&
            section.channels.none { ChannelPlacement.baseKeyOf(it.key) == ChannelPlacement.baseKeyOf(channel.key) }
    }

@Composable
internal fun ChannelNumberDialog(initialNumber: Int, onSave: (Int?) -> Unit, onDismiss: () -> Unit) {
    var text by remember(initialNumber) { mutableStateOf(initialNumber.toString()) }
    val number = text.trim().toIntOrNull()
    val valid = text.isBlank() || (number != null && number > 0)
    DialogSurface(onDismissRequest = onDismiss, title = stringResource(Res.string.livetv_action_renumber)) {
        NuvioInputField(value = text, onValueChange = { text = it }, placeholder = stringResource(Res.string.livetv_channel_number_hint))
        DialogButtons {
            DialogButton(text = stringResource(Res.string.action_cancel), onClick = onDismiss)
            DialogButton(
                text = stringResource(Res.string.action_save), style = DialogButtonStyle.Primary, enabled = valid,
                onClick = { if (valid) { onSave(number); onDismiss() } },
            )
        }
    }
}

@Composable
internal fun CopyChannelToGroupDialog(
    channel: LiveChannel,
    state: LiveTvListState,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val choices = remember(channel, state) { channelCopyDestinations(channel, state) }
    DialogSurface(onDismissRequest = onDismiss, title = stringResource(Res.string.livetv_action_copy_to_group)) {
        if (choices.isEmpty()) {
            Text(stringResource(Res.string.livetv_copy_group_empty), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.nuvio.colors.textMuted)
        } else {
            LazyColumn(Modifier.heightIn(max = 320.dp)) {
                items(choices, key = { it.group.id }) { section ->
                    DialogOption(
                        text = section.group.title,
                        description = section.channels.firstOrNull { it.sourceId == section.group.sourceId }?.sourceName,
                        selected = false,
                        onClick = { onCopy(section.group.id); onDismiss() },
                    )
                }
            }
        }
        DialogButtons { DialogButton(text = stringResource(Res.string.action_cancel), onClick = onDismiss) }
    }
}
