package com.nuvio.app.features.livetv.ui

import androidx.compose.foundation.layout.widthIn
import com.nuvio.app.features.livetv.sports.GameState
import com.nuvio.app.features.livetv.sports.SportsEvent
import com.nuvio.app.features.livetv.sports.TeamInfo
import com.nuvio.app.features.livetv.sports.SportsCatalog
import com.nuvio.app.features.livetv.sports.SportsLive
import com.nuvio.app.features.livetv.sports.Sport
import nuvio.composeapp.generated.resources.livetv_goal_title
import nuvio.composeapp.generated.resources.livetv_score_title
import nuvio.composeapp.generated.resources.livetv_goal_table_place
import nuvio.composeapp.generated.resources.livetv_goal_tap
import com.nuvio.app.features.livetv.model.BackupOrder
import com.nuvio.app.features.livetv.model.BackupSection
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Scoreboard
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.NuvioProgressBar
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.PlatformBackHandler
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.data.LiveTvRepository
import com.nuvio.app.features.livetv.model.EpgProgram
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.model.LiveTvClock
import com.nuvio.app.features.livetv.player.LiveTvPlayback
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.livetv.parental.ParentalControls
import com.nuvio.app.features.livetv.sports.SportsAddonSource
import com.nuvio.app.features.livetv.sports.SportsRepository
import com.nuvio.app.features.livetv.sports.SportsWatchRules
import com.nuvio.app.features.livetv.ui.sports.MobileSportsMatchCenter
import kotlinx.coroutines.delay
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_close
import nuvio.composeapp.generated.resources.livetv_player_channels
import nuvio.composeapp.generated.resources.livetv_player_guide
import org.jetbrains.compose.resources.stringResource
import nuvio.composeapp.generated.resources.livetv_ui_addon_stream
import nuvio.composeapp.generated.resources.livetv_ui_also_showing
import nuvio.composeapp.generated.resources.livetv_ui_backups
import nuvio.composeapp.generated.resources.livetv_ui_multiview
import nuvio.composeapp.generated.resources.livetv_backups_addon_tag
import nuvio.composeapp.generated.resources.livetv_backups_quality_other
import nuvio.composeapp.generated.resources.livetv_backups_same_channel
import nuvio.composeapp.generated.resources.livetv_ui_this_game
import nuvio.composeapp.generated.resources.livetv_sports_match_center
import nuvio.composeapp.generated.resources.livetv_player_go_live
import nuvio.composeapp.generated.resources.livetv_player_buffer_starting

private const val HOUR_MS = 60L * 60L * 1000L
private const val SLOT_MS = 30L * 60L * 1000L
private val MiniHourWidth = 200.dp
private val MiniRowHeight = 52.dp
private val MiniChannelWidth = 72.dp

private enum class OverlayPanel { CHANNELS, BACKUPS, MATCH_CENTER }

/**
 * Over a playing Live TV channel: a Channels button (with the player's controls) that opens a
 * panel of channels, with a Channels / Guide switch, and channel changing by swiping up or down
 * in the middle of the video. The panel sits on the right of a sideways phone, under the video
 * on an upright screen, and along the bottom of a tablet (which opens on the guide).
 */
