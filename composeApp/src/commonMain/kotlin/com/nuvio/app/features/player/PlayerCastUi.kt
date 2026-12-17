package com.nuvio.app.features.player

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeContent
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.NuvioBackButton
import com.nuvio.app.core.ui.NuvioLoadingIndicator
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.cast.CastConversion
import com.nuvio.app.features.cast.CastDevice
import com.nuvio.app.features.cast.CastProtocol
import com.nuvio.app.features.cast.CastState
import com.nuvio.app.features.cast.device
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/** The TVs on the Wi-Fi; tapping one casts to it. Shows "Stop casting" while a cast is on. */
@Composable
internal fun PlayerCastPanel(
    visible: Boolean,
    devices: List<CastDevice>,
    castState: CastState,
    onDeviceSelected: (CastDevice) -> Unit,
    onStopCasting: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = MaterialTheme.nuvio
    val castingDevice = castState.device.takeIf { castState is CastState.Active || castState is CastState.Connecting }
    PlayerSidePanel(
        visible = visible,
        onDismiss = onDismiss,
        width = 440.dp,
        modifier = modifier,
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
            PlayerPanelHeader(title = stringResource(Res.string.cast_panel_title)) {
                if (castingDevice != null) {
                    PlayerDialogButton(label = stringResource(Res.string.cast_stop), onClick = onStopCasting)
                }
                PlayerDialogButton(label = stringResource(Res.string.action_close), onClick = onDismiss)
            }
            Spacer(Modifier.height(16.dp))
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f, fill = false),
            ) {
                items(devices, key = { it.id }) { device ->
                    CastDeviceRow(
                        device = device,
                        selected = device.id == castingDevice?.id,
                        onClick = { onDeviceSelected(device) },
                    )
                }
                item(key = "searching") {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        NuvioLoadingIndicator(size = 18.dp)
                        Text(
                            text = stringResource(if (devices.isEmpty()) Res.string.cast_no_devices else Res.string.cast_searching),
                            color = tokens.colors.textSecondary,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                item(key = "hint") {
                    Text(
                        text = stringResource(Res.string.cast_fire_tv_hint),
                        color = tokens.colors.textMuted,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun CastDeviceRow(device: CastDevice, selected: Boolean, onClick: () -> Unit) {
    val tokens = MaterialTheme.nuvio
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(tokens.colors.surfaceCard)
            .then(if (selected) Modifier.border(2.dp, tokens.colors.focusRing, shape) else Modifier)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = when {
                selected -> Icons.Rounded.CastConnected
                device.protocol == CastProtocol.GoogleCast -> Icons.Rounded.Cast
                else -> Icons.Rounded.Tv
            },
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else tokens.colors.textPrimary,
            modifier = Modifier.size(24.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = device.name,
                color = tokens.colors.textPrimary,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = listOfNotNull(
                    stringResource(
                        if (device.protocol == CastProtocol.GoogleCast) Res.string.cast_protocol_google else Res.string.cast_protocol_dlna,
                    ),
                    device.detail,
                ).joinToString(" · "),
                color = tokens.colors.textMuted,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Covers the player while the video plays on a TV, with the TV's controls. */
@Composable
internal fun PlayerCastingOverlay(
    castState: CastState,
    /** What is being done to get the TV playing, shown under the title; null for the usual text. */
    status: String?,
    title: String,
    subtitle: String?,
    onTogglePlayback: () -> Unit,
    onSeekTo: (Long) -> Unit,
    /** An index into the cast media's audio tracks. */
    onSelectAudio: (Int) -> Unit,
    /** A caption track ID from [CastState.Active.captions], or null for none. */
    onSelectCaption: (Long?) -> Unit,
    onOpenDevices: () -> Unit,
    onStopCasting: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = MaterialTheme.nuvio
    var scrubMs by remember { mutableStateOf<Long?>(null) }
    val blockerInteraction = remember { MutableInteractionSource() }
    val device = castState.device ?: return
    val active = castState as? CastState.Active
    val isLive = active?.media?.isLive == true

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.94f))
            // Taps here must not reach the phone player's gestures underneath.
            .clickable(interactionSource = blockerInteraction, indication = null, onClick = {}),
    ) {
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .windowInsetsPadding(WindowInsets.safeContent.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onOpenDevices, modifier = Modifier.size(48.dp)) {
                Icon(
                    Icons.Rounded.CastConnected,
                    contentDescription = stringResource(Res.string.cast_action),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            NuvioBackButton(
                onClick = onBack,
                containerColor = Color.Transparent,
                contentColor = Color.White,
                buttonSize = 48.dp,
                iconSize = 24.dp,
                contentDescription = stringResource(Res.string.compose_player_close),
            )
        }

        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeContent)
                .padding(top = 72.dp, bottom = 12.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                Icons.Rounded.CastConnected,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(56.dp),
            )
            Text(
                text = stringResource(
                    if (active != null) Res.string.cast_casting_to else Res.string.cast_connecting_to,
                    device.name,
                ),
                color = tokens.colors.textSecondary,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            val conversion = active?.conversion ?: (castState as? CastState.Connecting)?.conversion
            if (conversion != null) {
                Text(
                    stringResource(when (conversion) {
                        CastConversion.Video -> Res.string.cast_convert_video
                        CastConversion.Audio -> Res.string.cast_convert_audio
                        CastConversion.Remux -> Res.string.cast_remux
                    }),
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = title,
                color = Color.White,
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (active == null || active.isBuffering || status != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NuvioLoadingIndicator(color = Color.White, size = 18.dp)
                    val text = status ?: if (active != null) stringResource(Res.string.cast_buffering) else null
                    if (text != null) {
                        Text(
                            text = text,
                            color = Color.White.copy(alpha = 0.7f),
                            style = MaterialTheme.typography.bodySmall,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            if (active != null) {
                if (!isLive && active.durationMs > 0L) {
                    val shownMs = scrubMs ?: active.positionMs.coerceAtMost(active.durationMs)
                    Slider(
                        value = shownMs.toFloat(),
                        onValueChange = { scrubMs = it.toLong() },
                        onValueChangeFinished = {
                            scrubMs?.let(onSeekTo)
                            scrubMs = null
                        },
                        valueRange = 0f..active.durationMs.toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = MaterialTheme.colorScheme.primary,
                            activeTrackColor = MaterialTheme.colorScheme.primary,
                            inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text(formatPlaybackTime(shownMs), color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.weight(1f))
                        Text(formatPlaybackTime(active.durationMs), color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.labelMedium)
                    }
                } else if (isLive) {
                    Text(
                        text = stringResource(Res.string.cast_live),
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(tokens.colors.danger)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    if (!isLive) {
                        CastControlButton(Icons.Rounded.Replay10, stringResource(Res.string.compose_player_seek_back_10)) {
                            onSeekTo((active.positionMs - 10_000L).coerceAtLeast(0L))
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                            .clickable(onClick = onTogglePlayback),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (active.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = stringResource(
                                if (active.isPlaying) Res.string.compose_action_pause else Res.string.action_play,
                            ),
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(40.dp),
                        )
                    }
                    if (!isLive) {
                        CastControlButton(Icons.Rounded.Forward10, stringResource(Res.string.compose_player_seek_forward_10)) {
                            val target = active.positionMs + 10_000L
                            onSeekTo(if (active.durationMs > 0L) target.coerceAtMost(active.durationMs) else target)
                        }
                    }
                }
                CastTrackButtons(active, onSelectAudio, onSelectCaption)
            }

            Spacer(Modifier.height(4.dp))
            PlayerDialogButton(label = stringResource(Res.string.cast_stop), onClick = onStopCasting)
        }
    }
}

/** Audio and caption pickers for the TV, shown only when there is something to choose. */
@Composable
private fun CastTrackButtons(
    active: CastState.Active,
    onSelectAudio: (Int) -> Unit,
    onSelectCaption: (Long?) -> Unit,
) {
    val tracks = active.media.tracks
    val audio = tracks.audio.takeIf { active.audioSelectable }.orEmpty()
    val captions = active.captions
    if (audio.isEmpty() && captions.isEmpty()) return
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
    ) {
        if (audio.isNotEmpty()) {
            CastTrackMenu(
                modifier = Modifier.weight(1f, fill = false),
                enabled = !active.isBuffering,
                description = stringResource(Res.string.cast_audio),
                icon = Icons.Rounded.GraphicEq,
                label = audio.getOrNull(tracks.audioIndex)?.label ?: stringResource(Res.string.cast_audio),
                options = audio.mapIndexed { i, track -> i to track.label },
                selected = tracks.audioIndex,
                onSelect = onSelectAudio,
            )
        }
        if (captions.isNotEmpty()) {
            val off = stringResource(Res.string.cast_captions_off)
            CastTrackMenu(
                modifier = Modifier.weight(1f, fill = false),
                enabled = true,
                description = stringResource(Res.string.cast_captions),
                icon = Icons.Rounded.ClosedCaption,
                label = captions.firstOrNull { it.id == active.activeCaption }?.label ?: off,
                options = listOf<Pair<Long?, String>>(null to off) + captions.map { it.id to it.label },
                selected = active.activeCaption,
                onSelect = onSelectCaption,
            )
        }
    }
}

@Composable
private fun <T> CastTrackMenu(
    modifier: Modifier,
    enabled: Boolean,
    description: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    var open by remember(enabled) { mutableStateOf(false) }
    Box(modifier) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(Color.White.copy(alpha = 0.12f))
                .clickable(enabled = enabled) { open = true }
                .heightIn(min = 48.dp)
                .padding(horizontal = 14.dp, vertical = 8.dp)
                .widthIn(max = 200.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(icon, contentDescription = description, tint = Color.White, modifier = Modifier.size(20.dp))
            Text(label, color = Color.White, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (value, text) ->
                DropdownMenuItem(
                    text = { Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = {
                        if (value == selected) Icon(Icons.Rounded.Check, contentDescription = null) else Spacer(Modifier.size(24.dp))
                    },
                    onClick = {
                        open = false
                        if (value != selected) onSelect(value)
                    },
                )
            }
        }
    }
}

@Composable
private fun CastControlButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick, modifier = Modifier.size(56.dp)) {
        Icon(icon, contentDescription = description, tint = Color.White, modifier = Modifier.size(36.dp))
    }
}
