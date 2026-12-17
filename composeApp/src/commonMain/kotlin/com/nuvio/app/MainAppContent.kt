package com.nuvio.app

import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CheckCircleOutline
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.navigation3.ui.NavDisplay
import com.nuvio.app.core.ui.LocalPosterClickAnchor
import com.nuvio.app.core.ui.LocalVerticalBarPadding
import com.nuvio.app.core.ui.collectMappedAsState
import com.nuvio.app.features.usenet.UsenetRepository
import com.nuvio.app.navigation.PosterNavigationState
import com.nuvio.app.navigation.posterNavigationEntry
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.auth.DeviceSessionRegistration
import com.nuvio.app.core.build.AppFeaturePolicy
import com.nuvio.app.core.deeplink.AppDeepLink
import com.nuvio.app.core.deeplink.AppDeepLinkRepository
import com.nuvio.app.core.format.formatReleaseDateForDisplay
import com.nuvio.app.core.network.NetworkCondition
import com.nuvio.app.core.network.NetworkStatusRepository
import com.nuvio.app.core.poster.playbackBackground
import com.nuvio.app.core.sync.AppForegroundMonitor
import com.nuvio.app.core.sync.AppVisibility
import com.nuvio.app.core.sync.ProfileSettingsSync
import com.nuvio.app.core.sync.SyncManager
import com.nuvio.app.core.ui.DisintegrationRequestController
import com.nuvio.app.core.ui.NativeTabBridge
import com.nuvio.app.features.livetv.sports.SportsRepository
import com.nuvio.app.core.ui.NuvioCardDepthSurface
import com.nuvio.app.core.ui.NuvioContinueWatchingActionSheet
import com.nuvio.app.core.ui.NuvioFloatingPrompt
import com.nuvio.app.core.ui.NuvioPosterZoomActionOverlay
import com.nuvio.app.core.ui.NuvioStatusModal
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.NuvioToastHost
import com.nuvio.app.core.ui.PosterZoomAnchor
import com.nuvio.app.core.ui.PosterZoomAnchorHolder
import com.nuvio.app.core.ui.PosterZoomOverlayAction
import com.nuvio.app.core.ui.PosterZoomOverlayExitAnimation
import com.nuvio.app.core.ui.TrackingListPickerDialog
import com.nuvio.app.core.ui.isLiquidGlassNativeTabBarSupported
import com.nuvio.app.core.ui.localizedContinueWatchingSubtitle
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.platformExitApp
import com.nuvio.app.features.addons.AddAddonResult
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.enabledAddons
import com.nuvio.app.features.addons.isWaitingForFirstEnabledManifest
import com.nuvio.app.features.catalog.CatalogTarget
import com.nuvio.app.features.cloud.CloudLibraryContentType
import com.nuvio.app.features.cloud.CloudLibraryFile
import com.nuvio.app.features.cloud.CloudLibraryItem
import com.nuvio.app.features.cloud.CloudLibraryPlaybackResult
import com.nuvio.app.features.cloud.CloudLibraryPlaybackTargetLookupResult
import com.nuvio.app.features.cloud.CloudLibraryRepository
import com.nuvio.app.features.cloud.cloudLibraryDisplayArtworkUrl
import com.nuvio.app.features.cloud.playbackVideoId
import com.nuvio.app.features.cloud.providerPosterUrl
import com.nuvio.app.features.collection.CollectionRepository
import com.nuvio.app.features.collection.CollectionSyncService
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.MetaScreenSettingsRepository
import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadSubtitles
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.home.HomeCatalogSection
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.home.HomeCatalogSettingsRepository
import com.nuvio.app.features.home.HomeRepository
import com.nuvio.app.features.home.buildAddonCatalogRefreshSignature
import com.nuvio.app.features.home.buildHomeCatalogDefinitions
import com.nuvio.app.features.home.opensDetails
import com.nuvio.app.features.home.components.shouldBlurContinueWatchingArtwork
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.library.LibrarySection
import com.nuvio.app.features.library.rememberLibrarySectionTitleResolver
import com.nuvio.app.features.library.LibrarySortOption
import com.nuvio.app.features.library.LibrarySourceMode
import com.nuvio.app.features.library.PendingTrackingMembershipRemoval
import com.nuvio.app.features.library.TrackingMembershipRemovalConfirmationHost
import com.nuvio.app.features.library.executeTrackingMembershipOperation
import com.nuvio.app.features.library.librarySectionItemKey
import com.nuvio.app.features.library.showTrackingMembershipRewriteFeedback
import com.nuvio.app.features.library.toLibraryItem
import com.nuvio.app.features.library.toMetaPreview
import com.nuvio.app.features.membership.MemberAccessRepository
import com.nuvio.app.features.notifications.EpisodeReleaseNotificationsRepository
import com.nuvio.app.features.p2p.P2pSettingsRepository
import com.nuvio.app.features.usenet.UsenetPlayback
import com.nuvio.app.features.party.PartyEvent
import com.nuvio.app.features.party.PartyMedia
import com.nuvio.app.features.party.PartyRepository
import com.nuvio.app.features.party.PartyScreen
import com.nuvio.app.features.party.PartySync
import com.nuvio.app.features.player.ExternalPlayerIntentResult
import com.nuvio.app.features.player.externalPlaybackSession
import com.nuvio.app.features.player.infusePlaybackCallbacks
import com.nuvio.app.features.player.recordExternalPlaybackProgress
import com.nuvio.app.features.player.ExternalPlayerPlatform
import com.nuvio.app.features.livetv.model.EpgProgram
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.player.LiveTvPlayback
import com.nuvio.app.features.livetv.player.PendingLiveTvLaunch
import com.nuvio.app.features.livetv.multiview.MultiviewScreen
import com.nuvio.app.features.livetv.multiview.MultiviewSession
import com.nuvio.app.features.livetv.multiview.LocalOpenMultiview
import com.nuvio.app.features.livetv.multiview.LocalOpenNuvioTitle
import com.nuvio.app.features.livetv.multiview.MultiviewQueue
import com.nuvio.app.features.livetv.sports.SportsWatchController
import com.nuvio.app.features.livetv.multiview.isMultiviewSupported
import com.nuvio.app.features.livetv.ui.LiveTvCloudSyncPrompts
import com.nuvio.app.features.livetv.ui.LiveTvGuideScreen
import com.nuvio.app.features.livetv.ui.OnDemandActions
import com.nuvio.app.features.livetv.ui.OnDemandScreen
import com.nuvio.app.features.livetv.ui.OnDemandSeeAllScreen
import com.nuvio.app.features.livetv.ui.CalendarScreen
import com.nuvio.app.features.livetv.ui.RecordingsScreen
import com.nuvio.app.features.livetv.ui.LiveTvManageScreen
import com.nuvio.app.features.livetv.ui.sports.SportsActions
import com.nuvio.app.features.livetv.ui.sports.SportsGameScreen
import com.nuvio.app.features.livetv.ui.sports.SportsLeagueScreen
import com.nuvio.app.features.livetv.ui.sports.SportsScreen
import com.nuvio.app.features.livetv.LiveTvDeepLinks
import com.nuvio.app.features.livetv.LiveTvLink
import com.nuvio.app.features.livetv.data.LiveTvRepository
import com.nuvio.app.features.livetv.record.LiveTvRecorder
import com.nuvio.app.features.livetv.record.LiveTvRecording
import com.nuvio.app.features.player.PlayerLaunch
import com.nuvio.app.features.player.PlayerLaunchStore
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.player.SubtitleLanguageOption
import com.nuvio.app.features.player.prepareExternalPlayerLaunch
import com.nuvio.app.features.player.LockPlayerToLandscape
import com.nuvio.app.features.player.HidePlayerSystemBars
import com.nuvio.app.features.player.rememberExternalPlayerLauncher
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.settings.AccountSettingsScreen
import com.nuvio.app.features.settings.AddonsSettingsScreen
import com.nuvio.app.features.settings.ContinueWatchingSettingsScreen
import com.nuvio.app.features.settings.HomescreenSettingsScreen
import com.nuvio.app.features.settings.LicensesAttributionsSettingsScreen
import com.nuvio.app.features.settings.MetaScreenSettingsScreen
import com.nuvio.app.features.settings.PluginsSettingsScreen
import com.nuvio.app.features.settings.SupportersContributorsSettingsScreen
import com.nuvio.app.features.settings.ThemeSettingsRepository
import com.nuvio.app.features.streams.BingeGroupCacheRepository
import com.nuvio.app.features.streams.StreamAutoPlayPolicy
import com.nuvio.app.features.streams.StreamLaunch
import com.nuvio.app.features.streams.PlaybackAvailability
import com.nuvio.app.features.streams.rememberPlaybackAvailability
import com.nuvio.app.features.streams.StreamLaunchStore
import com.nuvio.app.features.streams.StreamsRepository
import com.nuvio.app.features.tracking.TrackingLibraryTab
import com.nuvio.app.features.tracking.TrackingMembershipApplyResult
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.toggleTrackingLibraryMembership
import com.nuvio.app.features.updater.AppUpdaterHost
import com.nuvio.app.features.updater.AppUpdaterPlatform
import com.nuvio.app.features.updater.rememberAppUpdaterController
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watching.application.WatchingActions
import com.nuvio.app.features.watching.application.WatchingState
import com.nuvio.app.features.watching.application.canMarkWatched
import com.nuvio.app.features.watchprogress.ContinueWatchingItem
import com.nuvio.app.features.watchprogress.ContinueWatchingPreferencesRepository
import com.nuvio.app.features.watchprogress.ResumePromptRepository
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressSourceCoordinator
import com.nuvio.app.features.watchprogress.continueWatchingItemKey
import com.nuvio.app.features.watchprogress.nextUpDismissKey
import com.nuvio.app.features.watchprogress.toContinueWatchingItem
import com.nuvio.app.features.watching.domain.isSeriesLikeWatchingContentType
import com.nuvio.app.navigation.*
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import com.nuvio.app.features.servers.ServerRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString
import nuvio.composeapp.generated.resources.playlist_download_reconnect
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun MainAppContent(
    initialTab: AppScreenTab = AppScreenTab.Home,
    initialRoute: AppRoute = TabsRoute,
    useNativeNavigation: Boolean = false,
    useNativeTabBar: Boolean = false,
    useTabletFloatingTabBar: Boolean = false,
    ownsAppRuntime: Boolean = true,
    onNavigate: ((AppRoute, launchSingleTop: Boolean) -> Unit)? = null,
    onGoBack: (() -> Unit)? = null,
    onReplace: ((AppRoute) -> Unit)? = null,
    onActivate: ((AppScreenTab) -> Unit)? = null,
    onTabTitles: ((home: String, search: String, library: String, profile: String, switchProfile: String, addProfile: String) -> Unit)? = null,
    appGateController: AppGateController? = null,
    onRootContentReady: ((Boolean) -> Unit)? = null,
    onSwitchProfile: () -> Unit = {},
) {
        val navBackStack = rememberNavBackStack(navigationSavedStateConfiguration, initialRoute)
        val coroutineScope = rememberCoroutineScope()
        val pendingLiveTvLaunch = remember(coroutineScope) { PendingLiveTvLaunch(coroutineScope) }
        val pendingRecordingLaunch = remember(coroutineScope) {
            com.nuvio.app.features.livetv.record.documents.RecordingPlaybackCommand(coroutineScope)
        }
        DisposableEffect(pendingRecordingLaunch) { onDispose { pendingRecordingLaunch.cancel() } }
        val posterNavigation = remember { PosterNavigationState() }
        val posterTransitionEnabled by remember {
            MetaScreenSettingsRepository.ensureLoaded()
            MetaScreenSettingsRepository.uiState
        }.collectMappedAsState { it.posterTransitionEnabled }
        val posterNavigationEnabled = supportsPosterNavigationMotion &&
            posterTransitionEnabled && onNavigate == null
        val routeDisposalDecorator = remember {
            RouteDisposalNavEntryDecorator<NavKey> { key ->
                if (key is AppRoute) disposeRoute(key)
            }
        }
        val navController = remember(navBackStack, onNavigate, onGoBack, onReplace, posterNavigationEnabled) {
            NuvioNavigator(
                backStack = navBackStack,
                onExternalNavigate = onNavigate,
                onExternalBack = onGoBack,
                onExternalReplace = onReplace,
                onLocalNavigate = if (posterNavigationEnabled) posterNavigation::navigate else null,
                onLocalPop = if (posterNavigationEnabled) posterNavigation::clear else null,
                beforeNavigate = { route ->
                    if (route is PlayerRoute || route is StreamRoute || route is PartyRoute || route is LiveTvMultiviewRoute) {
                        pendingLiveTvLaunch.cancel()
                    }
                },
            )
        }
        val appUpdaterController = rememberAppUpdaterController()
        if (ownsAppRuntime) {
            remember {
                EpisodeReleaseNotificationsRepository.ensureLoaded()
            }
            remember {
                CollectionSyncService.startObserving()
            }
            remember {
                ProfileSettingsSync.startObserving()
            }
        }
        val hapticFeedback = LocalHapticFeedback.current
        val focusManager = LocalFocusManager.current
        val uriHandler = LocalUriHandler.current
        var selectedTab by rememberSaveable(initialTab) { mutableStateOf(initialTab) }
        var searchFocusRequestCount by remember { mutableStateOf(0) }
        val homeScrollToTopRequests = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
        val searchScrollToTopRequests = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
        val searchListState = rememberLazyListState()
        val libraryScrollToTopRequests = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
        val liveTvScrollToTopRequests = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
        val settingsRootActionRequests = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
        val currentRoute = navBackStack.lastOrNull() as? AppRoute
        LaunchedEffect(currentRoute, posterNavigationEnabled) {
            val request = posterNavigation.active
            if (!posterNavigationEnabled || (request != null && currentRoute != request.to)) posterNavigation.clear()
        }
        LaunchedEffect(posterNavigation.active?.to) {
            posterNavigation.active?.to?.let { route ->
                MetaDetailsRepository.load(route.type, route.id)
            }
        }
        DisposableEffect(posterNavigation) {
            onDispose { posterNavigation.clear() }
        }
        val liquidGlassNativeTabBarEnabled by remember {
            ThemeSettingsRepository.liquidGlassNativeTabBarEnabled
        }.collectAsStateWithLifecycle()
        val liquidGlassNativeTabBarSupported = remember { isLiquidGlassNativeTabBarSupported() }
        var showExitConfirmation by rememberSaveable { mutableStateOf(false) }
        var selectedPosterActionTarget by remember { mutableStateOf<PosterActionTarget?>(null) }
        var selectedPosterAnchor by remember { mutableStateOf<PosterZoomAnchor?>(null) }
        val posterOverlayHazeState = rememberHazeState()
        var selectedContinueWatchingForActions by remember { mutableStateOf<ContinueWatchingItem?>(null) }
        var selectedContinueWatchingZoomAnchor by remember { mutableStateOf<PosterZoomAnchor?>(null) }
        val libraryDisintegrationRequests = remember { DisintegrationRequestController<String>() }
        val continueWatchingDisintegrationRequests = remember { DisintegrationRequestController<String>() }
        var requestedSettingsPageName by rememberSaveable { mutableStateOf<String?>(null) }
        var showLibraryListPicker by remember { mutableStateOf(false) }
        var pickerItem by remember { mutableStateOf<LibraryItem?>(null) }
        var pickerTitle by remember { mutableStateOf("") }
        var pickerTabs by remember { mutableStateOf<List<TrackingLibraryTab>>(emptyList()) }
        var pickerMembership by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
        var pickerPending by remember { mutableStateOf(false) }
        var pickerError by remember { mutableStateOf<String?>(null) }
        var pendingTrackingRemoval by remember { mutableStateOf<PendingTrackingMembershipRemoval?>(null) }
        val trackingListsUpdateFailedMessage = stringResource(Res.string.tracking_lists_update_failed)
        remember { AddonRepository.initialize() }
        val librarySourceMode by remember {
            LibraryRepository.ensureLoaded()
            LibraryRepository.uiState
        }.collectMappedAsState { it.sourceMode }
        val authState by AuthRepository.state.collectAsStateWithLifecycle()
        val openPosterActions: (PosterActionTarget) -> Unit = { target ->
            hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
            focusManager.clearFocus(force = true)
            selectedPosterAnchor = PosterZoomAnchorHolder.consume()
            coroutineScope.launch {
                withFrameNanos { }
                selectedPosterActionTarget = target
            }
        }
        val activeProfileIndex by ProfileRepository.state.collectMappedAsState { it.activeProfile?.profileIndex }
    val playerSettingsUiState by remember {
        PlayerSettingsRepository.ensureLoaded()
        PlayerSettingsRepository.uiState
    }.collectAsStateWithLifecycle()
    val streamAutoPlayEnabled by PlayerSettingsRepository.uiState.collectMappedAsState(
        StreamAutoPlayPolicy::isEffectivelyEnabled,
    )
    var visiblePlayerEntries by remember { mutableIntStateOf(0) }
    var streamLandscapeLoadingVisible by remember(currentRoute) { mutableStateOf(false) }
    if (currentRoute is PlayerRoute || visiblePlayerEntries > 0 || streamLandscapeLoadingVisible ||
        (isMultiviewSupported && currentRoute is LiveTvMultiviewRoute)
    ) {
        LockPlayerToLandscape()
        HidePlayerSystemBars()
    }
    val p2pSettingsUiState by remember {
        P2pSettingsRepository.ensureLoaded()
        P2pSettingsRepository.uiState
    }.collectAsStateWithLifecycle()
    val watchedUiState by remember {
        WatchedRepository.ensureLoaded()
        WatchedRepository.uiState
    }.collectAsStateWithLifecycle()
    val fullyWatchedSeriesKeys by WatchedRepository.fullyWatchedSeriesKeys.collectAsStateWithLifecycle()
    val completedDownloads by remember {
        DownloadsRepository.ensureLoaded()
        DownloadsRepository.shownState
    }.collectMappedAsState { it.completedItems }
    val networkCondition by NetworkStatusRepository.uiState.collectMappedAsState { it.condition }
    val playbackAvailability = rememberPlaybackAvailability()
    val playbackUnavailableMessage = stringResource(Res.string.playback_unavailable_message)
    val downloadedProviderLabel = stringResource(Res.string.provider_downloaded)
    val externalPlayerNotConfiguredText = stringResource(Res.string.external_player_not_configured)
    val externalPlayerUnavailableText = stringResource(Res.string.external_player_unavailable)
    val externalPlayerFailedText = stringResource(Res.string.external_player_failed)
    val failedOpenBrowserText = stringResource(Res.string.settings_trakt_failed_open_browser)
    val cloudLibraryPlayFailedText = stringResource(Res.string.cloud_library_play_failed)
    val cloudLibraryPlayDisabledText = stringResource(Res.string.cloud_library_play_disabled)
    val cloudLibraryPlayNotConnectedText = stringResource(Res.string.cloud_library_play_not_connected)
    val nativeTabHomeTitle = stringResource(Res.string.compose_nav_home)
    val nativeTabSearchTitle = stringResource(Res.string.compose_nav_search)
    val nativeTabLibraryTitle = stringResource(Res.string.compose_nav_library)
    val nativeTabProfileTitle = stringResource(Res.string.compose_nav_profile)
    val nativeSwitchProfileTitle = stringResource(Res.string.compose_settings_root_switch_profile_title)
    val nativeAddProfileTitle = stringResource(Res.string.compose_profile_add_profile)
    val homescreenSettingsTitle = stringResource(Res.string.compose_settings_page_homescreen)
    val metaScreenSettingsTitle = stringResource(Res.string.compose_settings_page_meta_screen)
    val continueWatchingSettingsTitle = stringResource(Res.string.compose_settings_page_continue_watching)
    val debridSettingsTitle = stringResource(Res.string.compose_settings_page_debrid)
    val downloadsTitle = stringResource(Res.string.compose_settings_root_downloads_title)
    val calendarTitle = stringResource(Res.string.calendar_title)
    val addonsSettingsTitle = stringResource(Res.string.compose_settings_page_addons)
    val pluginsSettingsTitle = stringResource(Res.string.compose_settings_page_plugins)
    val accountSettingsTitle = stringResource(Res.string.compose_settings_page_account)
    val supportersSettingsTitle = stringResource(Res.string.compose_settings_page_supporters_contributors)
    val licensesSettingsTitle = stringResource(Res.string.compose_settings_page_licenses_attributions)
    val collectionsTitle = stringResource(Res.string.collections_header)
    val newCollectionTitle = stringResource(Res.string.collections_new)
    val detailsFallbackTitle = stringResource(Res.string.meta_section_details_title)
    val watchPartyTitle = stringResource(Res.string.party_title)
    val liveTvGuideTitle = stringResource(Res.string.livetv_guide)
    val liveTvSettingsTitle = stringResource(Res.string.compose_settings_page_livetv)
    val liveTvCatchupUnavailable = stringResource(Res.string.livetv_catchup_unavailable)
    val liveTvOnDemandTitle = stringResource(Res.string.livetv_on_demand)
    val liveTvRecordingsTitle = stringResource(Res.string.livetv_recordings)
    val liveTvCalendarTitle = stringResource(Res.string.livetv_calendar)
    val liveTvSportsTitle = stringResource(Res.string.livetv_sports)
    val liveTvChannelGone = stringResource(Res.string.livetv_channel_gone)
    val liveTvManageTitle = stringResource(Res.string.livetv_manage)
    val isRemoteLibrarySource = librarySourceMode != LibrarySourceMode.LOCAL
    val appContentGeneration = if (ownsAppRuntime && appGateController != null) {
        val generation by appGateController.contentGeneration.collectAsStateWithLifecycle()
        generation
    } else {
        0
    }
    var initialHomeReady by rememberSaveable(ownsAppRuntime, appContentGeneration) {
        mutableStateOf(!ownsAppRuntime)
    }
    var offlineLaunchRouteHandled by rememberSaveable { mutableStateOf(false) }
    var networkToastBaselineReady by rememberSaveable { mutableStateOf(false) }
    var lastNetworkToastCondition by rememberSaveable { mutableStateOf(NetworkCondition.Unknown.name) }
    var watchSourceReconnectPending by remember { mutableStateOf(false) }
    val serversRevision by remember {
        ServerRepository.ensureLoaded()
        ServerRepository.uiState
    }.collectMappedAsState { it.revision }

    LaunchedEffect(appContentGeneration, serversRevision) {
        if (!ownsAppRuntime) return@LaunchedEffect
        AddonRepository.uiState
            .map { state -> buildAddonCatalogRefreshSignature(state.addons) }
            .distinctUntilChanged()
            .collectLatest {
                val enabledAddons = AddonRepository.uiState.value.addons.enabledAddons()
                if (enabledAddons.isWaitingForFirstEnabledManifest()) return@collectLatest
                val definitions = withContext(Dispatchers.Default) {
                    buildHomeCatalogDefinitions(enabledAddons)
                }
                HomeCatalogSettingsRepository.syncCatalogs(enabledAddons, definitions)
                HomeRepository.refresh(enabledAddons, definitions = definitions)
            }
    }

    fun activateTab(tab: AppScreenTab) {
        if (useNativeNavigation && onActivate != null) {
            onActivate(tab)
        } else {
            selectedTab = tab
        }
    }

    fun handleRootTabClick(tab: AppScreenTab) {
        if (selectedTab != tab) {
            activateTab(tab)
            return
        }

        when (tab) {
            AppScreenTab.Home -> homeScrollToTopRequests.tryEmit(Unit)
            AppScreenTab.Search -> {
                searchFocusRequestCount++
                searchScrollToTopRequests.tryEmit(Unit)
            }
            AppScreenTab.Library -> libraryScrollToTopRequests.tryEmit(Unit)
            AppScreenTab.LiveTv -> liveTvScrollToTopRequests.tryEmit(Unit)
            AppScreenTab.Sports -> Unit // Keep the chosen Sports filter and position on reselect.
            AppScreenTab.Settings -> settingsRootActionRequests.tryEmit(Unit)
        }
    }

    LaunchedEffect(
        liquidGlassNativeTabBarSupported,
        liquidGlassNativeTabBarEnabled,
        useNativeNavigation,
        onActivate,
        initialTab,
        currentRoute,
    ) {
        NativeTabBridge.requestedTabs.collectLatest { requestedTab ->
            val requestedAppTab = requestedTab.toAppScreenTab()
            if (
                useNativeNavigation &&
                currentRoute is TabsRoute &&
                requestedAppTab == selectedTab
            ) {
                handleRootTabClick(requestedAppTab)
            } else if (
                !useNativeNavigation &&
                liquidGlassNativeTabBarSupported &&
                liquidGlassNativeTabBarEnabled
            ) {
                handleRootTabClick(requestedAppTab)
            }
        }
    }

    LaunchedEffect(
        nativeTabHomeTitle,
        nativeTabSearchTitle,
        nativeTabLibraryTitle,
        nativeTabProfileTitle,
        nativeSwitchProfileTitle,
        nativeAddProfileTitle,
        onTabTitles,
    ) {
        NativeTabBridge.publishTabTitles(
            home = nativeTabHomeTitle,
            search = nativeTabSearchTitle,
            library = nativeTabLibraryTitle,
            profile = nativeTabProfileTitle,
        )
        onTabTitles?.invoke(
            nativeTabHomeTitle,
            nativeTabSearchTitle,
            nativeTabLibraryTitle,
            nativeTabProfileTitle,
            nativeSwitchProfileTitle,
            nativeAddProfileTitle,
        )
    }

    LaunchedEffect(initialTab) {
        snapshotFlow { selectedTab }.collectLatest { tab ->
            NativeTabBridge.publishSelectedTab(tab.toNativeNavigationTab())
            if (tab != AppScreenTab.Search) {
                searchFocusRequestCount = 0
            }
        }
    }

    var profileSwitchLoading by remember { mutableStateOf(false) }

    val rootContentReady = !ownsAppRuntime || (initialHomeReady && !profileSwitchLoading)

    LaunchedEffect(
        rootContentReady,
        ownsAppRuntime,
        onRootContentReady,
    ) {
        if (ownsAppRuntime) {
            onRootContentReady?.invoke(rootContentReady)
            // Live TV hook: start-up reads (saved channels and guide, Sports' other leagues) wait for this.
            if (rootContentReady) com.nuvio.app.features.livetv.AppSettled.markDrawn()
        }
    }

    LaunchedEffect(
        currentRoute,
        liquidGlassNativeTabBarSupported,
        liquidGlassNativeTabBarEnabled,
        initialHomeReady,
        profileSwitchLoading,
        useNativeNavigation,
    ) {
        val visible = !useNativeNavigation &&
            liquidGlassNativeTabBarSupported &&
            liquidGlassNativeTabBarEnabled &&
            initialHomeReady &&
            !profileSwitchLoading &&
            currentRoute is TabsRoute
        NativeTabBridge.publishTabBarVisible(visible)
    }

    DisposableEffect(Unit) {
        onDispose {
            NativeTabBridge.publishTabBarVisible(false)
        }
    }

    LaunchedEffect(appContentGeneration) {
        if (!ownsAppRuntime) return@LaunchedEffect
        NetworkStatusRepository.ensureStarted()
        EpisodeReleaseNotificationsRepository.refreshAsync()
        kotlinx.coroutines.delay(5_000)
        initialHomeReady = true
    }

    LaunchedEffect(networkCondition) {
        if (!ownsAppRuntime) return@LaunchedEffect
        val condition = networkCondition
        if (!networkToastBaselineReady) {
            networkToastBaselineReady = true
            lastNetworkToastCondition = condition.name
            return@LaunchedEffect
        }

        val previousConditionName = lastNetworkToastCondition
        if (previousConditionName == condition.name) return@LaunchedEffect

        when (condition) {
            NetworkCondition.NoInternet -> {
                NuvioToastController.show(getString(Res.string.network_no_internet_connection))
            }

            NetworkCondition.ServersUnreachable -> {
                NuvioToastController.show(getString(Res.string.network_cannot_reach_servers))
            }

            NetworkCondition.Online -> {
                if (
                    previousConditionName == NetworkCondition.NoInternet.name ||
                    previousConditionName == NetworkCondition.ServersUnreachable.name
                ) {
                    MemberAccessRepository.refresh()
                    NuvioToastController.show(getString(Res.string.network_back_online))
                }
            }

            NetworkCondition.Unknown,
            NetworkCondition.Checking,
            -> Unit
        }

        lastNetworkToastCondition = condition.name
    }

    LaunchedEffect(
        networkCondition,
        (authState as? AuthState.Authenticated)?.userId,
        activeProfileIndex,
    ) {
        if (!ownsAppRuntime) return@LaunchedEffect
        when (networkCondition) {
            NetworkCondition.NoInternet,
            NetworkCondition.ServersUnreachable,
            -> watchSourceReconnectPending = true

            NetworkCondition.Online -> {
                if (!watchSourceReconnectPending) return@LaunchedEffect

                val profileId = activeProfileIndex
                    ?: ProfileRepository.activeProfileId
                val authenticatedState = authState as? AuthState.Authenticated
                if (authenticatedState != null && !authenticatedState.isAnonymous) {
                    SyncManager.requestForegroundPull(profileId = profileId)
                    watchSourceReconnectPending = false
                } else {
                    val result = WatchProgressSourceCoordinator.refreshActiveSource(
                        profileId = profileId,
                        force = true,
                    )
                    if (result.succeeded) {
                        watchSourceReconnectPending = false
                    }
                }
            }

            NetworkCondition.Unknown,
            NetworkCondition.Checking,
            -> Unit
        }
    }

    LaunchedEffect(
        initialHomeReady,
        offlineLaunchRouteHandled,
        networkCondition,
        completedDownloads,
    ) {
        if (!ownsAppRuntime) return@LaunchedEffect
        if (!initialHomeReady || offlineLaunchRouteHandled) return@LaunchedEffect

        when (networkCondition) {
            NetworkCondition.Unknown,
            NetworkCondition.Checking,
            -> return@LaunchedEffect

            NetworkCondition.Online -> {
                offlineLaunchRouteHandled = true
            }

            NetworkCondition.NoInternet,
            NetworkCondition.ServersUnreachable,
            -> {
                offlineLaunchRouteHandled = true
                val hasOfflineLibrary = completedDownloads.any {
                    it.folder != null || DownloadsRepository.playableLocalFileUri(it) != null
                }
                if (hasOfflineLibrary) {
                    activateTab(AppScreenTab.Library)
                    navController.navigate(DownloadsRoute(downloadsTitle)) {
                        launchSingleTop = true
                    }
                }
            }
        }
    }

    LaunchedEffect(authState, activeProfileIndex) {
        if (!ownsAppRuntime) return@LaunchedEffect
        val authenticatedState = authState as? AuthState.Authenticated
        val activeProfileId = activeProfileIndex
        val syncProfileId = activeProfileId?.takeIf {
            authenticatedState != null && !authenticatedState.isAnonymous
        }
        syncProfileId?.let(SyncManager::pullAllForProfile)
        try {
            AppForegroundMonitor.events().collect { visibility ->
                when (visibility) {
                    AppVisibility.Foreground -> {
                        UsenetRepository.onAppForegrounded()
                        NetworkStatusRepository.requestForegroundRefresh()
                        DeviceSessionRegistration.registerIfAuthenticated()
                        MemberAccessRepository.refreshIfStale()
                        if (syncProfileId != null) {
                            SyncManager.startPeriodicNuvioSyncPull(syncProfileId)
                            SyncManager.requestForegroundPull(syncProfileId)
                        } else {
                            SyncManager.stopPeriodicNuvioSyncPull()
                        }
                    }
                    AppVisibility.Background -> {
                        // The engine stops unless a session plays; a player in the background keeps it.
                        UsenetRepository.onAppBackgrounded()
                        SyncManager.stopPeriodicNuvioSyncPull()
                    }
                }
            }
        } finally {
            SyncManager.stopPeriodicNuvioSyncPull()
        }
    }
    var resumePromptItem by remember { mutableStateOf<ContinueWatchingItem?>(null) }
    var lastExternalPlayerLaunch by remember { mutableStateOf<PlayerLaunch?>(null) }
    val recordingExternalPlayback = remember {
        com.nuvio.app.features.livetv.record.documents.RecordingDocumentPlayback.externalOwner()
    }
    val activePlaybackProfileId = activeProfileIndex ?: ProfileRepository.activeProfileId
    val recordingProfileSnapshot = ProfileRepository.state.value
    val recordingProfileGeneration = com.nuvio.app.features.livetv.data.LiveTvPreferences.activeProfileGeneration
    LaunchedEffect(activePlaybackProfileId, currentRoute, ownsAppRuntime) { pendingRecordingLaunch.cancel() }
    LaunchedEffect(activePlaybackProfileId) { pendingLiveTvLaunch.cancel() }
    val multiviewSession = remember(activePlaybackProfileId) { MultiviewSession(activePlaybackProfileId) }
    var sportsMultiviewSession by remember(activePlaybackProfileId) { mutableStateOf(MultiviewSession(activePlaybackProfileId)) }
    val launchExternalPlayer = rememberExternalPlayerLauncher { result ->
        recordingExternalPlayback?.finish()
        // Back from the external player: nothing plays its Usenet session any more.
        UsenetPlayback.release(lastExternalPlayerLaunch?.sourceUrl)
        if (result != null) {
            val fallbackSession = lastExternalPlayerLaunch?.externalPlaybackSession()
            coroutineScope.launch {
                recordExternalPlaybackProgress(result, fallbackSession)
                result.callbackId?.let(infusePlaybackCallbacks::consume)
            }
        }
    }
    val continueWatchingPreferencesUiState by remember {
        ContinueWatchingPreferencesRepository.ensureLoaded()
        ContinueWatchingPreferencesRepository.uiState
    }.collectAsStateWithLifecycle()
    val showResumePromptOnLaunch by ContinueWatchingPreferencesRepository.uiState.collectMappedAsState {
        it.showResumePromptOnLaunch
    }

    LaunchedEffect(
        initialHomeReady,
        profileSwitchLoading,
        activeProfileIndex,
        showResumePromptOnLaunch,
    ) {
        if (!ownsAppRuntime) return@LaunchedEffect
        if (!initialHomeReady || profileSwitchLoading) return@LaunchedEffect
        if (resumePromptItem != null) return@LaunchedEffect
        if (currentRoute is StreamRoute || currentRoute is PlayerRoute || currentRoute is PartyRoute ||
            (isMultiviewSupported && currentRoute is LiveTvMultiviewRoute)
        ) return@LaunchedEffect
        if (showResumePromptOnLaunch) {
            resumePromptItem = ResumePromptRepository.consumeResumePrompt()
        }
    }

    LaunchedEffect(currentRoute) {
        val inPlaybackFlow = currentRoute is StreamRoute || currentRoute is PlayerRoute || currentRoute is PartyRoute ||
            (isMultiviewSupported && currentRoute is LiveTvMultiviewRoute)
        if (inPlaybackFlow) {
            resumePromptItem = null
        }
        // Live TV hook: a movie or episode (not a Live TV channel or recording) is open in the player.
        if (ownsAppRuntime) {
            val movie = (currentRoute as? PlayerRoute)?.let {
                com.nuvio.app.features.player.PlayerLaunchStore.contentTypeOf(it.launchId) != LiveTvPlayback.CONTENT_TYPE
            } == true
            com.nuvio.app.features.livetv.data.VideoPlaying.setMovieOpen(movie)
        }
    }

        LaunchedEffect(navController) {
            if (!ownsAppRuntime) return@LaunchedEffect
            AppDeepLinkRepository.pendingDeepLink.collectLatest { deepLink ->
                when (deepLink) {
                    is AppDeepLink.Meta -> {
                        activateTab(AppScreenTab.Home)
                        val routeTitle = runCatching {
                            MetaDetailsRepository.fetch(deepLink.type, deepLink.id)?.name
                        }.getOrNull().orEmpty().ifBlank { detailsFallbackTitle }
                        navController.navigate(
                            DetailRoute(
                                type = deepLink.type,
                                id = deepLink.id,
                                title = routeTitle,
                            )
                        ) {
                            launchSingleTop = true
                        }
                        AppDeepLinkRepository.markConsumed(deepLink)
                    }

                    is AppDeepLink.AddonInstall -> {
                        activateTab(AppScreenTab.Settings)
                        navController.navigate(AddonsSettingsRoute(addonsSettingsTitle)) {
                            launchSingleTop = true
                        }
                        NuvioToastController.show(getString(Res.string.addons_modal_checking_title))
                        AddonRepository.initialize()
                        when (val result = AddonRepository.addAddon(deepLink.manifestUrl)) {
                            is AddAddonResult.Success -> {
                                NuvioToastController.show(
                                    getString(Res.string.addons_modal_success_message, result.manifest.name),
                                )
                            }

                            is AddAddonResult.TrackingConsentRequired -> {
                                AddonRepository.requestTrackingConsent(result.manifest)
                            }

                            is AddAddonResult.Error -> {
                                NuvioToastController.show(result.message)
                            }
                        }
                        AppDeepLinkRepository.markConsumed(deepLink)
                    }

                    AppDeepLink.Downloads -> {
                        activateTab(AppScreenTab.Library)
                        navController.navigate(DownloadsRoute(downloadsTitle)) {
                            launchSingleTop = true
                        }
                        AppDeepLinkRepository.markConsumed(deepLink)
                    }

                    is AppDeepLink.Party -> {
                        appGateController?.appReady?.first { it }
                        navController.navigate(PartyRoute(code = deepLink.code, title = watchPartyTitle)) {
                            launchSingleTop = true
                        }
                        AppDeepLinkRepository.markConsumed(deepLink)
                    }

                    null -> Unit
                }
            }
        }

        suspend fun launchPreparedExternalPlayer(
            launch: PlayerLaunch,
            intent: ExternalPlayerIntentResult.Success,
        ): Boolean {
            val open = {
                lastExternalPlayerLaunch = launch
                launchExternalPlayer(intent)
            }
            return recordingExternalPlayback?.launch(launch.sourceUrl, open) ?: open()
        }

        suspend fun openExternalPlayback(launch: PlayerLaunch): Boolean {
            if (launch.stalkerMediaPolicy != null) {
                NuvioToastController.show(com.nuvio.app.features.livetv.stalker.StalkerPlaybackSupport.ENGINE)
                return false
            }
            pendingLiveTvLaunch.cancel()

            val bingeGroup = launch.bingeGroup
            if (bingeGroup != null && launch.parentMetaId.isNotBlank()) {
                BingeGroupCacheRepository.save(launch.parentMetaId, bingeGroup)
            }

            val baseRequest = launch.toExternalPlayerPlaybackRequest()
            val shouldForwardSubtitles = playerSettingsUiState.externalPlayerForwardSubtitles &&
                !playerSettingsUiState.preferredSubtitleLanguage.equals(SubtitleLanguageOption.NONE, ignoreCase = true)
            val shouldSendSkipSegments = playerSettingsUiState.externalPlayerSendSkipSegments
            if (shouldForwardSubtitles) {
                StreamsRepository.setOverlayVisible(true, getString(Res.string.streams_loading_subtitles))
            } else if (shouldSendSkipSegments) {
                StreamsRepository.setOverlayVisible(true, getString(Res.string.streams_loading_skip_segments))
            }
            val enrichedRequest = prepareExternalPlayerLaunch(
                request = baseRequest,
                type = launch.contentType ?: launch.parentMetaType,
                videoId = launch.videoId ?: launch.parentMetaId,
                contentId = launch.parentMetaId,
                forwardSubtitles = playerSettingsUiState.externalPlayerForwardSubtitles,
                sendSkipSegments = shouldSendSkipSegments,
                preferredLanguage = playerSettingsUiState.preferredSubtitleLanguage,
                secondaryLanguage = playerSettingsUiState.secondaryPreferredSubtitleLanguage,
                subtitleExtras = launch.subtitleExtras,
                onOverlayMessage = { message -> StreamsRepository.setOverlayVisible(true, message) },
            )
            StreamsRepository.setOverlayVisible(false)
            return when (
                val intentResult = ExternalPlayerPlatform.buildIntent(
                    request = enrichedRequest,
                    playerId = playerSettingsUiState.externalPlayerId,
                )
            ) {
                is ExternalPlayerIntentResult.Success -> {
                    val launched = launchPreparedExternalPlayer(launch, intentResult)
                    if (!launched) {
                        NuvioToastController.show(externalPlayerFailedText)
                    }
                    launched
                }
                ExternalPlayerIntentResult.NotConfigured -> {
                    NuvioToastController.show(externalPlayerNotConfiguredText)
                    false
                }
                ExternalPlayerIntentResult.Failed -> {
                    NuvioToastController.show(externalPlayerFailedText)
                    false
                }
            }.also { launched ->
                // A Usenet session opened for a player that never started has no owner.
                if (!launched) UsenetPlayback.release(launch.sourceUrl)
            }
        }

        fun openDownloadedItem(item: DownloadItem) {
            val sourceUrl = DownloadsRepository.playableLocalFileUri(item)
            if (sourceUrl == null) {
                item.folder?.let { folder ->
                    coroutineScope.launch { NuvioToastController.show(getString(Res.string.playlist_download_reconnect, folder.label)) }
                }
                return
            }
            val resumeEntry = item.videoId
                .takeIf { it.isNotBlank() }
                ?.let(WatchProgressRepository::progressForVideo)
                ?.takeIf { it.isResumable }

            val playerLaunch = PlayerLaunch(
                profileId = activePlaybackProfileId,
                title = item.title,
                sourceUrl = sourceUrl,
                sourceHeaders = emptyMap(),
                sourceResponseHeaders = emptyMap(),
                externalSubtitles = DownloadSubtitles.localSubtitles(sourceUrl),
                streamType = null,
                logo = item.logo,
                poster = item.poster,
                background = item.background,
                seasonNumber = item.seasonNumber,
                episodeNumber = item.episodeNumber,
                episodeTitle = item.episodeTitle,
                episodeThumbnail = item.episodeThumbnail,
                streamTitle = item.streamTitle,
                streamSubtitle = item.streamSubtitle,
                providerName = item.providerName,
                providerAddonId = item.providerAddonId,
                contentType = item.contentType,
                videoId = item.videoId,
                parentMetaId = item.parentMetaId,
                parentMetaType = item.parentMetaType,
                initialPositionMs = resumeEntry?.lastPositionMs?.takeIf { it > 0L } ?: 0L,
                initialProgressFraction = resumeEntry?.progressFraction?.takeIf { it > 0f },
            )
            if (playerSettingsUiState.externalPlayerEnabled) {
                coroutineScope.launch { openExternalPlayback(playerLaunch) }
                return
            }
            val launchId = PlayerLaunchStore.put(playerLaunch)
            navController.navigate(PlayerRoute(launchId = launchId, title = playerLaunch.title))
        }

        fun openLiveChannel(channel: LiveChannel, nowTitle: String?) {
            pendingLiveTvLaunch.start(
                prepare = { LiveTvPlayback.prepare(channel, activePlaybackProfileId, nowTitle?.let { com.nuvio.app.features.livetv.record.RecordingRules.shownTitle(it) }) },
                onPrepared = { result ->
                    result.onSuccess { launchId ->
                        if (launchId != null) navController.navigate(PlayerRoute(launchId = launchId, title = channel.name))
                    }.onFailure { failure ->
                        NuvioToastController.show(when (failure) {
                            is com.nuvio.app.features.livetv.stalker.StalkerRoutingException,
                            is com.nuvio.app.features.livetv.stalker.StalkerRouteMismatchException,
                            is com.nuvio.app.features.livetv.data.AddonChannels.AddonLinkException -> failure.message.orEmpty()
                            else -> "The provider could not open this channel. Check the source and VPN settings."
                        })
                    }
                },
            )
        }

        fun openOnDemandLaunch(playerLaunch: PlayerLaunch) {
            if (playerSettingsUiState.externalPlayerEnabled) {
                coroutineScope.launch { openExternalPlayback(playerLaunch) }
                return
            }
            val launchId = PlayerLaunchStore.put(playerLaunch)
            navController.navigate(PlayerRoute(launchId = launchId, title = playerLaunch.title))
        }

        val onDemandActions = OnDemandActions(
            onPlay = ::openOnDemandLaunch,
            onOpenStreams = { launch ->
                val id = StreamLaunchStore.put(launch)
                navController.navigate(StreamRoute(launchId = id, title = launch.title))
            },
            onOpenCatalog = { meta -> navController.navigate(DetailRoute(type = meta.type, id = meta.id, title = meta.name)) },
            onOpenDetails = { type, tmdbId, title -> navController.navigate(DetailRoute(type = type, id = "tmdb:$tmdbId", title = title)) },
            onSeeAll = { kind, categoryUid, title -> navController.navigate(LiveTvOnDemandSeeAllRoute(kind = kind.key, categoryUid = categoryUid, title = title)) },
        )

        androidx.compose.runtime.SideEffect { com.nuvio.app.features.livetv.ui.OnDemandSearchBridge.actions = onDemandActions }

        fun openRecording(rec: LiveTvRecording) {
            val expectedProfile = activePlaybackProfileId
            val expectedState = recordingProfileSnapshot
            val expectedGeneration = recordingProfileGeneration
            val origin = navController.currentRoute
            pendingRecordingLaunch.start(rec,
                current = {
                    ownsAppRuntime && navController.currentRoute === origin &&
                        ProfileRepository.activeProfileId == expectedProfile && ProfileRepository.state.value === expectedState &&
                        com.nuvio.app.features.livetv.data.LiveTvPreferences.activeProfile.value == expectedProfile &&
                        com.nuvio.app.features.livetv.data.LiveTvPreferences.activeProfileGeneration == expectedGeneration
                },
                createLaunch = { recordingUrl ->
                    // Use the poster already found by Recordings, with a bounded lookup.
                    val poster = withTimeoutOrNull(1_500) {
                        runCatching { com.nuvio.app.features.livetv.ui.recordingPosterFor(rec) }.getOrNull()
                    }
                    PlayerLaunch(
                        profileId = expectedProfile,
                        title = rec.title,
                        sourceUrl = recordingUrl,
                        // Network recordings and their offline copies both use HLS.
                        streamType = if (com.nuvio.app.features.livetv.record.NetworkLibrary.isNetwork(rec) ||
                            rec.fileName.endsWith(".m3u8", ignoreCase = true)) "hls" else null,
                        logo = rec.channelLogo,
                        poster = poster ?: rec.channelLogo,
                        streamTitle = rec.title,
                        streamSubtitle = rec.channelName,
                        pauseDescription = rec.description,
                        providerName = rec.channelName,
                        providerAddonId = LiveTvPlayback.PROVIDER_ID + "-recording",
                        contentType = LiveTvPlayback.CONTENT_TYPE,
                        videoId = "recording:" + rec.id,
                        parentMetaId = "recording:" + rec.id,
                        parentMetaType = LiveTvPlayback.CONTENT_TYPE,
                        sourceFilename = rec.fileName,
                        // Carries on from where you got to (on this phone or another device).
                        initialPositionMs = com.nuvio.app.features.livetv.record.RecordingResume.resumePositionMs(rec.id),
                    )
                },
                navigate = { playerLaunch ->
                    val launchId = PlayerLaunchStore.put(playerLaunch)
                    navController.navigate(PlayerRoute(launchId = launchId, title = rec.title))
                },
                onError = { error -> coroutineScope.launch {
                    NuvioToastController.show(error.message ?: getString(Res.string.livetv_recording_open_failed))
                } },
            )
        }

        fun openLiveCatchup(channel: LiveChannel, program: EpgProgram) {
            pendingLiveTvLaunch.start(
                prepare = { LiveTvPlayback.prepareCatchup(channel, program, activePlaybackProfileId) },
                onPrepared = { result ->
                    result.onSuccess { launchId ->
                        if (launchId == null) NuvioToastController.show(liveTvCatchupUnavailable)
                        else navController.navigate(PlayerRoute(launchId = launchId, title = program.title))
                    }.onFailure { failure ->
                        NuvioToastController.show(when (failure) {
                            is com.nuvio.app.features.livetv.stalker.StalkerRoutingException,
                            is com.nuvio.app.features.livetv.stalker.StalkerRouteMismatchException -> failure.message.orEmpty()
                            else -> "The provider could not open this archive. Check the source and VPN settings."
                        })
                    }
                },
            )
        }

        fun openSportsMultiview(channelKey: String? = null) {
            if (!isMultiviewSupported) return
            val watching = SportsWatchController(activePlaybackProfileId)
            val seed = try { watching.seedChannel(channelKey) } finally { watching.close() }
            sportsMultiviewSession = MultiviewSession(activePlaybackProfileId).also { session ->
                if (seed != null) { session.assign(0, seed); session.focus(0) }
            }
            navController.navigate(LiveTvMultiviewRoute(sportsMode = true)) {
                if (navController.currentRoute is PlayerRoute) popUpTo<PlayerRoute> { inclusive = true }
                launchSingleTop = true
            }
        }

        /** The player's Multiview button: the one Multiview, with this channel in the first pane. */
        fun openMultiviewWith(channelKey: String? = null) {
            if (!isMultiviewSupported) return
            // A game's add-on stream is only known to Sports: its Multiview seeds it in the first pane.
            if (channelKey?.startsWith("addon:") == true) {
                openSportsMultiview(channelKey)
                return
            }
            channelKey?.let(MultiviewQueue::addFirst)
            navController.navigate(LiveTvMultiviewRoute()) {
                if (navController.currentRoute is PlayerRoute) popUpTo<PlayerRoute> { inclusive = true }
                launchSingleTop = true
            }
        }

        /** Find in Nuvio from the player's guide: the title's page, in place of the player. */
        fun openNuvioTitleFromPlayer(type: String, tmdbId: Int, title: String) {
            navController.navigate(DetailRoute(type = type, id = "tmdb:$tmdbId", title = title)) {
                if (navController.currentRoute is PlayerRoute) popUpTo<PlayerRoute> { inclusive = true }
                launchSingleTop = true
            }
        }

        val sportsActions = SportsActions(
            onPlay = ::openLiveChannel,
            onPlayCatchup = ::openLiveCatchup,
            onOpenGame = { ev -> navController.navigate(LiveTvSportsGameRoute(eventId = ev.id, title = ev.title)) },
            onOpenLeague = { l -> navController.navigate(LiveTvSportsLeagueRoute(leagueId = l.id, title = l.name)) },
            onOpenMultiview = { openSportsMultiview() },
        )

        // Live TV hook: what Home's Live TV, Sports and On Demand rows open.
        androidx.compose.runtime.SideEffect {
            com.nuvio.app.features.livetv.home.HomeLiveRowActions.apply {
                playChannel = { channel, nowTitle -> openLiveChannel(channel, nowTitle) }
                openGuide = { navController.navigate(LiveTvGuideRoute(liveTvGuideTitle)) }
                openGame = { ev -> navController.navigate(LiveTvSportsGameRoute(eventId = ev.id, title = ev.title)) }
                openMultiview = if (isMultiviewSupported) { key -> openSportsMultiview(key) } else null
                openVodSeeAll = { kind, categoryUid, title ->
                    navController.navigate(LiveTvOnDemandSeeAllRoute(kind = kind.key, categoryUid = categoryUid, title = title))
                }
                // Downloaded and Recordings rows (Back comes back to Home).
                openDownload = { item -> openDownloadedItem(item) }
                openDownloadShow = { showId, title -> navController.navigate(DownloadShowRoute(showId, title)) }
                openDownloads = { navController.navigate(DownloadsRoute(downloadsTitle)) }
                playRecording = { rec -> openRecording(rec) }
                openRecordings = { showKey ->
                    showKey?.let { com.nuvio.app.features.livetv.ui.RecordingsLaunch.openShow(it) }
                    navController.navigate(LiveTvRecordingsRoute(liveTvRecordingsTitle))
                }
            }
        }

        fun openSportsRoot() = navController.openSportsRoot(
            showSportsTab = SportsRepository.settings.value.showInSidebar,
            useNativeNavigation = useNativeNavigation,
            title = liveTvSportsTitle,
            activateTab = ::activateTab,
        )

        // Live TV hook: a reminder or game notification was tapped.
        LaunchedEffect(navController) {
            if (!ownsAppRuntime) return@LaunchedEffect
            LiveTvDeepLinks.pending.collectLatest { link ->
                when (link) {
                    is LiveTvLink.Channel -> {
                        LiveTvRepository.ensureLoaded(updateCheckDelayMs = 0L)
                        val channel = withTimeoutOrNull(15_000L) {
                            LiveTvRepository.displayChannels.first { list -> list.any { it.key == link.key } }
                        }?.firstOrNull { it.key == link.key }
                        if (channel != null) openLiveChannel(channel, null) else NuvioToastController.show(liveTvChannelGone)
                        LiveTvDeepLinks.consume(link)
                    }
                    is LiveTvLink.SportsGame -> {
                        navController.openSportsGameNotification(
                            eventId = link.eventId,
                            title = liveTvSportsTitle,
                            showSportsTab = SportsRepository.settings.value.showInSidebar,
                            useNativeNavigation = useNativeNavigation,
                            activateTab = ::activateTab,
                        )
                        LiveTvDeepLinks.consume(link)
                    }
                    LiveTvLink.Sports -> {
                        openSportsRoot()
                        LiveTvDeepLinks.consume(link)
                    }
                    null -> Unit
                }
            }
        }

        fun openExternalStreamUrl(url: String): Boolean {
            val opened = runCatching {
                uriHandler.openUri(url)
            }.isSuccess
            if (!opened) {
                NuvioToastController.show(failedOpenBrowserText)
            }
            return opened
        }

        suspend fun launchCloudLibraryFile(
            item: CloudLibraryItem,
            file: CloudLibraryFile,
            resumePositionMs: Long? = null,
            resumeProgressFraction: Float? = null,
            startFromBeginning: Boolean = false,
        ): Boolean {
            return when (
                val resolved = CloudLibraryRepository.resolvePlayback(
                    item = item,
                    file = file,
                )
            ) {
                is CloudLibraryPlaybackResult.Success -> {
                    val playbackTitle = resolved.filename
                        ?.takeIf { it.isNotBlank() }
                        ?: file.name.ifBlank { item.name }
                    val playerLaunch = PlayerLaunch(
                        profileId = activePlaybackProfileId,
                        title = playbackTitle,
                        sourceUrl = resolved.url,
                        streamTitle = playbackTitle,
                        streamSubtitle = item.name.takeIf { it != playbackTitle },
                        providerName = item.providerName,
                        providerAddonId = "cloud:${item.providerId}",
                        poster = item.providerPosterUrl(),
                        contentType = CloudLibraryContentType,
                        videoId = item.playbackVideoId(file),
                        parentMetaId = item.stableKey,
                        parentMetaType = CloudLibraryContentType,
                        initialPositionMs = if (startFromBeginning) 0L else (resumePositionMs ?: 0L),
                        initialProgressFraction = if (startFromBeginning) null else resumeProgressFraction,
                    )
                    if (playerSettingsUiState.externalPlayerEnabled) {
                        openExternalPlayback(playerLaunch)
                        true
                    } else {
                        val launchId = PlayerLaunchStore.put(playerLaunch)
                        navController.navigate(PlayerRoute(launchId = launchId, title = playerLaunch.title))
                        true
                    }
                }

                else -> false
            }
        }

        fun launchPlaybackWithDownloadPreference(
            type: String,
            videoId: String,
            parentMetaId: String,
            parentMetaType: String,
            title: String,
            logo: String?,
            poster: String?,
            background: String?,
            seasonNumber: Int?,
            episodeNumber: Int?,
            episodeTitle: String?,
            episodeThumbnail: String?,
            pauseDescription: String?,
            resumePositionMs: Long?,
            resumeProgressFraction: Float?,
            manualSelection: Boolean,
            startFromBeginning: Boolean,
            downloadMode: Boolean = false,
        ) {
            val targetResumePositionMs = if (startFromBeginning) 0L else (resumePositionMs ?: 0L)
            val targetResumeProgressFraction = if (startFromBeginning) null else resumeProgressFraction

            if (!downloadMode && !manualSelection) {
                val downloadedItem = DownloadsRepository.findPlayableDownload(
                    parentMetaId = parentMetaId,
                    seasonNumber = seasonNumber,
                    episodeNumber = episodeNumber,
                    videoId = videoId,
                )
                val localSourceUrl = downloadedItem?.let(DownloadsRepository::playableLocalFileUri)
                if (!localSourceUrl.isNullOrBlank()) {
                    val playerLaunch = PlayerLaunch(
                        profileId = activePlaybackProfileId,
                        title = title,
                        sourceUrl = localSourceUrl,
                        sourceHeaders = emptyMap(),
                        sourceResponseHeaders = emptyMap(),
                        externalSubtitles = DownloadSubtitles.localSubtitles(localSourceUrl),
                        logo = logo,
                        poster = poster,
                        background = background,
                        seasonNumber = seasonNumber,
                        episodeNumber = episodeNumber,
                        episodeTitle = episodeTitle,
                        episodeThumbnail = episodeThumbnail,
                        streamTitle = downloadedItem.streamTitle.ifBlank { title },
                        streamSubtitle = downloadedItem.streamSubtitle,
                        pauseDescription = pauseDescription,
                        providerName = downloadedItem.providerName.ifBlank { downloadedProviderLabel },
                        providerAddonId = downloadedItem.providerAddonId,
                        contentType = type,
                        videoId = videoId,
                        parentMetaId = parentMetaId,
                        parentMetaType = parentMetaType,
                        initialPositionMs = targetResumePositionMs,
                        initialProgressFraction = targetResumeProgressFraction,
                    )
                    if (playerSettingsUiState.externalPlayerEnabled) {
                        coroutineScope.launch { openExternalPlayback(playerLaunch) }
                        return
                    }
                    val launchId = PlayerLaunchStore.put(playerLaunch)
                    navController.navigate(PlayerRoute(launchId = launchId, title = playerLaunch.title))
                    return
                }
            }

            if (!downloadMode && !PlaybackAvailability.current().canStream(type, videoId)) {
                NuvioToastController.show(playbackUnavailableMessage)
                return
            }

            val streamLaunchId = StreamLaunchStore.put(
                StreamLaunch(
                    profileId = activePlaybackProfileId,
                    type = type,
                    videoId = videoId,
                    parentMetaId = parentMetaId,
                    parentMetaType = parentMetaType,
                    title = title,
                    logo = logo,
                    poster = poster,
                    background = background,
                    seasonNumber = seasonNumber,
                    episodeNumber = episodeNumber,
                    episodeTitle = episodeTitle,
                    episodeThumbnail = episodeThumbnail,
                    pauseDescription = pauseDescription,
                    resumePositionMs = if (startFromBeginning) 0L else resumePositionMs,
                    resumeProgressFraction = targetResumeProgressFraction,
                    manualSelection = manualSelection,
                    startFromBeginning = startFromBeginning,
                    downloadMode = downloadMode,
                ),
            )
            navController.navigate(
                StreamRoute(launchId = streamLaunchId, title = title),
            )
        }

        fun openPartyMedia(media: PartyMedia) {
            if (navController.currentRoute is PlayerRoute) navController.popBackStack()
            val resumePositionMs = PartyRepository.playback.value
                ?.takeIf { it.mediaKey == null || it.mediaKey == media.key }
                ?.let { PartySync.expectedPositionMs(it, PartyRepository.nowMs()) }
            launchPlaybackWithDownloadPreference(
                type = media.type,
                videoId = media.videoId ?: media.metaId,
                parentMetaId = media.metaId,
                parentMetaType = media.metaType,
                title = media.title,
                logo = media.logo,
                poster = media.poster,
                background = media.background,
                seasonNumber = media.season,
                episodeNumber = media.episode,
                episodeTitle = media.episodeTitle,
                episodeThumbnail = null,
                pauseDescription = null,
                resumePositionMs = resumePositionMs,
                resumeProgressFraction = null,
                manualSelection = true,
                startFromBeginning = resumePositionMs == null,
            )
        }

        val onPlay: ContentPlayAction =
            { type, videoId, parentMetaId, parentMetaType, title, logo, poster, background, seasonNumber, episodeNumber, episodeTitle, episodeThumbnail, pauseDescription, resumePositionMs ->
                launchPlaybackWithDownloadPreference(
                    type = type,
                    videoId = videoId,
                    parentMetaId = parentMetaId,
                    parentMetaType = parentMetaType,
                    title = title,
                    logo = logo,
                    poster = poster,
                    background = background,
                    seasonNumber = seasonNumber,
                    episodeNumber = episodeNumber,
                    episodeTitle = episodeTitle,
                    episodeThumbnail = episodeThumbnail,
                    pauseDescription = pauseDescription,
                    resumePositionMs = resumePositionMs,
                    resumeProgressFraction = null,
                    manualSelection = false,
                    startFromBeginning = false,
                )
            }

        val onPlayManually: ContentPlayAction =
            { type, videoId, parentMetaId, parentMetaType, title, logo, poster, background, seasonNumber, episodeNumber, episodeTitle, episodeThumbnail, pauseDescription, resumePositionMs ->
                launchPlaybackWithDownloadPreference(
                    type = type,
                    videoId = videoId,
                    parentMetaId = parentMetaId,
                    parentMetaType = parentMetaType,
                    title = title,
                    logo = logo,
                    poster = poster,
                    background = background,
                    seasonNumber = seasonNumber,
                    episodeNumber = episodeNumber,
                    episodeTitle = episodeTitle,
                    episodeThumbnail = episodeThumbnail,
                    pauseDescription = pauseDescription,
                    resumePositionMs = resumePositionMs,
                    resumeProgressFraction = null,
                    manualSelection = true,
                    startFromBeginning = false,
                )
            }

        val onDownloadMedia: ContentPlayAction =
            { type, videoId, parentMetaId, parentMetaType, title, logo, poster, background, seasonNumber, episodeNumber, episodeTitle, episodeThumbnail, pauseDescription, _ ->
                launchPlaybackWithDownloadPreference(
                    type = type,
                    videoId = videoId,
                    parentMetaId = parentMetaId,
                    parentMetaType = parentMetaType,
                    title = title,
                    logo = logo,
                    poster = poster,
                    background = background,
                    seasonNumber = seasonNumber,
                    episodeNumber = episodeNumber,
                    episodeTitle = episodeTitle,
                    episodeThumbnail = episodeThumbnail,
                    pauseDescription = pauseDescription,
                    resumePositionMs = null,
                    resumeProgressFraction = null,
                    manualSelection = true,
                    startFromBeginning = false,
                    downloadMode = true,
                )
            }

        fun openPosterDownload(preview: MetaPreview) {
            if (preview.type.isSeriesLikeWatchingContentType()) {
                navController.navigate(
                    DetailRoute(
                        type = preview.type,
                        id = preview.id,
                        title = preview.name,
                        chooseDownloadEpisode = true,
                    ),
                )
            } else {
                onDownloadMedia(
                    preview.type, preview.id, preview.id, preview.type, preview.name,
                    preview.logo, preview.poster, preview.landscapePoster ?: preview.banner,
                    null, null, null, null, preview.description, null,
                )
            }
        }

        LaunchedEffect(Unit) {
            if (!ownsAppRuntime) return@LaunchedEffect
            PartyRepository.events.collect { event ->
                val message = when (event) {
                    is PartyEvent.MemberJoined -> getString(Res.string.party_member_joined, event.name)
                    is PartyEvent.MemberLeft -> getString(Res.string.party_member_left, event.name)
                    PartyEvent.Removed -> getString(Res.string.party_removed)
                    PartyEvent.Ended -> getString(Res.string.party_ended)
                    is PartyEvent.MediaChanged -> getString(Res.string.party_media_changed, event.media.title)
                    is PartyEvent.ControlChanged -> getString(
                        if (event.hostOnly) Res.string.party_control_host_only else Res.string.party_control_everyone,
                    )
                }
                NuvioToastController.show(message)
            }
        }

        val onCatalogClick: (HomeCatalogSection) -> Unit = { section ->
            val launchId = CatalogLaunchStore.put(
                CatalogLaunch(
                    title = section.title,
                    subtitle = section.subtitle,
                    target = section.target,
                ),
            )
            navController.navigate(
                CatalogRoute(
                    launchId = launchId,
                    title = section.title,
                    subtitle = section.subtitle,
                ),
            )
        }

        val librarySectionSubtitle = when (librarySourceMode) {
            LibrarySourceMode.LOCAL -> stringResource(Res.string.compose_catalog_subtitle_library)
            LibrarySourceMode.TRAKT -> stringResource(Res.string.compose_catalog_subtitle_trakt_library)
            LibrarySourceMode.SIMKL -> stringResource(Res.string.compose_catalog_subtitle_simkl_library)
                                    LibrarySourceMode.MDBLIST -> stringResource(Res.string.library_mdblist_title)
        }

        val resolveLibrarySectionTitle = rememberLibrarySectionTitleResolver()

        val onLibrarySectionViewAllClick: (LibrarySection, LibrarySortOption) -> Unit = { section, sortOption ->
            val sectionTitle = resolveLibrarySectionTitle(section.type, section.displayTitle)
            val launchId = CatalogLaunchStore.put(
                CatalogLaunch(
                    title = sectionTitle,
                    subtitle = librarySectionSubtitle,
                    target = CatalogTarget.Library(
                        contentType = section.items.firstOrNull()?.type ?: "movie",
                        sectionType = section.type,
                        sortOption = sortOption,
                    ),
                ),
            )
            navController.navigate(
                CatalogRoute(
                    launchId = launchId,
                    title = sectionTitle,
                    subtitle = librarySectionSubtitle,
                ),
            )
        }

        fun canPlayContinueWatching(item: ContinueWatchingItem): Boolean =
            item.isCloudLibraryContinueWatchingItem() || playbackAvailability.canPlay(
                type = item.parentMetaType,
                videoId = item.videoId,
                parentMetaId = item.parentMetaId,
                seasonNumber = item.seasonNumber,
                episodeNumber = item.episodeNumber,
            )

        fun canSelectContinueWatchingStreams(item: ContinueWatchingItem): Boolean =
            !item.isCloudLibraryContinueWatchingItem() &&
                playbackAvailability.canStream(item.parentMetaType, item.videoId)

        fun openContinueWatchingDownload(item: ContinueWatchingItem) {
            onDownloadMedia(
                item.parentMetaType, item.videoId, item.parentMetaId, item.parentMetaType,
                item.title, item.logo, item.poster, item.background, item.seasonNumber,
                item.episodeNumber, item.episodeTitle, item.episodeThumbnail, item.pauseDescription, null,
            )
        }

        val openContinueWatching: (ContinueWatchingItem, Boolean, Boolean) -> Unit = { item, manualSelection, startFromBeginning ->
            resumePromptItem = null
            if (item.isCloudLibraryContinueWatchingItem()) {
                coroutineScope.launch {
                    when (
                        val lookup = CloudLibraryRepository.findPlaybackTargetForProgressResult(
                            contentId = item.parentMetaId,
                            videoId = item.videoId,
                        )
                    ) {
                        is CloudLibraryPlaybackTargetLookupResult.Found -> {
                            val launched = launchCloudLibraryFile(
                                item = lookup.target.item,
                                file = lookup.target.file,
                                resumePositionMs = item.resumePositionMs,
                                resumeProgressFraction = item.resumeProgressFraction,
                                startFromBeginning = startFromBeginning,
                            )
                            if (!launched) {
                                NuvioToastController.show(cloudLibraryPlayFailedText)
                            }
                        }

                        CloudLibraryPlaybackTargetLookupResult.Disabled -> {
                            NuvioToastController.show(cloudLibraryPlayDisabledText)
                        }

                        is CloudLibraryPlaybackTargetLookupResult.NotConnected -> {
                            val providerName = lookup.providerName?.takeIf { it.isNotBlank() }
                            NuvioToastController.show(
                                providerName?.let { name ->
                                    getString(Res.string.cloud_library_play_provider_not_connected, name)
                                }
                                    ?: cloudLibraryPlayNotConnectedText,
                            )
                        }

                        CloudLibraryPlaybackTargetLookupResult.NotFound -> {
                            NuvioToastController.show(cloudLibraryPlayFailedText)
                        }
                    }
                }
            } else {
                launchPlaybackWithDownloadPreference(
                    type = item.parentMetaType,
                    videoId = item.videoId,
                    parentMetaId = item.parentMetaId,
                    parentMetaType = item.parentMetaType,
                    title = item.title,
                    logo = item.logo,
                    poster = item.poster,
                    background = item.playbackBackground(),
                    seasonNumber = item.seasonNumber,
                    episodeNumber = item.episodeNumber,
                    episodeTitle = item.episodeTitle,
                    episodeThumbnail = item.episodeThumbnail,
                    pauseDescription = item.pauseDescription,
                    resumePositionMs = item.resumePositionMs,
                    resumeProgressFraction = item.resumeProgressFraction,
                    manualSelection = manualSelection,
                    startFromBeginning = startFromBeginning,
                )
            }
        }

        val onContinueWatchingClick: (ContinueWatchingItem) -> Unit = { item ->
            if (
                !item.isCloudLibraryContinueWatchingItem() &&
                continueWatchingPreferencesUiState.clickAction.opensDetails(item)
            ) {
                navController.navigate(
                    DetailRoute(
                        type = item.parentMetaType,
                        id = item.parentMetaId,
                        title = item.title,
                    ),
                )
            } else {
                openContinueWatching(item, false, false)
            }
        }

        val onContinueWatchingStartFromBeginning: (ContinueWatchingItem) -> Unit = { item ->
            openContinueWatching(item, false, true)
        }

        val onContinueWatchingPlayManually: (ContinueWatchingItem) -> Unit = { item ->
            openContinueWatching(item, true, false)
        }

        val onContinueWatchingRemove: (ContinueWatchingItem) -> Unit = { item ->
            continueWatchingDisintegrationRequests.arm(continueWatchingItemKey(item))
            if (item.isNextUp) {
                ContinueWatchingPreferencesRepository.addDismissedNextUpKey(
                    nextUpDismissKey(
                        item.parentMetaId,
                        item.nextUpSeedSeasonNumber,
                        item.nextUpSeedEpisodeNumber,
                    ),
                )
            } else {
                WatchProgressRepository.removeProgress(contentId = item.parentMetaId)
            }
        }

        val onContinueWatchingMarkWatched: (ContinueWatchingItem) -> Unit = { item ->
            continueWatchingDisintegrationRequests.arm(continueWatchingItemKey(item))
            WatchingActions.markContinueWatchingWatched(item)
        }

        val onContinueWatchingLongPress: (ContinueWatchingItem) -> Unit = { item ->
            hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
            val zoomAnchor = PosterZoomAnchorHolder.consume()
            selectedContinueWatchingZoomAnchor = zoomAnchor
            selectedContinueWatchingForActions = item
        }

        LiveTvCloudSyncPrompts()

        AppUpdaterHost(
            controller = appUpdaterController,
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.nuvio.colors.background),
            ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (selectedPosterActionTarget != null || selectedContinueWatchingZoomAnchor != null) {
                            Modifier.hazeSource(state = posterOverlayHazeState)
                        } else {
                            Modifier
                        },
                    )
                    .background(MaterialTheme.nuvio.colors.background),
            ) {
            val verticalBarPadding = LocalVerticalBarPadding.current
            val drawsUnderVerticalBar = currentRoute.drawsUnderVerticalBar(selectedTab)
            SharedTransitionLayout {
                CompositionLocalProvider(
                    LocalOpenMultiview provides ::openMultiviewWith,
                    LocalOpenNuvioTitle provides ::openNuvioTitleFromPlayer,
                    LocalPosterClickAnchor provides if (posterNavigationEnabled) posterNavigation::prepare else null,
                    LocalUseNativeNavigation provides useNativeNavigation,
                    LocalNativeNavigationBarHidden provides (currentRoute?.hidesNavigationBar == true),
                    LocalVerticalBarPadding provides if (drawsUnderVerticalBar) verticalBarPadding else PaddingValues(),
                ) {
                NavDisplay(
                    backStack = navBackStack,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(if (drawsUnderVerticalBar) PaddingValues() else verticalBarPadding),
                    onBack = { navController.popBackStack() },
                    entryDecorators = listOf(
                        rememberSaveableStateHolderNavEntryDecorator<NavKey>(),
                        routeDisposalDecorator,
                    ),
                    sharedTransitionScope = this@SharedTransitionLayout,
                    entryProvider = entryProvider<NavKey> {
                entry<TabsRoute> {
                    MainTabsDestination(
                        selectedTab = selectedTab,
                        initialHomeReady = initialHomeReady,
                        rootRouteActive = currentRoute is TabsRoute,
                        useTabletFloatingTabBar = useTabletFloatingTabBar,
                        useNativeNavigation = useNativeNavigation,
                        useNativeTabBar = useNativeTabBar,
                        liquidGlassNativeTabBarSupported = liquidGlassNativeTabBarSupported,
                        liquidGlassNativeTabBarEnabled = liquidGlassNativeTabBarEnabled,
                        requests = remember(
                            homeScrollToTopRequests,
                            searchScrollToTopRequests,
                            libraryScrollToTopRequests,
                            settingsRootActionRequests,
                            liveTvScrollToTopRequests,
                        ) {
                            AppTabRequests(
                                homeScrollToTopRequests = homeScrollToTopRequests,
                                searchScrollToTopRequests = searchScrollToTopRequests,
                                libraryScrollToTopRequests = libraryScrollToTopRequests,
                                settingsRootActionRequests = settingsRootActionRequests,
                                liveTvScrollToTopRequests = liveTvScrollToTopRequests,
                            )
                        },
                        state = remember(
                            searchListState,
                            appContentGeneration,
                            activeProfileIndex,
                            searchFocusRequestCount,
                            currentRoute is TabsRoute,
                            libraryDisintegrationRequests.current,
                            continueWatchingDisintegrationRequests.current,
                            requestedSettingsPageName,
                        ) {
                            AppTabState(
                                searchListState = searchListState,
                                homeContentGeneration = appContentGeneration,
                                profileId = activeProfileIndex,
                                searchFocusRequestCount = searchFocusRequestCount,
                                rootActionsEnabled = currentRoute is TabsRoute,
                                animateHomeCollectionGifs = currentRoute is TabsRoute,
                                libraryDisintegrationRequest = libraryDisintegrationRequests.current,
                                continueWatchingDisintegrationRequest = continueWatchingDisintegrationRequests.current,
                                requestedSettingsPageName = requestedSettingsPageName,
                            )
                        },
                        actions = { isTabletLayout ->
                            AppTabActions(
                                onCatalogClick = onCatalogClick,
                                onPosterClick = navController::openPreview,
                                onPosterLongClick = { meta ->
                                    openPosterActions(
                                        PosterActionTarget(
                                            preview = meta,
                                            fromHome = selectedTab == AppScreenTab.Home,
                                        ),
                                    )
                                },
                                onLibraryPosterClick = { item ->
                                    navController.navigate(
                                        DetailRoute(type = item.type, id = item.id, title = item.name),
                                    )
                                },
                                onLibraryPosterLongClick = { item, section ->
                                    openPosterActions(
                                        PosterActionTarget(
                                            preview = item.toMetaPreview(),
                                            libraryItem = item,
                                            libraryListKey = section.type,
                                        ),
                                    )
                                },
                                onLibrarySectionViewAllClick = onLibrarySectionViewAllClick,
                                onCloudFilePlay = { item, file ->
                                    coroutineScope.launch {
                                        val resumeItem = WatchProgressRepository
                                            .progressForVideo(
                                                videoId = item.playbackVideoId(file),
                                                parentMetaId = item.id,
                                            )
                                            ?.takeIf { it.isResumable }
                                            ?.toContinueWatchingItem()
                                        if (
                                            !launchCloudLibraryFile(
                                                item = item,
                                                file = file,
                                                resumePositionMs = resumeItem?.resumePositionMs,
                                                resumeProgressFraction = resumeItem?.resumeProgressFraction,
                                            )
                                        ) {
                                            NuvioToastController.show(cloudLibraryPlayFailedText)
                                        }
                                    }
                                },
                                onConnectCloudClick = {
                                    if (useNativeNavigation && !isTabletLayout) {
                                        activateTab(AppScreenTab.Settings)
                                        navController.navigate(
                                            SettingsPageRoute(
                                                pageName = "Debrid",
                                                title = debridSettingsTitle,
                                            )
                                        )
                                    } else {
                                        requestedSettingsPageName = "Debrid"
                                        activateTab(AppScreenTab.Settings)
                                    }
                                },
                                onDownloadsClick = { navController.navigate(DownloadsRoute(downloadsTitle)) },
                                onCalendarClick = { navController.navigate(CalendarRoute(calendarTitle)) },
                                onContinueWatchingClick = onContinueWatchingClick,
                                onContinueWatchingLongPress = onContinueWatchingLongPress,
                                onSwitchProfile = onSwitchProfile,
                                onSettingsPageClick = if (useNativeNavigation && !isTabletLayout) {
                                    { pageName, title, settingTitle ->
                                        navController.navigate(SettingsPageRoute(pageName, title, settingTitle))
                                    }
                                } else {
                                    null
                                },
                                onHomescreenSettingsClick = { navController.navigate(HomescreenSettingsRoute(homescreenSettingsTitle)) },
                                onMetaScreenSettingsClick = { navController.navigate(MetaScreenSettingsRoute(metaScreenSettingsTitle)) },
                                onContinueWatchingSettingsClick = { navController.navigate(ContinueWatchingSettingsRoute(continueWatchingSettingsTitle)) },
                                onAddonsSettingsClick = { navController.navigate(AddonsSettingsRoute(addonsSettingsTitle)) },
                                onPluginsSettingsClick = {
                                    if (AppFeaturePolicy.pluginsEnabled) {
                                        navController.navigate(PluginsSettingsRoute(pluginsSettingsTitle))
                                    }
                                },
                                onAccountSettingsClick = { navController.navigate(AccountSettingsRoute(accountSettingsTitle)) },
                                onSupportersContributorsSettingsClick = {
                                    if (AppFeaturePolicy.supportersContributorsPageEnabled) {
                                        navController.navigate(SupportersContributorsSettingsRoute(supportersSettingsTitle))
                                    }
                                },
                                onLicensesAttributionsSettingsClick = {
                                    navController.navigate(LicensesAttributionsSettingsRoute(licensesSettingsTitle))
                                },
                                onCheckForUpdatesClick = if (AppFeaturePolicy.inAppUpdaterEnabled) {
                                    {
                                        appUpdaterController.checkForUpdates(
                                            force = true,
                                            showNoUpdateFeedback = true,
                                        )
                                    }
                                } else {
                                    null
                                },
                                onTestUpdateBannerClick = if (
                                    AppFeaturePolicy.inAppUpdaterEnabled && AppUpdaterPlatform.isDebugBuild
                                ) {
                                    appUpdaterController::showDebugTestUpdate
                                } else {
                                    null
                                },
                                onCollectionsSettingsClick = { navController.navigate(CollectionsRoute(collectionsTitle)) },
                                onWatchPartySettingsClick = { navController.navigate(PartyRoute(title = watchPartyTitle)) },
                                onLiveTvPlay = ::openLiveChannel,
                                onLiveTvReplay = ::openLiveCatchup,
                                onLiveTvOnDemandClick = { navController.navigate(LiveTvOnDemandRoute(liveTvOnDemandTitle)) },
                                onLiveTvRecordingsClick = { navController.navigate(LiveTvRecordingsRoute(liveTvRecordingsTitle)) },
                                onLiveTvGuideClick = { navController.navigate(LiveTvGuideRoute(liveTvGuideTitle)) },
                                onLiveTvSportsClick = ::openSportsRoot,
                                onSportsBack = { activateTab(AppScreenTab.Home) },
                                sportsActions = sportsActions,
                                onLiveTvMultiviewClick = { navController.navigate(LiveTvMultiviewRoute()) { launchSingleTop = true } },
                                onLiveTvManageClick = { navController.navigate(LiveTvManageRoute(liveTvManageTitle)) },
                                onLiveTvCalendarClick = { navController.navigate(LiveTvCalendarRoute(liveTvCalendarTitle)) },
                                onLiveTvSettingsClick = {
                                    if (useNativeNavigation && !isTabletLayout) {
                                        activateTab(AppScreenTab.Settings)
                                        navController.navigate(SettingsPageRoute(pageName = "LiveTv", title = liveTvSettingsTitle))
                                    } else {
                                        requestedSettingsPageName = "LiveTv"
                                        activateTab(AppScreenTab.Settings)
                                    }
                                },
                                onFolderClick = { collectionId, folderId ->
                                    val folderTitle = CollectionRepository.collections.value
                                        .firstOrNull { it.id == collectionId }
                                        ?.folders
                                        ?.firstOrNull { it.id == folderId }
                                        ?.title
                                        .orEmpty()
                                    navController.navigate(
                                        FolderDetailRoute(
                                            collectionId = collectionId,
                                            folderId = folderId,
                                            title = folderTitle.ifBlank { collectionsTitle },
                                        )
                                    )
                                },
                                onRequestedSettingsPageConsumed = {
                                    requestedSettingsPageName = null
                                },
                                onInitialHomeContentRendered = { initialHomeReady = true },
                            )
                        },
                        onBack = {
                            if (selectedTab != AppScreenTab.Home) {
                                activateTab(AppScreenTab.Home)
                            } else {
                                showExitConfirmation = !showExitConfirmation
                            }
                        },
                        onTabSelected = ::handleRootTabClick,
                        onProfileSelected = { profile ->
                            if (profile.profileIndex != ProfileRepository.state.value.activeProfile?.profileIndex) {
                                profileSwitchLoading = true
                                NativeTabBridge.publishTabBarVisible(false)
                                activateTab(AppScreenTab.Home)
                                ProfileRepository.selectProfile(profile.profileIndex)
                                SyncManager.pullAllForProfile(profile.profileIndex)
                            }
                        },
                        onAddProfileRequested = onSwitchProfile,
                    )
                }
                entry<DetailRoute> { route ->
                    DetailsDestination(
                        route = route,
                        navController = navController,
                        onPlay = onPlay,
                        onPlayManually = onPlayManually,
                        sharedTransitionScope = this@SharedTransitionLayout,
                        animatedVisibilityScope = LocalNavAnimatedContentScope.current,
                        onDownloadEpisode = onDownloadMedia,
                    )
                }
                entry<PersonDetailRoute> { route ->
                    PersonDestination(
                        route = route,
                        navController = navController,
                        sharedTransitionScope = this@SharedTransitionLayout,
                        animatedVisibilityScope = LocalNavAnimatedContentScope.current,
                    )
                }
                entry<EntityBrowseRoute> { route ->
                    EntityDestination(route = route, navController = navController)
                }
                entry<StreamRoute> { route ->
                    StreamDestination(
                        route = route,
                        onLandscapeLoadingChanged = { visible ->
                            if (currentRoute == route) streamLandscapeLoadingVisible = visible
                        },
                        navController = navController,
                        p2pEnabled = p2pSettingsUiState.p2pEnabled,
                        openExternalPlayback = ::openExternalPlayback,
                        openExternalStreamUrl = ::openExternalStreamUrl,
                    )
                }
                entry<PlayerRoute>(
                    metadata = if (isIos) {
                        NavDisplay.transitionSpec {
                            fadeIn(animationSpec = tween(220)) togetherWith
                                fadeOut(animationSpec = tween(220))
                        } + NavDisplay.popTransitionSpec {
                            fadeIn(animationSpec = tween(220)) togetherWith
                                fadeOut(animationSpec = tween(220))
                        }
                    } else {
                        emptyMap()
                    },
                ) { route ->
                    if (!isIos) {
                        DisposableEffect(route) {
                            visiblePlayerEntries += 1
                            onDispose { visiblePlayerEntries -= 1 }
                        }
                    }
                    PlayerDestination(
                        route = route,
                        navController = navController,
                        externalPlayerId = playerSettingsUiState.externalPlayerId,
                        externalPlayerNotConfiguredText = externalPlayerNotConfiguredText,
                        externalPlayerFailedText = externalPlayerFailedText,
                        launchPreparedExternalPlayer = ::launchPreparedExternalPlayer,
                        openExternalStreamUrl = ::openExternalStreamUrl,
                        onOpenPartyMedia = ::openPartyMedia,
                    )
                }
                entry<CatalogRoute> { route ->
                    CatalogDestination(
                        route = route,
                        navController = navController,
                        onPosterLongClick = openPosterActions,
                    )
                }
                entry<HomescreenSettingsRoute> { route ->
                    SettingsDestination(route, navController) { onBack ->
                        HomescreenSettingsScreen(onBack = onBack)
                    }
                }
                entry<MetaScreenSettingsRoute> { route ->
                    SettingsDestination(route, navController) { onBack ->
                        MetaScreenSettingsScreen(onBack = onBack)
                    }
                }
                entry<ContinueWatchingSettingsRoute> { route ->
                    SettingsDestination(route, navController) { onBack ->
                        ContinueWatchingSettingsScreen(onBack = onBack)
                    }
                }
                entry<SettingsPageRoute> { route ->
                    SettingsRootDestination(
                        route = route,
                        navController = navController,
                        useNativeNavigation = useNativeNavigation,
                        collectionsTitle = collectionsTitle,
                        onCheckForUpdates = if (AppFeaturePolicy.inAppUpdaterEnabled) {
                            { appUpdaterController.checkForUpdates(force = true, showNoUpdateFeedback = true) }
                        } else null,
                        onTestUpdateBanner = if (
                            AppFeaturePolicy.inAppUpdaterEnabled && AppUpdaterPlatform.isDebugBuild
                        ) appUpdaterController::showDebugTestUpdate else null,
                    )
                }
                entry<LiveTvGuideRoute> { route ->
                    val onBack = rememberGuardedPopBackStack(navController, route)
                    LiveTvGuideScreen(
                        onBack = onBack,
                        onPlayChannel = ::openLiveChannel,
                        modifier = Modifier.fillMaxSize(),
                        onPlayCatchup = ::openLiveCatchup,
                        onOpenTitle = { type, tmdbId, title -> navController.navigate(DetailRoute(type = type, id = "tmdb:$tmdbId", title = title)) },
                    )
                }
                entry<LiveTvRecordingsRoute> { route ->
                    val onBack = rememberGuardedPopBackStack(navController, route)
                    RecordingsScreen(
                        onBack = onBack,
                        onPlay = ::openRecording,
                        modifier = Modifier.fillMaxSize(),
                        onOpenSettings = { navController.navigate(LiveTvRecordingSettingsRoute()) },
                    )
                }
                entry<LiveTvRecordingSettingsRoute> { route ->
                    val onBack = rememberGuardedPopBackStack(navController, route)
                    com.nuvio.app.features.livetv.ui.LiveTvRecordingSettingsScreen(onBack = onBack)
                }
                entry<LiveTvOnDemandRoute> { route ->
                    val onBack = rememberGuardedPopBackStack(navController, route)
                    OnDemandScreen(onBack = onBack, actions = onDemandActions, modifier = Modifier.fillMaxSize())
                }
                entry<LiveTvCalendarRoute> { route ->
                    val onBack = rememberGuardedPopBackStack(navController, route)
                    CalendarScreen(
                        onBack = onBack,
                        onOpenTitle = { type, id, title -> navController.navigate(DetailRoute(type = type, id = id, title = title)) },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                entry<LiveTvManageRoute> { route ->
                    val onBack = rememberGuardedPopBackStack(navController, route)
                    LiveTvManageScreen(onBack = onBack, modifier = Modifier.fillMaxSize())
                }
                entry<LiveTvSportsRoute> { route ->
                    val onBack = rememberGuardedPopBackStack(navController, route)
                    SportsScreen(onBack = onBack, actions = sportsActions, modifier = Modifier.fillMaxSize())
                }
                entry<LiveTvMultiviewRoute> { route ->
                    val onBack = rememberGuardedPopBackStack(navController, route)
                    MultiviewScreen(
                        onBack = onBack,
                        session = if (route.sportsMode) sportsMultiviewSession else multiviewSession,
                        startOnSports = route.sportsMode,
                        active = currentRoute == route && visiblePlayerEntries == 0,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                entry<LiveTvSportsGameRoute> { route ->
                    val onBack = rememberGuardedPopBackStack(navController, route)
                    SportsGameScreen(
                        eventId = route.eventId,
                        onBack = onBack,
                        actions = sportsActions,
                        modifier = Modifier.fillMaxSize(),
                        active = currentRoute == route && visiblePlayerEntries == 0,
                    )
                }
                entry<LiveTvSportsLeagueRoute> { route ->
                    val onBack = rememberGuardedPopBackStack(navController, route)
                    SportsLeagueScreen(leagueId = route.leagueId, onBack = onBack, actions = sportsActions, modifier = Modifier.fillMaxSize())
                }
                entry<LiveTvOnDemandSeeAllRoute> { route ->
                    val onBack = rememberGuardedPopBackStack(navController, route)
                    OnDemandSeeAllScreen(
                        kindKey = route.kind,
                        categoryUid = route.categoryUid,
                        title = route.title,
                        onBack = onBack,
                        actions = onDemandActions,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                entry<DownloadsRoute> { route ->
                    DownloadsDestination(
                        route = route,
                        navController = navController,
                        useNativeNavigation = useNativeNavigation,
                        onOpenDownload = ::openDownloadedItem,
                    )
                }
                entry<CalendarRoute> { route ->
                    CalendarDestination(route = route, navController = navController)
                }
                entry<DownloadShowRoute> { route ->
                    DownloadShowDestination(
                        route = route,
                        navController = navController,
                        onOpenDownload = ::openDownloadedItem,
                    )
                }
                entry<AddonsSettingsRoute> { route ->
                    SettingsDestination(route, navController) { onBack ->
                        AddonsSettingsScreen(onBack = onBack)
                    }
                }
                if (AppFeaturePolicy.pluginsEnabled) {
                    entry<PluginsSettingsRoute> { route ->
                        SettingsDestination(route, navController) { onBack ->
                            PluginsSettingsScreen(onBack = onBack)
                        }
                    }
                }
                entry<PartyRoute> { route ->
                    SettingsDestination(route, navController) { onBack ->
                        PartyScreen(
                            initialCode = route.code,
                            onBack = onBack,
                            onWatch = ::openPartyMedia,
                        )
                    }
                }
                entry<AccountSettingsRoute> { route ->
                    SettingsDestination(route, navController) { onBack ->
                        AccountSettingsScreen(onBack = onBack)
                    }
                }
                entry<SupportersContributorsSettingsRoute> { route ->
                    SettingsDestination(route, navController) { onBack ->
                        if (AppFeaturePolicy.supportersContributorsPageEnabled) {
                            SupportersContributorsSettingsScreen(onBack = onBack)
                        } else {
                            LaunchedEffect(Unit) { onBack() }
                        }
                    }
                }
                entry<LicensesAttributionsSettingsRoute> { route ->
                    SettingsDestination(route, navController) { onBack ->
                        LicensesAttributionsSettingsScreen(onBack = onBack)
                    }
                }
                entry<CollectionsRoute> { route ->
                    CollectionsDestination(
                        route = route,
                        navController = navController,
                        newCollectionTitle = newCollectionTitle,
                    )
                }
                entry<CollectionEditorRoute> { route ->
                    CollectionEditorDestination(
                        route = route,
                        navController = navController,
                        useNativeNavigation = useNativeNavigation,
                    )
                }
                entry<CollectionEditorPageRoute> { route ->
                    CollectionEditorPageDestination(
                        route = route,
                        navController = navController,
                    )
                }
                entry<FolderDetailRoute> { route ->
                    FolderDestination(
                        route = route,
                        navController = navController,
                        onCatalogClick = onCatalogClick,
                    )
                }
                    }.let { provider ->
                        { key ->
                            routeDisposalDecorator.register(
                                key = key,
                                entry = if (posterNavigationEnabled) {
                                    posterNavigationEntry(key, provider(key), posterNavigation)
                                } else {
                                    provider(key)
                                },
                            )
                        }
                    },
                )
                }
            }
            }

            selectedPosterActionTarget?.let { posterActionTarget ->
                key(posterActionTarget) {
                    val preview = posterActionTarget.preview
                    val isSaved = LibraryRepository.isSaved(preview.id, preview.type)
                    val isWatched = WatchingState.isPosterWatched(
                        watchedKeys = watchedUiState.watchedKeys,
                        item = preview,
                        fullyWatchedSeriesKeys = fullyWatchedSeriesKeys,
                    )
                    val removesFromLibrary = isSaved &&
                        (posterActionTarget.libraryItem != null || !isRemoteLibrarySource)
                    NuvioPosterZoomActionOverlay(
                        imageUrl = selectedPosterAnchor?.imageUrl ?: preview.poster,
                        title = preview.name,
                        subtitle = preview.releaseInfo
                            ?.takeIf { it.isNotBlank() }
                            ?.let { formatReleaseDateForDisplay(it) }
                            ?: preview.type.replaceFirstChar { char ->
                                if (char.isLowerCase()) char.titlecase() else char.toString()
                            },
                        isWatched = isWatched,
                        anchor = selectedPosterAnchor,
                        actions = listOfNotNull(
                            if (posterActionTarget.fromHome &&
                                preview.id.isNotBlank() &&
                                (preview.type.equals("movie", ignoreCase = true) ||
                                    preview.type.isSeriesLikeWatchingContentType())
                            ) {
                                PosterZoomOverlayAction(
                                    icon = Icons.Default.Download,
                                    label = stringResource(
                                        if (preview.type.isSeriesLikeWatchingContentType()) Res.string.home_download_episodes
                                        else Res.string.home_download_movie,
                                    ),
                                    onSelected = { openPosterDownload(preview) },
                                )
                            } else null,
                            PosterZoomOverlayAction(
                                icon = if (isSaved) Icons.Default.DeleteOutline else Icons.Default.Add,
                                label = if (isSaved) {
                                    stringResource(Res.string.hero_remove_from_library)
                                } else {
                                    stringResource(Res.string.hero_add_to_library)
                                },
                                isDestructive = removesFromLibrary,
                                exitAnimation = if (removesFromLibrary && !isRemoteLibrarySource) {
                                    PosterZoomOverlayExitAnimation.DISINTEGRATE
                                } else {
                                    PosterZoomOverlayExitAnimation.COLLAPSE
                                },
                                onSelected = {
                                    val libraryItem = posterActionTarget.libraryItem
                                        ?: preview.toLibraryItem(savedAtEpochMs = 0L)
                                    if (posterActionTarget.libraryItem != null) {
                                        val animationKey = posterActionTarget.libraryListKey
                                            ?.let { listKey -> librarySectionItemKey(listKey, libraryItem) }
                                        if (isRemoteLibrarySource) {
                                            coroutineScope.launch {
                                                val listKey = posterActionTarget.libraryListKey
                                                val removeMembership: suspend (Set<TrackingProviderId>) ->
                                                    TrackingMembershipApplyResult = { confirmedProviders ->
                                                    if (listKey.isNullOrBlank()) {
                                                        val currentMembership = LibraryRepository.getMembershipSnapshot(libraryItem)
                                                        LibraryRepository.applyMembershipChanges(
                                                            item = libraryItem,
                                                            desiredMembership = currentMembership.mapValues { false },
                                                            confirmedRemovalProviders = confirmedProviders,
                                                        )
                                                    } else {
                                                        LibraryRepository.removeFromList(
                                                            item = libraryItem,
                                                            listKey = listKey,
                                                            confirmedRemovalProviders = confirmedProviders,
                                                        )
                                                    }
                                                }
                                                val removeMembershipWithAnimation:
                                                    suspend (Set<TrackingProviderId>) -> TrackingMembershipApplyResult =
                                                    { confirmedProviders ->
                                                        val request = if (removesFromLibrary) {
                                                            animationKey?.let(libraryDisintegrationRequests::arm)
                                                        } else {
                                                            null
                                                        }
                                                        try {
                                                            removeMembership(confirmedProviders).also { result ->
                                                                if (result.requiresRemovalConfirmation && request != null) {
                                                                    libraryDisintegrationRequests.cancel(request)
                                                                }
                                                            }
                                                        } catch (error: Throwable) {
                                                            request?.let(libraryDisintegrationRequests::cancel)
                                                            throw error
                                                        }
                                                    }
                                                executeTrackingMembershipOperation(
                                                    operation = { removeMembershipWithAnimation(emptySet()) },
                                                    onSuccess = { result ->
                                                        if (result.requiresRemovalConfirmation) {
                                                            pendingTrackingRemoval = PendingTrackingMembershipRemoval(
                                                                itemTitle = libraryItem.name,
                                                                confirmations = result.requiredRemovalConfirmations,
                                                                retry = removeMembershipWithAnimation,
                                                                onApplied = {},
                                                                onFailure = { error ->
                                                                    NuvioToastController.show(
                                                                        error.message
                                                                            ?: trackingListsUpdateFailedMessage,
                                                                    )
                                                                },
                                                            )
                                                        }
                                                    },
                                                    onFailure = { error ->
                                                        NuvioToastController.show(
                                                            error.message ?: trackingListsUpdateFailedMessage,
                                                        )
                                                    },
                                                )
                                            }
                                        } else {
                                            if (removesFromLibrary) {
                                                animationKey?.let(libraryDisintegrationRequests::arm)
                                            }
                                            LibraryRepository.remove(libraryItem.id)
                                        }
                                    } else {
                                        if (!isRemoteLibrarySource) {
                                            LibraryRepository.toggleLocalSaved(libraryItem)
                                        } else {
                                            pickerItem = libraryItem
                                            pickerTitle = preview.name
                                            pickerTabs = LibraryRepository.libraryListTabs(libraryItem)
                                            pickerMembership = pickerTabs.associate { it.key to false }
                                            pickerPending = true
                                            pickerError = null
                                            showLibraryListPicker = true
                                            coroutineScope.launch {
                                                runCatching {
                                                    val snapshot = LibraryRepository.getMembershipSnapshot(libraryItem)
                                                    val tabs = LibraryRepository.libraryListTabs(libraryItem)
                                                    pickerTabs = tabs
                                                    pickerMembership = tabs.associate { tab ->
                                                        tab.key to (snapshot[tab.key] == true)
                                                    }
                                                }.onFailure { error ->
                                                    pickerError = error.message ?: getString(Res.string.trakt_lists_load_failed)
                                                }
                                                pickerPending = false
                                            }
                                        }
                                    }
                                },
                            ),
                            PosterZoomOverlayAction(
                                icon = if (isWatched) Icons.Default.CheckCircle else Icons.Default.CheckCircleOutline,
                                label = if (isWatched) {
                                    stringResource(Res.string.hero_mark_unwatched)
                                } else {
                                    stringResource(Res.string.hero_mark_watched)
                                },
                                onSelected = {
                                    coroutineScope.launch {
                                        WatchingActions.togglePosterWatched(preview)
                                    }
                                },
                            ),
                        ),
                        hazeState = posterOverlayHazeState,
                        onDismissed = {
                            selectedPosterActionTarget = null
                            selectedPosterAnchor = null
                        },
                    )
                }
            }

            selectedContinueWatchingForActions?.let { item ->
                selectedContinueWatchingZoomAnchor?.let { anchor ->
                    key(item.videoId, anchor) {
                        val showManualPlayOption = streamAutoPlayEnabled && canSelectContinueWatchingStreams(item)
                        val showDetailsOption = !item.isCloudLibraryContinueWatchingItem()
                        NuvioPosterZoomActionOverlay(
                            imageUrl = cloudLibraryDisplayArtworkUrl(anchor.imageUrl ?: item.poster ?: item.imageUrl),
                            title = item.title,
                            subtitle = localizedContinueWatchingSubtitle(item),
                            blurred = item.shouldBlurContinueWatchingArtwork(
                                blurUnwatchedEpisodes = continueWatchingPreferencesUiState.blurNextUp,
                                useEpisodeThumbnails = continueWatchingPreferencesUiState.useEpisodeThumbnails,
                                artworkUrl = anchor.imageUrl ?: item.poster ?: item.imageUrl,
                            ),
                            depthSurface = NuvioCardDepthSurface.ContinueWatching,
                            anchor = anchor,
                            actions = buildList {
                                if (showDetailsOption) {
                                    add(
                                        PosterZoomOverlayAction(
                                            icon = Icons.Default.Info,
                                            label = stringResource(Res.string.cw_action_go_to_details),
                                            onSelected = {
                                                navController.navigate(
                                                    DetailRoute(
                                                        type = item.parentMetaType,
                                                        id = item.parentMetaId,
                                                        title = item.title,
                                                    ),
                                                )
                                            },
                                        ),
                                    )
                                }
                                if (item.canDownloadFromContinueWatching()) {
                                    add(
                                        PosterZoomOverlayAction(
                                            icon = Icons.Default.Download,
                                            label = stringResource(
                                                if (item.parentMetaType.isSeriesLikeWatchingContentType()) Res.string.home_download_episode
                                                else Res.string.home_download_movie,
                                            ),
                                            onSelected = { openContinueWatchingDownload(item) },
                                        ),
                                    )
                                }
                                if (showManualPlayOption) {
                                    add(
                                        PosterZoomOverlayAction(
                                            icon = Icons.Default.PlayArrow,
                                            label = stringResource(Res.string.play_manually),
                                            onSelected = { onContinueWatchingPlayManually(item) },
                                        ),
                                    )
                                }
                                if (!item.isNextUp && canPlayContinueWatching(item)) {
                                    add(
                                        PosterZoomOverlayAction(
                                            icon = Icons.Default.Replay,
                                            label = stringResource(Res.string.cw_action_start_from_beginning),
                                            onSelected = { onContinueWatchingStartFromBeginning(item) },
                                        ),
                                    )
                                }
                                if (item.canMarkWatched()) {
                                    add(
                                        PosterZoomOverlayAction(
                                            icon = Icons.Default.CheckCircle,
                                            label = stringResource(Res.string.hero_mark_watched),
                                            onSelected = { onContinueWatchingMarkWatched(item) },
                                        ),
                                    )
                                }
                                add(
                                    PosterZoomOverlayAction(
                                        icon = Icons.Default.DeleteOutline,
                                        label = stringResource(Res.string.cw_action_remove),
                                        isDestructive = true,
                                        onSelected = { onContinueWatchingRemove(item) },
                                    ),
                                )
                            },
                            hazeState = posterOverlayHazeState,
                            onDismissed = {
                                selectedContinueWatchingForActions = null
                                selectedContinueWatchingZoomAnchor = null
                            },
                        )
                    }
                }
            }

            NuvioContinueWatchingActionSheet(
                item = selectedContinueWatchingForActions.takeIf { selectedContinueWatchingZoomAnchor == null },
                showManualPlayOption = streamAutoPlayEnabled &&
                    selectedContinueWatchingForActions?.let(::canSelectContinueWatchingStreams) == true,
                showDetailsOption = selectedContinueWatchingForActions?.isCloudLibraryContinueWatchingItem() != true,
                onDismiss = { selectedContinueWatchingForActions = null },
                onOpenDetails = {
                    selectedContinueWatchingForActions?.let { item ->
                        navController.navigate(
                            DetailRoute(
                                type = item.parentMetaType,
                                id = item.parentMetaId,
                                title = item.title,
                            ),
                        )
                    }
                },
                onStartFromBeginning = selectedContinueWatchingForActions
                    ?.takeIf { !it.isNextUp && canPlayContinueWatching(it) }
                    ?.let { item -> { onContinueWatchingStartFromBeginning(item) } },
                onDownload = selectedContinueWatchingForActions
                    ?.takeIf { it.canDownloadFromContinueWatching() }
                    ?.let { item -> { openContinueWatchingDownload(item) } },
                onPlayManually = selectedContinueWatchingForActions
                    ?.let { item -> { onContinueWatchingPlayManually(item) } },
                onMarkWatched = selectedContinueWatchingForActions
                    ?.takeIf { it.canMarkWatched() }
                    ?.let { item -> { onContinueWatchingMarkWatched(item) } },
                onRemove = {
                    selectedContinueWatchingForActions?.let(onContinueWatchingRemove)
                },
            )

            TrackingListPickerDialog(
                visible = showLibraryListPicker,
                title = pickerTitle,
                tabs = pickerTabs,
                membership = pickerMembership,
                isPending = pickerPending,
                errorMessage = pickerError,
                onToggle = { listKey ->
                    pickerMembership = toggleTrackingLibraryMembership(
                        tabs = pickerTabs,
                        membership = pickerMembership,
                        key = listKey,
                    )
                },
                onDismiss = {
                    if (!pickerPending) {
                        showLibraryListPicker = false
                        pickerItem = null
                        pickerError = null
                    }
                },
                onSave = {
                    val item = pickerItem ?: return@TrackingListPickerDialog
                    coroutineScope.launch {
                        pickerPending = true
                        pickerError = null
                        val desiredMembership = pickerMembership.toMap()
                        val applyMembership: suspend (Set<TrackingProviderId>) ->
                            TrackingMembershipApplyResult = { confirmedProviders ->
                            LibraryRepository.applyMembershipChanges(
                                item = item,
                                desiredMembership = desiredMembership,
                                confirmedRemovalProviders = confirmedProviders,
                            )
                        }
                        val completeMembershipUpdate: suspend (TrackingMembershipApplyResult) -> Unit = { result ->
                            showTrackingMembershipRewriteFeedback(result)
                            showLibraryListPicker = false
                            pickerItem = null
                            pickerError = null
                        }
                        executeTrackingMembershipOperation(
                            operation = { applyMembership(emptySet()) },
                            onSuccess = { result ->
                                if (result.requiresRemovalConfirmation) {
                                    pendingTrackingRemoval = PendingTrackingMembershipRemoval(
                                        itemTitle = item.name,
                                        confirmations = result.requiredRemovalConfirmations,
                                        retry = applyMembership,
                                        onApplied = completeMembershipUpdate,
                                        onFailure = { error ->
                                            pickerError = error.message ?: trackingListsUpdateFailedMessage
                                        },
                                    )
                                } else {
                                    completeMembershipUpdate(result)
                                }
                            },
                            onFailure = { error ->
                                pickerError = error.message ?: trackingListsUpdateFailedMessage
                            },
                        )
                        pickerPending = false
                    }
                },
            )

            TrackingMembershipRemovalConfirmationHost(
                pending = pendingTrackingRemoval,
                onPendingChange = { pendingTrackingRemoval = it },
            )

            NuvioStatusModal(
                title = stringResource(Res.string.app_exit_title),
                message = stringResource(Res.string.app_exit_message),
                isVisible = showExitConfirmation,
                confirmText = stringResource(Res.string.action_yes),
                dismissText = stringResource(Res.string.action_no),
                onConfirm = {
                    showExitConfirmation = false
                    platformExitApp()
                },
                onDismiss = {
                    showExitConfirmation = false
                },
            )

            if (profileSwitchLoading) {
                LaunchedEffect(Unit) {
                    kotlinx.coroutines.delay(1200)
                    profileSwitchLoading = false
                }
            }

            NuvioFloatingPrompt(
                visible = resumePromptItem != null,
                imageUrl = resumePromptItem?.poster ?: resumePromptItem?.imageUrl,
                title = resumePromptItem?.title.orEmpty(),
                subtitle = resumePromptItem?.let { localizedContinueWatchingSubtitle(it) }.orEmpty(),
                progressFraction = resumePromptItem?.progressFraction ?: 0f,
                actionLabel = stringResource(Res.string.resume_prompt_action),
                onAction = {
                    val item = resumePromptItem ?: return@NuvioFloatingPrompt
                    resumePromptItem = null
                    openContinueWatching(item, false, false)
                },
                onDismiss = { resumePromptItem = null },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(15f),
            )

            NuvioToastHost(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .zIndex(20f),
            )

            }
        }
}

private fun AppRoute?.drawsUnderVerticalBar(selectedTab: AppScreenTab): Boolean =
    when (this) {
        is DetailRoute, is StreamRoute, is PlayerRoute -> true
        is TabsRoute -> selectedTab == AppScreenTab.Home || selectedTab == AppScreenTab.Library
        else -> false
    }