@Composable
internal fun LiveTvPlayerOverlay(
    currentKey: String?,
    controlsVisible: Boolean,
    enabled: Boolean,
    onPanelOpened: () -> Unit,
    onSwitch: (LiveChannel, nowTitle: String?) -> Unit,
    onOpenMultiview: (() -> Unit)? = null,
    matchCenterEnabled: Boolean = false,
    bufferStarting: Boolean = false,
    onGoLive: (() -> Unit)? = null,
) {
    val tokens = MaterialTheme.nuvio
    val state by remember { LiveTvRepository.ensureLoaded(); LiveTvViewState.list }.collectAsStateWithLifecycle()
    val programs by LiveTvRepository.programs.collectAsStateWithLifecycle()
    val playlists by LiveTvPreferences.playlists.collectAsStateWithLifecycle()
    val savedPlaylist by PlaylistFilter.selected.collectAsStateWithLifecycle()
    val now by produceState(LiveTvClock.nowMs()) {
        while (true) { value = LiveTvClock.nowMs(); delay(30_000) }
    }

    // Same groups as the Live TV list (playlist menu applied), without empty or locked ones.
    val allSections = state.sections.filter { it.channels.isNotEmpty() && !it.group.locked }
    val playlistIds = playlists.map { it.id }.filter { id -> allSections.any { it.group.sourceId == id } }
    val playlistId = PlaylistFilter.effective(savedPlaylist, playlistIds)
    val sections = if (playlistId == null) allSections else allSections.filter { it.group.sourceId == null || it.group.sourceId == playlistId }

    var panelOpen by rememberSaveable { mutableStateOf(false) }
    var panel by rememberSaveable { mutableStateOf(OverlayPanel.CHANNELS) }
    var openedMatchId by rememberSaveable { mutableStateOf<String?>(null) }
    var openedMatchChannel by rememberSaveable { mutableStateOf<String?>(null) }
    var groupId by rememberSaveable { mutableStateOf<String?>(null) }
    var showGuide by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var banner by remember { mutableStateOf<LiveChannel?>(null) }
    // The group you're in: the one picked in the panel, else the first that has the channel.
    val section = sections.firstOrNull { it.group.id == groupId && it.channels.any { c -> c.key == currentKey } }
        ?: sections.firstOrNull { it.group.id == groupId }
        ?: sections.firstOrNull { s -> s.channels.any { it.key == currentKey } }
        ?: sections.firstOrNull()

    fun nowTitle(c: LiveChannel): String? = programs[c.key]?.firstOrNull { it.startMs <= now && it.stopMs > now }?.title

    // Backups: other channels showing the game on now (yours, then your sports addons' streams),
    // then the same channel from your other playlists.
    val displayChannels by LiveTvRepository.displayChannels.collectAsStateWithLifecycle()
    val sportsMatches by SportsRepository.matches.collectAsStateWithLifecycle()
    val sportsSettings by SportsRepository.settings.collectAsStateWithLifecycle()
    val user by LiveTvPreferences.userState.collectAsStateWithLifecycle()
    val liveSettings by LiveTvPreferences.settings.collectAsStateWithLifecycle()
    val addons by AddonRepository.uiState.collectAsStateWithLifecycle()
    val unlocked by ParentalControls.unlocked.collectAsStateWithLifecycle()
    val backups = remember(currentKey, displayChannels, sportsMatches, sportsSettings, user, liveSettings, addons, unlocked, now / 60_000) {
        val key = currentKey ?: return@remember PlayerBackups.NONE
        val rules = SportsWatchRules(user, liveSettings, sportsSettings,
            addons.addons.filter { it.isActive }.mapTo(HashSet()) { "addon:${it.manifestUrl.hashCode().toUInt().toString(16)}:" }, unlocked)
        val game = runCatching { SportsRepository.liveGameOn(key) }.getOrNull()
        val gameRows = game?.channels.orEmpty().asSequence()
            .filter { it.channel.key != key }
            .mapNotNull { m ->
                if (m.channel.sourceId == SportsAddonSource.SOURCE_ID) m.channel.takeIf(rules::permitsAddon)?.let { it to m.how }
                else displayChannels.firstOrNull { it.key == m.channel.key }?.takeIf(rules::permits)?.let { it to null }
            }
            .distinctBy { it.first.key }.toList()
        val playing = displayChannels.firstOrNull { it.key == key }
        val taken = gameRows.mapTo(HashSet()) { it.first.key }
        val copies = playing?.let { LiveTvPlayback.copiesOf(it) }.orEmpty()
            .filter { it.key !in taken && !lockedAway(it, user, liveSettings, unlocked) }
        PlayerBackups(game?.event?.id, game?.event?.title, gameRows, copies)
    }
    val matchCenterOpen = panelOpen && panel == OverlayPanel.MATCH_CENTER
    val matchId = backups.eventId?.takeIf { matchCenterEnabled && sportsSettings.showInSidebar }
    LaunchedEffect(matchCenterOpen, matchCenterEnabled, currentKey, matchId, sportsSettings.showInSidebar) {
        if (matchCenterOpen && (!matchCenterEnabled || !sportsSettings.showInSidebar || openedMatchChannel != currentKey ||
                (matchId != null && matchId != openedMatchId))) {
            panelOpen = false
        }
    }
    // Under headings (by playlist / add-on, or by quality) in the order chosen in Settings ›
    // Live TV › Watching › Channel Order; headings only when there are two or more.
    val otherQuality = stringResource(Res.string.livetv_backups_quality_other)
    val playlistNames = remember(playlists) { playlists.associate { it.id to it.name } }
    val backupSections = remember(backups, liveSettings.backupGroupBy, liveSettings.backupSourceOrder, liveSettings.backupQualityOrder, liveSettings.backupGroupOrder, playlistNames, otherQuality) {
        val all = (backups.gameChannels.map { it.first } + backups.copies).distinctBy { it.key }
        val sections = BackupOrder.organize(all, liveSettings, playlistNames) { q -> BackupOrder.qualityHeading(q, otherQuality) }
        if (sections.size < 2) listOf(BackupSection("all", "", false, sections.firstOrNull()?.channels ?: all)) else sections
    }
    // While a game plays: ask your sports addons for its streams now and then (the repository
    // limits how often), so they turn up in the list.
    LaunchedEffect(backups.eventId, enabled) {
        val id = backups.eventId ?: return@LaunchedEffect
        if (!enabled) return@LaunchedEffect
        while (true) {
            SportsRepository.lookForLiveStreams(id)
            delay(60_000)
        }
    }

    // Goal pop-up: the game being watched scores (its score went up since we last saw it), with
    // the team's place in the live table when its league has one. Tap: the game panel.
    val sportsEvents by SportsRepository.events.collectAsStateWithLifecycle()
    val watchedGame = remember(backups.eventId, sportsEvents) { backups.eventId?.let { id -> sportsEvents.firstOrNull { it.id == id } } }
    // No scoring alerts for the game in the player (alerts for other games still come).
    DisposableEffect(backups.eventId) {
        val id = backups.eventId
        SportsLive.watching.value = id
        onDispose { if (SportsLive.watching.value == id) SportsLive.watching.value = null }
    }
    var goalNote by remember { mutableStateOf<GoalNote?>(null) }
    var lastScores by remember { mutableStateOf<Pair<String, Map<String, Double>>?>(null) }
    LaunchedEffect(watchedGame?.id, watchedGame?.away?.score, watchedGame?.home?.score) {
        val g = watchedGame
        if (g == null) { goalNote = null; return@LaunchedEffect }
        val scores = g.sides.mapNotNull { s -> s.score?.toDoubleOrNull()?.let { s.team.id to it } }.toMap()
        val before = lastScores
        lastScores = g.id to scores
        // The first look at a game (just tuned in) is no goal.
        if (before == null || before.first != g.id || scores.size != 2) return@LaunchedEffect
        val scorer = g.sides.firstOrNull { (scores[it.team.id] ?: 0.0) > (before.second[it.team.id] ?: Double.MAX_VALUE) } ?: return@LaunchedEffect
        if (!sportsSettings.goalPopups || sportsSettings.hideScores || g.state != GameState.LIVE || !enabled || panelOpen) return@LaunchedEffect
        // Only sports where a score is an event: in basketball it would pop up every few seconds.
        if (SportsCatalog.league(g.leagueId)?.sport?.fewScores != true) return@LaunchedEffect
        goalNote = GoalNote(g, scorer.team, null)
        val place = runCatching { SportsRepository.matchCenterStandings(g) }.getOrNull()
            ?.takeIf { it.projected }?.table?.groups?.asSequence()?.flatMap { it.rows }?.firstOrNull { it.id == scorer.team.id }?.pos
        if (place != null && goalNote?.event?.id == g.id) goalNote = goalNote?.copy(place = place)
        delay(8_000)
        goalNote = null
    }
    LaunchedEffect(panelOpen) { if (panelOpen) goalNote = null }

    // Swipe up / down in the middle of the video: next / previous channel in the group.
    val swipeSection by rememberUpdatedState(section)
    val swipeKey by rememberUpdatedState(currentKey)
    val swipeSwitch by rememberUpdatedState(onSwitch)
    DisposableEffect(enabled, matchCenterOpen) {
        val handler: (Boolean) -> Unit = handler@{ next ->
            val list = swipeSection?.channels ?: return@handler
            if (list.size < 2) return@handler
            val i = list.indexOfFirst { it.key == swipeKey }
            val target = when {
                i < 0 -> list.first()
                next -> list[(i + 1) % list.size]
                else -> list[(i - 1 + list.size) % list.size]
            }
            swipeSwitch(target, nowTitle(target))
            banner = target
        }
        if (enabled && !matchCenterOpen) LiveTvPlayback.channelSwipe = handler
        onDispose { if (LiveTvPlayback.channelSwipe === handler) LiveTvPlayback.channelSwipe = null }
    }
    LaunchedEffect(banner) {
        if (banner != null) { delay(3_500); banner = null }
    }
    LaunchedEffect(enabled) { if (!enabled) panelOpen = false }
    PlatformBackHandler(enabled = panelOpen) { panelOpen = false }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val tablet = minOf(maxWidth, maxHeight) >= 600.dp
        val landscape = maxWidth > maxHeight
        val guide = showGuide ?: tablet

        // A few seconds of "what's on" after a swipe.
        AnimatedVisibility(
            visible = banner != null && !panelOpen,
            enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(NuvioTokens.Space.s16),
        ) {
            banner?.let { c -> ChannelBanner(c, nowTitle(c)) }
        }

        AnimatedVisibility(
            visible = goalNote != null && !panelOpen && enabled,
            enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(NuvioTokens.Space.s16),
        ) {
            goalNote?.let { n ->
                GoalPopup(n) {
                    goalNote = null
                    if (matchId != null) {
                        openedMatchId = matchId
                        openedMatchChannel = currentKey
                        panel = OverlayPanel.MATCH_CENTER
                        panelOpen = true
                        onPanelOpened()
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = controlsVisible && !panelOpen && enabled,
            enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.CenterEnd).safeDrawingPadding().padding(end = NuvioTokens.Space.s16),
        ) {
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8)) {
                if (bufferStarting) {
                    Text(stringResource(Res.string.livetv_player_buffer_starting), style = MaterialTheme.typography.labelMedium,
                        color = Color.White, modifier = Modifier.background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(8.dp)).padding(8.dp))
                }
                if (onGoLive != null) OverlayAction(Icons.Filled.LiveTv, stringResource(Res.string.livetv_player_go_live), onGoLive)
                if (matchId != null) {
                    OverlayAction(Icons.Filled.Scoreboard, stringResource(Res.string.livetv_sports_match_center)) {
                        openedMatchId = matchId
                        openedMatchChannel = currentKey
                        panel = OverlayPanel.MATCH_CENTER
                        panelOpen = true
                        onPanelOpened()
                    }
                }
                if (!backups.isEmpty) {
                    OverlayAction(Icons.Filled.SwapHoriz, stringResource(Res.string.livetv_ui_backups)) {
                        panel = OverlayPanel.BACKUPS
                        panelOpen = true
                        onPanelOpened()
                    }
                }
                if (onOpenMultiview != null) {
                    OverlayAction(Icons.Filled.GridView, stringResource(Res.string.livetv_ui_multiview)) {
                        onPanelOpened()
                        onOpenMultiview()
                    }
                }
                OverlayAction(Icons.Filled.LiveTv, stringResource(Res.string.livetv_player_channels)) {
                    panel = OverlayPanel.CHANNELS
                    panelOpen = true
                    onPanelOpened()
                }
            }
        }

        if (panelOpen) {
            // Tapping outside the panel closes it.
            Box(
                modifier = Modifier.fillMaxSize().clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { panelOpen = false },
            )
        }
        val sideways = landscape && !tablet
        val panelTop: Dp = when {
            sideways -> 0.dp
            landscape -> maxHeight * 0.52f
            // Upright: under the video (16:9, centred), leaving at least the lower 45% for channels.
            else -> (maxHeight / 2 + maxWidth * (9f / 32f)).coerceAtMost(maxHeight * 0.55f)
        }
        val panelWidth: Dp = if (sideways) minOf(maxWidth * 0.5f, 420.dp) else maxWidth
        AnimatedVisibility(
            visible = panelOpen,
            enter = if (sideways) slideInHorizontally { it } else slideInVertically { it },
            exit = if (sideways) slideOutHorizontally { it } else slideOutVertically { it },
            modifier = Modifier.align(if (sideways) Alignment.TopEnd else Alignment.BottomCenter),
        ) {
            val shape = if (sideways) RoundedCornerShape(topStart = NuvioTokens.Radius.xl, bottomStart = NuvioTokens.Radius.xl)
            else RoundedCornerShape(topStart = NuvioTokens.Radius.xl, topEnd = NuvioTokens.Radius.xl)
            Column(
                modifier = Modifier
                    .width(panelWidth)
                    .height(maxHeight - panelTop)
                    .clip(shape)
                    .background(tokens.colors.background.copy(alpha = 0.95f))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                    .safeDrawingPadding()
                    .padding(top = NuvioTokens.Space.s8),
            ) {
                if (panel == OverlayPanel.MATCH_CENTER) {
                    openedMatchId?.let { eventId ->
                        MobileSportsMatchCenter(
                            eventId = eventId,
                            settings = sportsSettings,
                            use24h = liveSettings.use24HourClock,
                            active = matchCenterOpen && enabled && matchCenterEnabled,
                            onClose = { panelOpen = false },
                        )
                    }
                } else if (panel == OverlayPanel.BACKUPS) {
                    BackupsPanel(backups, backupSections, currentKey, onClose = { panelOpen = false }) { c ->
                        onSwitch(c, if (c.sourceId == SportsAddonSource.SOURCE_ID) backups.gameTitle else nowTitle(c))
                    }
                } else {
                // Groups, then the Channels / Guide switch.
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    LazyRow(
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = NuvioTokens.Space.s10),
                        horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s6),
                    ) {
                        items(sections, key = { it.group.id }) { s ->
                            PanelPill(s.group.title, selected = s.group.id == section?.group?.id) { groupId = s.group.id }
                        }
                    }
                    Box(
                        modifier = Modifier.padding(end = NuvioTokens.Space.s8).size(34.dp).clip(CircleShape)
                            .background(tokens.colors.surface).clickable { panelOpen = false },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Filled.Close, contentDescription = stringResource(Res.string.action_close), tint = tokens.colors.textPrimary, modifier = Modifier.size(NuvioTokens.Icon.sm))
                    }
                }
                Row(
                    modifier = Modifier.padding(horizontal = NuvioTokens.Space.s10, vertical = NuvioTokens.Space.s8)
                        .clip(RoundedCornerShape(NuvioTokens.Radius.md)).background(tokens.colors.surface).padding(NuvioTokens.Space.s2),
                ) {
                    SegmentButton(stringResource(Res.string.livetv_player_channels), selected = !guide, modifier = Modifier.weight(1f)) { showGuide = false }
                    SegmentButton(stringResource(Res.string.livetv_player_guide), selected = guide, modifier = Modifier.weight(1f)) { showGuide = true }
                }
                val channels = section?.channels.orEmpty()
                if (guide) {
                    MiniGuide(channels, currentKey, now, onSwitch = { c, t -> onSwitch(c, t) })
                } else {
                    val start = channels.indexOfFirst { it.key == currentKey }.coerceAtLeast(0)
                    val listState = rememberLazyListState(initialFirstVisibleItemIndex = start)
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = NuvioTokens.Space.s10, end = NuvioTokens.Space.s10, bottom = NuvioTokens.Space.s12),
                        verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s6),
                    ) {
                        items(channels, key = { it.key }) { c ->
                            val nn = programs[c.key]?.let { list -> list.firstOrNull { it.startMs <= now && it.stopMs > now } }
                            PanelChannelRow(c, nn, now, playing = c.key == currentKey) { onSwitch(c, nn?.title) }
                        }
                    }
                }
                }
            }
        }
    }
}

