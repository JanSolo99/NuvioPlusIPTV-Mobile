package com.nuvio.app.features.livetv.data

import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.livetv_guide_file_other_device
import org.jetbrains.compose.resources.getString
import com.nuvio.app.features.livetv.model.CatchupInfo
import com.nuvio.app.features.livetv.stalker.StalkerGateway
import com.nuvio.app.features.livetv.stalker.StalkerCatalogCache
import com.nuvio.stalker.StalkerConfig
import com.nuvio.stalker.StalkerError
import com.nuvio.stalker.StalkerException
import io.ktor.http.decodeURLQueryComponent
import io.ktor.http.encodeURLParameter
import com.nuvio.app.features.livetv.model.ChannelNameEditor
import com.nuvio.app.features.livetv.model.ChannelPlacement
import com.nuvio.app.features.livetv.model.EpgAssignment
import com.nuvio.app.features.livetv.model.EpgChannelEntry
import com.nuvio.app.features.livetv.model.EpgProgram
import com.nuvio.app.features.livetv.model.EpgSource
import com.nuvio.app.features.livetv.model.EpgSourceChannels
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.model.LiveTvClock
import com.nuvio.app.features.livetv.model.LiveTvLoadReport as REPORT
import com.nuvio.app.features.livetv.model.LiveTvSettings
import com.nuvio.app.features.livetv.model.PlaylistGroupOrder
import com.nuvio.app.features.livetv.model.PlaylistSource
import io.ktor.http.Url
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

data class LiveTvStatus(
    val loading: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    val loadedOnce: Boolean = false,
    /** A routine update (scheduled check, start-up, after a sync): no "working on it" line while channels are on screen. */
    val silent: Boolean = false,
)

/**
 * Live TV's data: downloads playlists (M3U links and Xtream logins) and guides (XMLTV) on a
 * schedule, builds the channel list, matches each channel to its listings and keeps the guide
 * in [EpgStore]. The behaviour and status fields follow the TV app's LiveTvRepository so a
 * setup synced from a TV behaves the same here.
 */
internal object LiveTvRepository {
    private val prefs = LiveTvPreferences
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val xtream = XtreamClient()

    private val _channels = MutableStateFlow<List<LiveChannel>>(emptyList())
    /** Every channel from every enabled playlist, as the playlists have them. */
    val channels: StateFlow<List<LiveChannel>> = _channels.asStateFlow()

    /**
     * Listings around now (a few hours back, half a day ahead), by channel key, title and times
     * only. The full guide is read from [EpgStore] as screens need it.
     */
    private val _programs = MutableStateFlow<Map<String, List<EpgProgram>>>(emptyMap())

    /**
     * Copy spots (see ChannelPlacement) that have a guide picked for that spot alone.
     * Their listings are stored under the spot's own tag; every other spot reads the
     * original channel's listings.
     */
    @kotlin.concurrent.Volatile private var placementGuideKeys: Set<String> = emptySet()

    /** The tag listings are stored under for [key]: the original's, unless this spot has its own guide. */
    private fun guideKeyFor(key: String): String =
        if (key in placementGuideKeys) key else ChannelPlacement.baseKeyOf(key)

    /**
     * The listings screens read, by channel key. A copy spot without a guide of its own
     * shows its original channel's listings, under the spot's tag.
     */
    val programs: StateFlow<Map<String, List<EpgProgram>>> = combine(_programs, prefs.userState) { progs, user ->
        val spots = HashSet<String>()
        user.channelCopies.values.forEach { spots += it }
        user.customGroups.forEach { spots += it.channelKeys }
        user.favorites.forEach { if (ChannelPlacement.isPlacement(it)) spots += it }
        val aliased = spots.filter { it !in user.epgOverrides }
            .mapNotNull { spot -> progs[ChannelPlacement.baseKeyOf(spot)]?.let { spot to it } }
        if (aliased.isEmpty()) progs else progs + aliased
    }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /** Channel key -> the guide channel picked automatically (shown in Assign EPG). */
    private val _autoMatches = MutableStateFlow<Map<String, EpgAssignment>>(emptyMap())
    val autoMatches: StateFlow<Map<String, EpgAssignment>> = _autoMatches.asStateFlow()

    /** Every loaded guide with its channel list (for Assign EPG). */
    private val _epgSources = MutableStateFlow<List<EpgSourceChannels>>(emptyList())
    val epgSources: StateFlow<List<EpgSourceChannels>> = _epgSources.asStateFlow()
    private val _epgListsLoading = MutableStateFlow(false)
    val epgListsLoading: StateFlow<Boolean> = _epgListsLoading.asStateFlow()

    /** Channel key -> logo from the guide it was matched to. */
    private val _epgLogos = MutableStateFlow<Map<String, String>>(emptyMap())
    val epgLogos: StateFlow<Map<String, String>> = _epgLogos.asStateFlow()

    private val _status = MutableStateFlow(LiveTvStatus())
    val status: StateFlow<LiveTvStatus> = _status.asStateFlow()

    /** Goes up each time the stored guide changes (screens reading from [EpgStore] reload). */
    private val _guideGeneration = MutableStateFlow(0)
    val guideGeneration: StateFlow<Int> = _guideGeneration.asStateFlow()

