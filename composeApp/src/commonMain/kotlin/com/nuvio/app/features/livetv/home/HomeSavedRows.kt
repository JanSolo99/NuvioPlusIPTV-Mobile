package com.nuvio.app.features.livetv.home

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import com.nuvio.app.core.ui.LocalScreenActive
import com.nuvio.app.core.ui.NuvioPosterCard
import com.nuvio.app.core.ui.NuvioShelfSection
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadedEntry
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.downloads.customPosterUrl
import com.nuvio.app.features.downloads.downloadedEntries
import com.nuvio.app.features.downloads.posterArtwork
import com.nuvio.app.features.downloads.rememberLibraryPosterPattern
import com.nuvio.app.features.livetv.record.LiveTvRecorder
import com.nuvio.app.features.livetv.record.LiveTvRecording
import com.nuvio.app.features.livetv.record.LiveTvRecordingScheduler
import com.nuvio.app.features.livetv.record.NetworkLibrary
import com.nuvio.app.features.livetv.record.OfflineRecordingState
import com.nuvio.app.features.livetv.record.OfflineRecordings
import com.nuvio.app.features.livetv.record.RecordedEntry
import com.nuvio.app.features.livetv.record.RecordedShow
import com.nuvio.app.features.livetv.record.RecordingStatus
import com.nuvio.app.features.livetv.record.SingleRecording
import com.nuvio.app.features.livetv.record.groupRecorded
import com.nuvio.app.features.livetv.record.recordingAiredMs
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.livetv.ui.RecordingEntry
import com.nuvio.app.features.livetv.ui.recordingEntries
import com.nuvio.app.features.livetv.ui.rememberRecordingPoster
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.livetv_rec_episodes
import nuvio.composeapp.generated.resources.livetv_ui_rec_away
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource

/** A retained or queued card belongs to the profile that actually rendered it. */
internal class HomeSavedRowOwner(private val allowed: () -> Boolean) {
    var present = true
    fun perform(action: () -> Unit) { if (present && allowed()) action() }
}

/** ProfileState is a data class; a fresh equal snapshot must still retire old callbacks. */
private class HomeSavedProfileKey(private val value: ProfileState) {
    override fun equals(other: Any?) = other is HomeSavedProfileKey && other.value === value
    override fun hashCode() = 0
}

@Composable
internal fun rememberHomeSavedRowOwner(): HomeSavedRowOwner {
    val profile by LiveTvPreferences.activeProfile.collectAsStateWithLifecycle()
    val state by ProfileRepository.state.collectAsStateWithLifecycle()
    val snapshot = state.let { ProfileRepository.state.value }
    val generation = LiveTvPreferences.activeProfileGeneration
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val active by rememberUpdatedState(LocalScreenActive.current)
    val owner = remember(profile, HomeSavedProfileKey(snapshot), generation, lifecycle) {
        val expectedProfile = profile
        val expectedSnapshot = snapshot
        val expectedGeneration = generation
        HomeSavedRowOwner {
            active && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && expectedProfile > 0 &&
                LiveTvPreferences.activeProfile.value == expectedProfile && ProfileRepository.activeProfileId == expectedProfile &&
                LiveTvPreferences.activeProfileGeneration == expectedGeneration &&
                ProfileRepository.state.value === expectedSnapshot
        }
    }
    DisposableEffect(owner) { onDispose { owner.present = false } }
    return owner
}

/**
 * What Home's Downloaded and Recordings rows show (same rows and ids as the TV): this profile's
 * finished downloads (each movie, a card per show), and finished recordings (a recording, or a
 * card per show), newest first. Only read while such a row is on Home.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal object HomeSavedRowsData {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val wantsDownloads = HomeLiveRows.shownRows.map { l -> l.any { it.kind == HomeLiveRow.KIND_DOWNLOADS } }.distinctUntilChanged()
    private val wantsRecordings = HomeLiveRows.shownRows.map { l -> l.any { it.kind == HomeLiveRow.KIND_RECORDINGS } }.distinctUntilChanged()

    /** Downloaded: each finished movie, and a card per show with a finished episode (as on Downloads). */
    val downloads: StateFlow<List<DownloadedEntry>> = wantsDownloads.flatMapLatest { wanted ->
        if (!wanted) flowOf(emptyList()) else DownloadsRepository.shownState.map { it.items.downloadedEntries() }
    }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The recordings Recordings lists (this phone's, the network folder's, copies saved here), finished ones only. */
    internal class Recorded(
        val entries: List<RecordedEntry> = emptyList(),
        val byRecording: Map<LiveTvRecording, RecordingEntry> = emptyMap(),
        val offline: OfflineRecordingState = OfflineRecordingState(),
        val networkAway: Boolean = false,
    )

    // Nothing about recordings is read (or started) until a Recordings row is on Home.
    val recordings: StateFlow<Recorded> = wantsRecordings.flatMapLatest { wanted ->
        if (!wanted) flowOf(Recorded()) else combine(
            LiveTvRecorder.recordings, NetworkLibrary.state, OfflineRecordings.state,
        ) { device, network, offline -> recorded(device, network, offline) }
    }.stateIn(scope, SharingStarted.Eagerly, Recorded())

    private fun recorded(device: List<LiveTvRecording>, network: NetworkLibrary.State, offline: OfflineRecordingState): Recorded {
        val all = recordingEntries(device, network, offline.ready)
        val done = all.filter { it.recording.status == RecordingStatus.DONE }
        return Recorded(
            entries = groupRecorded(done.map { it.recording }),
            byRecording = done.associateBy { it.recording },
            offline = offline,
            networkAway = network.folderLabel != null && network.reachable == false,
        )
    }

    private var started = false

    /** Starts what the rows read (once a row asks for it). */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            wantsDownloads.collect { if (it) DownloadsRepository.ensureLoaded() }
        }
        scope.launch {
            wantsRecordings.collect {
                if (it) {
                    LiveTvRecordingScheduler.start()
                    NetworkLibrary.start()
                    OfflineRecordings.start()
                }
            }
        }
    }

    /** Plays a recording: the copy saved on this phone, else from the network folder when it can be reached. */
    fun play(rec: LiveTvRecording) {
        val state = recordings.value
        val entry = state.byRecording[rec] ?: return
        val playable = entry.playable(state.offline.ready, state.networkAway)
        if (playable != null) HomeLiveRowActions.playRecording?.invoke(playable)
        else scope.launch { NuvioToastController.show(getString(Res.string.livetv_ui_rec_away)) }
    }
}