/** The goal pop-up's content: which game, who scored, and (when known) their place in the live table. */
private data class GoalNote(val event: SportsEvent, val team: TeamInfo, val place: Int?)

@Composable
private fun GoalPopup(n: GoalNote, onClick: () -> Unit) {
    val tokens = MaterialTheme.nuvio
    val sport = SportsCatalog.league(n.event.leagueId)?.sport
    val sides = if (sport != null) n.event.ordered(sport) else n.event.sides
    val goal = sport == Sport.FOOTBALL || sport == Sport.HOCKEY || sport == Sport.HANDBALL
    val shape = RoundedCornerShape(NuvioTokens.Radius.lg)
    Column(
        modifier = Modifier.widthIn(max = 300.dp).clip(shape)
            .background(Color.Black.copy(alpha = 0.78f))
            .border(1.dp, tokens.colors.accent.copy(alpha = 0.7f), shape)
            .clickable(onClick = onClick)
            .padding(NuvioTokens.Space.s12),
        verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s4),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8)) {
            Text(
                stringResource(if (goal) Res.string.livetv_goal_title else Res.string.livetv_score_title, n.team.name).uppercase(),
                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Black, color = tokens.colors.accent,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
            )
            n.event.status?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = Color.White, fontWeight = FontWeight.Bold, maxLines = 1) }
        }
        if (sides.size == 2) {
            Text(
                sides.joinToString("  –  ") { s -> "${s.team.abbr.ifBlank { s.team.name }} ${s.score ?: ""}".trim() },
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Black, color = Color.White, maxLines = 1,
            )
        }
        n.place?.let { Text(stringResource(Res.string.livetv_goal_table_place, n.team.name, it), style = MaterialTheme.typography.bodySmall, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Text(stringResource(Res.string.livetv_goal_tap), style = MaterialTheme.typography.labelSmall, color = tokens.colors.textMuted)
    }
}

