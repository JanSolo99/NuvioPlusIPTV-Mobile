package com.nuvio.app.features.livetv.multiview

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SportsSoccer
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.nuvio.app.core.ui.Chip
import com.nuvio.app.core.ui.LocalScreenActive
import com.nuvio.app.core.ui.NuvioBottomSheetActionRow
import com.nuvio.app.core.ui.NuvioBottomSheetDivider
import com.nuvio.app.core.ui.NuvioLoadingIndicator
import com.nuvio.app.core.ui.NuvioModalBottomSheet
import com.nuvio.app.core.ui.NuvioScreenHeader
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.PlatformBackHandler
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioSafeBottomPadding
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.data.bool
import com.nuvio.app.features.livetv.data.set
import com.nuvio.app.features.livetv.data.LiveTvKeys
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.foundation.shape.CircleShape
import com.nuvio.app.features.livetv.data.LiveTvRepository
import com.nuvio.app.features.livetv.data.VideoPlaying
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.player.LiveTvPlayback
import com.nuvio.app.features.livetv.sports.ChannelMatch
import com.nuvio.app.features.livetv.sports.ChannelPickerSearchResult
import com.nuvio.app.features.livetv.sports.channelPickerSearchResults
import com.nuvio.app.features.livetv.sports.SportsRepository
import com.nuvio.app.features.livetv.sports.SportsSettings
import com.nuvio.app.features.livetv.sports.SportsWatchController
import com.nuvio.app.features.livetv.sports.SportsWatchFilter
import com.nuvio.app.features.livetv.sports.SportsWatchGame
import com.nuvio.app.features.livetv.sports.SportsWatchRow
import com.nuvio.app.features.livetv.ui.ChannelLogo
import com.nuvio.app.features.livetv.ui.LiveTvViewState
import com.nuvio.app.features.livetv.ui.liveTvSideInsets
import com.nuvio.app.features.livetv.ui.sports.MobileSportsGameStrip
import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.coroutines.flow.MutableStateFlow
import nuvio.composeapp.generated.resources.livetv_ui_all_groups
import nuvio.composeapp.generated.resources.livetv_ui_back
import nuvio.composeapp.generated.resources.livetv_ui_groups_label
import nuvio.composeapp.generated.resources.livetv_ui_layout
import nuvio.composeapp.generated.resources.livetv_ui_multiview
import nuvio.composeapp.generated.resources.livetv_ui_mv_add_channel
import nuvio.composeapp.generated.resources.livetv_ui_mv_broadcast_gone
import nuvio.composeapp.generated.resources.livetv_ui_mv_cant_play
import nuvio.composeapp.generated.resources.livetv_ui_mv_edit
import nuvio.composeapp.generated.resources.livetv_ui_mv_empty_pane
import nuvio.composeapp.generated.resources.livetv_ui_mv_next
import nuvio.composeapp.generated.resources.livetv_ui_mv_no_available
import nuvio.composeapp.generated.resources.livetv_ui_mv_no_match
import nuvio.composeapp.generated.resources.livetv_ui_mv_no_other_stream
import nuvio.composeapp.generated.resources.livetv_ui_mv_none_in
import nuvio.composeapp.generated.resources.livetv_ui_mv_pane_n
import nuvio.composeapp.generated.resources.livetv_ui_mv_reconnecting
import nuvio.composeapp.generated.resources.livetv_ui_mv_search
import nuvio.composeapp.generated.resources.livetv_ui_mv_search_group
import nuvio.composeapp.generated.resources.livetv_ui_mv_show_controls
import nuvio.composeapp.generated.resources.livetv_ui_mv_some_missing
import nuvio.composeapp.generated.resources.livetv_ui_mv_tip
import nuvio.composeapp.generated.resources.livetv_ui_mv_tip_sports
import nuvio.composeapp.generated.resources.livetv_ui_mv_unavailable
import nuvio.composeapp.generated.resources.livetv_ui_pane
import nuvio.composeapp.generated.resources.livetv_ui_retry
import nuvio.composeapp.generated.resources.livetv_mv_two_stacked
import nuvio.composeapp.generated.resources.livetv_mv_three_top
import nuvio.composeapp.generated.resources.livetv_mv_three_left
import nuvio.composeapp.generated.resources.livetv_mv_four_top
import nuvio.composeapp.generated.resources.livetv_ui_sports
import nuvio.composeapp.generated.resources.Res
import org.jetbrains.compose.resources.stringResource

/**
 * One Multiview for everything: the channel picker (with your groups) and the Sports games are
 * two ways of filling the same panes. [startOnSports] opens it on the games (from the Sports
 * section). Channels set aside with "Add to Multiview" or the player's Multiview button are put
 * in the panes when it opens. Selections live only in memory; no stream links are saved.
 */
