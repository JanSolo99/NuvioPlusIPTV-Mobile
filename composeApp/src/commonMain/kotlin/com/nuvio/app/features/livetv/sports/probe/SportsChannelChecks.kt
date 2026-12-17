package com.nuvio.app.features.livetv.sports.probe

import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.data.LiveTvRepository
import com.nuvio.app.features.livetv.data.VideoPlaying
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.model.LiveTvClock
import com.nuvio.app.features.livetv.parental.ParentalControls
import com.nuvio.app.features.livetv.player.LiveTvPlayback
import com.nuvio.app.features.livetv.record.LiveTvRecorder
import com.nuvio.app.features.livetv.sports.GameState
import com.nuvio.app.features.livetv.sports.SportsAddonSource
import com.nuvio.app.features.livetv.sports.SportsEvent
import com.nuvio.app.features.livetv.sports.SportsRepository
import com.nuvio.app.features.livetv.sports.SportsVideos
import com.nuvio.app.features.livetv.sports.SportsWatchRules
import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

/** The active Sports game owns admission. Watching and recording always get priority. */
internal object SportsChannelChecks {
    private data class Preview(val eventId: String, val channelKey: String, val ready: Boolean = false)
    private data class Sources(val catalog: List<LiveChannel>, val selected: Map<String, LiveChannel>)
    private data class EventSnapshot(val id: String, val events: List<SportsEvent>, val known: List<SportsEvent>, val value: SportsEvent?)

    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private var page: SportsProbePage? = null
    private var preview: Preview? = null
    private var allowDuringPlayback = false
    private var sourceKeys = emptySet<String>()
    private var sources: Sources? = null
    private var eventSnapshot: EventSnapshot? = null
    private var cachedRules: SportsWatchRules? = null
    private var cachedAddons: List<*>? = null
    private var sourceIndexJob: Job? = null
    private var observers: Job? = null
    private var openingPlayback = 0
    private val queueState = lazy {
        SportsProbeQueue(scope, LiveChannelProbeEvidence.history, LiveTvClock::nowMs, { owner, channel -> authorized(owner, channel) },
            ::blocked, { preview?.channelKey }, { owner, channel -> check(owner, channel, longer = true) }) { owner, channel ->
            check(owner, channel)
        }
    }
    private val queue by queueState
    val results get() = queue.results
    val canRecheck get() = queue.canRecheck

    fun open(eventId: String, profileId: Int, candidates: List<LiveChannel>, allowDuringPlayback: Boolean) {
        if (!sportsProbeSupported || !currentProfile(profileId)) return
        val next = SportsProbePage(eventId, profileId, automatic = SportsRepository.settings.value.autoCheckChannels)
        if (page != next) {
            page?.let { close(it.eventId) }
            page = next
            observe(next)
        }
        this.allowDuringPlayback = allowDuringPlayback
        val selected = candidates.filter { it.sourceId != SportsVideos.SOURCE_ID }.distinctBy { it.key }
        val wanted = selected.filter { it.sourceId != SportsAddonSource.SOURCE_ID }.mapTo(HashSet(), LiveChannel::key)
        if (sourceKeys != wanted) {
            sourceKeys = wanted
            indexSources(next)
        }
        queue.open(next, selected)
    }

    fun recheck(eventId: String, profileId: Int): Boolean {
        val current = page?.takeIf { it.eventId == eventId && it.profileId == profileId } ?: return false
        val game = event(eventId) ?: return false
        if (!currentProfile(profileId) || (game.state != GameState.LIVE && game.state != GameState.PRE)) return false
        return queue.recheck(current)
    }

    fun close(eventId: String) {
        if (page?.eventId != eventId) return
        page = null
        observers?.cancel()
        sourceIndexJob?.cancel()
        sources = null
        eventSnapshot = null
        cachedRules = null
        cachedAddons = null
        sourceKeys = emptySet()
        queue.close(eventId)
    }

    /** True while this game's page has its checks open. */
    fun owns(eventId: String): Boolean = page?.eventId == eventId
    fun prioritize(eventId: String, visibleKeys: List<String>) = queue.prioritize(eventId, visibleKeys)
    suspend fun stopAndJoin(eventId: String) {
        if (page?.eventId == eventId) queue.stopAndJoin(eventId)
        else if (page == null && queueState.isInitialized()) queue.pauseAndJoin()
    }
    fun resume(eventId: String) { if (page?.eventId == eventId) queue.resume(eventId) }