@Composable
private fun OverlayAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(NuvioTokens.Radius.full)
    Row(
        modifier = Modifier.clip(shape)
            .background(Color.Black.copy(alpha = 0.55f))
            .border(1.dp, Color.White.copy(alpha = 0.2f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = NuvioTokens.Space.s14, vertical = NuvioTokens.Space.s10),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s6),
    ) {
        Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(NuvioTokens.Icon.md))
        Text(label, style = MaterialTheme.typography.labelLarge, color = Color.White, maxLines = 1)
    }
}

@Composable
private fun ChannelBanner(channel: LiveChannel, nowTitle: String?) {
    Row(
        modifier = Modifier.clip(RoundedCornerShape(NuvioTokens.Radius.lg)).background(Color.Black.copy(alpha = 0.6f))
            .padding(horizontal = NuvioTokens.Space.s12, vertical = NuvioTokens.Space.s8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s10),
    ) {
        ChannelLogo(channel, width = 52.dp, height = 34.dp)
        Column {
            Text(channel.number.toString() + "  " + channel.name, style = MaterialTheme.typography.titleSmall, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (nowTitle != null) Text(nowTitle, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.75f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun PanelPill(label: String, selected: Boolean, onClick: () -> Unit) {
    val tokens = MaterialTheme.nuvio
    val shape = RoundedCornerShape(NuvioTokens.Radius.full)
    Text(
        text = label,
        style = MaterialTheme.typography.labelLarge,
        color = if (selected) tokens.colors.onAccent else tokens.colors.textSecondary,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 1,
        modifier = Modifier
            .clip(shape)
            .background(if (selected) tokens.colors.accent else Color.Transparent)
            .border(1.dp, if (selected) tokens.colors.accent else tokens.colors.textPrimary.copy(alpha = 0.16f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = NuvioTokens.Space.s12, vertical = NuvioTokens.Space.s6),
    )
}

@Composable
private fun SegmentButton(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val tokens = MaterialTheme.nuvio
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(NuvioTokens.Radius.sm))
            .background(if (selected) tokens.colors.surfaceCard else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = NuvioTokens.Space.s6),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (selected) tokens.colors.textPrimary else tokens.colors.textMuted, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
    }
}

@Composable
private fun PanelChannelRow(channel: LiveChannel, now: EpgProgram?, nowMs: Long, playing: Boolean, onClick: () -> Unit) {
    val tokens = MaterialTheme.nuvio
    val settings by LiveTvPreferences.settings.collectAsStateWithLifecycle()
    val shape = RoundedCornerShape(NuvioTokens.Radius.lg)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (playing) tokens.colors.accent.copy(alpha = 0.22f) else tokens.colors.surface)
            .border(if (playing) 1.5.dp else 0.dp, if (playing) tokens.colors.accent else Color.Transparent, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = NuvioTokens.Space.s8, vertical = NuvioTokens.Space.s8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s10),
    ) {
        if (settings.phoneChannelLogos) ChannelLogo(channel, width = 52.dp, height = 36.dp)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s2)) {
            val head = listOfNotNull(
                channel.number.toString().takeIf { settings.phoneChannelNumbers },
                channel.name.takeIf { settings.phoneChannelNames || !settings.phoneChannelLogos },
            ).joinToString("  ")
            if (head.isNotBlank()) Text(head, style = MaterialTheme.typography.bodyMedium, color = tokens.colors.textPrimary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (now != null) {
                Text(com.nuvio.app.features.livetv.record.RecordingRules.shownTitle(now.title), style = MaterialTheme.typography.bodySmall, color = tokens.colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                NuvioProgressBar(progress = now.progress(nowMs), height = NuvioTokens.Space.s3, fillColor = tokens.colors.accent)
            }
        }
    }
}

/** The next few hours for the group's channels: tap a show on now to switch, a later one for its details. */
@Composable
private fun MiniGuide(channels: List<LiveChannel>, currentKey: String?, now: Long, onSwitch: (LiveChannel, String?) -> Unit) {
    val tokens = MaterialTheme.nuvio
    val density = LocalDensity.current
    val from = (now / SLOT_MS) * SLOT_MS
    val to = from + 4 * HOUR_MS
    var programs by remember { mutableStateOf<Map<String, List<EpgProgram>>>(emptyMap()) }
    LaunchedEffect(channels, from) {
        val out = HashMap<String, List<EpgProgram>>()
        channels.map { it.key }.chunked(100).forEach { part ->
            out += LiveTvRepository.programsIn(part, from, to)
            programs = HashMap(out)
        }
    }
    var detail by remember { mutableStateOf<Pair<LiveChannel, EpgProgram>?>(null) }
    val hScroll = rememberScrollState()
    val pxPerMs = with(density) { MiniHourWidth.toPx() } / HOUR_MS

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = NuvioTokens.Space.s10)) {
        Row(modifier = Modifier.fillMaxWidth().height(22.dp)) {
            Spacer(Modifier.width(MiniChannelWidth + NuvioTokens.Space.s6))
            Row(modifier = Modifier.weight(1f).horizontalScroll(hScroll, enabled = false)) {
                var t = from
                while (t < to) {
                    Text(
                        formatClock(t),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (now >= t && now < t + SLOT_MS) tokens.colors.textPrimary else tokens.colors.textMuted,
                        fontWeight = if (now >= t && now < t + SLOT_MS) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.width(MiniHourWidth / 2).padding(start = NuvioTokens.Space.s4),
                        maxLines = 1,
                    )
                    t += SLOT_MS
                }
            }
        }
        val start = channels.indexOfFirst { it.key == currentKey }.coerceAtLeast(0)
        LazyColumn(
            state = rememberLazyListState(initialFirstVisibleItemIndex = start),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = NuvioTokens.Space.s12),
            verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s4),
        ) {
            items(channels, key = { it.key }) { c ->
                MiniGuideRow(c, programs[c.key].orEmpty(), from, to, now, playing = c.key == currentKey, hScroll = hScroll, pxPerMs = pxPerMs,
                    onChannel = { onSwitch(c, programs[c.key]?.firstOrNull { it.startMs <= now && it.stopMs > now }?.title) },
                    onProgram = { p -> if (p.startMs <= now && p.stopMs > now) onSwitch(c, p.title) else detail = c to p },
                )
            }
        }
    }
    detail?.let { (c, p) ->
        val openTitle = com.nuvio.app.features.livetv.multiview.LocalOpenNuvioTitle.current
        val onOpenTitle: ((String, Int, String) -> Unit)? = if (openTitle == null) null else { type, id, name ->
            detail = null
            openTitle(type, id, name)
        }
        ProgramDetailsDialog(
            channel = c, program = p, now = now,
            onDismiss = { detail = null },
            onPlay = { detail = null; onSwitch(c, p.title) },
            onReplay = null,
            onOpenTitle = onOpenTitle,
        )
    }
}