@Composable
fun MultiviewScreen(
    onBack: () -> Unit,
    session: MultiviewSession,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    startOnSports: Boolean = false,
) {
    val tokens = MaterialTheme.nuvio
    if (!isMultiviewSupported) {
        Column(modifier.fillMaxSize().background(tokens.colors.background).statusBarsPadding()) {
            NuvioScreenHeader(title = stringResource(Res.string.livetv_ui_multiview), onBack = onBack, includeStatusBarPadding = false)
            Text(stringResource(Res.string.livetv_ui_mv_unavailable), color = tokens.colors.textPrimary, modifier = Modifier.padding(NuvioTokens.Space.s16))
        }
        return
    }
    val selection by session.selection.collectAsStateWithLifecycle()
    val someMissingText = stringResource(Res.string.livetv_ui_mv_some_missing)
    val noOtherStreamText = stringResource(Res.string.livetv_ui_mv_no_other_stream)
    val broadcastGoneText = stringResource(Res.string.livetv_ui_mv_broadcast_gone)
    val tipSportsText = stringResource(Res.string.livetv_ui_mv_tip_sports)
    val tipText = stringResource(Res.string.livetv_ui_mv_tip)
    // The Sports games come from the Sports watch model, made only once the Sports picker is used
    // (so plain channel Multiview doesn't pay for it).
    var sportsUsed by remember(session) { mutableStateOf(startOnSports) }
    var showingSports by remember(session) { mutableStateOf(startOnSports) }
    val sports = remember(session, sportsUsed) { if (sportsUsed) SportsWatchController(session.profileId) else null }
    DisposableEffect(sports) { onDispose { sports?.close() } }
    val noGames = remember { MutableStateFlow(emptyList<SportsWatchGame>()) }
    val noRows = remember { MutableStateFlow(emptyList<SportsWatchRow>()) }
    val noChannels = remember { MutableStateFlow(emptyList<LiveChannel>()) }
    val defaultSportsSettings = remember { MutableStateFlow(SportsSettings()) }
    val sportsGames by (sports?.games ?: noGames).collectAsStateWithLifecycle()
    val sportsRows by (sports?.rows ?: noRows).collectAsStateWithLifecycle()
    val noFilters = remember { MutableStateFlow(emptyList<SportsWatchFilter>()) }
    val noFilterKey = remember { MutableStateFlow<String?>(null) }
    val sportsFilters by (sports?.filters ?: noFilters).collectAsStateWithLifecycle()
    val sportsFilterKey by (sports?.filterKey ?: noFilterKey).collectAsStateWithLifecycle()
    val sportsChannels by (sports?.allowedChannels ?: noChannels).collectAsStateWithLifecycle()
    val sportsSettings by (sports?.settings ?: defaultSportsSettings).collectAsStateWithLifecycle()
    val listFlow = remember { LiveTvRepository.ensureLoaded(); LiveTvViewState.list }
    val collectedList by listFlow.collectAsStateWithLifecycle()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    // Lifecycle-aware collection can lag the first resumed frame. Resolve against the current
    // filtered value before recreating native connections or displaying stale picker rows.
    val list = if (lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) listFlow.value else collectedList
    // This is the same filtered list used by Live TV search: hidden and locked content is absent.
    // Sports adds the channels its games use (its own sources), checked by its own rules.
    val allowed = remember(list.visible, sportsChannels, sports, selection.channels) {
        val base = list.visible.associateBy { it.key }
        if (sports == null) base
        else {
            // A freshly seeded channel is checked synchronously while the eager permission
            // projection catches up; an empty first flow emission must not discard that seed.
            val current = base + sportsChannels.associateBy { it.key }
            current + selection.channels.filterNotNull().filter { it.key !in current && sports.mayPlay(it) }.associateBy { it.key }
        }
    }
    val permittedSelection = remember(selection, allowed) { selection.retainAllowed(allowed) }
    val zoom = remember(session) { MultiviewZoomState() }
    val zoomedPane = zoom.pane(permittedSelection)
    LaunchedEffect(session, allowed) { session.retainAllowed(allowed) }
    fun profileIsCurrent(): Boolean = session.isForProfile(
        ProfileRepository.state.value.activeProfile?.profileIndex ?: ProfileRepository.activeProfileId,
    )
    val playbackActive = active && LocalScreenActive.current && profileIsCurrent() && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val probeRetired = com.nuvio.app.features.livetv.ui.rememberLiveProbePlaybackAdmission(playbackActive)
    val audio = remember(session) { MultiviewAudioCoordinator() }
    var editingPane by remember(session) { mutableStateOf<Int?>(null) }
    var expandedLayoutWindow by remember { mutableStateOf(false) }
    var sportsControlsOpen by remember(session) { mutableStateOf(startOnSports) }
    var sportsTargetPane by remember(session) {
        mutableIntStateOf((0 until selection.layout.paneCount).firstOrNull { selection.channels[it] == null }
            ?: selection.focusedPane ?: 0)
    }
    val sportsEvents = remember(session) { mutableStateMapOf<Int, String>() }
    var pickerGroup by remember(session) { mutableStateOf<String?>(null) }
    val sportsShown = SportsRepository.settings.collectAsStateWithLifecycle().value.showInSidebar
    val playerPermission = remember(sports) {
        sports?.let { watch ->
            { channel: LiveChannel ->
                profileIsCurrent() && (LiveTvViewState.list.value.visible.any { it == channel } || watch.mayPlay(channel))
            }
        }
    }

    // Channels set aside with "Add to Multiview" (or the player's button) go into the panes.
    val queued = remember(session) { MultiviewQueue.take() }
    var seeded by remember(session) { mutableStateOf(queued.isEmpty()) }
    LaunchedEffect(session, list.visible) {
        if (seeded || list.visible.isEmpty()) return@LaunchedEffect
        seeded = true
        val byKey = list.visible.associateBy { it.key }
        val chosen = queued.mapNotNull { byKey[it] }
        if (chosen.isEmpty() || !profileIsCurrent()) return@LaunchedEffect
        val firstPane = session.placeQueued(chosen) ?: return@LaunchedEffect
        // The first one (the channel you were watching) keeps the sound.
        session.focus(firstPane)
        audio.focus(session.selection.value.paneIds[firstPane])
        if (queued.size > chosen.size) NuvioToastController.show(someMissingText)
    }

    // Now-showing titles for the pane labels, refreshed each minute from the guide in memory.
    val paneKeys = permittedSelection.channels.take(permittedSelection.layout.paneCount).mapNotNull { it?.key }
    val nowShowing by produceState(emptyMap<String, String>(), paneKeys) {
        while (true) {
            value = LiveTvRepository.nowNext(paneKeys).mapNotNull { (key, nn) -> nn.now?.title?.let { key to it } }.toMap()
            kotlinx.coroutines.delay(60_000L)
        }
    }

    fun openSportsPane(pane: Int) {
        sportsTargetPane = pane
        sportsControlsOpen = true
    }
    fun openPicker(pane: Int) {
        if (showingSports) openSportsPane(pane) else editingPane = pane
    }
    fun showSports(pane: Int) {
        editingPane = null
        sportsUsed = true
        showingSports = true
        openSportsPane(pane)
    }
    fun showChannels(pane: Int) {
        sportsControlsOpen = false
        showingSports = false
        editingPane = pane
    }
    fun playMatch(pane: Int, eventId: String, channelKey: String?): Boolean {
        val watch = sports ?: return false
        val current = watch.resolve(eventId, channelKey) ?: return false
        if (!profileIsCurrent()) return false
        sportsEvents[pane] = eventId
        session.assign(pane, current.channel)
        session.focus(pane)
        audio.focus(session.selection.value.paneIds[pane])
        return true
    }
    /** The game playing in this pane and its streams after the current one (the next to try). */
    fun nextStreams(pane: Int): Pair<String, List<ChannelMatch>>? {
        val channelKey = permittedSelection.channels.getOrNull(pane)?.key ?: return null
        val eventId = sportsEvents[pane]
            ?: sportsGames.firstOrNull { game -> game.channels.any { it.channel.key == channelKey } }?.event?.id
            ?: return null
        val game = sportsGames.firstOrNull { it.event.id == eventId } ?: return null
        val streams = game.channels.distinctBy { it.channel.key }
        val at = streams.indexOfFirst { it.channel.key == channelKey }
        return eventId to streams.drop(at + 1)
    }
    /**
     * A pane whose channel won't play (out of reconnect tries): the game's next stream (a game
     * pane), else a copy of the channel from another playlist. Follows the "Backup channel"
     * setting like the full-screen player; the pane keeps its sound choice.
     */
    fun switchToBackup(pane: Int, failed: LiveChannel, tried: Set<String>): Boolean {
        if (!profileIsCurrent()) return false
        nextStreams(pane)?.let { (eventId, candidates) ->
            if (LiveTvPreferences.currentSettings().autoBackupChannel) {
                val watch = sports
                val next = candidates.asSequence().filter { it.channel.key !in tried }
                    .mapNotNull { watch?.resolve(eventId, it.channel.key)?.channel }
                    .firstOrNull { it.key !in tried && playerPermission?.invoke(it) != false }
                if (next != null) {
                    com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Multiview: ${failed.name} won't play: switched P${pane + 1} to ${next.name}, same game")
                    sportsEvents[pane] = eventId
                    session.assign(pane, next)
                    return true
                }
            }
        }
        val backup = LiveTvPlayback.backupChannel(failed, tried)
            ?.takeIf { c -> playerPermission?.invoke(c) ?: LiveTvViewState.list.value.visible.any { it == c } } ?: return false
        com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Multiview: ${failed.name} won't play: switched P${pane + 1} to ${backup.name} (${backup.group})")
        session.assign(pane, backup)
        return true
    }
    PlatformBackHandler(enabled = sportsControlsOpen) { sportsControlsOpen = false }
    MultiviewZoomBackHandler(zoom, permittedSelection, enabled = playbackActive && !sportsControlsOpen)

    LaunchedEffect(audio, playbackActive, permittedSelection.focusedOwnerId) {
        audio.focus(permittedSelection.focusedOwnerId.takeIf { playbackActive })
    }
    if (playbackActive) {
        DisposableEffect(audio) {
            VideoPlaying.opened()
            onDispose {
                audio.muteAll()
                VideoPlaying.closed()
            }
        }
    }

    // The top bar, the pane names and the pane edges show and fade together, like on TV: one timer,
    // restarted by any touch. The panes use the whole screen; the bar floats over them while shown.
    var overlayTick by remember(session) { mutableIntStateOf(0) }
    var overlaysShown by remember(session) { mutableStateOf(true) }
    val overlaysStay = editingPane != null || (showingSports && sportsControlsOpen)
    LaunchedEffect(overlayTick, overlaysStay) {
        overlaysShown = true
        if (!overlaysStay) {
            delay(MULTIVIEW_OVERLAY_MS)
            overlaysShown = false
        }
    }
    val density = LocalDensity.current
    // No header bar: two small round buttons float in the top corners, so nothing on screen moves
    // when the controls fade in or out. While the games strip is open, the panes shrink to sit
    // above it (instead of the names being pushed around).
    val sportsStripOpen = showingSports && sportsControlsOpen && sports != null
    var sportsStripHeight by remember { mutableStateOf(0.dp) }
    // The "how to use" tip shows once per device, as a short pop-up instead of a permanent line.
    LaunchedEffect(Unit) {
        if (LiveTvPreferences.rawDevice.value.bool(LiveTvKeys.multiviewHintShown) != true) {
            NuvioToastController.show(
                if (showingSports) tipSportsText
                else tipText
            )
            LiveTvPreferences.editDevice { it[LiveTvKeys.multiviewHintShown] = true }
        }
    }

    BoxWithConstraints(
        modifier.fillMaxSize().background(tokens.colors.background).statusBarsPadding()
            .liveTvSideInsets().padding(bottom = nuvioSafeBottomPadding())
            .pointerInput(session) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.type == PointerEventType.Press || event.type == PointerEventType.Release) overlayTick++
                    }
                }
            },
    ) {
        // The games strip may reduce the video height; it does not turn a tablet into a phone.
        val expandedLandscape = maxWidth > maxHeight && minOf(maxWidth, maxHeight) >= 600.dp
        SideEffect { expandedLayoutWindow = expandedLandscape }
        Box(Modifier.fillMaxSize()) {
            MultiviewVideoGrid(
                selection = permittedSelection,
                zoomedPane = zoomedPane,
                expandedLandscape = expandedLandscape,
                modifier = Modifier.fillMaxSize()
                    .padding(bottom = if (sportsStripOpen) sportsStripHeight else 0.dp)
                    .padding(NuvioTokens.Space.s4),
            ) { pane, paneModifier ->
                val channel = permittedSelection.channels[pane]
                MultiviewPane(
                    ownerId = permittedSelection.paneIds[pane],
                    pane = pane,
                    channel = channel,
                    nowTitle = channel?.key?.let { nowShowing[it] },
                    focused = permittedSelection.focusedPane == pane,
                    overlaysShown = overlaysShown,
                    playbackActive = playbackActive && probeRetired,
                    audio = audio,
                    mayPlayChannel = playerPermission,
                    // A game stream that failed: the button tries the game's next stream.
                    nextStream = { nextStreams(pane)?.second?.firstOrNull()?.channel?.name },
                    onNextStream = {
                        val (eventId, candidates) = nextStreams(pane) ?: return@MultiviewPane
                        if (candidates.none { playMatch(pane, eventId, it.channel.key) }) {
                            NuvioToastController.show(noOtherStreamText)
                        }
                    },
                    onFocus = {
                        session.focus(pane)
                        // Re-selecting the same pane retries lost system audio focus.
                        audio.focus(permittedSelection.paneIds[pane])
                        // With the games open, a tap also picks the pane they fill.
                        if (showingSports && sportsControlsOpen) openSportsPane(pane)
                    },
                    onEdit = { openPicker(pane) },
                    onExpand = if (channel != null && permittedSelection.layout.paneCount > 1) ({ zoom.toggle(permittedSelection, pane) }) else null,
                    expanded = zoomedPane == pane,
                    onBackup = { failed, tried -> switchToBackup(pane, failed, tried) },
                    modifier = paneModifier.padding(NuvioTokens.Space.s4),
                )
            }
            if (showingSports && sportsControlsOpen && sports != null) {
            val target = sportsTargetPane.coerceIn(0, permittedSelection.layout.paneCount - 1)
            MobileSportsGameStrip(
                games = sportsGames,
                rows = sportsRows,
                selectedEventId = sportsEvents[target] ?: sportsGames.firstOrNull { game ->
                    game.channels.any { it.channel.key == permittedSelection.channels[target]?.key }
                }?.event?.id,
                paneChannelKeys = permittedSelection.channels.take(permittedSelection.layout.paneCount).map { it?.key },
                focusedPane = target,
                paneCount = permittedSelection.layout.paneCount,
                hideScores = sportsSettings.hideScores,
                onGame = { game -> sports.openGame(game.event.id) },
                onPlayGame = { game ->
                    sports.openGame(game.event.id)
                    playMatch(target, game.event.id, null)
                },
                onStream = { game, channelKey ->
                    if (!playMatch(target, game.event.id, channelKey)) NuvioToastController.show(broadcastGoneText)
                },
                onAdd = {
                    val count = session.selection.value.layout.paneCount
                    if (count < 4) {
                        session.setLayout(MultiviewLayout.entries.first { it.paneCount == count + 1 })
                        sportsTargetPane = count
                    }
                },
                onRemove = {
                    val count = session.selection.value.layout.paneCount
                    if (count > 1) {
                        val remaining = sportsEvents.entries.filter { it.key in 0 until count && it.key != target }
                            .associate { (pane, eventId) -> (if (pane > target) pane - 1 else pane) to eventId }
                        sportsEvents.clear()
                        sportsEvents.putAll(remaining)
                        session.removePane(target)
                        sportsTargetPane = target.coerceAtMost(count - 2)
                    }
                },
                onPane = ::openSportsPane,
                onClose = { sportsControlsOpen = false },
                onChannels = { showChannels(target) },
                filters = sportsFilters,
                filterKey = sportsFilterKey,
                onFilter = { key -> sports.pickFilter(key) },
                modifier = Modifier.align(Alignment.BottomCenter)
                    .onSizeChanged { sportsStripHeight = with(density) { it.height.toDp() } },
            )
            }
        }
        // With everything hidden, the first tap only brings the bar and names back (it doesn't
        // also move the sound or open a menu), like a video player's controls.
        if (!overlaysShown) {
            Box(
                Modifier.fillMaxSize().clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = stringResource(Res.string.livetv_ui_mv_show_controls),
                ) { overlayTick++ },
            )
        }
        AnimatedVisibility(
            visible = overlaysShown,
            enter = fadeIn(tween(MULTIVIEW_FADE_MS)),
            exit = fadeOut(tween(MULTIVIEW_FADE_MS)),
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(NuvioTokens.Space.s12),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                MultiviewCornerButton(onClick = { if (zoomedPane != null) zoom.collapse() else onBack() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(Res.string.livetv_ui_back), tint = tokens.colors.textPrimary)
                }
                MultiviewCornerButton(onClick = { openPicker(permittedSelection.focusedPane ?: sportsTargetPane.takeIf { showingSports } ?: 0) }) {
                    Icon(Icons.Filled.Tune, contentDescription = stringResource(Res.string.livetv_ui_mv_edit), tint = tokens.colors.textPrimary)
                }
            }
        }
    }
    editingPane?.let { requestedPane ->
        if (playbackActive) {
            // Your groups, as the Live TV list shows them (Favorites and Recently watched first).
            val groups = remember(list.sections) {
                list.sections.filter { !it.group.locked && it.channels.isNotEmpty() }
                    .map { MultiviewPickerGroup(it.group.id, it.group.title, it.channels) }
            }
            MultiviewControlsSheet(
                selection = permittedSelection,
                initialPane = requestedPane.coerceAtMost(permittedSelection.layout.paneCount - 1),
                channels = list.visible,
                groups = groups,
                group = pickerGroup?.takeIf { id -> groups.any { it.id == id } },
                onGroup = { pickerGroup = it },
                onSports = if (sportsShown) ({ pane: Int -> showSports(pane) }) else null,
                onLayout = session::setLayout,
                onAssign = { pane, channel ->
                    // Recheck the current list so a parental/profile update cannot commit a stale row.
                    val current = LiveTvViewState.list.value.visible.firstOrNull { it.key == channel.key }
                    if (profileIsCurrent() && current != null) {
                        sportsEvents.remove(pane)
                        session.assign(pane, current)
                    }
                    editingPane = null
                },
                onClear = { sportsEvents.remove(it); session.assign(it, null) },
                onDismiss = { editingPane = null },
                expandedLandscapeWindow = expandedLayoutWindow,
            )
        }
    }
}

