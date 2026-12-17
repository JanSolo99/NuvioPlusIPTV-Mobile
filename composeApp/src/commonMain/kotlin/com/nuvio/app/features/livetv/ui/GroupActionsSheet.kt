package com.nuvio.app.features.livetv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.NuvioBottomSheetActionRow
import com.nuvio.app.core.ui.NuvioBottomSheetDivider
import com.nuvio.app.core.ui.NuvioModalBottomSheet
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.dismissNuvioBottomSheet
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.data.LiveTvRepository
import com.nuvio.app.features.livetv.model.ChannelGroup
import com.nuvio.app.features.livetv.model.LiveChannel
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.livetv_add_favorite_group
import nuvio.composeapp.generated.resources.livetv_addon_guide_matching_off
import nuvio.composeapp.generated.resources.livetv_addon_guide_matching_on
import nuvio.composeapp.generated.resources.livetv_update_now
import nuvio.composeapp.generated.resources.livetv_recent_clear
import nuvio.composeapp.generated.resources.livetv_recent_cleared
import nuvio.composeapp.generated.resources.livetv_remove_favorite_group
import nuvio.composeapp.generated.resources.livetv_sort_a_z
import org.jetbrains.compose.resources.stringResource

/** Hold on a group card: star it as a favorite group (listed first), or take the star off. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupActionsSheet(group: ChannelGroup, channels: List<LiveChannel> = emptyList(), onDismiss: () -> Unit) {
    // Recently watched: its own menu, to clear the list.
    if (group.id == ChannelGroup.RECENT) {
        RecentActionsSheet(group, onDismiss)
        return
    }
    val tokens = MaterialTheme.nuvio
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val user by LiveTvPreferences.userState.collectAsStateWithLifecycle()
    val favorite = group.id in user.favoriteGroups
    fun close(then: () -> Unit = {}) {
        scope.launch { dismissNuvioBottomSheet(sheetState) { onDismiss(); then() } }
    }
    NuvioModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = NuvioTokens.Space.s16, vertical = NuvioTokens.Space.s12),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s12),
        ) {
            GroupIconBox(group, size = 40.dp)
            Column(modifier = Modifier.weight(1f)) {
                Text(group.title, style = MaterialTheme.typography.titleMedium, color = tokens.colors.textPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        NuvioBottomSheetDivider()
        // Favorites itself can't be starred (it's not a playlist or your own group).
        if (group.id != ChannelGroup.FAVORITES) NuvioBottomSheetActionRow(
            title = stringResource(if (favorite) Res.string.livetv_remove_favorite_group else Res.string.livetv_add_favorite_group),
            icon = if (favorite) Icons.Filled.Star else Icons.Filled.StarBorder,
            onClick = { LiveTvPreferences.setGroupFavorite(group.id, !favorite); close() },
        )
        // Favorites / your own groups: put them in A–Z order once (you can still rearrange them after).
        if ((group.id == ChannelGroup.FAVORITES || group.id.startsWith(ChannelGroup.CUSTOM_PREFIX)) && channels.size > 1) {
            NuvioBottomSheetActionRow(
                title = stringResource(Res.string.livetv_sort_a_z),
                icon = Icons.Filled.Sort,
                onClick = {
                    val keys = ChannelNameSort.sort(channels).map { it.key }
                    if (group.id == ChannelGroup.FAVORITES) LiveTvPreferences.setFavoritesOrder(keys)
                    else LiveTvPreferences.setCustomGroupOrder(group.id, keys)
                    LiveTvPreferences.markOwnOrder(group.id)
                    close()
                },
            )
        }
        // A group from an add-on's channel list: that list's guide matching and update.
        val playlists by LiveTvPreferences.playlists.collectAsStateWithLifecycle()
        playlists.firstOrNull { it.id == group.sourceId && it.isAddon }?.let { list ->
            NuvioBottomSheetActionRow(
                title = stringResource(if (list.guideNameMatch) Res.string.livetv_addon_guide_matching_on else Res.string.livetv_addon_guide_matching_off) + " · " + list.name,
                icon = Icons.Filled.LiveTv,
                onClick = { LiveTvRepository.setGuideNameMatch(list.id, !list.guideNameMatch); close() },
            )
            NuvioBottomSheetActionRow(
                title = stringResource(Res.string.livetv_update_now) + " · " + list.name,
                icon = Icons.Filled.Refresh,
                onClick = { LiveTvRepository.updatePlaylistNow(list.id); close() },
            )
        }
        Spacer(Modifier.height(NuvioTokens.Space.s12))
    }
}

/** Long press on Recently watched: clear the whole list. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecentActionsSheet(group: ChannelGroup, onDismiss: () -> Unit) {
    val tokens = MaterialTheme.nuvio
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val cleared = stringResource(Res.string.livetv_recent_cleared)
    NuvioModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = NuvioTokens.Space.s16, vertical = NuvioTokens.Space.s12),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s12),
        ) {
            GroupIconBox(group, size = 40.dp)
            Text(group.title, style = MaterialTheme.typography.titleMedium, color = tokens.colors.textPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        }
        NuvioBottomSheetDivider()
        NuvioBottomSheetActionRow(
            title = stringResource(Res.string.livetv_recent_clear),
            icon = Icons.Filled.Delete,
            onClick = {
                LiveTvPreferences.clearRecent()
                NuvioToastController.show(cleared)
                scope.launch { dismissNuvioBottomSheet(sheetState) { onDismiss() } }
            },
        )
        Spacer(Modifier.height(NuvioTokens.Space.s12))
    }
}