    /** Ordinary live launches (including deep links) also get priority over a Sports preview. */
    val previewActive: Boolean get() = preview != null
    fun beginPlaybackOpen() { openingPlayback++; LiveChannelProbeLease.beginMediaOpen() }
    suspend fun awaitCheckClosure() {
        if (queueState.isInitialized()) {
            val current = page
            if (current != null) queue.stopAndJoin(current.eventId) else queue.pauseAndJoin()
        }
        LiveChannelProbeLease.awaitClosure()
    }
    fun endPlaybackOpen(prepared: Boolean) {
        openingPlayback--
        LiveChannelProbeLease.endMediaOpen()
        if (openingPlayback == 0 && !prepared) page?.let { resume(it.eventId) }
    }

    suspend fun pauseForPreview(eventId: String, channelKey: String) {
        preview = Preview(eventId, channelKey)
        LiveChannelProbeLease.withMediaReader { queue.pauseAndJoin() }
    }

    fun updatePreview(eventId: String, channelKey: String, ready: Boolean) {
        val current = preview ?: return
        if (current.eventId != eventId || current.channelKey != channelKey || current.ready == ready) return
        preview = current.copy(ready = ready)
        queue.refresh()
    }

    fun clearPreview(eventId: String, channelKey: String) {
        val current = preview ?: return
        if (current.eventId != eventId || current.channelKey != channelKey) return
        preview = null
        queue.refresh()
    }

    fun mayPreview(eventId: String, profileId: Int, channel: LiveChannel): Boolean = openingPlayback == 0 && permits(
        SportsProbePage(eventId, profileId), channel,
        if (channel.sourceId == SportsAddonSource.SOURCE_ID) null
        else LiveTvRepository.displayChannels.value.firstOrNull { it.key == channel.key },
        strict = true,
    )

    fun rememberPlayback(profileId: Int, channel: LiveChannel, width: Int, height: Int, frameRate: Float) {
        if (!sportsProbeSupported || !currentProfile(profileId) || !SportsRepository.settings.value.autoCheckChannels) return
        queue.rememberPlayback(profileId, channel, SportsProbeResult(SportsProbeStatus.WORKING,
            width = width, height = height, playbackVerified = true, frameRate = frameRate))
    }

    private fun blocked(): Boolean {
        if (LiveChannelProbeLease.mediaBusy || openingPlayback > 0 || VideoPlaying.open.value > 0 || LiveTvRecorder.anyRecording()) return true
        val visiblePreview = preview ?: return false
        return visiblePreview.eventId != page?.eventId || !allowDuringPlayback || !visiblePreview.ready
    }

    private fun currentProfile(profileId: Int): Boolean = profileId == LiveTvPreferences.activeProfile.value &&
        profileId == (ProfileRepository.state.value.activeProfile?.profileIndex ?: ProfileRepository.activeProfileId)

    private fun authorized(owner: SportsProbePage, candidate: LiveChannel, strict: Boolean = false): Boolean {
        if (page != owner || owner.automatic != SportsRepository.settings.value.autoCheckChannels) return false
        val catalog = LiveTvRepository.displayChannels.value
        val fresh = sources?.takeIf { it.catalog === catalog }?.selected?.get(candidate.key)
        return permits(owner, candidate, fresh, strict)
    }

    private fun permits(owner: SportsProbePage, candidate: LiveChannel, freshPlaylistChannel: LiveChannel?, strict: Boolean): Boolean {
        if (!currentProfile(owner.profileId) || candidate.sourceId == SportsVideos.SOURCE_ID) return false
        val settings = SportsRepository.settings.value
        val game = event(owner.eventId) ?: return false
        if (!settings.showInSidebar || game.state == GameState.POST ||
            (!owner.automatic && game.state == GameState.OFF) || game.leagueId in settings.hiddenLeagues ||
            "${owner.eventId}|${candidate.key}" in settings.blocked) return false
        val listed = SportsRepository.matches.value[owner.eventId].orEmpty().firstOrNull {
            it.channel.key == candidate.key
        }?.channel ?: return false
        if (!sameTransport(candidate, listed)) return false
        val rules = rules(strict)
        if (candidate.sourceId == SportsAddonSource.SOURCE_ID) return rules.permitsAddon(listed)
        val fresh = freshPlaylistChannel ?: return false
        val playlists = if (strict) LiveTvPreferences.currentPlaylists() else LiveTvPreferences.playlists.value
        return playlists.any { it.id == fresh.sourceId && it.enabled && it.importLive } &&
            sameTransport(candidate, fresh) && rules.permits(fresh)
    }