/** A group in the Multiview channel picker. */
internal data class MultiviewPickerGroup(val id: String, val title: String, val channels: List<LiveChannel>)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MultiviewPane(
    ownerId: Int,
    pane: Int,
    channel: LiveChannel?,
    nowTitle: String?,
    focused: Boolean,
    overlaysShown: Boolean,
    playbackActive: Boolean,
    audio: MultiviewAudioCoordinator,
    mayPlayChannel: ((LiveChannel) -> Boolean)?,
    nextStream: () -> String?,
    onNextStream: () -> Unit,
    onFocus: () -> Unit,
    onEdit: () -> Unit,
    onExpand: (() -> Unit)?,
    expanded: Boolean,
    onBackup: (failed: LiveChannel, tried: Set<String>) -> Boolean,
    modifier: Modifier,
) {
    val tokens = MaterialTheme.nuvio
    var attempt by remember(ownerId, channel) { mutableIntStateOf(0) }
    // Channels this pane already moved off because they wouldn't play (a run of backups).
    val backupTried = remember(ownerId) { HashSet<String>() }
    // A pane that is empty, loading or has failed keeps its name and edge (never an unnamed black box).
    var busy by remember(ownerId, channel) { mutableStateOf(false) }
    val overlay by animateFloatAsState(
        if (overlaysShown || busy || channel == null || !playbackActive) 1f else 0f,
        tween(MULTIVIEW_FADE_MS), label = "multiviewPaneOverlay",
    )
    val edge = if (focused) tokens.colors.accent else tokens.colors.borderDefault
    Box(
        modifier.clip(tokens.shapes.compactCard).background(tokens.colors.surfaceCard)
            .border(if (focused) 2.dp else 1.dp, edge.copy(alpha = edge.alpha * overlay), tokens.shapes.compactCard),
    ) {
        if (channel != null && playbackActive) {
            // A replacement gets a new native owner; disposing the old pane closes its connection.
            key(ownerId, channel, attempt) {
                val player = rememberMultiviewPlayer(mayPlayChannel)
                val state by player.state.collectAsStateWithLifecycle()
                PlatformMultiviewSurface(player, Modifier.fillMaxSize())
                LaunchedEffect(player, expanded) { player.setExpanded(expanded) }
                DisposableEffect(player, channel) {
                    player.setMuted(true)
                    player.play(channel)
                    onDispose {
                        player.setPaused(true)
                        player.release()
                    }
                }
                // Sound follows the native owner when its visible slot is compacted.
                DisposableEffect(player, audio, ownerId) {
                    audio.register(ownerId, player)
                    onDispose { audio.unregister(ownerId, player) }
                }
                LaunchedEffect(state.isLoading, state.error) { busy = state.isLoading || state.error != null }
                if (state.isLoading) NuvioLoadingIndicator(modifier = Modifier.align(Alignment.Center))
                // Out of tries on this channel: a backup copy (or the game's next stream) if there is one.
                LaunchedEffect(state.failed) {
                    if (state.failed) {
                        backupTried += channel.key
                        onBackup(channel, backupTried.toSet())
                    }
                }
                // Reconnecting: nothing for the first few seconds (most drops are back by then), then a quiet mark.
                var showReconnecting by remember { mutableStateOf(false) }
                LaunchedEffect(state.isReconnecting) {
                    showReconnecting = false
                    if (state.isReconnecting) {
                        delay(RECONNECT_MARK_AFTER_MS)
                        showReconnecting = true
                    }
                }
                if (showReconnecting && state.isReconnecting) {
                    Text(
                        stringResource(Res.string.livetv_ui_mv_reconnecting),
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.colors.textSecondary,
                        modifier = Modifier.align(Alignment.TopStart).padding(NuvioTokens.Space.s8)
                            .clip(tokens.shapes.compactCard).background(tokens.colors.surface.copy(alpha = 0.8f))
                            .padding(horizontal = NuvioTokens.Space.s6, vertical = NuvioTokens.Space.s2),
                    )
                }
                if (state.error != null) {
                    Column(
                        modifier = Modifier.align(Alignment.Center).padding(NuvioTokens.Space.s12).zIndex(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(state.error ?: stringResource(Res.string.livetv_ui_mv_cant_play), color = tokens.colors.textPrimary, style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s4)) {
                            TextButton(onClick = { attempt++ }) { Text(stringResource(Res.string.livetv_ui_retry), color = tokens.colors.accent) }
                            // A game's stream: try the game's next stream in this pane.
                            nextStream()?.let { name ->
                                TextButton(onClick = onNextStream) {
                                    Text(stringResource(Res.string.livetv_ui_mv_next, name), color = tokens.colors.accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
        // The shared touch layer also keeps native video views from consuming selection gestures.
        Box(
            Modifier.fillMaxSize().combinedClickable(
                onClick = { if (channel == null) onEdit() else onFocus() },
                onLongClick = onEdit,
            ).semantics {
                contentDescription = "Pane ${pane + 1}, ${channel?.name ?: "add channel"}${if (focused) ", audio selected" else ""}"
                selected = focused
            },
            contentAlignment = Alignment.Center,
        ) {
            if (channel == null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8)) {
                    Icon(Icons.Filled.Add, contentDescription = null, tint = tokens.colors.accent)
                    Text(stringResource(Res.string.livetv_ui_mv_add_channel), color = tokens.colors.textPrimary, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        // Names hidden: only a faint speaker on the pane that has the sound.
        if (focused && overlay < 1f) Icon(
            Icons.Filled.VolumeUp,
            contentDescription = null,
            tint = tokens.colors.textPrimary,
            modifier = Modifier.align(Alignment.TopEnd).padding(NuvioTokens.Space.s8).size(16.dp)
                .graphicsLayer { alpha = 0.6f * (1f - overlay) },
        )
        // A light label over a soft fade (no solid bar): name and what's on, a small speaker on the
        // pane with the sound, and a quiet ⋮ to change the pane.
        if (overlay > 0f) Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .graphicsLayer { alpha = overlay }
                .background(Brush.verticalGradient(listOf(
                    tokens.colors.background.copy(alpha = 0f),
                    tokens.colors.background.copy(alpha = 0.6f),
                )))
                .padding(start = NuvioTokens.Space.s8, top = NuvioTokens.Space.s16),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s4),
        ) {
            if (focused) Icon(
                Icons.Filled.VolumeUp,
                contentDescription = "Audio selected",
                tint = tokens.colors.textPrimary,
                modifier = Modifier.padding(bottom = NuvioTokens.Space.s8).size(14.dp),
            )
            Column(Modifier.weight(1f).padding(bottom = NuvioTokens.Space.s6)) {
                Text(
                    channel?.name ?: stringResource(Res.string.livetv_ui_mv_pane_n, pane + 1),
                    style = MaterialTheme.typography.labelMedium,
                    color = tokens.colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (nowTitle != null) Text(
                    nowTitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            onExpand?.let { MultiviewExpandButton(expanded, it) }
            IconButton(onClick = onEdit, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Filled.MoreVert,
                    contentDescription = "Change pane ${pane + 1}",
                    tint = tokens.colors.textSecondary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/** A small round button floating over the videos (Multiview has no header bar). */
@Composable
private fun MultiviewCornerButton(onClick: () -> Unit, content: @Composable () -> Unit) {
    val tokens = MaterialTheme.nuvio
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(40.dp).clip(CircleShape).background(tokens.colors.background.copy(alpha = 0.6f)),
    ) { content() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MultiviewControlsSheet(
    selection: MultiviewSelection,
    initialPane: Int,
    channels: List<LiveChannel>,
    onLayout: (MultiviewLayout) -> Unit,
    onAssign: (Int, LiveChannel) -> Unit,
    onClear: (Int) -> Unit,
    onDismiss: () -> Unit,
    /** Your channel groups; the picker can show one group's channels. */
    groups: List<MultiviewPickerGroup> = emptyList(),
    group: String? = null,
    onGroup: (String?) -> Unit = {},
    /** Switches this Multiview to the Sports games for the pane (null: no Sports button). */
    onSports: ((Int) -> Unit)? = null,
    /** The actual screen window; modal content may be capped to 640dp on a wide tablet. */
    expandedLandscapeWindow: Boolean = false,
) {
    val tokens = MaterialTheme.nuvio
    var targetPane by remember { mutableStateOf(initialPane) }
    var query by remember { mutableStateOf("") }
    val target = targetPane.coerceAtMost(selection.layout.paneCount - 1)
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scoped = remember(channels, groups, group) { groups.firstOrNull { it.id == group }?.channels ?: channels }
    val groupTitle = groups.firstOrNull { it.id == group }?.title
    val result by produceState(ChannelPickerSearchResult<LiveChannel>("", emptyList()), scoped) {
        channelPickerSearchResults(scoped, snapshotFlow { query }) {
            "${it.name} ${it.number} ${it.group}"
        }.collect { value = it }
    }
    val matches = result.forQuery(query)

    NuvioModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = Modifier.fillMaxWidth().fillMaxHeight(),
        showDragHandle = false,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // Short windows use one scrollable control row, leaving the remaining height to
            // channels. At 360dp: 40 header + ~48 controls + 52 search + 1 divider + 20 shell.
            val singleControlRow = maxWidth >= 560.dp || maxHeight < 480.dp
            // With an IME-reduced 180dp window, merge the header into that same toolbar:
            // The merged toolbar also removes outer search spacing to preserve a full row.
            val mergedToolbar = maxHeight < 240.dp
            val actions: @Composable () -> Unit = {
                IconButton(onClick = { onClear(target) }, enabled = selection.channels[target] != null, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Filled.DeleteOutline, contentDescription = "Clear pane ${target + 1}", tint = if (selection.channels[target] == null) tokens.colors.textDisabled else tokens.colors.textPrimary)
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Filled.Close, contentDescription = "Close Multiview controls", tint = tokens.colors.textPrimary)
                }
            }
            Column(Modifier.fillMaxSize()) {
                if (mergedToolbar) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            MultiviewPickerControls(selection, target, singleRow = true, onTarget = { targetPane = it }, onLayout = onLayout, showTitle = true, expandedLandscape = expandedLandscapeWindow,
                                groups = groups, group = group, onGroup = onGroup, onSports = onSports?.let { open -> { open(target) } })
                        }
                        actions()
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = NuvioTokens.Space.s12),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(Res.string.livetv_ui_multiview), style = MaterialTheme.typography.titleMedium, color = tokens.colors.textPrimary, fontWeight = FontWeight.SemiBold)
                        Text(
                            "${target + 1} · ${selection.channels[target]?.name ?: stringResource(Res.string.livetv_ui_mv_empty_pane)}",
                            modifier = Modifier.weight(1f).padding(start = NuvioTokens.Space.s12),
                            style = MaterialTheme.typography.labelMedium,
                            color = tokens.colors.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        actions()
                    }
                    MultiviewPickerControls(selection, target, singleRow = singleControlRow, onTarget = { targetPane = it }, onLayout = onLayout, expandedLandscape = expandedLandscapeWindow,
                        groups = groups, group = group, onGroup = onGroup, onSports = onSports?.let { open -> { open(target) } })
                }
                Box(Modifier.fillMaxWidth().padding(horizontal = NuvioTokens.Space.s12, vertical = if (mergedToolbar) 0.dp else NuvioTokens.Space.s4)) {
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = tokens.colors.textPrimary),
                        cursorBrush = SolidColor(tokens.colors.accent),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(tokens.shapes.compactCard)
                            .background(tokens.colors.surfaceCard)
                            .border(tokens.borders.thin, tokens.colors.borderDefault, tokens.shapes.compactCard)
                            .padding(horizontal = NuvioTokens.Space.s12, vertical = NuvioTokens.Space.s8)
                            .semantics { contentDescription = "Search channels for pane ${target + 1}" },
                        decorationBox = { field ->
                            Box(contentAlignment = Alignment.CenterStart) {
                                if (query.isEmpty()) Text(groupTitle?.let { stringResource(Res.string.livetv_ui_mv_search_group, it, target + 1) } ?: stringResource(Res.string.livetv_ui_mv_search, target + 1), style = MaterialTheme.typography.bodyMedium, color = tokens.colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                field()
                            }
                        },
                    )
                }
                NuvioBottomSheetDivider()
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    if (matches.isEmpty()) {
                        item { Text(if (channels.isEmpty()) stringResource(Res.string.livetv_ui_mv_no_available) else if (query.isBlank() && groupTitle != null) stringResource(Res.string.livetv_ui_mv_none_in, groupTitle) else stringResource(Res.string.livetv_ui_mv_no_match), color = tokens.colors.textMuted, modifier = Modifier.padding(NuvioTokens.Space.s16)) }
                    }
                    items(matches, key = { it.key }) { channel ->
                        NuvioBottomSheetActionRow(
                            title = channel.name,
                            selected = selection.channels[target]?.key == channel.key,
                            onClick = { onAssign(target, channel) },
                            trailingContent = { Text(channel.group, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = tokens.colors.textMuted, modifier = Modifier.fillMaxWidth(0.35f)) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MultiviewPickerControls(
    selection: MultiviewSelection,
    target: Int,
    singleRow: Boolean,
    onTarget: (Int) -> Unit,
    onLayout: (MultiviewLayout) -> Unit,
    showTitle: Boolean = false,
    expandedLandscape: Boolean = false,
    groups: List<MultiviewPickerGroup> = emptyList(),
    group: String? = null,
    onGroup: (String?) -> Unit = {},
    onSports: (() -> Unit)? = null,
) {
    val tokens = MaterialTheme.nuvio
    // Sports games, then your groups: "All" and each group with its channel count.
    val sources: @Composable () -> Unit = {
        if (onSports != null) {
            Row(
                Modifier.clip(tokens.shapes.compactCard).background(tokens.colors.surfaceCard)
                    .border(tokens.borders.thin, tokens.colors.borderDefault, tokens.shapes.compactCard)
                    .clickable(onClick = onSports).heightIn(min = 32.dp)
                    .padding(horizontal = NuvioTokens.Space.s10, vertical = NuvioTokens.Space.s4),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s4),
            ) {
                Icon(Icons.Filled.SportsSoccer, contentDescription = null, tint = tokens.colors.textPrimary, modifier = Modifier.size(16.dp))
                Text(stringResource(Res.string.livetv_ui_sports), style = MaterialTheme.typography.labelMedium, color = tokens.colors.textPrimary)
            }
        }
        if (groups.isNotEmpty()) {
            Text(stringResource(Res.string.livetv_ui_groups_label), style = MaterialTheme.typography.labelMedium, color = tokens.colors.textMuted)
            Chip(stringResource(Res.string.livetv_ui_all_groups), selected = group == null, onClick = { onGroup(null) })
            groups.forEach { g ->
                Chip("${g.title} · ${g.channels.size}", selected = group == g.id, onClick = { onGroup(g.id) })
            }
        }
    }
    val hasSources = onSports != null || groups.isNotEmpty()
    val layouts: @Composable () -> Unit = {
        Text(stringResource(Res.string.livetv_ui_layout), style = MaterialTheme.typography.labelMedium, color = tokens.colors.textMuted)
        tabletMultiviewChoices(expandedLandscape).forEach { layout ->
            LayoutChip(layout, selected = effectiveMultiviewLayout(selection.layout, expandedLandscape, false) == layout, onClick = { onLayout(layout) })
        }
    }
    val panes: @Composable () -> Unit = {
        Text(stringResource(Res.string.livetv_ui_pane), style = MaterialTheme.typography.labelMedium, color = tokens.colors.textMuted)
        repeat(selection.layout.paneCount) { pane ->
            Chip("${pane + 1}", selected = target == pane, onClick = { onTarget(pane) })
        }
    }
    if (singleRow) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).heightIn(min = 40.dp).padding(horizontal = NuvioTokens.Space.s12),
            horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showTitle) Text(stringResource(Res.string.livetv_ui_multiview), style = MaterialTheme.typography.labelLarge, color = tokens.colors.textPrimary)
            layouts()
            Spacer(Modifier.width(NuvioTokens.Space.s8))
            panes()
            if (hasSources) {
                Spacer(Modifier.width(NuvioTokens.Space.s8))
                sources()
            }
        }
    } else {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).heightIn(min = 40.dp).padding(horizontal = NuvioTokens.Space.s12),
            horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
            verticalAlignment = Alignment.CenterVertically,
        ) { layouts() }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).heightIn(min = 40.dp).padding(horizontal = NuvioTokens.Space.s12),
            horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
            verticalAlignment = Alignment.CenterVertically,
        ) { panes() }
        if (hasSources) Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).heightIn(min = 40.dp).padding(horizontal = NuvioTokens.Space.s12),
            horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
            verticalAlignment = Alignment.CenterVertically,
        ) { sources() }
    }
}

/** A layout choice with a little picture of how the panes sit (like the TV app's layout picker). */
@Composable
private fun LayoutChip(layout: MultiviewLayout, selected: Boolean, onClick: () -> Unit) {
    val tokens = MaterialTheme.nuvio
    val shape = RoundedCornerShape(NuvioTokens.Radius.md)
    val color = if (selected) tokens.colors.textPrimary else tokens.colors.textMuted
    Row(
        Modifier.clip(shape)
            .background(if (selected) tokens.colors.overlaySelected else androidx.compose.ui.graphics.Color.Transparent)
            .border(tokens.borders.thin, if (selected) tokens.colors.borderSelected else tokens.colors.borderStrong, shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = NuvioTokens.Space.s12, vertical = NuvioTokens.Space.s6),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
    ) {
        Canvas(Modifier.size(width = 26.dp, height = 18.dp)) {
            val gap = 1.dp.toPx()
            layout.paneBounds(tall = false, expandedLandscape = true).forEach { pane ->
                drawRoundRect(color = color, topLeft = Offset(size.width * pane.left + gap / 2, size.height * pane.top + gap / 2),
                    size = Size((size.width * (pane.right - pane.left) - gap).coerceAtLeast(0f), (size.height * (pane.bottom - pane.top) - gap).coerceAtLeast(0f)),
                    cornerRadius = CornerRadius(2.dp.toPx()))
            }
        }
        Text(multiviewLayoutLabel(layout), style = MaterialTheme.typography.labelLarge, color = color)
    }
}

@Composable
private fun multiviewLayoutLabel(layout: MultiviewLayout): String = when (layout) {
    MultiviewLayout.DUAL_STACKED -> stringResource(Res.string.livetv_mv_two_stacked)
    MultiviewLayout.TRIPLE_WIDE_TOP -> stringResource(Res.string.livetv_mv_three_top)
    MultiviewLayout.TRIPLE_BIG_LEFT -> stringResource(Res.string.livetv_mv_three_left)
    MultiviewLayout.QUAD_WIDE_TOP -> stringResource(Res.string.livetv_mv_four_top)
    else -> layout.title
}

private const val RECONNECT_MARK_AFTER_MS = 4_000L

/** How long the top bar, pane names and pane edges stay up after the last touch (same as TV). */
private const val MULTIVIEW_OVERLAY_MS = 5_000L
private const val MULTIVIEW_FADE_MS = 450