    /**
     * The channel list with your renames, numbers, group names, the channel name editor and
     * logo choices applied: what every screen shows.
     */
    val displayChannels: StateFlow<List<LiveChannel>> = displayChannelChanges(
        _channels, prefs.userState, prefs.settings, _epgLogos,
        prefs.playlists.map { list -> list.filter { it.logoSource == "epg" }.mapTo(HashSet()) { it.id } }.distinctUntilChanged()
    ) { channels, overrides, cleanup, logos, preferEpg ->
        withPickedLogos(withLogos(named(channels, overrides, cleanup.removals, cleanup.cleanGroups), logos, preferEpg), overrides.channelLogos)
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private var initialized = false
    private var firstCheckDone = false
    /** When the last automatic check finished (see [refreshIfStale]). */
    private var lastAutoCheckAt = 0L
    private val embeddedEpgUrls = HashMap<String, List<String>>()
    private var refreshJob: Job? = null

    // ---------------------------------------------------------------- lifecycle

    /** Loads what's saved straight away, then checks for playlist and guide updates. */
    fun ensureLoaded(updateCheckDelayMs: Long = 4_000L) {
        if (initialized) return
        initialized = true
        // Copy spots with a guide of their own, kept up to date for listing lookups.
        scope.launch {
            prefs.userState.collect { user ->
                placementGuideKeys = user.epgOverrides.keys.filterTo(HashSet()) { ChannelPlacement.isPlacement(it) }
            }
        }
        // The servers channels play from get the player's automatic DNS retry.
        scope.launch { channels.collect { LiveTvDns.noteChannels(it) } }
        // Settings left behind by playlists deleted before this was done on delete (or deleted
        // on another device and synced here). Not with no playlists at all: a fresh install or a
        // restore still on its way.
        runCatching {
            val ids = prefs.currentPlaylists().mapTo(HashSet()) { it.id }
            if (ids.isNotEmpty()) {
                val n = prefs.forgetDeletedPlaylists(ids)
                if (n > 0) REPORT.add("Took out $n saved settings for channels and groups of deleted playlists")
            }
        }
        scope.launch {
            // The channel list saved last time goes on screen first; only playlists that changed
            // since are read again (quietly, the channels already showing).
            runCatching { mutex.withLock { runCatching { loadSavedChannels() }; rebuildLocked(waitForMovie = true) } }
            // Copies made before they had tags of their own get them now (once; safe to re-run).
            runCatching {
                val n = prefs.convertCopiesToPlacements(_channels.value)
                if (n > 0) REPORT.add("Copied channels: $n spot(s) given tags of their own, so hiding or deleting the original no longer takes the copy with it")
            }
            // Nothing saved to show yet (first start, or the saved list couldn't be used): read the
            // playlists now rather than wait.
            if (updateCheckDelayMs > 0 && _channels.value.isNotEmpty()) delay(updateCheckDelayMs)
            autoCheck()
            firstCheckDone = true
            // Keep checking while the app stays open: the guide runs out after a day or two.
            while (true) {
                delay(STALE_CHECK_MS)
                autoCheck()
                runCatching { withContext(Dispatchers.Default) { EpgStore.compact() } }
            }
        }
    }

    /** Opening Live TV: update anything past its update time. */
    fun refreshIfStale() {
        if (!firstCheckDone || mutex.isLocked) return
        // Just checked (the start-up check, or Live TV opened a moment ago): nothing can be due yet.
        if (LiveTvClock.nowMs() - lastAutoCheckAt < RECHECK_GAP_MS) return
        scope.launch { autoCheck() }
    }

    /** An automatic check for anything past its update time; remembers when it finished. */
    private suspend fun autoCheck() {
        // Automatic updates (downloading and reading playlists and guides) don't start while a
        // movie or episode plays: they competed with the video for memory and it stalled.
        VideoPlaying.awaitNoMovie()
        try { runCatching { refreshInternal(forcePlaylists = false, forceEpg = false, routine = true) } }
        finally { lastAutoCheckAt = LiveTvClock.nowMs() }
    }

    fun refreshAll(force: Boolean = true) {
        scope.launch { runCatching { refreshInternal(forcePlaylists = force, forceEpg = force) } }
    }

    fun refreshEpgOnly() {
        scope.launch { runCatching { refreshInternal(forcePlaylists = false, forceEpg = true) } }
    }

    /** "Hide Stray Entries" switched: the channel list is made again from the downloaded playlists. */
    fun rebuildChannelList() {
        scope.launch { runCatching { rebuild() } }
    }

    /** After a restore from Google Drive: rebuild from the new sources, downloading what's missing. */
    fun reloadAfterSync(changedPlaylists: Set<String> = emptySet()) {
        scope.launch {
            val stalkerIds = changedPlaylists.filterTo(HashSet()) { id ->
                prefs.currentPlaylists().firstOrNull { it.id == id }?.isStalker == true
            }
            stalkerIds.forEach { id ->
                StalkerGateway.sourceChanged(id)
                com.nuvio.app.features.livetv.ondemand.OnDemandRepository.sourceChanged(id)
            }
            // Queue invalidation with the update instead of waiting for the repository lock
            // before admission, which would miss the current batch's final matching boundary.
            runCatching { refreshInternal(forcePlaylists = false, forceEpg = false,
                forceIds = changedPlaylists, routine = _channels.value.isNotEmpty(),
                rebuildChannels = true, discardSources = stalkerIds) }
        }
    }

    // ---------------------------------------------------------------- sources

    @OptIn(ExperimentalUuidApi::class)
    private fun newId(): String = Uuid.random().toString()

    fun addPlaylist(name: String, url: String, userAgent: String = "", epgUrl: String = "", importVod: Boolean = true): String {
        val id = newId()
        prefs.updatePlaylists {
            it + PlaylistSource(
                id = id, name = name.ifBlank { "Playlist" }, url = url.trim(), userAgent = userAgent.trim(),
                importVod = importVod, vodSwitchSet = !importVod
            )
        }
        val guideId = addGuideForNewPlaylist(id, name.ifBlank { "Playlist" }, epgUrl)
        scope.launch { runCatching { refreshInternal(forcePlaylists = false, forceEpg = false, forceIds = setOfNotNull(id, guideId)) } }
        return id
    }

    /**
     * The guide link typed in while adding a playlist: added as a guide that's switched on for
     * that playlist only (switched off in every other playlist's Guides settings). Null when no
     * link was given. The same link as a guide already added: that guide is switched on for the
     * new playlist (it is already, unless every other playlist has it off) and no copy is made.
     */
    private fun addGuideForNewPlaylist(playlistId: String, playlistName: String, epgUrl: String): String? {
        val url = PlaylistSource.tidyLink(epgUrl)
        if (url.isBlank()) return null
        // The same link written a little differently (http/https, a trailing slash, letter case in
        // the server name) is still the same guide: making a second copy switched it off for the
        // playlists that were already getting their listings from it.
        fun sameLink(u: String): String {
            val t = PlaylistSource.tidyLink(u).trimEnd('/')
            val rest = t.substringAfter("://", t)
            val host = rest.substringBefore('/').lowercase()
            return host + rest.removePrefix(rest.substringBefore('/'))
        }
        val key = sameLink(url)
        prefs.currentEpgSources().firstOrNull { it.url.trim() == url || sameLink(it.url) == key }?.let { existing ->
            prefs.updatePlaylists { list -> list.map { if (it.id == playlistId) it.copy(guidesOff = it.guidesOff - existing.id) else it } }
            if (!existing.enabled) prefs.updateEpgSources { l -> l.map { if (it.id == existing.id) it.copy(enabled = true) else it } }
            return existing.id
        }
        val guideId = newId()
        prefs.updateEpgSources { it + EpgSource(id = guideId, name = "$playlistName guide", url = url) }
        prefs.updatePlaylists { list -> list.map { if (it.id == playlistId) it else it.copy(guidesOff = it.guidesOff + guideId) } }
        return guideId
    }

    /**
     * A playlist's Guides switch: [guideKey] (an added guide's id, or another playlist's
     * [PlaylistSource.builtInGuideKey]) on or off for playlist [playlistId]. The guide is matched
     * again; a guide that wasn't used by any playlist before is downloaded now.
     */
    fun setPlaylistGuide(playlistId: String, guideKey: String, on: Boolean) {
        prefs.updatePlaylists { list ->
            list.map { if (it.id == playlistId) it.copy(guidesOff = if (on) it.guidesOff - guideKey else it.guidesOff + guideKey) else it }
        }
        scope.launch {
            runCatching { refreshInternal(forcePlaylists = false, forceEpg = false, rebuildChannels = true) }
        }
    }

    /**
     * An add-on's channel list added as a playlist (Live TV settings › Add channels from an
     * add-on). The same list added again is left as it is. Returns the playlist's id.
     */
    fun addAddonList(name: String, addonUrl: String, type: String, catalogId: String): String {
        prefs.currentPlaylists().firstOrNull {
            it.isAddon && AddonChannels.sameAddon(it.url, addonUrl) && it.addonType == type && it.addonCatalog == catalogId
        }?.let { return it.id }
        val id = newId()
        prefs.updatePlaylists {
            it + PlaylistSource(
                id = id, name = name.ifBlank { "Add-on channels" }, url = addonUrl,
                providerKind = PlaylistSource.ADDON_TYPE, addonType = type, addonCatalog = catalogId,
                importVod = false, vodSwitchSet = true
            )
        }
        scope.launch { runCatching { refreshInternal(forcePlaylists = false, forceEpg = false, forceIds = setOf(id)) } }
        return id
    }

    /**
     * Guide matching by channel name for an add-on list switched on or off (its channels have no
     * guide ids, so names are all there is to go on). The guide is matched again.
     */
    fun setGuideNameMatch(playlistId: String, on: Boolean) {
        prefs.updatePlaylists { list -> list.map { if (it.id == playlistId) it.copy(guideNameMatch = on) else it } }
        scope.launch {
            runCatching { refreshInternal(forcePlaylists = false, forceEpg = false, rebuildChannels = true) }
        }
    }

    /** Add-on lists whose guide matching by channel name is switched off. */
    private fun nameMatchOff(): Set<String> =
        prefs.currentPlaylists().filter { it.isAddon && !it.guideNameMatch }.mapTo(HashSet()) { it.id }

    /** Playlists that bring a guide of their own (Xtream and Stalker logins, M3U links whose header names one, add-on lists with a guide). */
    fun playlistsWithOwnGuide(playlists: List<PlaylistSource>): Set<String> =
        playlists.filter { it.isXtream || it.isStalker || !embeddedEpgUrls[it.id].isNullOrEmpty() || hasAddonGuide(it) }.mapTo(HashSet()) { it.id }

    fun addXtream(name: String, server: String, username: String, password: String, importVod: Boolean = false, importLive: Boolean = true, epgUrl: String = ""): String {
        val id = newId()
        val fromLink = PlaylistSource.credentialsFromLink(server)
        val user = username.trim().ifBlank { fromLink?.first.orEmpty() }
        val pass = password.trim().ifBlank { fromLink?.second.orEmpty() }
        prefs.updatePlaylists {
            it + PlaylistSource(
                id = id, name = name.ifBlank { "Xtream" }, url = "",
                xtreamServer = PlaylistSource.cleanXtreamServer(server),
                xtreamUsername = user, xtreamPassword = pass,
                importVod = importVod, importLive = importLive
            )
        }
        val guideId = addGuideForNewPlaylist(id, name.ifBlank { "Xtream" }, epgUrl)
        scope.launch { runCatching { refreshInternal(forcePlaylists = false, forceEpg = false, forceIds = setOfNotNull(id, guideId)) } }
        return id
    }

    fun addStalker(name: String, config: StalkerConfig, userAgent: String = "", importVod: Boolean = true,
        importLive: Boolean = true, useEmbeddedEpg: Boolean = true, epgUrl: String = ""): String {
        val id = newId()
        prefs.updatePlaylists { it + PlaylistSource(id = id, name = name.ifBlank { "Stalker" }, url = "",
            providerKind = "stalker", stalker = config, userAgent = userAgent.trim(), importVod = importVod,
            importLive = importLive, useEmbeddedEpg = useEmbeddedEpg) }
        val guideId = addGuideForNewPlaylist(id, name.ifBlank { "Stalker" }, epgUrl)
        scope.launch { runCatching { refreshInternal(false, false, setOfNotNull(id, guideId)) } }
        return id
    }

    fun updatePlaylist(input: PlaylistSource) {
        val source = if (input.isXtream) {
            val fromLink = PlaylistSource.credentialsFromLink(input.xtreamServer)
            input.copy(
                xtreamServer = PlaylistSource.cleanXtreamServer(input.xtreamServer),
                xtreamUsername = input.xtreamUsername.trim().ifBlank { fromLink?.first.orEmpty() },
                xtreamPassword = input.xtreamPassword.trim().ifBlank { fromLink?.second.orEmpty() }
            )
        } else input
        val before = prefs.currentPlaylists().firstOrNull { it.id == source.id }
        if (before != null && PlaylistNameChanges.onlyNameChanged(before, source)) {
            renamePlaylist(before, source.name)
            return
        }
        prefs.updatePlaylists { list -> list.map { if (it.id == source.id) source else it } }
        if (before == null || !before.sameConnection(source)) scope.launch {
            StalkerGateway.sourceChanged(source.id)
            if (before?.isStalker == true || source.isStalker) com.nuvio.app.features.livetv.ondemand.OnDemandRepository.sourceChanged(source.id)
        }
        if (!source.liveEnabled) {
            dropPlaylistNow(source.id)
            if (before != null && !before.sameConnection(source) && (before.isStalker || source.isStalker)) {
                scope.launch { mutex.withLock { discardStalkerSnapshots(source.id) } }
            }
            if (before?.liveEnabled == true) scope.launch { runCatching { rebuild() } }
            return
        }
        val credentialsChanged = before == null || !before.sameConnection(source)
        scope.launch {
            val discard = if (credentialsChanged && (before?.isStalker == true || source.isStalker)) setOf(source.id) else emptySet()
            runCatching { refreshInternal(forcePlaylists = false, forceEpg = false,
                forceIds = if (credentialsChanged) setOf(source.id) else emptySet(),
                rebuildChannels = true, discardSources = discard) }
        }
    }

    /** A global format choice updates fresh stored sources and refreshes them together. */
    fun setXtreamStreamFormat(format: String) {
        if (format !in listOf("auto", "ts", "m3u8")) return
        val liveIds = HashSet<String>()
        prefs.updatePlaylists { list ->
            list.map { current ->
                if (!current.isXtream || current.streamFormat == format) current
                else current.copy(streamFormat = format).also { if (it.liveEnabled) liveIds += it.id }
            }
        }
        if (liveIds.isEmpty()) return
        scope.launch {
            runCatching { refreshInternal(forcePlaylists = false, forceEpg = false, forceIds = liveIds, rebuildChannels = true) }
        }
    }

    /** Only the label changes. Current provider/cache fields stay intact; nothing is downloaded. */
    fun renamePlaylist(expected: PlaylistSource, name: String): Boolean {
        var changed = false
        prefs.updatePlaylists { list ->
            list.map { current ->
                PlaylistNameChanges.rename(current, expected, name).also { next ->
                    if (next !== current) changed = true
                }
            }
        }
        if (changed) scope.launch { runCatching { rebuild() } }
        return changed
    }

    fun updatePlaylistNow(id: String) {
        scope.launch { runCatching { refreshInternal(forcePlaylists = false, forceEpg = false, forceIds = setOf(id)) } }
    }

    fun removePlaylist(id: String) {
        prefs.updatePlaylists { list -> list.filterNot { it.id == id } }
        prefs.setPlaylistAccount(id, null)
        LiveTvFiles.delete(LiveTvDirs.PLAYLISTS, "$id.m3u")
        LiveTvFiles.delete(LiveTvDirs.PLAYLISTS, groupOrderFile(id))
        LiveTvFiles.delete(LiveTvDirs.PLAYLISTS, addonGuideFile(id))
        LiveTvFiles.delete(LiveTvDirs.PLAYLISTS, "$id.episodes")
        embeddedEpgUrls.remove(id)
        discardStalkerSnapshots(id)
        scope.launch { StalkerGateway.invalidateSource(id) }
        dropPlaylistNow(id)
        // Its hidden groups, favorites, custom groups' channels, reminders and so on go with it.
        runCatching {
            val n = prefs.forgetDeletedPlaylists(prefs.currentPlaylists().mapTo(HashSet()) { it.id })
            if (n > 0) REPORT.add("Playlist deleted: took out $n saved settings for its channels and groups")
        }
        scope.launch { runCatching { rebuild() } }
    }

    private fun dropPlaylistNow(id: String) {
        builtSegments = builtSegments - id
        val remaining = _channels.value.filterNot { it.sourceId == id }
        if (remaining.size == _channels.value.size) return
        val keys = remaining.mapTo(HashSet()) { it.key }
        _channels.value = remaining
        // A copy spot's listings stay while its original channel does.
        _programs.value = _programs.value.filterKeys { it in keys || ChannelPlacement.baseKeyOf(it) in keys }
    }

    fun setPlaylistEnabled(id: String, enabled: Boolean) {
        prefs.updatePlaylists { list -> list.map { if (it.id == id) it.copy(enabled = enabled) else it } }
        if (!enabled) dropPlaylistNow(id)
        scope.launch {
            runCatching { refreshInternal(forcePlaylists = false, forceEpg = false, rebuildChannels = true) }
        }
    }

    fun movePlaylist(id: String, delta: Int) {
        prefs.updatePlaylists { list ->
            val m = list.toMutableList()
            val i = m.indexOfFirst { it.id == id }
            if (i < 0) return@updatePlaylists list
            val item = m.removeAt(i)
            m.add((i + delta).coerceIn(0, m.size), item)
            m
        }
        scope.launch { runCatching { rebuild() } }
    }

    fun addEpg(name: String, url: String, userAgent: String = ""): String {
        val id = newId()
        prefs.updateEpgSources { it + EpgSource(id = id, name = name.ifBlank { "EPG" }, url = url.trim(), userAgent = userAgent.trim()) }
        scope.launch { runCatching { refreshInternal(forcePlaylists = false, forceEpg = false, forceIds = setOf(id)) } }
        return id
    }

    fun updateEpg(source: EpgSource) {
        prefs.updateEpgSources { list ->
            list.map { old ->
                if (old.id != source.id) old
                // A new link or user agent: the remembered fallback is worked out again.
                else if (old.url.trim() != source.url.trim() || old.userAgent.trim() != source.userAgent.trim())
                    source.copy(url = source.url.trim(), userAgent = source.userAgent.trim(), fallbackUserAgent = "")
                else source
            }
        }
        scope.launch { runCatching { refreshInternal(forcePlaylists = false, forceEpg = false, forceIds = setOf(source.id)) } }
    }

    fun removeEpg(id: String) {
        prefs.updateEpgSources { list -> list.filterNot { it.id == id } }
        LiveTvFiles.delete(LiveTvDirs.EPG, "$id.xml")
        scope.launch {
            runCatching { refreshInternal(forcePlaylists = false, forceEpg = true, rebuildChannels = true) }
        }
    }

    fun setEpgEnabled(id: String, enabled: Boolean) {
        prefs.updateEpgSources { list -> list.map { if (it.id == id) it.copy(enabled = enabled) else it } }
        scope.launch { runCatching { refreshInternal(forcePlaylists = false, forceEpg = true) } }
    }

    fun setPlaylistLogoSource(id: String, logoSource: String) {
        prefs.updatePlaylists { list -> list.map { if (it.id == id) it.copy(logoSource = logoSource) else it } }
    }

    /** Catch-up time zone picked for one playlist ("" = Automatic): only replay links change, nothing reloads. */
    fun setPlaylistCatchupZone(id: String, zone: String) {
        prefs.updatePlaylists { list -> list.map { if (it.id == id) it.copy(catchupTimezone = zone) else it } }
    }

    /** A playlist's built-in guide time shift: the guide is matched and stored again with it. */
    fun setPlaylistGuideShift(id: String, minutes: Int) {
        val before = prefs.currentPlaylists().firstOrNull { it.id == id }?.guideShiftMinutes ?: return
        if (before == minutes) return
        prefs.updatePlaylists { list -> list.map { if (it.id == id) it.copy(guideShiftMinutes = minutes) else it } }
        rematchEpg()
    }

    /** A playlist's catch-up time shift: only the next catch-up link changes, nothing reloads. */
    fun setPlaylistCatchupShift(id: String, minutes: Int) {
        prefs.updatePlaylists { list -> list.map { if (it.id == id) it.copy(catchupShiftMinutes = minutes) else it } }
    }

    /** A guide source's time shift: the guide is matched and stored again with it. */
    fun setEpgShift(id: String, minutes: Int) {
        val before = prefs.currentEpgSources().firstOrNull { it.id == id }?.shiftMinutes ?: return
        if (before == minutes) return
        prefs.updateEpgSources { list -> list.map { if (it.id == id) it.copy(shiftMinutes = minutes) else it } }
        rematchEpg()
    }

    // ---------------------------------------------------------------- refresh

    /** True while a routine update runs (see [refreshInternal], [rebuildLocked]): its progress isn't announced. */
    @kotlin.concurrent.Volatile private var routineRun = false

    private fun setStatus(loading: Boolean, message: String?, error: String? = null) {
        _status.value = _status.value.copy(loading = loading, message = message, error = error, silent = routineRun)
    }

    private suspend fun rebuild() {
        refreshQueue.submit(GuideRefreshRequest(download = false, rebuildChannels = true, quiet = true))
    }

    private val refreshQueue = GuideRefreshQueue(scope) { initial, drain ->
        mutex.withLock {
            var request = drain()?.let(initial::merge) ?: initial
            var forceRead = false
            var routine = request.quiet
            var firstError: String? = null
            val t0 = LiveTvClock.nowMs()
            REPORT.add(if (routine) "Update check started" else "Update started")
            try {
                do {
                    routine = routine && request.quiet
                    routineRun = routine
                    forceRead = forceRead || request.forceEpg
                    request.discardSources.forEach { discardStalkerSnapshots(it) }
                    if (request.rebuildChannels) rebuildLocked(matchGuide = false)
                    routineRun = routine
                    if (request.download) {
                        val error = refreshBody(request.forcePlaylists, request.forceEpg, request.forceIds)
                        if (firstError == null) firstError = error
                    }
                    val next = drain() ?: break
                    REPORT.add("Update: queued changes included before matching the guide")
                    request = next
                } while (true)
                finishGuideRefresh(forceRead, firstError)
                REPORT.add("Update finished in ${(LiveTvClock.nowMs() - t0) / 1000} s")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                REPORT.add("Update failed after ${(LiveTvClock.nowMs() - t0) / 1000} s: ${e.message ?: e::class.simpleName}")
                _status.value = LiveTvStatus(loading = false, loadedOnce = true, error = e.message ?: "Update failed")
            } finally { routineRun = false }
            runCatching { sweepLeftoverFiles() }
        }
    }

    private suspend fun refreshInternal(
        forcePlaylists: Boolean, forceEpg: Boolean, forceIds: Set<String> = emptySet(),
        routine: Boolean = false, rebuildChannels: Boolean = false, discardSources: Set<String> = emptySet(),
    ) {
        refreshQueue.submit(GuideRefreshRequest(
            rebuildChannels = rebuildChannels, forcePlaylists = forcePlaylists,
            forceEpg = forceEpg, forceIds = forceIds, quiet = routine, discardSources = discardSources,
        ))
    }

    private suspend fun refreshBody(forcePlaylists: Boolean, forceEpg: Boolean, forceIds: Set<String>): String? {
        val settings = prefs.currentSettings()
        val now = LiveTvClock.nowMs()
        val playlists = prefs.currentPlaylists().filter { it.liveEnabled }
        var changed = false
        var firstError: String? = null
        // Playlists downloaded for the first time (just added): the channel list is still made
        // from every playlist, but the message only names these.
        val newlyAdded = ArrayList<String>()

        val playlistsT0 = LiveTvClock.nowMs()
        for (pl in playlists) {
            val file = playlistFile(pl.id)
            val exists = LiveTvFiles.exists(LiveTvDirs.PLAYLISTS, file)
            val stale = !exists || now - LiveTvFiles.lastModified(LiveTvDirs.PLAYLISTS, file) > settings.playlistRefreshHours.coerceAtLeast(1) * HOUR
            if (!(forcePlaylists || stale || pl.id in forceIds)) {
                if (pl.isM3u && pl.m3uLogin == null && !pl.vodInPlaylist && exists && linkLoginChecked.add(pl.id)) {
                    // Playlists saved before movies, series and logins were read from their links:
                    // looked at once per start, so On Demand doesn't wait for the next playlist update.
                    runCatching { refreshM3uAccount(pl) }
                }
                continue
            }
            setStatus(loading = true, message = "Updating playlist \"${pl.name}\"…")
            REPORT.add("Checking playlist \"${pl.name}\" for updates")
            val result = runCatching {
                if (pl.isStalker) downloadStalker(pl, file)
                else if (pl.isAddon) downloadAddonList(pl, file)
                else if (pl.isXtream) downloadXtream(pl, file)
                else if (!pl.isM3u) throw StalkerException(StalkerError.UNSUPPORTED)
                else downloadM3u(pl, file)
            }
            if (pl.isM3u) runCatching { refreshM3uAccount(pl) }
            val err = result.exceptionOrNull()?.let {
                if (it is kotlinx.coroutines.CancellationException) throw it
                else if (pl.isStalker) StalkerGateway.safeUpdateError(it) else it.message ?: "Download failed"
            }
            prefs.updatePlaylists { list ->
                list.map { if (it.id == pl.id) it.copy(lastUpdatedMs = if (err == null) now else it.lastUpdatedMs, lastError = err) else it }
            }
            if (err != null && firstError == null) firstError = "${pl.name}: $err"
            REPORT.add(when {
                err != null -> "Playlist \"${pl.name}\" failed: $err" + if (pl.isXtream) " (Xtream login: server ${if (pl.xtreamServer.isBlank()) "missing" else "set"}, user ${if (pl.xtreamUsername.isBlank()) "missing" else "set"})" else ""
                result.getOrNull() == true || !exists -> "Playlist \"${pl.name}\": new content"
                else -> "Playlist \"${pl.name}\": no changes"
            })
            if (!exists && LiveTvFiles.exists(LiveTvDirs.PLAYLISTS, file)) newlyAdded += pl.name
            if (result.getOrNull() == true || (!exists && LiveTvFiles.exists(LiveTvDirs.PLAYLISTS, file))) changed = true
        }

        if (changed || _channels.value.isEmpty()) {
            val adding = addingMessage(newlyAdded)
            setStatus(loading = true, message = adding ?: "Reading channels…")
            buildChannels(adding)
        }

        REPORT.add("Guide update: playlist downloads/channel preparation took ${LiveTvClock.nowMs() - playlistsT0} ms")
        val guidesT0 = LiveTvClock.nowMs()
        val targets = collectEpgTargets()
        for (target in targets) {
            val file = epgFile(target.fileId)
            val exists = LiveTvFiles.exists(LiveTvDirs.EPG, file)
            val stale = !exists || now - LiveTvFiles.lastModified(LiveTvDirs.EPG, file) > settings.epgRefreshHours.coerceAtLeast(1) * HOUR
            val forcedHere = target.sourceId in forceIds || target.playlistId in forceIds
            if (!(forceEpg || stale || forcedHere)) continue
            setStatus(loading = true, message = "Downloading guide \"${target.name}\"…")
            REPORT.add(if (target.stalkerSource != null) "Reading guide \"${target.name}\" from the portal"
                else if (target.addonSource != null) "Reading guide \"${target.name}\" from the add-on"
                else "Downloading guide \"${target.name}\" (user agent: ${target.userAgent.ifBlank { "app default" }})")
            val guideT0 = LiveTvClock.nowMs()
            val result = runCatching {
                if (target.stalkerSource != null) {
                    val client = StalkerGateway.client(target.stalkerSource)
                    // Request the full configured display horizon; the portal decides its available archive/future coverage.
                    val hours = (settings.epgPastHours.coerceAtLeast(1) + settings.epgFutureDays.coerceAtLeast(1) * 24)
                    val identity = StalkerGateway.sourceIdentity(target.stalkerSource)
                    LiveTvFiles.writeTextStream(LiveTvDirs.EPG, file,
                        publish = { commit -> prefs.withCurrentPlaylist(target.stalkerSource, commit) }) { emit ->
                        client.forEachProgramme(hours) { programme -> emit(StalkerCatalogCache.guideLine(programme, identity)) }
                    }
                } else if (target.addonSource != null) {
                    // Days from the guide's past hours to its days ahead; the add-on decides what it has.
                    val from = now - settings.epgPastHours.coerceAtLeast(1) * HOUR
                    val to = now + settings.epgFutureDays.coerceAtLeast(1) * 24 * HOUR
                    // As saved now: the list may have just been found at a new address above.
                    val source = prefs.currentPlaylists().firstOrNull { it.id == target.addonSource.id } ?: target.addonSource
                    try {
                        LiveTvFiles.writeTextStream(LiveTvDirs.EPG, file) { emit ->
                            AddonChannels.writeGuide(source, from, to, emit)
                        }
                    } catch (e: AddonChannels.AddonLinkException) {
                        val moved = addonListMoved(source) ?: throw e
                        LiveTvFiles.writeTextStream(LiveTvDirs.EPG, file) { emit ->
                            AddonChannels.writeGuide(moved, from, to, emit)
                        }
                    }
                } else downloadGuide(target, file) { bytes ->
                    setStatus(loading = true, message = "Downloading guide \"${target.name}\" (${sizeLabel(bytes)})…")
                }
            }
            if (result.getOrNull() == true) changed = true
            val err = result.exceptionOrNull()?.let {
                if (it is kotlinx.coroutines.CancellationException) throw it
                else if (isStorageFull(it)) STORAGE_FULL
                else if (target.stalkerSource != null) StalkerGateway.safeUpdateError(it) else it.message ?: "Download failed"
            }
            if (target.sourceId != null) {
                prefs.updateEpgSources { list ->
                    list.map { if (it.id == target.sourceId) it.copy(lastUpdatedMs = if (err == null) now else it.lastUpdatedMs, lastError = err) else it }
                }
            }
            if (err != null && firstError == null) firstError = "${target.name}: $err"
            val took = (LiveTvClock.nowMs() - guideT0) / 1000
            REPORT.add(when {
                err != null -> "Guide \"${target.name}\" failed: $err"
                result.getOrNull() == true -> "Guide \"${target.name}\": downloaded, new copy ${sizeLabel(LiveTvFiles.size(LiveTvDirs.EPG, file))} in $took s"
                else -> "Guide \"${target.name}\": downloaded, same as the copy we had ($took s)"
            })
        }

        REPORT.add("Guide update: guide downloads took ${LiveTvClock.nowMs() - guidesT0} ms")
        return firstError
    }

    private suspend fun finishGuideRefresh(forceRead: Boolean, firstError: String?) {
        val settings = prefs.currentSettings()
        val targets = collectEpgTargets()
        guideStoreError = null
        if (forceRead || EpgStore.fingerprint() != guideFingerprint(settings, targets)) {
            setStatus(loading = true, message = "Matching guide data…")
            val t0 = LiveTvClock.nowMs()
            buildPrograms(settings, targets)
            REPORT.add("Guide update: final matching/storage took ${LiveTvClock.nowMs() - t0} ms")
        } else REPORT.add("Guide update: matching inputs unchanged; kept the stored guide")
        _status.value = LiveTvStatus(loading = false, loadedOnce = true, error = firstError ?: guideStoreError)
    }

    /**
     * Reads the saved channels and guide (nothing downloaded). The stored guide goes on screen
     * straight away, even when something it depends on changed since (an update cut short, a
     * changed playlist or guide file): it stays there while the guide is matched again, so the
     * guide is never empty at start-up just because it's being brought up to date.
     */
    private suspend fun rebuildLocked(matchGuide: Boolean = true, waitForMovie: Boolean = false) {
        // Channels already on screen (a rebuild after a change): reading the guide again isn't announced.
        val hadChannels = _channels.value.isNotEmpty()
        routineRun = hadChannels
        try {
            // The start-up load ([waitForMovie]): when the saved list is out of date and playlists
            // have to be read again, that waits while a movie or episode plays (those reads take a
            // lot of memory and the video stalled). The saved list itself is already on screen.
            if (waitForMovie && hadChannels && channelsOutOfDate()) awaitMovieForStartupRead("channel list")
            val t0 = LiveTvClock.nowMs()
            buildChannels()
            if (!hadChannels) REPORT.add("Start-up: channels ready from the saved playlists: ${_channels.value.size} in ${LiveTvClock.nowMs() - t0} ms")
            if (!matchGuide) return
            val settings = prefs.currentSettings()
            val targets = collectEpgTargets()
            val stored = runCatching { EpgStore.fingerprint() }.getOrNull()
            if (_channels.value.isNotEmpty() && stored == guideFingerprint(settings, targets)) {
                val g0 = LiveTvClock.nowMs()
                loadGuideWindow()
                _autoMatches.value = withContext(Dispatchers.Default) { EpgStore.autoMatches() }
                REPORT.add("Stored guide used: ${_programs.value.size} channels with listings in ${LiveTvClock.nowMs() - g0} ms")
            } else if (_channels.value.isNotEmpty() && targets.any { LiveTvFiles.exists(LiveTvDirs.EPG, epgFile(it.fileId)) }) {
                REPORT.add(if (stored == null) "No stored guide yet" else "Stored guide out of date (a playlist, guide or guide setting changed since)")
                if (stored != null) {
                    REPORT.add("Stored guide shown as it was while it's brought up to date")
                    // The guide as it was last stored, shown as it is while it's brought up to date.
                    runCatching {
                        loadGuideWindow()
                        _autoMatches.value = withContext(Dispatchers.Default) { EpgStore.autoMatches() }
                    }
                    routineRun = true
                }
                if (waitForMovie) awaitMovieForStartupRead("guide")
                setStatus(loading = true, message = "Matching guide data…")
                buildPrograms(settings, targets)
            }
        } finally { routineRun = false }
        _status.value = _status.value.copy(loading = false, loadedOnce = true, silent = false)
    }

    /** Any playlist whose saved channels are out of date (its file changed since): reading it again is the heavy part. */
    private fun channelsOutOfDate(): Boolean {
        val old = _channels.value.groupBy { it.sourceId }
        return prefs.currentPlaylists().filter { it.liveEnabled && !it.isStalker }.any { pl ->
            LiveTvFiles.exists(LiveTvDirs.PLAYLISTS, playlistFile(pl.id)) &&
                (builtSegments[pl.id] != playlistSegment(pl) || old[pl.id] == null)
        }
    }

    /** See [rebuildLocked]: waits while a movie or episode plays, and says so in the report. */
    private suspend fun awaitMovieForStartupRead(what: String) {
        if (!VideoPlaying.movieOpen.value) return
        val t0 = LiveTvClock.nowMs()
        VideoPlaying.awaitNoMovie()
        REPORT.add("Start-up $what read waited ${(LiveTvClock.nowMs() - t0) / 1000} s for the movie or episode to finish")
    }

    private suspend fun sweepLeftoverFiles() = withContext(Dispatchers.Default) {
        val now = LiveTvClock.nowMs()
        val oldEnough = now - 14L * 24 * HOUR
        val guideIds = collectEpgTargets().mapTo(HashSet()) { it.fileId }
        prefs.currentEpgSources().forEach { guideIds += it.id }
        val stalkerIds = prefs.currentPlaylists().filter { it.isStalker }.map { it.id }
        LiveTvFiles.list(LiveTvDirs.EPG).filter { name -> stalkerIds.any { name.startsWith("auto_stalker_${it}_") && name.contains("_archive_") } }
            .forEach { guideIds += it.substringBefore(".xml") }
        val playlistIds = prefs.currentPlaylists().mapTo(HashSet()) { it.id }
        var count = 0
        var freed = 0L
        fun sweep(dir: String, idOf: (String) -> String, keep: Set<String>) {
            LiveTvFiles.list(dir).forEach { name ->
                if (LiveTvFiles.lastModified(dir, name) > oldEnough) return@forEach
                if (idOf(name) in keep) return@forEach
                freed += LiveTvFiles.size(dir, name)
                LiveTvFiles.delete(dir, name)
                count++
            }
        }
        // Half-written downloads (".tmp") left by an update that was cut off (app closed, phone off):
        // a big guide's can be 100 MB or more, the space the next update needs. Only ones
        // untouched for an hour, so nothing being written right now.
        val tmpCutoff = now - HOUR
        for (dir in listOf(LiveTvDirs.EPG, LiveTvDirs.PLAYLISTS)) {
            LiveTvFiles.list(dir).forEach { name ->
                if (!name.endsWith(".tmp") || LiveTvFiles.lastModified(dir, name) > tmpCutoff) return@forEach
                freed += LiveTvFiles.size(dir, name)
                LiveTvFiles.delete(dir, name)
                count++
            }
        }
        sweep(LiveTvDirs.EPG, { it.substringBefore(".xml").substringBefore(".tmp") }, guideIds)
        sweep(LiveTvDirs.PLAYLISTS, { it.substringBefore(".m3u").substringBefore(".groups").substringBefore(".episodes").substringBefore(".tmp") }, playlistIds)
        if (count > 0) REPORT.add("Cleanup: deleted $count saved guide/playlist files no source uses (${freed / (1024 * 1024)} MB freed)")
    }

    // ---------------------------------------------------------------- downloads

    private fun discardStalkerSnapshots(id: String) {
        LiveTvFiles.delete(LiveTvDirs.PLAYLISTS, playlistFile(id))
        LiveTvFiles.list(LiveTvDirs.EPG).filter { it.startsWith("auto_stalker_${id}_") || it.startsWith("stalker_${id}.") || it.startsWith("stalker_${id}_archive_") }
            .forEach { LiveTvFiles.delete(LiveTvDirs.EPG, it) }
    }

    private fun stalkerGuideId(source: PlaylistSource): String = "auto_stalker_${source.id}_${StalkerGateway.sourceIdentity(source)}"

    private suspend fun downloadStalker(pl: PlaylistSource, file: String): Boolean {
        val client = StalkerGateway.client(pl)
        val groups = client.liveGroups()
        val identity = StalkerGateway.sourceIdentity(pl)
        val channels = client.liveChannels().map { it.copy(stream = it.stream.copy(sourceIdentity = identity)) }
        // Both paginated calls finish before replacing the working snapshot.
        return LiveTvFiles.writeTextStream(LiveTvDirs.PLAYLISTS, file,
            publish = { commit -> prefs.withCurrentPlaylist(pl, commit) }) { emit ->
            StalkerCatalogCache.channelLines(groups, channels).forEach(emit)
        }
    }

    /**
     * An add-on list whose add-on changed (reinstalled with a new address, or the list's id
     * renamed): looked for in the saved add-on and the installed ones, and saved where it was
     * found, so the next updates (and other devices through sync) use it. The playlist stays the
     * same, so its favorites, hidden groups and picked guides are kept. Null when it wasn't found.
     */
    private suspend fun addonListMoved(pl: PlaylistSource): PlaylistSource? {
        val installed = runCatching { com.nuvio.app.features.addons.AddonRepository.uiState.value.addons }.getOrDefault(emptyList())
        val moved = try { AddonChannels.relocate(pl, installed) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { null }
            ?: return null
        prefs.updatePlaylists { list ->
            list.map { if (it.id == pl.id) it.copy(url = moved.url, addonType = moved.type, addonCatalog = moved.catalog) else it }
        }
        REPORT.add("Add-on list \"${pl.name}\": the add-on changed; found the list again" +
            (if (!AddonChannels.sameAddon(moved.url, pl.url)) " at the installed add-on's new address" else "") +
            (if (moved.catalog != pl.addonCatalog) " under its new id \"${moved.catalog}\"" else "") + " and saved it")
        return pl.copy(url = moved.url, addonType = moved.type, addonCatalog = moved.catalog)
    }

    /**
     * An add-on's channel list, saved like any playlist. Its channels' links are placeholders the
     * add-on is asked about when a channel is tuned (see [AddonChannels]).
     */
    private suspend fun downloadAddonList(pl: PlaylistSource, file: String): Boolean {
        val lines = ArrayList<String>()
        // Read in full first, so a list cut off half-way leaves the saved one as it was.
        val result = try {
            AddonChannels.download(pl) { lines += it }
        } catch (e: AddonChannels.AddonLinkException) {
            // The add-on changed (new address or list id): found again and saved, then read from there.
            val moved = addonListMoved(pl) ?: throw e
            lines.clear()
            AddonChannels.download(moved) { lines += it }
        }
        val order = result.order
        // Lists that bring their own guide (Stremio's native EPG) get it as their built-in guide.
        runCatching {
            if (result.guide) LiveTvFiles.writeSmall(LiveTvDirs.PLAYLISTS, addonGuideFile(pl.id), "1")
            else LiveTvFiles.delete(LiveTvDirs.PLAYLISTS, addonGuideFile(pl.id))
        }
        if (order.isNotEmpty()) runCatching { LiveTvFiles.writeSmall(LiveTvDirs.PLAYLISTS, groupOrderFile(pl.id), order.joinToString("\n")) }
        // One line each (the writer adds no line breaks of its own).
        return LiveTvFiles.writeTextStream(LiveTvDirs.PLAYLISTS, file) { emit -> lines.forEach { emit(it + "\n") } }
    }

    private fun playlistFile(id: String) = "$id.m3u"
    /** An Xtream login's group names in the provider's order (see [PlaylistGroupOrder]). */
    private fun groupOrderFile(id: String) = "$id.groups"
    /** Present for an add-on list that brings its own guide (found when the list is read). */
    private fun addonGuideFile(id: String) = "$id.addonguide"
    private fun hasAddonGuide(pl: PlaylistSource) = pl.isAddon && LiveTvFiles.exists(LiveTvDirs.PLAYLISTS, addonGuideFile(pl.id))

    /** The providers' own group order, for the group list. */
    private fun loadGroupOrder(playlists: List<PlaylistSource>) {
        PlaylistGroupOrder.ranks = runCatching {
            val multi = playlists.size > 1
            val ranks = HashMap<String, Int>()
            for (pl in playlists) {
                if (pl.isStalker) {
                    runCatching { StalkerCatalogCache.channels(pl.id).first }.getOrDefault(emptyList()).forEachIndexed { index, group ->
                        ranks["${pl.id}::stalker::${group.id.encodeURLParameter()}"] = index
                    }
                    continue
                }
                val text = LiveTvFiles.readSmall(LiveTvDirs.PLAYLISTS, groupOrderFile(pl.id)) ?: continue
                text.lines().filter { it.isNotBlank() }.forEachIndexed { i, name ->
                    if ((if (multi) "${pl.id}::$name" else name) !in ranks) ranks[if (multi) "${pl.id}::$name" else name] = i
                }
            }
            ranks
        }.getOrDefault(emptyMap())
    }
    private fun epgFile(id: String) = "$id.xml"

    /** An Xtream login: the API's channel list written as an M3U; get.php when the API won't answer. */
    private suspend fun downloadXtream(pl: PlaylistSource, file: String): Boolean {
        val viaApi = runCatching { xtream.livePlaylistM3u(pl) { count -> setStatus(loading = true, message = "Reading \"${pl.name}\": $count channels…") } }
        val playlist = viaApi.getOrNull()
        if (playlist != null) {
            playlist.account.account?.let { a ->
                prefs.setPlaylistAccount(pl.id, a)
                a.daysLeftLabel()?.let { REPORT.add("Account for \"${pl.name}\": " + if (it == "expired") "expired" else "expires in $it") }
            }
            if (playlist.groupOrder.isNotEmpty()) runCatching { LiveTvFiles.writeSmall(LiveTvDirs.PLAYLISTS, groupOrderFile(pl.id), playlist.groupOrder.joinToString("\n")) }
            playlist.account.serverTimezone?.let { tz ->
                if (tz != pl.serverTimezone) prefs.updatePlaylists { l -> l.map { if (it.id == pl.id) it.copy(serverTimezone = tz) else it } }
                ServerZones.noteFound(pl.id)
            }
            return LiveTvFiles.writeText(LiveTvDirs.PLAYLISTS, file, playlist.m3u)
        }
        val e = viaApi.exceptionOrNull()
        if (e is XtreamLoginError) throw e
        if (e is kotlinx.coroutines.CancellationException) throw e
        // The panel's API failed: the plain playlist link usually still works.
        REPORT.add("Playlist \"${pl.name}\": the Xtream API didn't answer (${e?.message?.take(120) ?: "no reason given"}); trying the plain playlist link")
        return LiveTvFiles.download(pl.resolvedUrl(), LiveTvDirs.PLAYLISTS, file, pl.userAgent) { bytes ->
            setStatus(loading = true, message = "Downloading playlist \"${pl.name}\" (${sizeLabel(bytes)})…")
        }
    }

    /**
     * Downloads an M3U link. With no user agent set for it: if the link answers the app's
     * default (browser-style) user agent with a video, web page or "forbidden" instead of
     * channels, it's asked again as a media player (VLC), like other IPTV apps. The one that
     * worked is remembered for this playlist (and used for its channels and guide), and
     * checked again the same way whenever it stops working.
     */
    private suspend fun downloadM3u(pl: PlaylistSource, file: String): Boolean {
        val url = pl.resolvedUrl()
        val progress: (Long) -> Unit = { bytes -> setStatus(loading = true, message = "Downloading playlist \"${pl.name}\" (${sizeLabel(bytes)})…") }
        if (pl.userAgent.isNotBlank()) return LiveTvFiles.download(url, LiveTvDirs.PLAYLISTS, file, pl.userAgent, onProgress = progress)
        val first = pl.fallbackUserAgent.ifBlank { XtreamClient.DEFAULT_UA }
        val second = if (first == XtreamClient.DEFAULT_UA) PLAYER_UA else XtreamClient.DEFAULT_UA
        val firstProblem = try {
            return LiveTvFiles.download(url, LiveTvDirs.PLAYLISTS, file, first, checkPlaylist = true, onProgress = progress)
        } catch (e: NotAPlaylistException) {
            e.what
        }
        fun nameOf(ua: String) = if (ua == XtreamClient.DEFAULT_UA) "the app's user agent" else "a media player's user agent"
        REPORT.add("Playlist \"${pl.name}\": ${nameOf(first)} got $firstProblem, not channels; trying ${nameOf(second)}")
        val changed = try {
            LiveTvFiles.download(url, LiveTvDirs.PLAYLISTS, file, second, checkPlaylist = true, onProgress = progress)
        } catch (e: NotAPlaylistException) {
            REPORT.add("Playlist \"${pl.name}\": ${nameOf(second)} got ${e.what} too")
            error("The link sent $firstProblem instead of a channel list. If the provider asks for a specific user agent, enter it in this playlist's settings.")
        }
        val remember = if (second == XtreamClient.DEFAULT_UA) "" else second
        REPORT.add("Playlist \"${pl.name}\": loaded with ${nameOf(second)}; using it for this playlist from now on")
        prefs.updatePlaylists { list -> list.map { if (it.id == pl.id) it.copy(fallbackUserAgent = remember) else it } }
        // Its channels' user agent changed too, so they're made again even if the list is the same.
        return changed || remember != pl.fallbackUserAgent
    }

    /** "Adding channels from …" for playlists just added, or null when none were. */
    private fun addingMessage(names: List<String>): String? = when (names.size) {
        0 -> null
        1 -> "Adding channels from \"${names[0]}\"…"
        else -> "Adding channels from ${names.size} new playlists…"
    }

    /** M3U playlists already looked at for movies, series and a login since the app started. */
    private val linkLoginChecked: MutableSet<String> = HashSet()

    /**
     * What an M3U playlist offers besides its channels. Its own movie and episode entries (read
     * into On Demand straight from the playlist), and, for playlists from an Xtream provider, the
     * account: the same server's player_api.php has the expiry date and connections, and fuller
     * movie and series details. The login comes from the link itself (…/get.php?username=…) or,
     * for short links that hide it, from the playlist's channel links (…/live/user/pass/123.ts);
     * one found in the channel links is only kept once the provider accepts it.
     */
    private suspend fun refreshM3uAccount(pl: PlaylistSource) {
        val file = playlistFile(pl.id)
        val scan = if (LiveTvFiles.exists(LiveTvDirs.PLAYLISTS, file)) scanPlaylistLinks(file) else null
        val hasVodEntries = scan?.second ?: pl.vodInPlaylist
        val login = pl.loginInLink() ?: scan?.first
        // The login kept for the channel links: the accepted one, the last accepted one when the
        // provider can't be asked right now, or none when the links no longer carry one.
        var kept: Triple<String, String, String>? =
            if (scan != null && scan.first == null) null
            else pl.linkServer.takeIf { it.isNotBlank() }?.let { Triple(it, pl.linkUsername, pl.linkPassword) }
        if (login != null) {
            val (server, user, pass) = login
            val api = "$server/player_api.php?username=${user.encodeURLParameter()}&password=${pass.encodeURLParameter()}"
            val checked = runCatching {
                val info = xtream.accountInfo(api, pl.effectiveUserAgent)
                if (info.authFailed) error("the provider didn't accept the login")
                info
            }
            checked.onSuccess { info ->
                kept = login
                info.account?.let { prefs.setPlaylistAccount(pl.id, it) }
            }
            if (checked.isFailure && checked.exceptionOrNull() is kotlinx.coroutines.CancellationException) throw checked.exceptionOrNull()!!
        }
        val keptNow = kept
        val loginChanged = (keptNow?.first ?: "") != pl.linkServer || (keptNow?.second ?: "") != pl.linkUsername || (keptNow?.third ?: "") != pl.linkPassword
        if (!loginChanged && hasVodEntries == pl.vodInPlaylist) return
        prefs.updatePlaylists { list ->
            list.map {
                if (it.id != pl.id) it
                else {
                    // Movies and series found for the first time: switched on, like a new Xtream
                    // login (playlists saved before they were read had them off). Not when the user
                    // switched them off.
                    val hadVod = it.vodInPlaylist || it.linkServer.isNotBlank() || it.loginInLink() != null
                    val hasVod = hasVodEntries || keptNow != null || it.loginInLink() != null
                    it.copy(
                        linkServer = keptNow?.first ?: "", linkUsername = keptNow?.second ?: "", linkPassword = keptNow?.third ?: "",
                        vodInPlaylist = hasVodEntries,
                        importVod = if (!hadVod && hasVod && !it.vodSwitchSet) true else it.importVod
                    )
                }
            }
        }
        // On Demand imports this playlist again with what was found.
        com.nuvio.app.features.livetv.ondemand.OnDemandRepository.sourceChanged(pl.id)
    }

    /**
     * Reads a playlist's links for two things: the Xtream login in its channel links (the first
     * ".../live/user/pass/123.ts", /movie/, /series/ or short ".../user/pass/123" link) and
     * whether it lists movies or episodes. Stops as soon as it has both.
     */
    private fun scanPlaylistLinks(file: String): Pair<Triple<String, String, String>?, Boolean>? = runCatching {
        var login: Triple<String, String, String>? = null
        var vod = false
        LiveTvFiles.readChunks(LiveTvDirs.PLAYLISTS, file) { chunks ->
            for (raw in linesOf(chunks)) {
                val line = raw.trim()
                if (line.isEmpty() || line[0] == '#') continue
                val link = line.substringBefore('|')
                if (!vod && isVodEntry(link)) vod = true
                if (login == null) XTREAM_CHANNEL_LINK.matchEntire(link)?.let { m ->
                    fun dec(v: String) = runCatching { v.replace("+", "%2B").decodeURLQueryComponent() }.getOrDefault(v)
                    val server = PlaylistSource.cleanXtreamServer(m.groupValues[1])
                    val user = dec(m.groupValues[2])
                    val pass = dec(m.groupValues[3])
                    if (server.isNotBlank() && user.isNotBlank() && pass.isNotBlank()) login = Triple(server, user, pass)
                }
                if (vod && login != null) break
            }
        } ?: return@runCatching null
        login to vod
    }.getOrNull()

    private fun sizeLabel(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> "${bytes / (1024L * 1024 * 1024)} GB"
        bytes >= 1024L * 1024 -> "${bytes / (1024L * 1024)} MB"
        else -> "${(bytes / 1024).coerceAtLeast(1)} KB"
    }

    // ---------------------------------------------------------------- channels

    /**
     * A channel renamed in the playlist (by the provider or a playlist editor) gets a new key.
     * This moves favorites, hidden channels, groups you made, renames, guide choices and so on
     * over to it (see [RenamedChannels]). [before]: each channel's stream link before the
     * playlists were read again, null when there's no earlier list. Without one, any channel can
     * be the match, so that's only done once per device (for channels renamed before this existed).
     */
    private fun carryOverRenamedChannels(before: Map<String, String>?, now: List<LiveChannel>) {
        runCatching {
            if (now.isEmpty()) return
            val firstTime = !prefs.renamedChannelsChecked()
            if (before == null && !firstTime) return
            val current = now.mapTo(HashSet(now.size * 2)) { it.key }
            val lost = prefs.channelKeysInUse().filter { it !in current }
            val moves = RenamedChannels.match(lost, now, before.orEmpty(), onlyNew = !firstTime)
            if (moves.isNotEmpty()) {
                prefs.moveChannelKeys(moves)
                REPORT.add("Renamed channels: settings moved over for ${moves.size}")
            }
            if (firstTime) prefs.setRenamedChannelsChecked()
        }
    }

    // ---------------------------------------------------------------- saved channel list

    /** What the saved channel list holds (its playlists' segments and channel count); null: nothing saved. */
    @kotlin.concurrent.Volatile private var savedStamp: String? = null
    private val saveMutex = Mutex()

    private fun stampOf(segments: Map<String, String>, savedCount: Int): String =
        segments.entries.sortedBy { it.key }.joinToString(",") { it.key + "=" + it.value } + "#" + savedCount

    /**
     * Start: the channel list saved last time, so channels show at once. Only playlists still on
     * (and still downloaded) are taken; their channels are re-read straight after by
     * [buildChannels] only if the playlist changed since. Provider portals aren't in it (they're
     * read from their own saved copy, as before).
     */
    private suspend fun loadSavedChannels() = withContext(Dispatchers.Default) {
        if (_channels.value.isNotEmpty()) return@withContext
        val t0 = LiveTvClock.nowMs()
        val on = prefs.currentPlaylists().filter { it.liveEnabled && !it.isStalker && LiveTvFiles.exists(LiveTvDirs.PLAYLISTS, playlistFile(it.id)) }
            .mapTo(HashSet()) { it.id }
        if (on.isEmpty()) return@withContext
        val saved = LiveTvFiles.readChunks(LiveTvDirs.STATE, SavedChannels.FILE) { chunks -> SavedChannels.read(linesOf(chunks)) }
        if (saved == null) {
            if (LiveTvFiles.exists(LiveTvDirs.STATE, SavedChannels.FILE)) {
                REPORT.add("Saved channel list couldn't be used: reading the playlists")
                LiveTvFiles.delete(LiveTvDirs.STATE, SavedChannels.FILE)
            }
            return@withContext
        }
        savedStamp = stampOf(saved.segments, saved.channels.size)
        val channels = saved.channels.filter { it.sourceId in on }
        if (channels.isEmpty()) return@withContext
        saved.epgUrls.forEach { (id, urls) -> if (id in on) embeddedEpgUrls[id] = urls }
        builtSegments = saved.segments.filterKeys { it in on }
        _channels.value = channels
        REPORT.add("Start-up: ${channels.size} channels shown from the saved list in ${LiveTvClock.nowMs() - t0} ms")
    }

    /** Saves the channel list (in the background) when it's not what's saved already. */
    private fun saveChannelsIfChanged(segments: Map<String, String>, list: List<LiveChannel>) {
        val ids = segments.keys
        val toSave = list.filter { it.sourceId in ids }
        val stamp = stampOf(segments, toSave.size)
        if (stamp == savedStamp) return
        savedStamp = stamp
        val urls = embeddedEpgUrls.filterKeys { it in ids }
        scope.launch(Dispatchers.Default) {
            saveMutex.withLock {
                // Newer list made meanwhile: that one gets saved instead.
                if (savedStamp != stamp) return@withLock
                runCatching {
                    if (toSave.isEmpty()) LiveTvFiles.delete(LiveTvDirs.STATE, SavedChannels.FILE)
                    else LiveTvFiles.writeTextStream(LiveTvDirs.STATE, SavedChannels.FILE) { write ->
                        SavedChannels.write(segments, urls, toSave, write)
                    }
                }.onFailure {
                    savedStamp = null
                    REPORT.add("Saving the channel list for a faster start failed: ${it.message ?: it::class.simpleName}")
                }
            }
        }
    }

    /** Each playlist's part of what the current channel list was read from (see [buildChannels]). */
    @kotlin.concurrent.Volatile private var builtSegments: Map<String, String> = emptyMap()

    /** One playlist's file and settings that its channels depend on: the same value means its channels are unchanged. */
    private fun playlistSegment(pl: PlaylistSource): String {
        val f = playlistFile(pl.id)
        return "${pl.id}:${pl.name.hashCode()}:${pl.effectiveUserAgent.hashCode()}:${pl.streamFormat}:" +
            "${LiveTvFiles.size(LiveTvDirs.PLAYLISTS, f)}:${LiveTvFiles.lastModified(LiveTvDirs.PLAYLISTS, f)}" +
            // Stray entries are left out unless that's switched off. Only "off" is added, so lists
            // saved before this setting existed stay valid (they're cleaned at the next update).
            (if (prefs.currentSettings().hideStrayEntries) "" else ":stray=off") +
            // Playlist reading version: changing it makes each playlist read once more after an
            // update, so channels saved by an older version pick up the newer Kodi DRM lines.
            ":read=2"
    }

    private class ChannelEntryFailure(cause: Throwable) : RuntimeException(cause)

    /**
     * Makes one channel list from every playlist that's on (numbers carry on from one playlist
     * to the next). Only playlists that changed are read again: the others' channels are taken
     * from the list already there, so turning a playlist off reads nothing and turning one on
     * reads just that one. [fixedMessage]: shown for the whole read instead of naming each
     * playlist, so adding a playlist doesn't look like the others are loading again.
     */
    private suspend fun buildChannels(fixedMessage: String? = null) = withContext(Dispatchers.Default) {
        val t0 = LiveTvClock.nowMs()
        val before = _channels.value.takeIf { it.isNotEmpty() }?.associate { it.key to it.url }
        val reuseSegments = builtSegments
        val oldBySource = _channels.value.groupBy { it.sourceId }
        val playlists = prefs.currentPlaylists().filter { it.liveEnabled }
        val multi = playlists.size > 1
        val out = ArrayList<LiveChannel>()
        val usedKeys = HashSet<String>()
        // Provider portals are always read from their own saved copy (no file date to go by).
        val segments = HashMap<String, String>()
        playlists.forEach { if (!it.isStalker) segments[it.id] = playlistSegment(it) }
        val toRead = playlists.count { it.isStalker || reuseSegments[it.id] != segments[it.id] || oldBySource[it.id] == null }
        var read = 0
        var counter = 1
        for (pl in playlists) {
            val file = playlistFile(pl.id)
            if (!LiveTvFiles.exists(LiveTvDirs.PLAYLISTS, file)) continue
            val old = oldBySource[pl.id]
            if (!pl.isStalker && old != null && reuseSegments[pl.id] == segments[pl.id]) {
                // Unchanged: same channels; only numbers (they carry on from the playlists
                // before it) and group ids (prefixed when there's more than one playlist) follow.
                for (c in old) {
                    val number = if (c.autoNumber) counter else c.number
                    counter = maxOf(counter, number) + 1
                    usedKeys += c.key
                    val groupId = if (c.stalker != null) c.groupId else if (multi) "${pl.id}::${c.group}" else c.group
                    out += if (number == c.number && groupId == c.groupId) c else c.copy(number = number, groupId = groupId)
                }
                continue
            }
            read++
            if (fixedMessage == null) setStatus(loading = true, message = "Reading channels from \"${pl.name}\"" + (if (toRead > 1) " ($read of $toRead)" else "") + "…")
            if (pl.isStalker) {
                val (groups, raw) = runCatching { StalkerCatalogCache.channels(pl.id) }.getOrNull() ?: continue
                val titles = groups.associate { it.id to it.name }
                for (c in raw) {
                    val key = StalkerCatalogCache.channelKey(pl.id, c.id)
                    if (!usedKeys.add(key)) continue
                    val group = titles[c.groupId] ?: "Uncategorized"
                    val given = c.number?.toIntOrNull()?.takeIf { it > 0 }
                    val number = given ?: counter
                    counter = maxOf(counter, number) + 1
                    out += LiveChannel(key, pl.id, pl.name, c.name, c.epgId, c.name, c.logo,
                        groupId = "${pl.id}::stalker::${c.groupId.orEmpty().encodeURLParameter()}", group = group,
                        number = number, url = StalkerGateway.locator(pl.id, c.stream),
                        headers = pl.userAgent.takeIf { it.isNotBlank() }?.let { mapOf("User-Agent" to it) }.orEmpty(),
                        catchup = if (c.archiveEnabled && c.archiveDays > 0) CatchupInfo("stalker", null, c.archiveDays) else null,
                        stalker = c.stream, autoNumber = given == null)
                }
                if (raw.size != pl.channelCount) prefs.updatePlaylists { list -> list.map { if (it.id == pl.id) it.copy(channelCount = raw.size) else it } }
                continue
            }
            if (!pl.isM3u && !pl.isXtream && !pl.isAddon) continue
            val firstNumber = counter
            val tail = PlaylistChannelTail(out, usedKeys, firstNumber)
            // Each link is sorted once, before its entry is built: movies and episodes are left
            // out while reading; the marked/unmarked counts decide the stray check at the end
            // (only known once the whole playlist is read), with one flag per unmarked channel.
            var vodLinks = 0
            var liveLinks = 0
            var unmarkedLinks = 0
            var linkKind = PlaylistLinks.Kind.UNMARKED
            // The playlist's own User-Agent: one shared copy for every channel with no headers of its own.
            val agent = pl.effectiveUserAgent
            val agentOnly = if (agent.isNotBlank()) mapOf("User-Agent" to agent) else emptyMap()
            val parsed = runCatching {
                LiveTvFiles.readChunks(LiveTvDirs.PLAYLISTS, file) { chunks ->
                    M3uParser.read(linesOf(chunks), { url ->
                        // Add-on lists: every entry is a channel (its link is asked for when tuned).
                        linkKind = if (pl.isAddon) PlaylistLinks.Kind.LIVE else PlaylistLinks.classify(url)
                        (linkKind == PlaylistLinks.Kind.VOD).also { if (it) vodLinks++ }
                    }) { e ->
                        try {
                            if (linkKind == PlaylistLinks.Kind.LIVE) liveLinks++ else {
                                unmarkedLinks++
                                tail.unmarkedEntry()
                            }
                            val groupTitle = e.group?.ifBlank { null } ?: "Uncategorized"
                            val baseKey = "${pl.id}|${e.tvgId ?: ""}|${e.name}"
                            var key = baseKey
                            var n = 2
                            while (!usedKeys.add(key)) { key = "$baseKey#${n++}" }
                            val number = e.chno ?: counter
                            counter = maxOf(counter, number) + 1
                            val headers = if (agent.isNotBlank() && e.headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                                if (e.headers.isEmpty()) agentOnly else e.headers + ("User-Agent" to agent)
                            } else e.headers
                            out += LiveChannel(
                                key = key,
                                sourceId = pl.id,
                                sourceName = pl.name,
                                name = e.name,
                                tvgId = e.tvgId,
                                tvgName = e.tvgName,
                                logo = e.logo,
                                groupId = if (multi) "${pl.id}::$groupTitle" else groupTitle,
                                group = groupTitle,
                                number = number,
                                url = e.url,
                                headers = headers,
                                catchup = e.catchup,
                                drm = e.drm,
                                tvgShiftMinutes = e.tvgShiftMinutes,
                                autoNumber = e.chno == null,
                                guideLanguage = e.guideLanguage,
                            )
                        } catch (failure: Throwable) {
                            // Building a channel used to happen after reading, outside the read's
                            // own failure handling: keep it that way rather than hiding the error.
                            throw ChannelEntryFailure(failure)
                        }
                    }
                }
            }
            parsed.exceptionOrNull()?.let { failure -> if (failure is ChannelEntryFailure) throw failure.cause ?: failure }
            val epgUrls = parsed.getOrNull()
            if (epgUrls == null) {
                tail.rollback()
                counter = firstNumber
                continue
            }
            embeddedEpgUrls[pl.id] = epgUrls
            val hideStrays = !pl.isAddon && prefs.currentSettings().hideStrayEntries && isMarkedPlaylist(liveLinks + vodLinks, unmarkedLinks)
            if (hideStrays) counter = tail.removeStrays(counter) { EPISODE_NAME.containsMatchIn(it) }
            val strays = tail.removed
            val count = unmarkedLinks + liveLinks - strays
            REPORT.add("Playlist \"${pl.name}\": $count channels read" + if (strays > 0) ", $strays stray entr${if (strays == 1) "y" else "ies"} left out" else "")
            if (count != pl.channelCount) {
                prefs.updatePlaylists { list -> list.map { if (it.id == pl.id) it.copy(channelCount = count) else it } }
            }
        }
        loadGroupOrder(playlists)
        builtSegments = segments
        // A playlist switched off while the channels were being read: leave its channels out
        // (it was already taken out of the guide, and this would have put it back).
        val stillOn = prefs.currentPlaylists().filter { it.liveEnabled }.mapTo(HashSet()) { it.id }
        val kept = if (out.all { it.sourceId in stillOn }) out else out.filter { it.sourceId in stillOn }
        _channels.value = kept
        saveChannelsIfChanged(segments, kept)
        if (read < playlists.size) REPORT.add("Channel list: read $read playlist(s), kept ${playlists.size - read} unchanged")
        if (read > 0) REPORT.add("Channel list updated: ${kept.size} channels in ${LiveTvClock.nowMs() - t0} ms")
        carryOverRenamedChannels(before, kept)
        // Copies made before they had tags of their own get them now (once; safe to re-run).
        runCatching {
            val n = prefs.convertCopiesToPlacements(kept)
            if (n > 0) REPORT.add("Copied channels: $n spot(s) given tags of their own, so hiding or deleting the original no longer takes the copy with it")
        }
    }

    /** The chunks of a file as lines (a line may span two chunks). */
    internal fun linesOf(chunks: Sequence<String>): Sequence<String> = sequence {
        var carry = StringBuilder()
        for (chunk in chunks) {
            var start = 0
            while (true) {
                val nl = chunk.indexOf('\n', start)
                if (nl < 0) { carry.append(chunk, start, chunk.length); break }
                if (carry.isEmpty()) yield(chunk.substring(start, nl))
                else { carry.append(chunk, start, nl); yield(carry.toString()); carry = StringBuilder() }
                start = nl + 1
            }
        }
        if (carry.isNotEmpty()) yield(carry.toString())
    }

    // ---------------------------------------------------------------- guide

    private data class EpgTarget(
        val fileId: String,
        val sourceId: String?,
        val name: String,
        val url: String,
        val userAgent: String,
        val playlistId: String? = null,
        /** How far this guide's listings are moved (its own time shift), in ms. */
        val shiftMs: Long = 0L,
        val stalkerSource: PlaylistSource? = null,
        /** No user agent typed in for it (or its playlist): turned away, it's asked again as a media player. */
        val autoAgent: Boolean = false,
        /** An add-on list's own guide (Stremio's native EPG): read from the add-on, not downloaded from [url]. */
        val addonSource: PlaylistSource? = null,
    )

    /**
     * Downloads a guide. With no user agent typed in for it (or its playlist): if the server
     * turns the app's default (browser-style) user agent away, as some guide providers do to keep
     * out web scrapers (often with a 404), it's asked again as a media player (VLC), like other
     * IPTV apps. The one that worked is remembered for that guide on this device.
     */
    private suspend fun downloadGuide(target: EpgTarget, file: String, progress: (Long) -> Unit): Boolean {
        // A guide file picked on this phone: the new file (when one came) becomes this guide's copy.
        if (GuideFiles.isUpload(target.url)) {
            val pending = GuideFiles.pendingName(GuideFiles.idOf(target.url))
            if (LiveTvFiles.exists(LiveTvDirs.EPG, pending) && LiveTvFiles.replace(LiveTvDirs.EPG, pending, file)) {
                REPORT.add("Guide \"${target.name}\": the guide file picked on this phone is in")
                return true
            }
            if (LiveTvFiles.exists(LiveTvDirs.EPG, file)) return false
            error(getString(Res.string.livetv_guide_file_other_device))
        }
        if (!target.autoAgent) return LiveTvFiles.download(target.url, LiveTvDirs.EPG, file, target.userAgent, onProgress = progress)
        val first = target.userAgent.ifBlank { XtreamClient.DEFAULT_UA }
        val second = if (first == PLAYER_UA) XtreamClient.DEFAULT_UA else PLAYER_UA
        fun nameOf(ua: String) = if (ua == PLAYER_UA) "a media player's user agent" else "the app's user agent"
        val refused = try {
            return LiveTvFiles.download(target.url, LiveTvDirs.EPG, file, first, onProgress = progress)
        } catch (e: HttpStatusException) {
            if (e.code !in GUIDE_AGENT_RETRY_CODES) throw e
            e
        }
        REPORT.add("Guide \"${target.name}\": ${nameOf(first)} got HTTP ${refused.code}; trying ${nameOf(second)}")
        val changed = try {
            LiveTvFiles.download(target.url, LiveTvDirs.EPG, file, second, onProgress = progress)
        } catch (e: HttpStatusException) {
            throw HttpStatusException(e.code, XtreamClient.httpError(e.code) + ". If this guide's provider asks for a specific user agent, enter it in the guide's settings.")
        }
        REPORT.add("Guide \"${target.name}\": loaded with ${nameOf(second)}" + if (target.sourceId != null) "; using it for this guide from now on" else "")
        target.sourceId?.let { id ->
            val remember = if (second == XtreamClient.DEFAULT_UA) "" else second
            prefs.updateEpgSources { list -> list.map { if (it.id == id) it.copy(fallbackUserAgent = remember) else it } }
        }
        return changed
    }

    /** Each guide file's time shift (ms), as last collected. */
    @kotlin.concurrent.Volatile private var targetShifts: Map<String, Long> = emptyMap()

    /**
     * How far a channel's stored listings were moved: the time shift of the guide it's matched to
     * (or given in Assign EPG; its playlist's own guide when it has none) plus the playlist's
     * tvg-shift for it. Catch-up takes this back off: the archive goes by the guide's own times.
     */
    fun guideShiftMs(channel: LiveChannel): Long {
        // A spot's own guide pick wins; otherwise the original's pick, then the automatic match.
        val overrides = prefs.currentUserState().epgOverrides
        val a = overrides[channel.key]?.takeUnless { it.isNone }
            ?: overrides[ChannelPlacement.baseKeyOf(channel.key)]?.takeUnless { it.isNone }
            ?: _autoMatches.value[ChannelPlacement.baseKeyOf(channel.key)]
        val named = a?.let { m -> prefs.currentEpgSources().firstOrNull { it.id == m.sourceId } }
        val source = named?.let { it.shiftMinutes * MINUTE }
            ?: a?.let { targetShifts[it.sourceId] }
            ?: prefs.currentPlaylists().firstOrNull { it.id == channel.sourceId }?.let { it.guideShiftMinutes * MINUTE }
            ?: 0L
        return source + channel.tvgShiftMinutes * MINUTE
    }

    private fun List<EpgProgram>.shiftedBy(ms: Long): List<EpgProgram> =
        if (ms == 0L || isEmpty()) this else map { it.copy(startMs = it.startMs + ms, stopMs = it.stopMs + ms) }

    /**
     * The first [maxBytes] of each guide on this device that comes from [pl]'s provider (one on
     * the provider's own site, an Xtream panel guide, or one named after the playlist), with its
     * name: for working out the provider's time zone.
     */
    internal suspend fun providerGuideStarts(pl: PlaylistSource, links: List<String>, maxBytes: Int): List<Pair<String, String>> =
        withContext(Dispatchers.Default) {
            fun site(link: String): String? = hostOf(link)?.split('.')?.filter { it.isNotEmpty() }?.takeLast(2)?.joinToString(".")?.takeIf { it.contains('.') }
            val sites = links.mapNotNull { site(it) }.toSet()
            val name = normalize(pl.name)
            collectEpgTargets().filter { t ->
                t.playlistId == pl.id || site(t.url) in sites || t.url.contains("xmltv.php", ignoreCase = true) ||
                    (name.length >= 3 && normalize(t.name).contains(name))
            }.mapNotNull { t ->
                val file = epgFile(t.fileId)
                if (!LiveTvFiles.exists(LiveTvDirs.EPG, file)) return@mapNotNull null
                val text = runCatching {
                    LiveTvFiles.readChunks(LiveTvDirs.EPG, file) { chunks ->
                        val sb = StringBuilder()
                        for (c in chunks) { sb.append(c); if (sb.length >= maxBytes) break }
                        sb.toString()
                    }
                }.getOrNull() ?: return@mapNotNull null
                t.name to text
            }
        }

    private fun hostOf(u: String): String? = runCatching { Url(PlaylistSource.tidyLink(u)).host.lowercase() }.getOrNull()

    /** Named guides first (they win on conflicts), then the guides playlists point to. */
    private fun collectEpgTargets(): List<EpgTarget> {
        val targets = mutableListOf<EpgTarget>()
        val allPlaylists = prefs.currentPlaylists()
        // Guide link -> the playlists that bring it as their own (built-in) guide.
        val ownersByUrl = HashMap<String, MutableSet<String>>()
        prefs.currentEpgSources().filter { it.enabled && it.url.isNotBlank() }.forEach { src ->
            val host = hostOf(src.url)
            val borrowed = if (src.userAgent.isNotBlank()) "" else allPlaylists.firstOrNull { pl ->
                pl.effectiveUserAgent.isNotBlank() && host != null && hostOf(if (pl.isXtream) pl.xtreamBase() else pl.url) == host
            }?.effectiveUserAgent.orEmpty()
            // Its own user agent first, then its playlist's, then the one that worked last time.
            val ua = src.userAgent.ifBlank { borrowed }.ifBlank { src.fallbackUserAgent }
            targets += EpgTarget(src.id, src.id, src.name, src.url, ua, shiftMs = src.shiftMinutes * MINUTE,
                autoAgent = src.userAgent.isBlank() && borrowed.isBlank())
        }
        for (pl in allPlaylists.filter { it.liveEnabled && it.useEmbeddedEpg }) {
            if (pl.isAddon) {
                // The add-on's own guide, when its list has one (Stremio's native EPG).
                if (hasAddonGuide(pl)) targets += EpgTarget("auto_addon_${pl.id}", null, "${pl.name} (built-in)", "", "",
                    playlistId = pl.id, shiftMs = pl.guideShiftMinutes * MINUTE, addonSource = pl)
                continue
            }
            if (pl.isStalker) {
                if (pl.stalker == null) continue
                targets += EpgTarget(stalkerGuideId(pl), null, "${pl.name} (built-in)", "", pl.userAgent,
                    playlistId = pl.id, shiftMs = pl.guideShiftMinutes * MINUTE, stalkerSource = pl)
                continue
            }
            val urls = mutableListOf<String>()
            pl.xtreamEpgUrl()?.let { urls += it }
            urls += embeddedEpgUrls[pl.id].orEmpty()
            urls.distinctBy { guideKey(it) }.forEach { link ->
                // The same guide as one already in the list (even written differently): that one
                // is this playlist's built-in guide too, so it isn't downloaded and read twice.
                val existing = targets.firstOrNull { it.stalkerSource == null && it.addonSource == null && it.url.isNotBlank() && guideKey(it.url) == guideKey(link) }
                val url = existing?.url ?: link
                ownersByUrl.getOrPut(url) { HashSet() } += pl.id
                if (existing == null) {
                    targets += EpgTarget(
                        GuideIds.builtIn(url), null, "${pl.name} (built-in)", url, pl.effectiveUserAgent,
                        playlistId = pl.id, shiftMs = pl.guideShiftMinutes * MINUTE,
                        autoAgent = pl.userAgent.isBlank(),
                    )
                }
            }
        }
        // Built-in guides used to be named differently here than on the TV, so a channel matched to
        // one by hand lost its guide after syncing. Now named like the TV; picks saved under the old
        // name (here, or on a phone not updated yet) are read as the new one.
        val renamed = targets.filter { it.sourceId == null && it.stalkerSource == null && it.addonSource == null && it.url.isNotBlank() }
            .associate { GuideIds.oldBuiltIn(it.url) to it.fileId }
        prefs.setGuideIdAliases(renamed)
        // A guide already downloaded under its old name is kept (moved to the new name), not downloaded again.
        renamed.forEach { (old, new) ->
            if (old != new && LiveTvFiles.exists(LiveTvDirs.EPG, epgFile(old)) && !LiveTvFiles.exists(LiveTvDirs.EPG, epgFile(new))) {
                LiveTvFiles.replace(LiveTvDirs.EPG, epgFile(old), epgFile(new))
            }
        }
        // Which playlists each guide is for (each playlist's Guides switches). A playlist's own
        // built-in guide is always on for it (its "Load built-in guide" switch decides that).
        val live = allPlaylists.filter { it.liveEnabled }
        val users = HashMap<String, Set<String>>()
        for (t in targets) {
            val owners = if (t.stalkerSource != null || t.addonSource != null) setOfNotNull(t.playlistId) else ownersByUrl[t.url].orEmpty()
            val key = t.sourceId ?: t.playlistId?.let { PlaylistSource.builtInGuideKey(it) }
            users[t.fileId] = live.filter { it.id in owners || key == null || key !in it.guidesOff }.mapTo(HashSet()) { it.id }
        }
        // A guide no playlist uses isn't downloaded or read (only when there are playlists to use one).
        if (live.isNotEmpty()) targets.removeAll { users[it.fileId].isNullOrEmpty() }
        val everyone = live.mapTo(HashSet()) { it.id }
        guideUsers = users.filter { (id, set) -> set != everyone && targets.any { it.fileId == id } }
        targetShifts = targets.associate { it.fileId to it.shiftMs }
        return targets
    }

    /**
     * What makes two guide links the same guide: one Xtream login's xmltv.php (on any of the
     * provider's addresses), or the same address written differently (http/https, letter case,
     * order of the parts after "?").
     */
    private fun guideKey(link: String): String {
        val u = runCatching { Url(link.trim()) }.getOrNull() ?: return link.trim()
        val q = u.parameters
        val user = q["username"]
        val pass = q["password"]
        if (u.encodedPath.endsWith("xmltv.php", ignoreCase = true) && !user.isNullOrBlank() && !pass.isNullOrBlank()) return "xmltv|$user|$pass"
        val params = q.entries().flatMap { (k, v) -> v.map { "$k=$it" } }.sorted().joinToString("&")
        val port = if (u.specifiedPort > 0) ":${u.specifiedPort}" else ""
        return "${u.host.lowercase()}$port${u.encodedPath}?$params"
    }

    /**
     * Guide file id -> the playlists it's switched on for, for guides that aren't on for every
     * playlist (as last collected). A guide not listed here is used by every playlist.
     */
    @kotlin.concurrent.Volatile private var guideUsers: Map<String, Set<String>> = emptyMap()

    /** Whether channels of playlist [playlistId] may get their listings from guide file [fileId]. */
    private fun guideFor(fileId: String, playlistId: String): Boolean =
        guideUsers[fileId]?.let { playlistId in it } ?: true

    /** The guides' per-playlist switches as the fingerprint sees them (null when every guide is on for every playlist: older stamps stay valid). */
    private fun guideUsersStamp(): String? {
        val g = guideUsers
        if (g.isEmpty()) return null
        return g.toSortedMap().entries.joinToString(";") { (id, set) -> id + "=" + set.sorted().joinToString(",") }.hashCode().toString()
    }

    private fun targetStamp(t: EpgTarget): String {
        val file = epgFile(t.fileId)
        // Let the parser report a damaged feed while still importing the other guides.
        val stamp = runCatching { LiveTvFiles.contentStamp(LiveTvDirs.EPG, file) }.getOrElse {
            "unreadable:${LiveTvFiles.lastModified(LiveTvDirs.EPG, file)}:${LiveTvFiles.size(LiveTvDirs.EPG, file)}"
        }
        return "${t.fileId}:$stamp" + (if (t.shiftMs != 0L) ":s=${t.shiftMs / MINUTE}" else "")
    }

    private fun guideFingerprint(settings: LiveTvSettings, targets: List<EpgTarget>): String {
        val h = guideChannelSignature(_channels.value)
        val overrides = prefs.currentUserState().epgOverrides
        // Listings are parsed into a rolling horizon. Even static XML needs another pass as
        // later hours enter that horizon, at the chosen refresh interval (at most 12 hours).
        val window = LiveTvClock.nowMs() / (settings.epgRefreshHours.coerceIn(1, 12) * HOUR)
        return "v$GUIDE_VERSION|win=$window|$h|${overrides.hashCode()}|${settings.epgPastHours}|${settings.epgFutureDays}|" + targets.joinToString(",") { targetStamp(it) } +
            (guideUsersStamp()?.let { "|gu=$it" } ?: "") +
            (nameMatchOff().takeIf { it.isNotEmpty() }?.let { "|nm=" + it.sorted().joinToString(",") } ?: "")
    }

    private fun defaultWindow(now: Long = LiveTvClock.nowMs()) = (now - 3 * HOUR) to (now + 12 * HOUR)

    private suspend fun loadGuideWindow() = withContext(Dispatchers.Default) {
        val (from, to) = defaultWindow()
        _programs.value = EpgStore.range(from, to, light = true)
        _guideGeneration.value++
    }

    private suspend fun buildPrograms(settings: LiveTvSettings, targets: List<EpgTarget>) = withContext(Dispatchers.Default) {
        val all = _channels.value
        if (all.isEmpty()) {
            _programs.value = emptyMap()
            return@withContext
        }
        val t0 = LiveTvClock.nowMs()
        // The same guide files that were just kept back (see "kept the stored guide" below):
        // reading them again would only be kept back again, so the stored guide stays.
        readGuideCollapse()?.let { (fp, _) ->
            if (fp == guideFingerprint(settings, targets)) {
                REPORT.add("Guide: same guide files as the read that was kept back; stored guide stays")
                return@withContext
            }
        }
        val hidden = prefs.currentHiddenEverywhere()
        val shownChannels = all.filter { c -> !hidden.hides(c.key, c.groupId) }
        if (shownChannels.size < all.size) REPORT.add("Guide: ${all.size - shownChannels.size} hidden channels left out")
        // Copy spots with a guide picked for that spot alone join the matching as channels
        // of their own, so their listings are stored under the spot's tag. Spots without
        // their own guide read the original's listings and need nothing here.
        val userNow = prefs.currentUserState()
        // Built only when a copy spot has a guide of its own (a map of every channel otherwise).
        val byBaseKey by lazy { shownChannels.associateBy { it.key } }
        val spotChannels = buildList {
            val spots = HashSet<String>()
            userNow.channelCopies.values.forEach { spots += it }
            userNow.customGroups.forEach { spots += it.channelKeys }
            spots.forEach { spot ->
                if (spot in userNow.epgOverrides) {
                    byBaseKey[ChannelPlacement.baseKeyOf(spot)]?.let { base ->
                        add(base.copy(key = spot, groupId = ChannelPlacement.groupOf(spot) ?: base.groupId))
                    }
                }
            }
        }
        val channels = if (spotChannels.isEmpty()) shownChannels else shownChannels + spotChannels
        val now = LiveTvClock.nowMs()
        val windowStart = now - settings.epgPastHours.coerceAtLeast(1) * HOUR
        val windowEnd = now + settings.epgFutureDays.coerceAtLeast(1) * 24 * HOUR
        // Only the hand-picked keys are looked up (one pass over the channels, no set of every key).
        val overrides = prefs.currentUserState().epgOverrides.let { picked ->
            if (picked.isEmpty()) emptyMap()
            else {
                val present = HashSet<String>()
                channels.forEach { if (it.key in picked) present += it.key }
                picked.filterKeys { it in present }
            }
        }

        val byTvgId = HashMap<String, MutableList<LiveChannel>>()
        val byName = HashMap<String, MutableList<LiveChannel>>()
        // No guide can use these when this setup has no guide sources.
        // Add-on lists with guide matching switched off: their channels only get listings that
        // were picked by hand (they have no guide ids, so name matching is all they'd get).
        val noNameMatch = nameMatchOff()
        if (targets.isNotEmpty()) channels.forEach { c ->
            if (c.key in overrides) return@forEach
            // An add-on channel's own id: its list's own guide (when it has one) lists it under that.
            val addonId = if (c.tvgId.isNullOrBlank()) AddonChannels.channelId(c.url) else null
            if (addonId != null) {
                byTvgId.getOrPut(addonId.lowercase()) { ArrayList() }.add(c)
                // Guide matching off: only the add-on's own guide (by id), no matching by name.
                if (c.sourceId in noNameMatch) return@forEach
                val tvgKey = normalize(c.tvgName ?: "")
                if (tvgKey.isNotEmpty()) byName.getOrPut(tvgKey) { ArrayList() }.add(c)
                normalize(c.name).takeIf { it.isNotEmpty() && it != tvgKey }?.let { byName.getOrPut(it) { ArrayList() }.add(c) }
                return@forEach
            }
            if (c.sourceId in noNameMatch) return@forEach
            c.tvgId?.lowercase()?.takeIf { it.isNotBlank() }?.let { byTvgId.getOrPut(it) { ArrayList() }.add(c) }
            // Each channel goes into a name's list once, even when its names read the same.
            val tvgKey = normalize(c.tvgName ?: "")
            if (tvgKey.isNotEmpty()) byName.getOrPut(tvgKey) { ArrayList() }.add(c)
            val nameKey = normalize(c.name)
            if (nameKey.isNotEmpty() && nameKey != tvgKey) byName.getOrPut(nameKey) { ArrayList() }.add(c)
            c.tvgId?.let { idName(it) }?.takeIf { it.length >= 3 && it != tvgKey && it != nameKey }?.let { k ->
                byName.getOrPut(k) { ArrayList() }.add(c)
            }
        }

        class Candidate(val score: Int, val sourceId: String, val xmltvId: String, val programs: List<EpgProgram>, val icon: String?)
        val best = HashMap<String, Candidate>()
        // Every guide's whole channel list is only kept while a picker that shows them is open:
        // otherwise each big guide's list stayed in memory while the next guide was read.
        val keepLists = listsWanted > 0
        val sourceLists = ArrayList<EpgSourceChannels>()
        val readFiles = HashSet<String>()
        // What each channel was matched to last time, for a guide file that turns out broken.
        val storedMatches: Map<String, EpgAssignment> by lazy {
            runCatching { EpgStore.autoMatches() }.getOrDefault(emptyMap()) + overrides
        }
        val channelsByKeyAll: Map<String, LiveChannel> by lazy { channels.associateBy { it.key } }

        for ((order, target) in targets.withIndex()) {
            val file = epgFile(target.fileId)
            if (!LiveTvFiles.exists(LiveTvDirs.EPG, file) && target.stalkerSource == null) continue
            setStatus(loading = true, message = "Matching guide \"${target.name}\"" + (if (targets.size > 1) " (${order + 1} of ${targets.size})" else "") + "…")
            val src = target.fileId
            val pinnedHere = overrides.filterValues { it.sourceId == src }.entries.groupBy({ it.value.xmltvId }, { it.key })
            // A guide channel's matches keep the list they were found as (no extra copy each);
            // only a guide channel matched through more than one list gets a merged set.
            val idHits = HashMap<String, Collection<LiveChannel>>()
            val nameHits = HashMap<String, Collection<LiveChannel>>()
            val mergedIds = HashSet<String>()
            val mergedNames = HashSet<String>()
            fun addHit(hits: HashMap<String, Collection<LiveChannel>>, merged: HashSet<String>, id: String, chans: Collection<LiveChannel>) {
                val cur = hits[id]
                when {
                    cur == null -> hits[id] = chans
                    cur === chans -> Unit
                    id in merged -> (cur as MutableCollection<LiveChannel>).addAll(chans)
                    else -> { hits[id] = LinkedHashSet<LiveChannel>(cur).also { it.addAll(chans) }; merged += id }
                }
            }
            fun matchOne(id: String, names: List<String>) {
                // Only channels of playlists this guide is switched on for.
                byTvgId[id.lowercase()]?.filter { guideFor(src, it.sourceId) }?.takeIf { it.isNotEmpty() }?.let { addHit(idHits, mergedIds, id, it) }
                // Names match only within the same country: "AT| TV1" isn't Bulgaria's "TV1.bg".
                val theirs = guideCountry(id)
                (names.map { normalize(it) } + normalize(id) + idName(id)).distinct().forEach { k ->
                    if (k.isNotEmpty()) byName[k]?.filter { guideFor(src, it.sourceId) }?.let { sameCountry(it, theirs) }?.takeIf { it.isNotEmpty() }?.let { addHit(nameHits, mergedNames, id, it) }
                }
            }
            if (target.stalkerSource != null) {
                val portal = target.stalkerSource
                val raw = runCatching { StalkerCatalogCache.channels(portal.id).second }.getOrDefault(emptyList())
                val native = runCatching {
                    val base = StalkerCatalogCache.guide(file, windowStart - target.shiftMs, windowEnd - target.shiftMs)
                    val archives = LiveTvFiles.list(LiveTvDirs.EPG).filter { it.startsWith("${target.fileId}_archive_") && it.endsWith(".xml") }
                    if (archives.isEmpty()) base else base.toMutableMap().apply {
                        archives.forEach { snapshot ->
                            StalkerCatalogCache.guide(snapshot, windowStart - target.shiftMs, windowEnd - target.shiftMs).forEach { (id, list) ->
                                this[id] = (this[id].orEmpty() + list).associateBy { it.startMs to it.stopMs }.values.toList()
                            }
                        }
                    }
                }.getOrDefault(emptyMap())
                val used = HashSet<String>()
                val directById = channels.filter { it.sourceId == portal.id && it.stalker != null && it.key !in overrides }.groupBy { it.stalker!!.providerId }
                val channelsByKey = channels.associateBy { it.key }
                raw.forEach { remote ->
                    val list = native[remote.id]?.let { cleanListings(it).shiftedBy(target.shiftMs) } ?: return@forEach
                    if (list.isEmpty()) return@forEach
                    val direct = directById[remote.id].orEmpty()
                    val pinned = pinnedHere[remote.id].orEmpty().mapNotNull { channelsByKey[it] }
                    (direct + pinned).forEach { channel ->
                        val score = (if (channel.key in overrides) 8 else 0) + (if (!isPlaceholderListing(list)) 2 else 0) + 1
                        if (best[channel.key]?.score?.let { it >= score } != true) {
                            best[channel.key] = Candidate(score, src, remote.id, list, remote.logo)
                            used += remote.id
                        }
                    }
                }
                readFiles += src
                if (keepLists) sourceLists += EpgSourceChannels(src, target.name, target.name,
                    raw.map { EpgChannelEntry(it.id, listOf(it.name), it.logo) }, used, guideUsers[src])
                REPORT.add("Guide \"${target.name}\": ${raw.size} portal channels, ${native.size} with listings, ${used.size} used")
                continue
            }
            val collected = HashMap<String, MutableList<EpgProgram>>()
            // Guide channels the file lists in more than one part (see oneSchedule).
            val repeated = HashSet<String>()
            var listed: Map<String, XmltvChannel> = emptyMap()
            val readT0 = LiveTvClock.nowMs()
            val result = runCatching {
                LiveTvFiles.readChunks(LiveTvDirs.EPG, file) { chunks ->
                    XmltvParser.parse(
                        chunks, windowStart - target.shiftMs, windowEnd - target.shiftMs,
                        keepUnlisted = { xid ->
                            matchOne(xid, emptyList())
                            xid in pinnedHere || idHits.containsKey(xid) || nameHits.containsKey(xid)
                        },
                        // This guide's own time shift, applied as it's stored.
                        onPrograms = { xid, list ->
                            val had = collected[xid]
                            if (had != null && had.isNotEmpty()) repeated += xid
                            (had ?: ArrayList<EpgProgram>().also { collected[xid] = it }).addAll(list.shiftedBy(target.shiftMs))
                        },
                        selectChannels = { chans ->
                            listed = chans
                            if (chans.isEmpty()) null
                            else {
                                chans.values.forEach { matchOne(it.id, it.displayNames) }
                                (idHits.keys + nameHits.keys + pinnedHere.keys).toSet()
                            }
                        }
                    )
                }
            }.onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                REPORT.add("Guide \"${target.name}\" couldn't be read (${e.message?.take(140) ?: e::class.simpleName}); ${LiveTvFiles.size(LiveTvDirs.EPG, file) / 1024} KB")
            }.getOrNull() ?: continue
            // A guide file broken part-way (cut off, bad characters) is still used for what it has,
            // but not when the listings stored from it before reach further ahead: a short broken
            // copy then replaced a good one, leaving channels with empty guides for days.
            if (result.error != null) {
                val mine = storedMatches.filterValues { it.sourceId == src }
                if (mine.isNotEmpty()) {
                    val newCount = collected.values.sumOf { l -> l.count { it.stopMs > now } }
                    val newLast = collected.values.maxOfOrNull { l -> l.maxOfOrNull { it.stopMs } ?: 0L } ?: 0L
                    val old = runCatching { EpgStore.range(now, windowEnd, light = true, channels = mine.keys) }.getOrDefault(emptyMap())
                    val oldCount = old.values.sumOf { it.size }
                    val oldLast = old.values.maxOfOrNull { l -> l.maxOfOrNull { it.stopMs } ?: 0L } ?: 0L
                    if (oldLast > now && oldLast > newLast && newCount < oldCount) {
                        val kept = runCatching { EpgStore.range(windowStart, windowEnd, channels = mine.keys) }.getOrDefault(emptyMap())
                        kept.forEach { (key, list) ->
                            val a = mine[key] ?: return@forEach
                            // Stored listings already carry the playlist's tvg-shift, which is added again below.
                            val shift = (channelsByKeyAll[key]?.tvgShiftMinutes ?: 0) * MINUTE
                            val score = if (key in overrides) 9 else 3
                            if (list.isNotEmpty() && (best[key]?.score ?: -1) < score) best[key] = Candidate(score, src, a.xmltvId, list.shiftedBy(-shift), null)
                        }
                        readFiles += src
                        if (keepLists) sourceLists += EpgSourceChannels(src, target.name, hostOf(target.url) ?: target.name,
                            listed.values.map { EpgChannelEntry(it.id, it.displayNames, it.icon) }, mine.values.mapTo(HashSet()) { it.xmltvId }, guideUsers[src])
                        REPORT.add("Guide \"${target.name}\": the new copy is broken (${result.error}) and has less in it ($newCount listings ahead) than the one stored before ($oldCount); kept the stored one")
                        continue
                    }
                }
            }
            if (repeated.isNotEmpty()) {
                var fixed = 0
                repeated.forEach { xid ->
                    val before = collected[xid] ?: return@forEach
                    val one = oneSchedule(before)
                    if (one.size != before.size) { collected[xid] = one.toMutableList(); fixed++ }
                }
                if (fixed > 0) REPORT.add("Guide \"${target.name}\": $fixed channels listed more than once in the file now have one schedule")
            }
            val entryCount = if (listed.isNotEmpty()) listed.size else result.programChannelIds.size
            val used = HashSet<String>()
            fun offer(xid: String, chans: Collection<LiveChannel>, idMatch: Boolean, pinned: Boolean) {
                val list = collected[xid]?.let { cleanListings(it) } ?: return
                if (list.isEmpty()) return
                val real = !isPlaceholderListing(list)
                val score = (if (pinned) 8 else 0) + (if (real) 2 else 0) + (if (idMatch) 1 else 0)
                val icon = listed[xid]?.icon
                chans.forEach { c ->
                    val cur = best[c.key]
                    if (cur == null || score > cur.score) {
                        best[c.key] = Candidate(score, src, xid, list, icon)
                        used += xid
                    }
                }
            }
            pinnedHere.forEach { (xid, keys) -> offer(xid, keys.mapNotNull { k -> channels.firstOrNull { it.key == k } }, idMatch = true, pinned = true) }
            idHits.forEach { (xid, chans) -> offer(xid, chans, idMatch = true, pinned = false) }
            nameHits.forEach { (xid, chans) -> offer(xid, chans, idMatch = false, pinned = false) }
            readFiles += src
            if (keepLists) sourceLists += EpgSourceChannels(
                src, target.name, hostOf(target.url) ?: target.name,
                listed.values.map { EpgChannelEntry(it.id, it.displayNames, it.icon) }
                    .ifEmpty { result.programChannelIds.map { EpgChannelEntry(it, emptyList(), null) } },
                used, guideUsers[src]
            )
            REPORT.add("Guide \"${target.name}\": $entryCount guide channels, ${collected.size} kept with listings, ${used.size} used, read in ${LiveTvClock.nowMs() - readT0} ms")
            if (entryCount >= 20 && used.isEmpty()) REPORT.add("Guide \"${target.name}\" matched none of the channels: its channel ids and names don't match the playlist's")
        }

        val programs = HashMap<String, List<EpgProgram>>(best.size)
        val auto = HashMap<String, EpgAssignment>(best.size)
        val logos = HashMap<String, String>()
        // Channels with a tvg-shift in the playlist: their listings moved by that too.
        val tvgShifts = channels.filter { it.tvgShiftMinutes != 0 }.associate { it.key to it.tvgShiftMinutes * MINUTE }
        best.forEach { (key, c) ->
            // Entries that only say there's nothing listed aren't stored: the guide shows a gap the same way.
            programs[key] = c.programs.let { l -> if (l.any { isEmptyListing(it) }) l.filterNot { isEmptyListing(it) } else l }.shiftedBy(tvgShifts[key] ?: 0L)
            if (key !in overrides) auto[key] = EpgAssignment(c.sourceId, c.xmltvId)
            c.icon?.takeIf { it.isNotBlank() }?.let { logos[key] = it }
        }
        if (tvgShifts.isNotEmpty()) REPORT.add("Guide: ${tvgShifts.size} channels moved by the playlist's tvg-shift")
        // Shows that already aired and the new guide no longer has (many guides start at "now", or
        // put "No information" over yesterday): carried over from the stored guide, so the guide
        // and catch-up still show them for as long as Past Shows Kept says. Only for channels still
        // on the same guide channel.
        runCatching {
            val storedMatches = EpgStore.autoMatches()
            val same = programs.keys.filter { key ->
                val c = best[key] ?: return@filter false
                val before = overrides[key] ?: storedMatches[key] ?: return@filter false
                before.sourceId == c.sourceId && before.xmltvId == c.xmltvId
            }
            var carried = 0
            for (part in same.chunked(400)) {
                val old = EpgStore.range(windowStart, now, light = false, channels = part)
                for (key in part) {
                    val before = old[key] ?: continue
                    carryAired(before, programs[key].orEmpty(), windowStart, now)?.let { (list, added) ->
                        programs[key] = list; carried += added
                    }
                }
            }
            if (carried > 0) REPORT.add("Guide: kept $carried shows from before that the new guide no longer lists (within Past Shows Kept)")
        }
        // A re-read must never leave the guide worse off than it was. A provider's guide file
        // that's still being filled in matches almost nothing, and storing that replaced a guide
        // that worked (and the next update read the same half-empty file again). So when this
        // read loses more than half of the channels the stored guide had, it's not stored and the
        // working guide stays. Only channels still in the playlists, matched automatically, from
        // a guide that was read and is still on for them, are counted, so deleting channels or
        // playlists or switching a guide off never trips it. A guide that really did shrink is
        // taken on the third guide download in a row that finds it the same way.
        run {
            val sourceOf = channels.associate { it.key to it.sourceId }
            // Add-on lists with name matching switched off lose their name matches on purpose.
            val nameOff = nameMatchOff()
            val stored = runCatching { EpgStore.autoMatches() }.getOrDefault(emptyMap())
            val before = stored.count { (key, m) ->
                val src = sourceOf[key]
                src != null && src !in nameOff && key !in overrides && m.sourceId in readFiles && guideFor(m.sourceId, src)
            }
            val after = auto.keys.count { key -> key !in overrides && sourceOf[key].let { it != null && it !in nameOff } }
            if (before >= MIN_GUIDE_FOR_COLLAPSE_CHECK && after * 2 < before) {
                // Counted once per new guide download (the fingerprint holds each guide file's
                // stamp), not once per app start that reads the same file again.
                val fp = guideFingerprint(settings, targets)
                val last = readGuideCollapse()
                val seen = if (last?.first == fp) last.second else (last?.second ?: 0) + 1
                if (seen < GUIDE_COLLAPSE_ACCEPT_AFTER) {
                    runCatching { LiveTvFiles.writeSmall(LiveTvDirs.STATE, GUIDE_COLLAPSE_FILE, fp + "\n" + seen) }
                    REPORT.add(
                        "Guide: kept the stored guide — this read matched $after channels against the $before it had " +
                            "(the guide file is probably still being filled in; seen $seen time(s))"
                    )
                    return@withContext
                }
                REPORT.add("Guide: matched $after channels against $before in $seen guide downloads in a row, so the smaller guide is used")
            }
            runCatching { LiveTvFiles.delete(LiveTvDirs.STATE, GUIDE_COLLAPSE_FILE) }
        }
        setStatus(loading = true, message = "Storing the guide…")
        runCatching { EpgStore.replaceAll(guideFingerprint(settings, targets), programs, auto) }
            .onFailure {
                REPORT.add("Guide couldn't be stored (${it.message?.take(120) ?: it::class.simpleName}): the stored guide stays as it was until the next update")
                // Storage full: say so (a failure always gets its own message), and keep the guide from before.
                if (isStorageFull(it)) guideStoreError = "The guide couldn't update. $STORAGE_FULL"
            }
        _autoMatches.value = auto
        _epgLogos.value = logos
        // Every guide's channel list is only kept while Assign EPG or the logo picker is open.
        // (A picker opened during the update reads its own lists, see ensureSourceLists.)
        if (keepLists && listsWanted > 0) _epgSources.value = sourceLists
        val (from, to) = defaultWindow(now)
        val copies = GuideWindowCopies(from, to)
        val window = HashMap<String, List<EpgProgram>>(best.size)
        best.forEach { (key, c) ->
            val list = copies.forGuide(c.sourceId, c.xmltvId, c.programs)
            if (list.isNotEmpty()) window[key] = tvgShifts[key]?.let { list.shiftedBy(it) } ?: list
        }
        _programs.value = window
        _guideGeneration.value++
        REPORT.add("Guide matched and stored: ${programs.size} of ${channels.size} channels have listings, in ${LiveTvClock.nowMs() - t0} ms")
    }

    /** Listings cleaned the TV app's way: sorted, overlaps resolved, placeholders over real shows dropped. */
    /**
     * Some guide files list a channel several times over, further down the file: the same
     * schedule again, a copy an hour early, another source's titles. Joined, they ended up on top
     * of each other. Here the channel is left with one schedule: times the file gives most often
     * win, then the part listed first; a show running into the next by up to 5 minutes still
     * counts as following it.
     */
    internal fun oneSchedule(list: List<EpgProgram>): List<EpgProgram> {
        class Slot(val start: Long, val stop: Long, val first: Int, val program: EpgProgram) { var listed = 0 }
        val slots = LinkedHashMap<Pair<Long, Long>, Slot>()
        list.forEachIndexed { i, p -> slots.getOrPut(p.startMs to p.stopMs) { Slot(p.startMs, p.stopMs, i, p) }.listed++ }
        fun soft(start: Long, stop: Long) = minOf(5 * 60_000L, (stop - start) / 2)
        val kept = ArrayList<Slot>()
        for (slot in slots.values.sortedWith(compareByDescending<Slot> { it.listed }.thenBy { it.first })) {
            val mine = soft(slot.start, slot.stop)
            val clash = kept.any { k ->
                if (k.start <= slot.start) k.stop - soft(k.start, k.stop) > slot.start
                else k.start < slot.stop - mine
            }
            if (!clash) kept += slot
        }
        return kept.sortedBy { it.start }.map { it.program }
    }

    private fun cleanListings(list: List<EpgProgram>): List<EpgProgram> {
        if (list.isEmpty()) return list
        val sorted = list.filter { it.stopMs > it.startMs }.sortedBy { it.startMs }
        val out = ArrayList<EpgProgram>(sorted.size)
        var lastStop = Long.MIN_VALUE
        for (p in sorted) {
            if (p.startMs < lastStop) {
                // Overlaps the show before: a placeholder gives way; a real show cuts the one before.
                if (isPlaceholderTitle(p.title)) continue
                val prev = out.lastOrNull()
                if (prev != null && prev.stopMs > p.startMs) {
                    if (isPlaceholderTitle(prev.title)) out.removeAt(out.lastIndex) else out[out.lastIndex] = prev.copy(stopMs = p.startMs)
                }
            }
            out += p
            lastStop = p.stopMs
        }
        return out
    }

    private fun isPlaceholderListing(list: List<EpgProgram>): Boolean = list.all { isPlaceholderTitle(it.title) }

    /**
     * [new] with the real shows of [old] that ended between [from] and [until] added wherever
     * [new] has no real show at that time (a placeholder there gives way, unless it's still on
     * after [until]). Null when nothing was added.
     */
    private fun carryAired(old: List<EpgProgram>, new: List<EpgProgram>, from: Long, until: Long): Pair<List<EpgProgram>, Int>? {
        val out = ArrayList(new)
        var added = 0
        for (o in old.sortedBy { it.startMs }) {
            if (o.stopMs <= from || o.stopMs > until || o.stopMs <= o.startMs || isPlaceholderTitle(o.title)) continue
            fun overlaps(p: EpgProgram) = p.startMs < o.stopMs && p.stopMs > o.startMs
            if (out.any { overlaps(it) && (!isPlaceholderTitle(it.title) || it.stopMs > until) }) continue
            out.removeAll { overlaps(it) }
            out += o
            added++
        }
        return if (added == 0) null else out.sortedBy { it.startMs } to added
    }

    /** How many pickers (Assign EPG, Change logo) are open and want every guide's channel list. */
    @kotlin.concurrent.Volatile private var listsWanted = 0

    /**
     * Assign EPG or the logo picker closed: once none is open, the guides' channel lists (which
     * can hold tens of thousands of channels) are let go; they're read again the next time.
     */
    fun releaseSourceLists() {
        listsWanted = (listsWanted - 1).coerceAtLeast(0)
        if (listsWanted == 0) _epgSources.value = emptyList()
    }

    /**
     * Assign EPG (or the logo picker) opened: make sure every guide's channel list is there.
     * Each call is matched by one [releaseSourceLists] when the picker closes.
     */
    fun ensureSourceLists() {
        listsWanted++
        if (_epgSources.value.isNotEmpty() || _epgListsLoading.value) return
        _epgListsLoading.value = true
        scope.launch {
            runCatching {
                val targets = collectEpgTargets()
                val lists = ArrayList<EpgSourceChannels>()
                for (t in targets) {
                    val file = epgFile(t.fileId)
                    if (!LiveTvFiles.exists(LiveTvDirs.EPG, file)) continue
                    val listed = withContext(Dispatchers.Default) {
                        if (t.stalkerSource != null) StalkerCatalogCache.channels(t.stalkerSource.id).second.associate {
                            it.id to XmltvChannel(it.id, listOf(it.name), it.logo)
                        } else LiveTvFiles.readChunks(LiveTvDirs.EPG, file) { chunks ->
                            var found: Map<String, XmltvChannel> = emptyMap()
                            // Only the channel list is needed: stop at the first show.
                            XmltvParser.parse(chunks, 0L, 1L, selectChannels = { chans -> found = chans; throw ChannelListRead() })
                            found
                        }
                    }.orEmpty()
                    val used = _autoMatches.value.values.filter { it.sourceId == t.fileId }.mapTo(HashSet()) { it.xmltvId }
                    lists += EpgSourceChannels(t.fileId, t.name, hostOf(t.url) ?: t.name, listed.values.map { EpgChannelEntry(it.id, it.displayNames, it.icon) }, used, guideUsers[t.fileId])
                }
                // Only if a picker is still open (and an update didn't put fresher lists there meanwhile).
                if (listsWanted > 0 && _epgSources.value.isEmpty()) _epgSources.value = lists
            }
            _epgListsLoading.value = false
        }
    }

    private class ChannelListRead : RuntimeException()

    /** Assign EPG: these channels' guides were changed; match again. */
    fun applyEpgChanges(changes: Map<String, EpgAssignment?>) {
        changes.forEach { (key, a) -> prefs.setEpgOverride(key, a) }
        rematchEpg()
    }

    fun rematchEpg() {
        scope.launch {
            mutex.withLock {
                runCatching {
                    setStatus(loading = true, message = "Matching guide data…")
                    buildPrograms(prefs.currentSettings(), collectEpgTargets())
                }
                _status.value = _status.value.copy(loading = false, loadedOnce = true)
            }
        }
    }

    // ---------------------------------------------------------------- guide reads

    /** What's on now and next for each channel, from the hours kept in memory. */
    fun nowNext(keys: Collection<String>, nowMs: Long = LiveTvClock.nowMs()): Map<String, NowNext> {
        val progs = _programs.value
        val out = HashMap<String, NowNext>()
        keys.forEach { k ->
            val l = progs[guideKeyFor(k)] ?: return@forEach
            val cur = l.firstOrNull { nowMs >= it.startMs && nowMs < it.stopMs }
            val nxt = l.firstOrNull { it.startMs >= (cur?.stopMs ?: nowMs) }
            out[k] = NowNext(cur, nxt)
        }
        return out
    }

    /** Listings for these channels across [fromMs, toMs), read from the stored guide. */
    suspend fun programsIn(keys: Collection<String>, fromMs: Long, toMs: Long): Map<String, List<EpgProgram>> =
        withContext(Dispatchers.Default) {
            // Asked by spot tag, answered by spot tag; listings are read by original tag.
            val askedByGuide = keys.groupBy { guideKeyFor(it) }
            val loaded = EpgStore.range(fromMs, toMs, light = true, channels = askedByGuide.keys)
            buildMap { askedByGuide.forEach { (guideKey, asked) -> asked.forEach { put(it, loaded[guideKey].orEmpty()) } } }
        }

    suspend fun guideCoverageListings(keys: Collection<String>, fromMs: Long, toMs: Long): Map<String, List<EpgProgram>> =
        withContext(Dispatchers.Default) {
            val askedByGuide = keys.groupBy { guideKeyFor(it) }
            val loaded = EpgStore.rangeForGuideCoverage(fromMs, toMs, askedByGuide.keys) ?: error("Stored TV guide is unavailable")
            buildMap { askedByGuide.forEach { (guideKey, asked) -> asked.forEach { put(it, loaded[guideKey].orEmpty()) } } }
        }

    /**
     * Every airing of a show whose title contains [query] between [fromMs] and [toMs], on
     * [channels] (keys), soonest first, at most [limit]: (channel key, show). Without the guide's
     * "nothing listed" entries. For the guide search's "Shows" list.
     */
    suspend fun titleAirings(query: String, channels: Collection<String>, fromMs: Long, toMs: Long, limit: Int = 150): List<Pair<String, EpgProgram>> =
        withContext(Dispatchers.Default) {
            val q = query.trim()
            if (q.length < 3) return@withContext emptyList()
            // Asked by spot tag, answered by spot tag; listings are read by original tag.
            val askedByGuide = channels.groupBy { guideKeyFor(it) }
            val wanted = askedByGuide.keys
            EpgStore.findByWords(fromMs, toMs, fromMs, listOf(q), inDescription = false, limit = 2_000)
                .filter { (ch, p) -> ch in wanted && p.title.contains(q, ignoreCase = true) && !isPlaceholderTitle(p.title) }
                .flatMap { (guideKey, p) -> askedByGuide[guideKey].orEmpty().map { it to p } }
                .sortedBy { it.second.startMs }
                .take(limit)
        }

    /** One show's full details. */
    suspend fun programDetails(channelKey: String, startMs: Long): EpgProgram? =
        withContext(Dispatchers.Default) { EpgStore.program(guideKeyFor(channelKey), startMs) }
            ?: _programs.value[guideKeyFor(channelKey)]?.firstOrNull { it.startMs == startMs }

    /** A retained UI row must still belong to the currently configured portal identity. */
    fun isCurrentStalkerChannel(channel: LiveChannel): Boolean {
        val ref = channel.stalker ?: return false
        val source = prefs.currentPlaylists().firstOrNull { it.id == channel.sourceId && it.liveEnabled && it.isStalker } ?: return false
        return ref.sourceIdentity != null && ref.sourceIdentity == StalkerGateway.sourceIdentity(source)
    }

    /** A channel's whole schedule for the days the guide keeps. */
    suspend fun channelSchedule(channelKey: String, fromMs: Long, toMs: Long): List<EpgProgram> {
        // Archive listings belong to the original channel, whichever spot asked for them.
        ensureArchives(listOf(ChannelPlacement.baseKeyOf(channelKey)), fromMs, toMs)
        return withContext(Dispatchers.Default) { EpgStore.channelRange(guideKeyFor(channelKey), fromMs, toMs) }
    }

    /** Some portals expose historical listings only through a channel/day archive API. */
    private suspend fun ensureArchives(keys: Collection<String>, fromMs: Long, toMs: Long) {
        val now = LiveTvClock.nowMs()
        if (fromMs >= now || fromMs >= toMs) return
        val wanted = keys.toHashSet()
        val selected = _channels.value.filter { it.key in wanted && it.stalker != null && it.catchup != null }
        if (selected.isEmpty()) return
        mutex.withLock {
            for (channel in selected) {
                val source = prefs.currentPlaylists().firstOrNull { it.id == channel.sourceId && it.liveEnabled && it.useEmbeddedEpg } ?: continue
                val config = source.stalker ?: continue
                if (channel.stalker?.sourceIdentity != StalkerGateway.sourceIdentity(source)) continue
                val override = prefs.currentUserState().epgOverrides[channel.key]
                if (override != null && (override.isNone || override.sourceId != stalkerGuideId(source))) continue
                val assigned = _autoMatches.value[channel.key]
                if (override == null && assigned != null && assigned.sourceId != stalkerGuideId(source)) continue
                val shift = guideShiftMs(channel)
                // Only as far back as "Past guide kept", like the guide file's listings.
                val keptFrom = now - prefs.currentSettings().epgPastHours.coerceAtLeast(1) * HOUR
                val start = maxOf(fromMs - shift, now - channel.catchup!!.days * 24L * HOUR, keptFrom)
                val end = minOf(toMs - shift, now)
                if (start >= end) continue
                val first = CivilTime.at(start, config.timezone)
                val last = CivilTime.at(end - 1, config.timezone)
                val firstDay = CivilTime.daysFromCivil(first.year, first.month, first.day)
                val lastDay = CivilTime.daysFromCivil(last.year, last.month, last.day)
                for (day in firstDay..lastDay) {
                    val date = CivilTime.atUtc(day * 24 * HOUR).let { "${it.year.toString().padStart(4, '0')}-${it.month.toString().padStart(2, '0')}-${it.day.toString().padStart(2, '0')}" }
                    val file = "${stalkerGuideId(source)}_archive_${channel.stalker!!.providerId.encodeURLParameter()}_$date.xml"
                    // Archive listings may be corrected by the provider, including on closed dates.
                    val fresh = LiveTvFiles.exists(LiveTvDirs.EPG, file) && now - LiveTvFiles.lastModified(LiveTvDirs.EPG, file) < HOUR
                    if (fresh) continue
                    try {
                        val identity = StalkerGateway.sourceIdentity(source)
                        val rows = StalkerGateway.client(source).archiveGuide(channel.stalker.providerId, date)
                        LiveTvFiles.writeTextStream(LiveTvDirs.EPG, file,
                            publish = { commit -> prefs.withCurrentPlaylist(source, commit) }) { emit -> rows.forEach { emit(StalkerCatalogCache.guideLine(it, identity)) } }
                        val incoming = rows.filter { it.channelId == channel.stalker.providerId }.map { p ->
                            EpgProgram(p.startMillis + shift, p.stopMillis + shift, p.title, p.description, p.category,
                                stalkerProgramId = p.archiveProgramId, stalkerArchiveAvailable = p.archiveAvailable,
                                stalkerSourceIdentity = identity.takeIf { p.archiveProgramId != null })
                        }
                        withContext(Dispatchers.Default) {
                            val previous = EpgStore.channelRange(channel.key, 0L, Long.MAX_VALUE)
                            val merged = cleanListings((previous + incoming.filterNot { isEmptyListing(it) }).associateBy { it.startMs to it.stopMs }.values.toList())
                            prefs.withCurrentPlaylist(source) {
                                EpgStore.replaceChannels(EpgStore.fingerprint().orEmpty(), setOf(channel.key), mapOf(channel.key to merged),
                                    _autoMatches.value[channel.key]?.let { mapOf(channel.key to it) }.orEmpty())
                            }
                        }
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        // The existing guide remains usable if the portal archive is unavailable.
                    }
                }
            }
        }
    }

    /** Moves the in-memory window along (called now and then while Live TV is open). */
    fun refreshWindow() {
        scope.launch { runCatching { loadGuideWindow() } }
    }

    // ---------------------------------------------------------------- display names and logos

    private fun named(channels: List<LiveChannel>, user: ChannelDisplayOverrides, nameRemovals: String, cleanGroups: Boolean = false): List<LiveChannel> {
        val terms = ChannelNameEditor.terms(nameRemovals)
        if (user.channelNames.isEmpty() && user.channelNumbers.isEmpty() && user.groupNames.isEmpty() && terms.isEmpty()) return channels
        val spaced = if (terms.isEmpty()) emptyMap() else channels.groupBy { it.sourceId }.mapValues { (_, list) -> ChannelNameEditor.spacePrefixes(list.map { it.name }, terms) }
        val currentKeys = channels.mapTo(HashSet()) { it.key }
        // A copy spot's rename/number belongs to that spot alone: never carried onto the original.
        val namesById = stableIndex(user.channelNames.filterKeys { it !in currentKeys && !ChannelPlacement.isPlacement(it) })
        val numbersById = stableIndex(user.channelNumbers.filterKeys { it !in currentKeys && !ChannelPlacement.isPlacement(it) })
        // Group names get the same cleaning when that's switched on. Worked out once per
        // distinct group name; a group you renamed yourself keeps your name.
        val cleanedGroups: Map<String, String> =
            if (cleanGroups && terms.isNotEmpty()) channels.mapTo(HashSet()) { it.group }.associateWith { ChannelNameEditor.clean(it, terms) }
            else emptyMap()
        return channels.map { c ->
            val id = stableId(c.key)
            val cleaned = if (terms.isEmpty()) null else ChannelNameEditor.clean(c.name, terms, spaced[c.sourceId].orEmpty()).takeIf { it != c.name }
            val name = user.channelNames[c.key] ?: id?.let { namesById[it] } ?: cleaned ?: c.name
            val number = user.channelNumbers[c.key] ?: id?.let { numbersById[it] } ?: c.number
            val group = user.groupNames[c.groupId] ?: cleanedGroups[c.group]?.ifBlank { null } ?: c.group
            // Only channels that actually change are copied: the rest stay the same objects as
            // the playlist's list, so the app doesn't hold every channel twice.
            if (name == c.name && number == c.number && group == c.group) c
            else c.copy(name = name, number = number, group = group)
        }
    }

    private fun withLogos(channels: List<LiveChannel>, epgLogos: Map<String, String>, preferEpg: Set<String>): List<LiveChannel> {
        if (epgLogos.isEmpty()) return channels
        return channels.map { c ->
            val fromGuide = epgLogos[c.key]
            val own = c.logo?.takeIf { it.isNotBlank() }
            val logo = if (c.sourceId in preferEpg) fromGuide ?: c.logo else own ?: fromGuide
            // The one not chosen stands behind it, for when the chosen one can't be loaded.
            val backup = (if (logo == fromGuide) own else fromGuide)?.takeIf { it != logo }
            if (logo == c.logo && backup == c.logoBackup) c else c.copy(logo = logo, logoBackup = backup)
        }
    }

    private fun withPickedLogos(channels: List<LiveChannel>, picked: Map<String, String>): List<LiveChannel> {
        if (picked.isEmpty()) return channels
        val current = channels.mapTo(HashSet()) { it.key }
        // A copy spot's picked logo belongs to that spot alone: never carried onto the original.
        val byId = stableIndex(picked.filterKeys { it !in current && !ChannelPlacement.isPlacement(it) })
        return channels.map { c ->
            val logo = picked[c.key] ?: stableId(c.key)?.let { byId[it] }
            if (logo == null || logo == c.logo) c
            else c.copy(logo = logo, logoBackup = c.logo?.takeIf { it.isNotBlank() } ?: c.logoBackup)
        }
    }

    /** "playlist|tvg-id" from a channel key, or null when the channel has no tvg-id. */
    private fun stableId(key: String): String? {
        val parts = key.split('|', limit = 3)
        if (parts.size < 3 || parts[1].isBlank()) return null
        return parts[0] + "|" + parts[1]
    }

    private fun <T> stableIndex(byKey: Map<String, T>): Map<String, T> {
        val out = HashMap<String, T>()
        byKey.forEach { (k, v) -> stableId(k)?.let { if (it !in out) out[it] = v } }
        return out
    }

    // ---------------------------------------------------------------- helpers

    private const val HOUR = 60L * 60L * 1000L

    /** The message when the phone ran out of storage during a guide update. */
    private const val STORAGE_FULL = "Not enough storage space on this device. The guide from before is kept."

    /** Set when the matched guide couldn't be stored because storage is full (shown once the update ends). */
    @kotlin.concurrent.Volatile private var guideStoreError: String? = null

    /** The last guide read that was kept back for losing most of its channels: its fingerprint and how many downloads in a row did. */
    private fun readGuideCollapse(): Pair<String, Int>? = runCatching {
        val lines = LiveTvFiles.readSmall(LiveTvDirs.STATE, GUIDE_COLLAPSE_FILE)?.lines() ?: return null
        lines[0] to lines[1].trim().toInt()
    }.getOrNull()

    /** The device ran out of storage (the guide database or a file couldn't be written). */
    private fun isStorageFull(e: Throwable): Boolean {
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth++ < 8) {
            if (t::class.simpleName == "SQLiteFullException") return true
            val m = t.message.orEmpty()
            if ("ENOSPC" in m || "No space left" in m || "SQLITE_FULL" in m || "database or disk is full" in m) return true
            t = t.cause
        }
        return false
    }
    private const val MINUTE = 60_000L
    /** A stored guide smaller than this isn't checked for a collapse (small guides change a lot). */
    private const val MIN_GUIDE_FOR_COLLAPSE_CHECK = 50
    /** A guide download that keeps losing most channels is taken on this many downloads in a row. */
    private const val GUIDE_COLLAPSE_ACCEPT_AFTER = 3
    private const val GUIDE_COLLAPSE_FILE = "guide_collapse_check.txt"
    private const val STALE_CHECK_MS = 30L * 60L * 1000L
    /** Opening Live TV doesn't check again this soon after the last automatic check. */
    private const val RECHECK_GAP_MS = 5L * 60L * 1000L
    private const val GUIDE_VERSION = 2
    /** Tried for M3U links that don't send channels to the default user agent (see [downloadM3u]). */
    private const val PLAYER_UA = "VLC/3.0.20 LibVLC/3.0.20"
    /** Answers a guide server gives a user agent it doesn't like (see downloadGuide). */
    private val GUIDE_AGENT_RETRY_CODES = setOf(401, 403, 404, 406, 451, 884)

