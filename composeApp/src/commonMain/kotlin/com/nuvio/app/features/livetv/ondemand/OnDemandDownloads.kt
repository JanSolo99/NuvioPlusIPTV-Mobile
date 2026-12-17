package com.nuvio.app.features.livetv.ondemand

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.nuvio.app.core.i18n.localizedSeasonEpisodeCode
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.downloads.DownloadFolder
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.downloads.PlaylistDownloadSize
import com.nuvio.app.features.downloads.formatBytes
import com.nuvio.app.features.downloads.probePlaylistDownloadSize
import com.nuvio.app.features.downloads.rememberPlaylistDownloadFolderPicker
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.parental.ParentalControls
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamProxyHeaders
import kotlinx.coroutines.CancellationException
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_cancel
import nuvio.composeapp.generated.resources.playlist_download_checking_size
import nuvio.composeapp.generated.resources.playlist_download_confirm
import nuvio.composeapp.generated.resources.playlist_download_confirmation
import nuvio.composeapp.generated.resources.playlist_download_protected
import nuvio.composeapp.generated.resources.playlist_download_size_estimate
import nuvio.composeapp.generated.resources.playlist_download_size_exact
import nuvio.composeapp.generated.resources.playlist_download_size_unavailable
import nuvio.composeapp.generated.resources.playlist_download_unavailable
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

internal sealed interface PlaylistDownloadSelection {
    data class Ready(
        val item: VodItem,
        val episode: VodEpisode?,
        val url: String,
        val headers: Map<String, String>,
        val playlistName: String,
        val adult: Boolean,
        val playlistSource: PlaylistDownloadSource? = null,
    ) : PlaylistDownloadSelection

    data class Blocked(val message: StringResource) : PlaylistDownloadSelection
}

