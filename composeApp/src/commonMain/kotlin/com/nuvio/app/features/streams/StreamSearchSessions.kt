package com.nuvio.app.features.streams

import co.touchlab.kermit.Logger
import com.nuvio.app.features.addons.buildAddonResourceUrl
import com.nuvio.app.features.addons.fetchAddonResponseText
import com.nuvio.app.features.debrid.LocalDebridAvailabilityService
import com.nuvio.app.features.plugins.PluginRepository
import com.nuvio.app.features.plugins.pluginContentId
import com.nuvio.app.features.servers.ServerStreamSource
import com.nuvio.app.features.usenet.UsenetStreamSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.streams_failed_to_load_scraper
import org.jetbrains.compose.resources.getString
import kotlin.time.TimeSource

/** One source search: the same title, episode and source setup for the same profile. */
internal data class StreamSearchKey(
    val profileId: Int,
    val type: String,
    val videoId: String,
    val season: Int?,
    val episode: Int?,
    val sourceConfiguration: String,
)

/** The addons, servers and plugin scrapers one search queries. */
internal class StreamSearchTargets(
    val type: String,
    val videoId: String,
    val season: Int?,
    val episode: Int?,
    val streamAddons: List<InstalledStreamAddonTarget>,
    val serverSources: List<ServerStreamSource>,
    val pluginProviderGroups: List<PluginProviderGroup>,
    /** The built-in Usenet search, when it is set up and can search this title. */
    val usenetSource: UsenetStreamSource? = null,
    /** The debrid account streams are checked with, as the checked streams are kept with the search. */
    val debridConfiguration: String = LocalDebridAvailabilityService.cacheCheckConfiguration(),
) {
    val totalTasks: Int
        get() = streamAddons.size + serverSources.size + pluginProviderGroups.sumOf { it.scrapers.size } +
            (if (usenetSource != null) 1 else 0)

    /** Changes whenever the queried sources or the debrid account change, so a search for an older setup is not reused. */
    val sourceConfiguration: String
        get() = buildList {
            streamAddons.forEach { add("addon:${it.addonId}") }
            serverSources.forEach { add("server:${it.addonId}") }
            usenetSource?.let { add("usenet:${it.configurationKey}") }
            pluginProviderGroups.forEach { group ->
                add("plugin:${group.addonId}:${group.scrapers.joinToString(",") { it.id }}")
            }
            add("debrid:$debridConfiguration")
        }.joinToString("|")
}

/**
 * Keeps source searches alive independently of the screens that show them, so the stream screen,
 * the player's sources panel and the next-episode search share one search per title and episode.
 * A search in progress is joined, and a finished one is reused for a short time. Results are
 * memory-only because addon links may expire.
 */
internal object StreamSearchSessions {
    private const val COMPLETED_TTL_MS = 15 * 60 * 1_000L
    private const val MAX_SESSIONS = 12

    private val log = Logger.withTag("StreamSearchSessions")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val sessions = LinkedHashMap<StreamSearchKey, Session>()

    private data class Progress(
        val completions: List<StreamLoadCompletion> = emptyList(),
        val isComplete: Boolean = false,
    )

    private class Session(
        val totalTasks: Int,
        val recoveryRevision: Long,
        retained: List<StreamLoadCompletion> = emptyList(),
        val retainedAtMs: Long? = null,
    ) {
        val progress = MutableStateFlow(Progress(completions = retained))
        var job: Job? = null
        var completedAtMs: Long? = null
        var invalidated = false
    }

    /**
     * Emits every result of the search for [targets], first the ones that already arrived and
     * then new ones, and completes when the search ends. A new search starts only when none is
     * held for the same request or [forceRefresh] is set.
     */
    fun search(
        profileId: Int,
        targets: StreamSearchTargets,
        forceRefresh: Boolean,
    ): Flow<StreamLoadCompletion> = flow {
        val key = StreamSearchKey(
            profileId = profileId,
            type = targets.type,
            videoId = targets.videoId,
            season = targets.season,
            episode = targets.episode,
            sourceConfiguration = targets.sourceConfiguration,
        )
        val session = acquire(key, targets, forceRefresh)
        var emitted = 0
        emitAll(
            session.progress.transformWhile { progress ->
                while (emitted < progress.completions.size) {
                    emit(progress.completions[emitted])
                    emitted++
                }
                !progress.isComplete
            },
        )
    }