    private val PLACEHOLDER_TITLES = Regex(
        """(programming|program|programme|no information|no info|no program information|no programme information|""" +
            """to be announced|tba|tbd|n/?a|off air|no data|no epg|not available|information not available|""" +
            """regular programming|scheduled programming|paid programming|coming soon|no program guide available)\.?"""
    )
    /** An Xtream channel, movie or episode link, with the login in it. */
    private val XTREAM_CHANNEL_LINK = Regex(
        """^(https?://[^\s?#]+?)/(?:live/|movie/|series/)?([^/\s?#]+)/([^/\s?#]+)/\d+(?:\.[A-Za-z0-9]+)?(?:\?.*)?$""",
        RegexOption.IGNORE_CASE
    )
    private val qualityTokens = Regex("""\b(fhd|uhd|hd|sd|4k|8k|hevc|h265|h264|1080p|720p|backup|raw|\d{2,3}\s?fps)\b""")
    private val prefixToken = Regex("""^[a-z]{2,3}\s*[:|]\s*""")
    private val leadingSymbols = Regex("""^[^\p{L}\p{N}\[(|]+""")
    private val bracketed = Regex("""\[.*?]|\(.*?\)""")
    private val countryEnd = Regex("""(\.(com|co|net|tv))?\.[a-z]{2}$""", RegexOption.IGNORE_CASE)