/** Keep only catalog IDs across a trip to the system picker, including activity recreation. */
@Composable
internal fun rememberPlaylistDownloadAction(
    screenId: String,
    title: String,
    poster: String?,
): ((itemUid: String, episodeId: String?) -> Unit)? {
    val profileId = ProfileRepository.activeProfileId
    var pendingUid by rememberSaveable(screenId, profileId) { mutableStateOf<String?>(null) }
    var pendingEpisode by rememberSaveable(screenId, profileId) { mutableStateOf<String?>(null) }
    var confirmed by rememberSaveable(screenId, profileId) { mutableStateOf(false) }
    var selection by remember(screenId, profileId) { mutableStateOf<PlaylistDownloadSelection.Ready?>(null) }
    fun clearRequest() {
        selection = null
        pendingUid = null
        pendingEpisode = null
        confirmed = false
    }

    val picker = rememberPlaylistDownloadFolderPicker(profileId) { if (it == null) clearRequest() } ?: return null
    LaunchedEffect(pendingUid, pendingEpisode, confirmed, picker.folder) {
        val uid = pendingUid ?: return@LaunchedEffect
        val folder = picker.folder
        if (confirmed && folder == null) return@LaunchedEffect
        val message = try {
            when (val prepared = preparePlaylistDownload(uid, pendingEpisode, profileId)) {
                is PlaylistDownloadSelection.Blocked -> getString(prepared.message)
                is PlaylistDownloadSelection.Ready -> {
                    if (!confirmed) {
                        selection = prepared
                        return@LaunchedEffect
                    }
                    enqueuePlaylistDownload(prepared, requireNotNull(folder), title, poster)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            getString(Res.string.playlist_download_unavailable)
        }
        clearRequest()
        NuvioToastController.show(message)
    }
    selection?.let { prepared ->
        PlaylistDownloadConfirmation(
            selection = prepared,
            title = title,
            onConfirm = {
                selection = null
                confirmed = true
                if (picker.folder == null) picker.choose()
            },
            onDismiss = ::clearRequest,
        )
    }
    return { uid, episodeId ->
        if (pendingUid == null) {
            pendingEpisode = episodeId
            pendingUid = uid
        }
    }
}

internal suspend fun preparePlaylistDownload(
    uid: String,
    episodeId: String?,
    profileId: Int,
): PlaylistDownloadSelection {
    val unavailable = PlaylistDownloadSelection.Blocked(Res.string.playlist_download_unavailable)
    val item = OnDemandRepository.itemByUid(uid) ?: return unavailable
    val playlist = OnDemandRepository.playlist(item.playlistId)
    val category = "${item.kind.key}:${item.playlistId}:${item.categoryId}"
    val settings = LiveTvPreferences.currentSettings()
    val user = LiveTvPreferences.currentUserState()
    if (profileId != ProfileRepository.activeProfileId || playlist == null || !playlist.enabled ||
        !playlist.importVod ||
        user.hidesVodCategory(category) || (item.kind == VodKind.SERIES) != (episodeId != null)
    ) return unavailable
    val adult = OnDemandRepository.isAdult(item)
    // A file exported to a shared drive cannot enforce an in-app PIN.
    if (ParentalControls.enabled(settings) && ("vod:$category" in user.lockedGroups || (adult && settings.lockAdultContent))) {
        return PlaylistDownloadSelection.Blocked(Res.string.playlist_download_protected)
    }
    val episode = if (episodeId != null) {
        OnDemandRepository.info(item)?.episodes?.firstOrNull { it.id == episodeId } ?: return unavailable
    } else null
    if (profileId != ProfileRepository.activeProfileId) return unavailable
    val ref = if (episode == null) item.stalker else episode.stalker
    val portal = if (playlist.isStalker) {
        if (!playlistPortalDownloadsSupported() || ref == null ||
            ref.kind !in setOf(com.nuvio.stalker.StalkerContentKind.VOD, com.nuvio.stalker.StalkerContentKind.SERIES)) return unavailable
        val identity = com.nuvio.app.features.livetv.stalker.StalkerGateway.sourceIdentity(playlist)
        if (ref.sourceIdentity != identity) return unavailable
        PlaylistDownloadSource(profileId, item.uid, episode?.id, identity, category, adult, episode?.ext ?: item.ext ?: "mp4")
            .takeIf(::playlistDownloadSourceAllowed) ?: return unavailable
    } else {
        if (ref != null) return unavailable
        null
    }
    val url = portal?.placeholderUrl ?: if (episode == null) OnDemandRepository.movieUrl(item) else episode.url
    if (url.isNullOrBlank()) return unavailable
    return PlaylistDownloadSelection.Ready(item, episode, url, if (portal == null) OnDemandRepository.headersFor(item) else emptyMap(), playlist.name, adult, portal)
}

private suspend fun enqueuePlaylistDownload(
    selection: PlaylistDownloadSelection.Ready,
    folder: DownloadFolder,
    title: String,
    poster: String?,
): String {
    val item = selection.item
    val episode = selection.episode
    val stream = StreamItem(
        url = selection.url, name = item.displayTitle, addonName = selection.playlistName, addonId = OnDemandStreams.GROUP_ID,
        behaviorHints = StreamBehaviorHints(proxyHeaders = StreamProxyHeaders(request = selection.headers)),
    )
    if (selection.adult) OnDemandPlayback.markNeverSaved(item)
    return DownloadsRepository.enqueueFromStream(
        contentType = item.kind.key, videoId = OnDemandPlayback.videoId(item, episode),
        parentMetaId = OnDemandPlayback.metaId(item, null), parentMetaType = item.kind.key,
        title = title, logo = null, poster = poster, background = null,
        seasonNumber = episode?.season, episodeNumber = episode?.episode, episodeTitle = episode?.title,
        episodeThumbnail = episode?.image, stream = stream, folder = folder,
        playlistSource = selection.playlistSource,
        vodCategory = "${item.kind.key}:${item.playlistId}:${item.categoryId}",
    ).toastMessage()
}

@Composable
private fun PlaylistDownloadConfirmation(
    selection: PlaylistDownloadSelection.Ready,
    title: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    var checking by remember(selection) { mutableStateOf(true) }
    var size by remember(selection) { mutableStateOf<PlaylistDownloadSize?>(null) }
    LaunchedEffect(selection) {
        val estimate = if (selection.episode == null) OnDemandRepository.cachedMovieSizeEstimate(selection.item)
            else selection.episode.estimatedBytes
        size = try {
            if (selection.playlistSource != null) estimate?.takeIf { it > 0 }?.let { PlaylistDownloadSize(it, estimated = true) }
            else probePlaylistDownloadSize(selection.url, selection.headers, estimate)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        checking = false
    }
    val episode = selection.episode
    val name = listOfNotNull(
        title,
        episode?.let { localizedSeasonEpisodeCode(it.season, it.episode) },
        episode?.title?.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    val result = size
    val sizeText = when {
        checking -> stringResource(Res.string.playlist_download_checking_size)
        result == null -> stringResource(Res.string.playlist_download_size_unavailable)
        result.estimated -> stringResource(Res.string.playlist_download_size_estimate, formatBytes(result.bytes))
        else -> stringResource(Res.string.playlist_download_size_exact, formatBytes(result.bytes))
    }
    DialogSurface(onDismissRequest = onDismiss, title = stringResource(Res.string.playlist_download_confirmation), message = name) {
        Text(sizeText)
        DialogButtons {
            DialogButton(text = stringResource(Res.string.action_cancel), onClick = onDismiss)
            DialogButton(
                text = stringResource(Res.string.playlist_download_confirm),
                onClick = onConfirm,
                enabled = !checking,
                style = DialogButtonStyle.Primary,
            )
        }
    }
}