@Composable
private fun MiniGuideRow(
    channel: LiveChannel,
    programs: List<EpgProgram>,
    from: Long,
    to: Long,
    now: Long,
    playing: Boolean,
    hScroll: ScrollState,
    pxPerMs: Float,
    onChannel: () -> Unit,
    onProgram: (EpgProgram) -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    val density = LocalDensity.current
    val shape = RoundedCornerShape(NuvioTokens.Radius.md)
    Row(modifier = Modifier.fillMaxWidth().height(MiniRowHeight), horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s6)) {
        Box(
            modifier = Modifier.width(MiniChannelWidth).fillMaxHeight().clip(shape)
                .background(tokens.colors.surface)
                .border(if (playing) 1.5.dp else 0.dp, if (playing) tokens.colors.accent else Color.Transparent, shape)
                .clickable(onClick = onChannel),
            contentAlignment = Alignment.Center,
        ) {
            ChannelLogo(channel, width = MiniChannelWidth - 8.dp, height = MiniRowHeight - 12.dp)
        }
        Box(modifier = Modifier.weight(1f).fillMaxHeight().horizontalScroll(hScroll)) {
            Box(modifier = Modifier.width(with(density) { ((to - from) * pxPerMs).toDp() }).fillMaxHeight()) {
                programs.forEach { p ->
                    val s = p.startMs.coerceAtLeast(from)
                    val e = p.stopMs.coerceAtMost(to)
                    if (e <= s) return@forEach
                    val x = with(density) { ((s - from) * pxPerMs).toDp() }
                    val w = with(density) { ((e - s) * pxPerMs).toDp() } - 3.dp
                    if (w <= 0.dp) return@forEach
                    val live = p.startMs <= now && p.stopMs > now
                    Box(
                        modifier = Modifier.offset(x = x).width(w).fillMaxHeight().clip(shape)
                            .background(if (live) tokens.colors.accent.copy(alpha = 0.25f) else tokens.colors.surface)
                            .border(1.dp, if (live) tokens.colors.accent.copy(alpha = 0.45f) else Color.Transparent, shape)
                            .clickable { onProgram(p) }
                            .padding(horizontal = NuvioTokens.Space.s8, vertical = NuvioTokens.Space.s4),
                    ) {
                        Column {
                            Text(com.nuvio.app.features.livetv.record.RecordingRules.shownTitle(p.title), style = MaterialTheme.typography.bodySmall, color = tokens.colors.textPrimary, fontWeight = if (live) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (w > 60.dp) Text(formatClock(p.startMs), style = MaterialTheme.typography.labelSmall, color = tokens.colors.textMuted, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

/** What the player's Backups list offers for the channel playing. */
private data class PlayerBackups(
    val eventId: String?,
    val gameTitle: String?,
    /** Other channels showing the game; the text is the add-on's line ("From HighFly") for add-on streams. */
    val gameChannels: List<Pair<LiveChannel, String?>>,
    /** The same channel from your other playlists. */
    val copies: List<LiveChannel>,
) {
    val isEmpty: Boolean get() = gameChannels.isEmpty() && copies.isEmpty()
    companion object { val NONE = PlayerBackups(null, null, emptyList(), emptyList()) }
}

/** Locked groups and adult channels stay out of the Backups list until unlocked, like everywhere else. */
private fun lockedAway(
    c: LiveChannel,
    user: com.nuvio.app.features.livetv.model.LiveUserState,
    live: com.nuvio.app.features.livetv.model.LiveTvSettings,
    unlocked: Set<String>,
): Boolean {
    if (!ParentalControls.enabled(live) || c.groupId in unlocked) return false
    return c.groupId in user.lockedGroups ||
        (live.lockAdultContent && (ParentalControls.isAdult(c.group) || ParentalControls.isAdult(c.name)))
}

@Composable
private fun BackupsPanel(
    backups: PlayerBackups,
    sections: List<BackupSection>,
    currentKey: String?,
    onClose: () -> Unit,
    onPick: (LiveChannel) -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    // Add-on streams' line ("Add-on stream · HighFly"), and the playing channel's own copies
    // ("Same channel") when the game's other channels share the list.
    val addonLines = remember(backups) { backups.gameChannels.filter { it.second != null }.mapTo(HashSet()) { it.first.key } }
    val sameChannel = remember(backups) { if (backups.gameChannels.isEmpty()) emptySet() else backups.copies.mapTo(HashSet()) { it.key } }
    val gameKeys = remember(backups) { backups.gameChannels.mapTo(HashSet()) { it.first.key } }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(start = NuvioTokens.Space.s14, end = NuvioTokens.Space.s8, bottom = NuvioTokens.Space.s6),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(Res.string.livetv_ui_backups), style = MaterialTheme.typography.titleMedium, color = tokens.colors.textPrimary,
                fontWeight = FontWeight.SemiBold)
            if (backups.gameChannels.isNotEmpty()) {
                Text(stringResource(Res.string.livetv_ui_also_showing, backups.gameTitle ?: stringResource(Res.string.livetv_ui_this_game)),
                    style = MaterialTheme.typography.bodySmall, color = tokens.colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Box(
            modifier = Modifier.size(34.dp).clip(CircleShape).background(tokens.colors.surface).clickable(onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Close, contentDescription = stringResource(Res.string.action_close), tint = tokens.colors.textPrimary, modifier = Modifier.size(NuvioTokens.Icon.sm))
        }
    }
    val addonTag = stringResource(Res.string.livetv_backups_addon_tag)
    val sameTag = stringResource(Res.string.livetv_backups_same_channel)
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = NuvioTokens.Space.s10, end = NuvioTokens.Space.s10, bottom = NuvioTokens.Space.s12),
        verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s6),
    ) {
        for (section in sections) {
            if (section.title.isNotBlank()) item(key = "h:" + section.key) {
                val parts = listOfNotNull(section.title, section.channels.size.toString(), addonTag.takeIf { section.addon })
                BackupsHeading(parts.joinToString(" · "))
            }
            items(section.channels, key = { section.key + "|" + it.key }) { c ->
                val subtitle = when {
                    c.key in addonLines -> stringResource(Res.string.livetv_ui_addon_stream, c.sourceName)
                    c.key in gameKeys -> c.group
                    else -> listOfNotNull(sameTag.takeIf { c.key in sameChannel }, c.sourceName, c.group)
                        .filter { it.isNotBlank() }.distinct().joinToString(" · ")
                }
                BackupRow(c, subtitle = subtitle, playing = c.key == currentKey) { onPick(c) }
            }
        }
    }
}

@Composable
private fun BackupsHeading(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.nuvio.colors.textMuted, fontWeight = FontWeight.SemiBold,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(start = NuvioTokens.Space.s4, top = NuvioTokens.Space.s8, bottom = NuvioTokens.Space.s2))
}

@Composable
private fun BackupRow(channel: LiveChannel, subtitle: String, playing: Boolean, onClick: () -> Unit) {
    val tokens = MaterialTheme.nuvio
    val shape = RoundedCornerShape(NuvioTokens.Radius.lg)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (playing) tokens.colors.accent.copy(alpha = 0.22f) else tokens.colors.surface)
            .border(if (playing) 1.5.dp else 0.dp, if (playing) tokens.colors.accent else Color.Transparent, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = NuvioTokens.Space.s8, vertical = NuvioTokens.Space.s8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s10),
    ) {
        ChannelLogo(channel, width = 52.dp, height = 36.dp)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s2)) {
            Text(channel.name, style = MaterialTheme.typography.bodyMedium, color = tokens.colors.textPrimary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = tokens.colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