    /** A movie or episode in an M3U (by its link), not a live channel. */
    fun isVodEntry(url: String): Boolean = PlaylistLinks.classify(url) == PlaylistLinks.Kind.VOD

    /** "S01E02", "S1 E2", "S01.E02": named like a series episode, not a channel. */
    private val EPISODE_NAME = Regex("""\bS\d{1,3}\s*[._-]?\s*E\d{1,4}\b""", RegexOption.IGNORE_CASE)

    /**
     * A playlist whose links say what each entry is (/live/, /movie/, /series/): at least 50
     * marked, and no more than 1 in 100 unmarked. Many providers' live links have no marker at
     * all, so the stray check only applies where nearly everything has one.
     */
    internal fun isMarkedPlaylist(marked: Int, unmarked: Int): Boolean =
        marked >= 50 && unmarked * 100 <= marked

    /**
     * A stray entry in a marked playlist: no marker in its link and named like an episode.
     * Providers' exports sometimes tack these on; they showed up as one-item Live TV groups
     * ("EURO Russian" with "RU | Telekanal S02 E02"). A marked live channel is never one.
     */
    internal fun isStrayEntry(e: M3uEntry): Boolean =
        !PlaylistLinks.hasLivePath(e.url) && EPISODE_NAME.containsMatchIn(e.name)