// ------------------------------------------------------------------ the rows

@Composable
internal fun DownloadsHomeRow(title: String, sectionPadding: Dp, modifier: Modifier) {
    val owner = rememberHomeSavedRowOwner()
    val entries by HomeSavedRowsData.downloads.collectAsStateWithLifecycle()
    if (entries.isEmpty()) return
    val pattern = rememberLibraryPosterPattern()
    NuvioShelfSection(
        title = title,
        entries = entries,
        modifier = modifier,
        headerHorizontalPadding = sectionPadding,
        rowContentPadding = PaddingValues(horizontal = sectionPadding),
        onViewAllClick = HomeLiveRowActions.openDownloads?.let { action -> { owner.perform(action) } },
        key = { it.key },
    ) { entry ->
        val item: DownloadItem = when (entry) {
            is DownloadedEntry.Movie -> entry.item
            is DownloadedEntry.Show -> entry.episodes.first()
        }
        val poster = remember(item.parentMetaId, pattern) { item.customPosterUrl(pattern) } ?: item.posterArtwork()
        val open: () -> Unit = when (entry) {
            // A movie plays; a show opens its episodes on Downloads.
            is DownloadedEntry.Movie -> { { HomeLiveRowActions.openDownload?.invoke(entry.item) } }
            is DownloadedEntry.Show -> { { HomeLiveRowActions.openDownloadShow?.invoke(item.parentMetaId, item.title) } }
        }
        NuvioPosterCard(
            title = item.title,
            imageUrl = poster,
            fallbackImageUrl = item.posterArtwork(),
            detailLine = (entry as? DownloadedEntry.Show)?.let { s ->
                pluralStringResource(Res.plurals.livetv_rec_episodes, s.episodes.size, s.episodes.size)
            },
            onClick = { owner.perform {
                if (DownloadsRepository.uiState.value.items.any { it == item }) open()
            } },
            // Hold: the Downloads page (remove, and the rest of its options).
            onLongClick = { owner.perform { HomeLiveRowActions.openDownloads?.invoke() } },
        )
    }
}

@Composable
internal fun RecordingsHomeRow(title: String, sectionPadding: Dp, modifier: Modifier) {
    val owner = rememberHomeSavedRowOwner()
    val recorded by HomeSavedRowsData.recordings.collectAsStateWithLifecycle()
    val entries = recorded.entries
    if (entries.isEmpty()) return
    NuvioShelfSection(
        title = title,
        entries = entries,
        modifier = modifier,
        headerHorizontalPadding = sectionPadding,
        rowContentPadding = PaddingValues(horizontal = sectionPadding),
        onViewAllClick = { owner.perform { HomeLiveRowActions.openRecordings?.invoke(null) } },
        key = { it.key },
    ) { entry ->
        when (entry) {
            is RecordedShow -> {
                val newest = entry.episodes.maxBy { recordingAiredMs(it) }
                NuvioPosterCard(
                    title = entry.title,
                    imageUrl = rememberRecordingPoster(entry.title, newest.channelName) ?: newest.channelLogo,
                    fallbackImageUrl = newest.channelLogo,
                    detailLine = pluralStringResource(Res.plurals.livetv_rec_episodes, entry.episodes.size, entry.episodes.size),
                    // A show opens its folder on Recordings.
                    onClick = { owner.perform { HomeLiveRowActions.openRecordings?.invoke(entry.key) } },
                    onLongClick = { owner.perform { HomeLiveRowActions.openRecordings?.invoke(entry.key) } },
                )
            }
            is SingleRecording -> {
                val r = entry.rec
                NuvioPosterCard(
                    title = r.title,
                    imageUrl = rememberRecordingPoster(r.title, r.channelName) ?: r.channelLogo,
                    fallbackImageUrl = r.channelLogo,
                    detailLine = r.episode ?: r.channelName,
                    // Plays where you left off; hold opens Recordings (its options).
                    onClick = { owner.perform { HomeSavedRowsData.play(r) } },
                    onLongClick = { owner.perform { HomeLiveRowActions.openRecordings?.invoke(null) } },
                )
            }
        }
    }
}