    /** Drops every held search, for example after the source setup or the profile changed. */
    suspend fun clear() = mutex.withLock {
        sessions.values.forEach { it.cancel() }
        sessions.clear()
    }

    suspend fun hasFailures(profileId: Int, targets: StreamSearchTargets): Boolean = mutex.withLock {
        sessions[StreamSearchKey(profileId, targets.type, targets.videoId, targets.season, targets.episode,
            targets.sourceConfiguration)]?.progress?.value?.completions?.any { it.failed() } == true
    }

    private suspend fun acquire(key: StreamSearchKey, targets: StreamSearchTargets, forceRefresh: Boolean): Session {
        var created: Session? = null
        val selected = mutex.withLock {
            val recoveryRevision = StreamSourceRecovery.revision.value
            var queriedTargets = targets
            var retained = emptyList<StreamLoadCompletion>()
            var retainedAtMs: Long? = null
            var recovering = false
            removeExpiredLocked()
            removeObsoleteLocked(key)
            if (forceRefresh) {
                sessions.remove(key)?.cancel()
            } else {
                sessions[key]?.let { existing ->
                    val failed = existing.progress.value.completions.filter { it.failed() }
                    if (!existing.progress.value.isComplete || recoveryRevision <= existing.recoveryRevision || failed.isEmpty()) {
                        log.d { "Joining source search for ${key.type} ${key.videoId}" }
                        return@withLock existing
                    }
                    // Keep working sources and their original expiry; only failed tasks query again.
                    queriedTargets = targets.onlyFailed(failed)
                    retained = existing.progress.value.completions.filterNot { it.failed() }.map { it.reused() }
                    retainedAtMs = existing.completedAtMs
                    recovering = true
                }
            }
            Session(targets.totalTasks, recoveryRevision, retained, retainedAtMs).also { session ->
                session.job = scope.launch(start = CoroutineStart.LAZY) {
                    val label = StreamSourceLookupReport.label(key.type, key.season, key.episode)
                    val addonResults = MutableStateFlow<List<AddonLookupResult>>(emptyList())
                    val addonCount = queriedTargets.streamAddons.size
                    val action = if (recovering) "retrying failed sources" else "searching"
                    StreamSourceLookupReport.record(label, "$action with $addonCount add-ons and ${queriedTargets.totalTasks - addonCount} other sources")
                    try {
                        coroutineScope {
                            launchStreamSearchTasks(queriedTargets, forceRefresh || recovering, { result ->
                                addonResults.update { it + result }
                            }) { completion ->
                                session.progress.update { it.copy(completions = it.completions + completion) }
                            }
                        }
                        val completions = session.progress.value.completions
                        if (completions.size == session.totalTasks) {
                            StreamSourceLookupReport.onDemandOnly(completions)?.let { reason ->
                                StreamSourceLookupReport.record(label, "On Demand only: $reason")
                            }
                        }
                    } finally {
                        if (addonCount > 0) {
                            StreamSourceLookupReport.record(label, StreamSourceLookupReport.addons(addonCount, addonResults.value))
                        }
                        complete(key, session)
                    }
                }
                sessions[key] = session
                trimLocked()
                created = session
            }
        }
        withContext(NonCancellable) { created?.job?.start() }
        return selected
    }

    private suspend fun complete(key: StreamSearchKey, session: Session) {
        if (session.invalidated) return
        mutex.withLock {
            if (sessions[key] !== session) return@withLock
            val hasResults = session.progress.value.completions.any { completion ->
                when (completion) {
                    is StreamLoadCompletion.Addon -> completion.group.streams.isNotEmpty()
                    is StreamLoadCompletion.PluginScraper -> completion.streams.isNotEmpty()
                }
            }
            if (hasResults) session.completedAtMs = session.retainedAtMs ?: epochMs() else sessions.remove(key)
            // A subscriber may immediately rejoin after seeing completion; publish expiry first.
            session.progress.update { it.copy(isComplete = true) }
        }
    }