    /**
     * Entries that only say there's nothing listed ("No information", "No Program Guide
     * Available"…, with no description): not stored, since the guide shows a gap the same way.
     * Narrower than [isPlaceholderTitle] ("To be announced", "Paid programming" are still stored).
     */
    private val EMPTY_TITLES = Regex(
        """(no information|no info|no program information|no programme information|no data|no epg|""" +
            """not available|information not available|no program guide available|no programme guide available)\.?"""
    )

    internal fun isEmptyListing(p: EpgProgram): Boolean =
        p.description.isNullOrBlank() && p.title.length < 40 && EMPTY_TITLES.matches(p.title.trim().lowercase())

    /** "Programming", "No information", "To Be Announced"… (no real show). */
    fun isPlaceholderTitle(title: String): Boolean = PLACEHOLDER_TITLES.matches(title.trim().lowercase())

    /** A guide or tvg-id as a name: "GloboSP.br" -> "globosp". */
    internal fun idName(id: String): String = normalize(id.trim().replace(countryEnd, ""))

    /**
     * Country codes a guide id or a channel's tag can name, as the area they belong to. Places
     * whose providers often mix each other's channels under one tag share an area (Germany,
     * Austria and Switzerland; the UK and Ireland; the US and Canada; Australia and New
     * Zealand). Codes that are just as often a language (EN, ES, AR, PT…) never block a match.
     */
    private val COUNTRY_AREA: Map<String, String> = buildMap {
        listOf("de", "at", "ch").forEach { put(it, "dach") }
        listOf("uk", "gb", "ie").forEach { put(it, "ukie") }
        listOf("us", "ca").forEach { put(it, "usca") }
        listOf("au", "nz").forEach { put(it, "aunz") }
        listOf("fr", "it", "nl", "be", "pl", "bg", "ro", "hu", "gr", "tr", "se", "no", "dk", "fi", "cz", "sk",
            "hr", "rs", "si", "ba", "mk", "al", "ua", "lt", "lv", "ee", "in", "pk", "br", "mx", "il", "za")
            .forEach { put(it, it) }
    }
    private val guideCountryRx = Regex("""\.([a-z]{2})(?:@.*)?$""", RegexOption.IGNORE_CASE)
    private val tagCountryRx = Regex("""^\s*[\[(]?([A-Za-z]{2})[\])]?\s*[|:\-]""")