    private fun sameTransport(a: LiveChannel, b: LiveChannel): Boolean = a.key == b.key &&
        a.sourceId == b.sourceId && a.url == b.url && a.headers == b.headers && a.drm == b.drm && a.stalker == b.stalker

    private fun event(id: String): SportsEvent? {
        val events = SportsRepository.events.value
        val known = SportsRepository.known.value
        val latest = eventSnapshot
        if (latest != null && latest.id == id && latest.events === events && latest.known === known) return latest.value
        return (events.firstOrNull { it.id == id } ?: known.firstOrNull { it.id == id }).also {
            eventSnapshot = EventSnapshot(id, events, known, it)
        }
    }

    private fun rules(strict: Boolean): SportsWatchRules {
        val user = if (strict) LiveTvPreferences.currentUserState() else LiveTvPreferences.userState.value
        val live = if (strict) LiveTvPreferences.currentSettings() else LiveTvPreferences.settings.value
        val sports = SportsRepository.settings.value
        val unlocked = ParentalControls.unlocked.value
        val addons = AddonRepository.uiState.value.addons
        val cached = cachedRules
        if (!strict && cached != null && cached.user === user && cached.live === live && cached.sports === sports &&
            cached.unlockedGroups === unlocked && cachedAddons === addons) return cached
        val prefixes = addons.asSequence().filter { it.isActive }
            .map { "addon:${it.manifestUrl.hashCode().toUInt().toString(16)}:" }.toSet()
        return SportsWatchRules(user, live, sports, prefixes, unlocked).also {
            if (!strict) {
                cachedRules = it
                cachedAddons = addons
            }
        }
    }

    private suspend fun check(owner: SportsProbePage, channel: LiveChannel, longer: Boolean = false): SportsProbeResult {
        val legacyAddon = channel.sourceId == SportsAddonSource.SOURCE_ID || com.nuvio.app.features.livetv.data.AddonChannels.isRef(channel.url)
        // Existing addon JSON resolution uses a blocking upstream helper. Do not make normal
        // playback wait for that legacy request: acquire strict ownership before media only.
        if (legacyAddon) return checkOwned(owner, channel, leased = false, longer = longer)
        return LiveChannelProbeLease.check(LiveChannelProbeOwner.Sports(owner.eventId, owner.profileId),
            { authorized(owner, channel, strict = true) && !blocked() }) { checkOwned(owner, channel, leased = true, longer = longer) }
            ?: SportsProbeResult(SportsProbeStatus.DEFERRED)
    }