    private fun removeExpiredLocked() {
        val now = epochMs()
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val session = iterator.next().value
            val completedAt = session.completedAtMs ?: continue
            if (now - completedAt >= COMPLETED_TTL_MS) {
                iterator.remove()
                session.cancel()
            }
        }
    }

    /** Another profile's searches, and searches for the same episode with an older source setup, are dropped. */
    private fun removeObsoleteLocked(requested: StreamSearchKey) {
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val (existing, session) = iterator.next()
            val otherProfile = existing.profileId != requested.profileId
            val sameEpisode = existing.type == requested.type &&
                existing.videoId == requested.videoId &&
                existing.season == requested.season &&
                existing.episode == requested.episode
            if (otherProfile || (sameEpisode && existing.sourceConfiguration != requested.sourceConfiguration)) {
                iterator.remove()
                session.cancel()
            }
        }
    }

    private fun trimLocked() {
        while (sessions.size > MAX_SESSIONS) {
            val oldest = sessions.entries.iterator()
            if (!oldest.hasNext()) return
            val session = oldest.next().value
            oldest.remove()
            session.cancel()
        }
    }

    private fun Session.cancel() {
        invalidated = true
        progress.update { it.copy(isComplete = true) }
        job?.cancel()
    }
}

private fun StreamLoadCompletion.failed(): Boolean = when (this) {
    is StreamLoadCompletion.Addon -> group.streams.isEmpty() && !group.error.isNullOrBlank()
    is StreamLoadCompletion.PluginScraper -> streams.isEmpty() && !error.isNullOrBlank()
}

private fun StreamLoadCompletion.reused(): StreamLoadCompletion = when (this) {
    is StreamLoadCompletion.Addon -> copy(reused = true)
    is StreamLoadCompletion.PluginScraper -> copy(reused = true)
}

private fun StreamSearchTargets.onlyFailed(failed: List<StreamLoadCompletion>): StreamSearchTargets {
    val addons = failed.filterIsInstance<StreamLoadCompletion.Addon>().mapTo(HashSet()) { it.group.addonId }
    val plugins = failed.filterIsInstance<StreamLoadCompletion.PluginScraper>()
    return StreamSearchTargets(
        type = type,
        videoId = videoId,
        season = season,
        episode = episode,
        streamAddons = streamAddons.filter { it.addonId in addons },
        serverSources = serverSources.filter { it.addonId in addons },
        pluginProviderGroups = pluginProviderGroups.mapNotNull { group ->
            val scrapers = group.scrapers.filter { scraper ->
                plugins.any { it.addonId == group.addonId && (it.scraperId == null || it.scraperId == scraper.id) }
            }
            group.copy(scrapers = scrapers).takeIf { scrapers.isNotEmpty() }
        },
        usenetSource = usenetSource?.takeIf { it.addonId in addons },
        debridConfiguration = debridConfiguration,
    )
}