    /** "TV1.bg" -> Bulgaria's area; null when the id names no country (or a language-like code). */
    internal fun guideCountry(id: String): String? =
        guideCountryRx.find(id.trim())?.groupValues?.get(1)?.lowercase()?.let { COUNTRY_AREA[it] }

    /** "AT| TV1 HD" (or a group "AT | Sport") -> Austria's area; null when it doesn't say. */
    internal fun channelCountry(c: LiveChannel): String? =
        tagCountryRx.find(c.name)?.groupValues?.get(1)?.lowercase()?.let { COUNTRY_AREA[it] }
            ?: tagCountryRx.find(c.group)?.groupValues?.get(1)?.lowercase()?.let { COUNTRY_AREA[it] }

    /** [list] without the channels that clearly belong to another country than [area]. */
    internal fun sameCountry(list: List<LiveChannel>, area: String?): List<LiveChannel> =
        if (area == null) list else list.filter { c -> channelCountry(c).let { it == null || it == area } }

    internal fun normalize(name: String): String {
        // Fancy letters read as plain ones ("ᴿᴬᵂ ⁶⁰ᶠᵖˢ" is "RAW 60fps", so it's dropped like the
        // plain words are), and emoji or symbols in front ("📺 TV: A&E") don't hide the tag.
        val plain = if (name.all { it.code < 0x80 }) name else com.nuvio.app.features.livetv.ui.ChannelNameSort.foldFancy(name)
        var n = plain.lowercase().trim()
        n = n.replace(leadingSymbols, "")
        n = n.replace(prefixToken, "")
        n = n.replace(bracketed, " ")
        n = n.replace(qualityTokens, " ")
        return n.filter { it.isLetterOrDigit() }
    }
}