    private suspend fun checkOwned(owner: SportsProbePage, channel: LiveChannel, leased: Boolean, longer: Boolean = false): SportsProbeResult {
        if (!authorized(owner, channel, strict = true) || blocked()) return SportsProbeResult(SportsProbeStatus.DEFERRED)
        if (channel.drm != null) return SportsProbeResult(SportsProbeStatus.PROTECTED)
        val started = TimeSource.Monotonic.markNow()
        // Add-on links often go through a server that takes a few seconds to answer the first
        // time; normal playback waits for it, so the check does too.
        val addon = channel.sourceId == com.nuvio.app.features.livetv.sports.SportsAddonSource.SOURCE_ID ||
            com.nuvio.app.features.livetv.data.AddonChannels.isRef(channel.url)
        val budget = when {
            addon -> SPORTS_ADDON_PROBE_TIMEOUT_MS
            longer -> SPORTS_PROBE_TIMEOUT_RECHECK_MS
            else -> SPORTS_PROBE_TIMEOUT_MS
        }
        val request = withTimeoutOrNull(budget) { LiveTvPlayback.requestFor(channel, probeMimeType = false) }
            ?: return SportsProbeResult(SportsProbeStatus.DEFERRED)
        currentCoroutineContext().ensureActive()
        if (!authorized(owner, channel, strict = true) || blocked()) return SportsProbeResult(SportsProbeStatus.DEFERRED)
        if (!request.url.startsWith("https://", true) && !request.url.startsWith("http://", true)) {
            return SportsProbeResult(SportsProbeStatus.UNVERIFIED)
        }
        if (request.streamType == "dash") return SportsProbeResult(SportsProbeStatus.UNVERIFIED)
        val remaining = budget - started.elapsedNow().inWholeMilliseconds
        if (remaining <= 0L) return SportsProbeResult(SportsProbeStatus.DEFERRED)
        suspend fun probe(source: SportsProbeSource): SportsProbeResult {
            suspend fun currentProbe(): SportsProbeResult {
                currentCoroutineContext().ensureActive()
                val left = budget - started.elapsedNow().inWholeMilliseconds
                if (left <= 0 || !authorized(owner, channel, strict = true) || blocked()) return SportsProbeResult(SportsProbeStatus.DEFERRED)
                return probeSportsSource(source.copy(checkTimeoutMs = minOf(left, source.checkTimeoutMs)))
            }
            return if (leased) currentProbe() else LiveChannelProbeLease.check(LiveChannelProbeOwner.Sports(owner.eventId, owner.profileId),
                { authorized(owner, channel, strict = true) && !blocked() }) { currentProbe() }
                ?: SportsProbeResult(SportsProbeStatus.DEFERRED)
        }
        val first = probe(SportsProbeSource(request.url, request.headers, request.streamType, request.mediaPolicy, remaining))
        // A link that doesn't say what kind of stream it is: tried as HLS too, like the player
        // does, instead of being reported as not working.
        if (first.detail != SPORTS_PROBE_UNKNOWN_FORMAT || request.streamType != null) return first
        val left = budget - started.elapsedNow().inWholeMilliseconds
        if (left < 1_500L) return first
        currentCoroutineContext().ensureActive()
        val hls = probe(SportsProbeSource(request.url, request.headers, "hls", request.mediaPolicy, left))
        return if (hls.detail == SPORTS_PROBE_UNKNOWN_FORMAT) first else hls
    }

    private fun indexSources(owner: SportsProbePage) {
        sourceIndexJob?.cancel()
        val current = LiveTvRepository.displayChannels.value
        val wanted = sourceKeys
        sourceIndexJob = scope.launch {
            val selected = withContext(Dispatchers.Default) {
                buildMap {
                    for ((index, channel) in current.withIndex()) {
                        if (index % 1024 == 0) currentCoroutineContext().ensureActive()
                        if (channel.key in wanted) put(channel.key, channel)
                        if (size == wanted.size) break
                    }
                }
            }
            if (owner == page && current === LiveTvRepository.displayChannels.value && wanted == sourceKeys) {
                sources = Sources(current, selected)
                queue.refresh()
            }
        }
    }

    private fun observe(owner: SportsProbePage) {
        observers = scope.launch {
            fun <T> watch(flow: Flow<T>) = launch { flow.collect { queue.refresh() } }
            watch(VideoPlaying.open)
            watch(LiveChannelProbeLease.mediaReaders)
            watch(LiveTvRecorder.recordings.map { recordings -> recordings.any { it.isRecording } }.distinctUntilChanged())
            watch(LiveTvPreferences.activeProfile)
            watch(ProfileRepository.state.map { it.activeProfile?.profileIndex }.distinctUntilChanged())
            watch(LiveTvPreferences.playlists)
            watch(LiveTvPreferences.settings.map { it.parentalPin to it.lockAdultContent }.distinctUntilChanged())
            watch(LiveTvPreferences.userState.distinctUntilChanged { a, b ->
                a.hiddenChannels == b.hiddenChannels && a.hiddenGroups == b.hiddenGroups &&
                    a.lockedGroups == b.lockedGroups && a.hiddenPlaylists == b.hiddenPlaylists
            })
            watch(ParentalControls.unlocked)
            watch(AddonRepository.uiState.map { it.addons }.distinctUntilChanged())
            watch(SportsRepository.settings)
            watch(SportsRepository.matches.map { it[owner.eventId] }.distinctUntilChanged())
            watch(SportsRepository.events.map { games -> games.firstOrNull { it.id == owner.eventId }?.state }.distinctUntilChanged())
            launch {
                LiveTvRepository.displayChannels.collect {
                    queue.refresh()
                    indexSources(owner)
                }
            }
            launch {
                sportsProbeTransportChanges {
                    scope.launch { if (page == owner) queue.transportChanged() }
                }
            }
        }
    }
}