/** Queries every addon, server and plugin scraper of [targets] in parallel and reports each result. */
private fun CoroutineScope.launchStreamSearchTasks(
    targets: StreamSearchTargets,
    forceRefresh: Boolean,
    onAddonLookup: (AddonLookupResult) -> Unit,
    onCompletion: (StreamLoadCompletion) -> Unit,
) {
    val log = Logger.withTag("StreamSearch")
    targets.streamAddons.forEachIndexed { index, addon ->
        launch {
            val started = TimeSource.Monotonic.markNow()
            val url = buildAddonResourceUrl(
                manifestUrl = addon.manifest.transportUrl,
                resource = "stream",
                type = targets.type,
                id = targets.videoId,
            )
            log.d { "Fetching streams from: $url" }
            val result = runCatchingUnlessCancelled {
                val payload = fetchAddonResponseText(url = url, forceRefresh = forceRefresh)
                StreamParser.parse(
                    payload = payload,
                    addonName = addon.addonName,
                    addonId = addon.addonId,
                    addonLogo = addon.manifest.logoUrl,
                )
            }
            onAddonLookup(AddonLookupResult(
                number = index + 1,
                streamCount = result.getOrNull()?.size ?: 0,
                failure = result.exceptionOrNull()?.let { StreamSourceLookupReport.failureLabel(it.message) },
                elapsedMs = started.elapsedNow().inWholeMilliseconds,
            ))
            val group = result.fold(
                onSuccess = { streams ->
                    log.d { "Got ${streams.size} streams from ${addon.addonName}" }
                    AddonStreamGroup(addon.addonName, addon.addonId, streams, isLoading = false)
                },
                onFailure = { error ->
                    log.w(error) { "Failed to fetch streams from ${addon.addonName}" }
                    AddonStreamGroup(addon.addonName, addon.addonId, emptyList(), isLoading = false, error = error.message)
                },
            )
            onCompletion(StreamLoadCompletion.Addon(group.withDebridAvailability()))
        }
    }

    targets.serverSources.forEach { source ->
        launch { onCompletion(StreamLoadCompletion.Addon(source.load())) }
    }

    targets.usenetSource?.let { source ->
        // Each update replaces the group; it stays loading until every indexer answered.
        launch { source.search().collect { group -> onCompletion(StreamLoadCompletion.Addon(group)) } }
    }

    targets.pluginProviderGroups.forEach { providerGroup ->
        providerGroup.scrapers.forEach { scraper ->
            launch {
                val completion = PluginRepository.executeScraper(
                    scraper = scraper,
                    tmdbId = pluginContentId(
                        videoId = targets.videoId,
                        season = targets.season,
                        episode = targets.episode,
                    ),
                    mediaType = targets.type,
                    season = targets.season,
                    episode = targets.episode,
                ).fold(
                    onSuccess = { results ->
                        StreamLoadCompletion.PluginScraper(
                            addonId = providerGroup.addonId,
                            scraperId = scraper.id,
                            streams = results.map { result ->
                                result.toStreamItem(
                                    scraper = scraper,
                                    addonName = providerGroup.addonName,
                                    addonId = providerGroup.addonId,
                                    includeScraperNameInSubtitle = false,
                                )
                            },
                            error = null,
                        )
                    },
                    onFailure = { error ->
                        log.w(error) { "Plugin scraper failed: ${scraper.name}" }
                        StreamLoadCompletion.PluginScraper(
                            addonId = providerGroup.addonId,
                            scraperId = scraper.id,
                            streams = emptyList(),
                            error = error.message ?: getString(Res.string.streams_failed_to_load_scraper, scraper.name),
                        )
                    },
                )
                onCompletion(completion)
            }
        }
    }
}

/**
 * Checks which torrents of an installed addon are cached with the debrid service, once per search
 * as on TV, so every screen joining the search gets the checked streams instead of asking again.
 * A failed check leaves the streams unchecked rather than ending the whole search.
 */
private suspend fun AddonStreamGroup.withDebridAvailability(): AddonStreamGroup {
    if (streams.isEmpty()) return this
    val eligibleGroupIds = setOf(addonId)
    if (!LocalDebridAvailabilityService.hasPendingCacheCheck(listOf(this), eligibleGroupIds)) return this
    val checking = LocalDebridAvailabilityService.markChecking(listOf(this), eligibleGroupIds).firstOrNull() ?: this
    return runCatchingUnlessCancelled {
        LocalDebridAvailabilityService.annotateCachedAvailability(listOf(checking), eligibleGroupIds).firstOrNull()
    }.getOrNull() ?: this
}

/** Ends the loading state of sources a dropped search never reported. */
internal fun StreamsUiState.withoutPendingGroups(): StreamsUiState {
    if (groups.none { it.isLoading } && !isAnyLoading) return this
    val settled = groups.map { group -> if (group.isLoading) group.copy(isLoading = false) else group }
    return copy(
        groups = settled,
        isAnyLoading = false,
        emptyStateReason = settled.toEmptyStateReason(anyLoading = false),
    )
}
