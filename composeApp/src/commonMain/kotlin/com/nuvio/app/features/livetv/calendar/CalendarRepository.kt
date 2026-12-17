package com.nuvio.app.features.livetv.calendar

import com.nuvio.app.features.calendar.isPausedOrDropped
import com.nuvio.app.features.library.LibraryRepository
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import com.nuvio.app.features.calendar.CalendarRepository as NuvioCalendar
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.model.LiveTvClock
import com.nuvio.app.features.livetv.model.LiveTvSettings
import com.nuvio.app.features.livetv.sports.SportsDates
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import com.nuvio.app.features.livetv.data.LiveTvRepository
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.nuvio.app.features.livetv.data.LiveTvDirs
import com.nuvio.app.features.livetv.data.LiveTvFiles
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The Calendar: upcoming episodes of the shows in your Library and watch history, and release
 * dates of the movies in your Library. Dates come from [CalendarSources]; what you've seen comes
 * from your watch history, so watched episodes are marked and episodes ahead of you can be hidden.
 */
internal object CalendarRepository {
    private const val MAX_SHOWS = 400
    private const val MAX_MOVIES = 200
    private const val DAY = 24 * 3_600_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private var job: Job? = null
    private var airingJob: Job? = null
    private var airingGeneration = 0L

    private val _state = MutableStateFlow(CalendarState())
    val state: StateFlow<CalendarState> = _state.asStateFlow()

    private val _follows = MutableStateFlow<List<CalendarFollow>>(emptyList())
    val follows: StateFlow<List<CalendarFollow>> = _follows.asStateFlow()
    private val _hidden = MutableStateFlow<List<CalendarHidden>>(emptyList())
    val hidden: StateFlow<List<CalendarHidden>> = _hidden.asStateFlow()
    private val _airing = MutableStateFlow(AiringToday())
    val airing: StateFlow<AiringToday> = _airing.asStateFlow()

    /** Shows on the Calendar without a bell (followed for you), as of the last look. */
    private val autoShows = MutableStateFlow<List<CalendarFollowing>>(emptyList())

    /** The Following tab: bells first, then the shows followed for you (watching, Library, your lists). */
    val following: StateFlow<List<CalendarFollowing>> = kotlinx.coroutines.flow.combine(follows, autoShows) { bells, auto ->
        val autoById = auto.associateBy { it.follow.id }
        val rung = bells.distinctBy { it.id }.map { f ->
            CalendarFollowing(f, setOf(CalendarReason.BELL) + (autoById[f.id] ?: f.imdbId?.let { autoById[it] })?.reasons.orEmpty())
        }
        val rungIds = bells.flatMap { listOfNotNull(it.id, it.imdbId) }.toSet()
        rung + auto.filter { it.follow.id !in rungIds && (it.follow.imdbId == null || it.follow.imdbId !in rungIds) }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Nuvio's Calendar got new episode dates (from your add-ons or your other devices): put them in. */
    private var nuvioWatch: Job? = null
    private var listsLoaded = false
    private val guidePublication = SynchronizedObject()
    private val _guideSources = MutableStateFlow(CalendarGuideSources())
    internal val guideSources: StateFlow<CalendarGuideSources> = _guideSources.asStateFlow()

    private fun publishBase(profile: Int, state: CalendarState? = null, airing: AiringToday? = null) = synchronized(guidePublication) {
        if (profile != LiveTvPreferences.activeProfile.value) return@synchronized
        val previous = _guideSources.value.takeIf { it.profile == profile } ?: CalendarGuideSources(profile = profile)
        if (state != null) _state.value = state
        if (airing != null) _airing.value = airing
        _guideSources.value = CalendarGuideSources(profile, previous.revision + 1,
            state?.entries ?: previous.entries, airing?.entries ?: previous.airing, airing?.dayMs ?: previous.airingDay)
        CalendarGuide.clear()
    }

    private fun clearGuideProfile() = synchronized(guidePublication) {
        airingGeneration++
        airingJob?.cancel()
        airingJob = null
        _guideSources.value = CalendarGuideSources(profile = LiveTvPreferences.activeProfile.value,
            revision = _guideSources.value.revision + 1)
        CalendarGuide.clear()
        _state.value = CalendarState()
        _airing.value = AiringToday()
    }

    internal fun publishGuide(request: CalendarGuideRequest, hits: Map<String, List<CalendarGuideHit>>) = synchronized(guidePublication) {
        if (_guideSources.value !== request.source || !CalendarGuideSessions.isCurrent(request)) return@synchronized
        CalendarGuide.publish(hits)
        _state.value = _state.value.copy(entries = CalendarGuide.project(request.source.entries, hits))
        if (_airing.value.dayMs == request.source.airingDay) {
            _airing.value = _airing.value.copy(entries = CalendarGuide.project(request.source.airing, hits)
                .sortedWith(compareBy<CalendarEntry> { it.streaming }.thenBy { it.airMs ?: Long.MAX_VALUE }.thenBy { it.title }))
        }
    }

    internal fun beginAiring(day: Long, force: Boolean): CalendarAiringTicket? = synchronized(guidePublication) {
        val current = _airing.value
        if (!force && current.dayMs == day && (current.loading || current.entries.isNotEmpty())) return@synchronized null
        val ticket = CalendarAiringTicket(LiveTvPreferences.activeProfile.value, day, ++airingGeneration)
        publishBase(ticket.profile, airing = AiringToday(day, current.entries.takeIf { current.dayMs == day }.orEmpty(), loading = true))
        ticket
    }

    internal fun finishAiring(ticket: CalendarAiringTicket, result: AiringToday): Boolean = synchronized(guidePublication) {
        if (ticket.profile != LiveTvPreferences.activeProfile.value || ticket.generation != airingGeneration ||
            _airing.value.dayMs != ticket.day) return@synchronized false
        publishBase(ticket.profile, airing = result.copy(dayMs = ticket.day))
        true
    }

    private fun savedAirings(): List<CalendarEntry> {
        val hidden = _hidden.value.mapTo(HashSet()) { it.id }
        return CalendarAirings.entries(_follows.value, LiveTvClock.nowMs()).filter { it.contentId !in hidden && it.airingFollowId !in hidden }
    }

    /** A movie bell changes only this projection; it never starts a metadata refresh. */
    private fun publishMovieChoices(profile: Int) = synchronized(guidePublication) {
        if (profile != LiveTvPreferences.activeProfile.value) return@synchronized
        val source = _guideSources.value.takeIf { it.profile == profile } ?: CalendarGuideSources(profile = profile)
        val entries = (source.entries.filter { it.airingFollowId == null } + savedAirings())
            .sortedWith(compareBy<CalendarEntry> { it.dayMs }.thenBy { it.airMs ?: Long.MAX_VALUE }.thenBy { it.title })
        publishBase(profile, state = _state.value.copy(entries = entries))
    }

    private fun str(o: JsonObject, k: String) = o[k]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }.orEmpty()

    private fun decodeFollows(raw: String): List<CalendarFollow> = CalendarFollows.decode(raw)
    private fun mergeFollows(raw: String, mine: List<CalendarFollow>): String = CalendarFollows.merge(raw, mine)

    private fun decodeHidden(raw: String): List<CalendarHidden> = runCatching {
        Json.parseToJsonElement(raw.ifBlank { "[]" }).jsonArray.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            CalendarHidden(str(o, "id").ifBlank { return@mapNotNull null }, str(o, "name"))
        }
    }.getOrDefault(emptyList())

    private fun encodeHidden(list: List<CalendarHidden>): String =
        buildJsonArray { for (h in list) add(buildJsonObject { put("id", h.id); put("name", h.name) }) }.toString()

    private fun loadLists() {
        if (listsLoaded) return
        listsLoaded = true
        // Followed and hidden shows used to be kept in files on the phone only. Move what's there into the
        // synced setting once (the files are emptied afterwards), so it follows the Nuvio profile like on the TV.
        runCatching {
            val oldFollows = LiveTvFiles.readSmall(LiveTvDirs.CALENDAR, "follows.json")?.let(::decodeFollows).orEmpty()
            val oldHidden = LiveTvFiles.readSmall(LiveTvDirs.CALENDAR, "hidden.json")?.let(::decodeHidden).orEmpty()
            if (oldFollows.isNotEmpty()) LiveTvPreferences.editCalendarFollows { raw ->
                val there = decodeFollows(raw)
                mergeFollows(raw, there + oldFollows.filter { o -> there.none { it.id == o.id } })
            }
            if (oldHidden.isNotEmpty()) LiveTvPreferences.editCalendarHiddenShows { raw ->
                val there = decodeHidden(raw)
                encodeHidden(there + oldHidden.filter { o -> there.none { it.id == o.id } })
            }
            if (oldFollows.isNotEmpty()) LiveTvFiles.writeSmall(LiveTvDirs.CALENDAR, "follows.json", "[]")
            if (oldHidden.isNotEmpty()) LiveTvFiles.writeSmall(LiveTvDirs.CALENDAR, "hidden.json", "[]")
        }
        _follows.value = decodeFollows(LiveTvPreferences.calendarFollowsNow())
        _hidden.value = decodeHidden(LiveTvPreferences.calendarHiddenShowsNow())
        // Follow the synced setting from here on: a sync from the TV, or another Nuvio profile, updates the lists.
        // Switching Nuvio profile: drop the old profile's shows at once and build this profile's own
        // (its Library, watch history and bells), even when both profiles' bell lists happen to match.
        scope.launch {
            LiveTvPreferences.activeProfile.drop(1).distinctUntilChanged().collect {
                clearGuideProfile()
                delay(500)
                job?.cancel()
                refresh(force = false)
            }
        }
        scope.launch {
            LiveTvPreferences.calendarFollows.collect { raw ->
                val list = decodeFollows(raw)
                if (list != _follows.value) {
                    val onlyAirings = list.filterNot { it.isAiring } == _follows.value.filterNot { it.isAiring }
                    _follows.value = list
                    if (onlyAirings) publishMovieChoices(LiveTvPreferences.activeProfile.value) else refresh(force = false)
                }
            }
        }
        scope.launch {
            LiveTvPreferences.calendarHiddenShows.collect { raw ->
                val list = decodeHidden(raw)
                if (list != _hidden.value) { _hidden.value = list; refresh(force = false) }
            }
        }
    }

    private fun saveLists(expectedProfile: Int = LiveTvPreferences.activeProfile.value) {
        val hidden = _hidden.value
        LiveTvPreferences.editCalendarHiddenShows { raw ->
            if (expectedProfile != LiveTvPreferences.activeProfile.value) raw else encodeHidden(hidden)
        }
    }

    /** Reads the followed / hidden lists from disk (once). */
    fun ensureLoaded() = loadLists()

    fun isFollowed(id: String): Boolean = _follows.value.any { !it.isAiring && (it.id == id || it.imdbId == id) }
    fun isFollowed(entry: CalendarEntry): Boolean = entry.airingFollowId?.let { id -> _follows.value.any { it.id == id } } ?: isFollowed(entry.contentId)

    /** Follows [e]'s show or movie if it isn't followed yet, otherwise stops following it. Returns whether it's followed now. */
    fun toggleFollow(e: CalendarEntry, expectedProfile: Int = LiveTvPreferences.activeProfile.value): Boolean {
        if (expectedProfile != LiveTvPreferences.activeProfile.value) return false
        loadLists()
        e.airingFollowId?.let { id ->
            val existing = decodeFollows(LiveTvPreferences.calendarFollowsNow()).firstOrNull { it.id == id } ?: return false
            return toggleFollow(existing, expectedProfile)
        }
        val existing = decodeFollows(LiveTvPreferences.calendarFollowsNow()).firstOrNull { !it.isAiring && (it.id == e.contentId || it.imdbId == e.contentId) }
        return toggleFollow(existing ?: CalendarFollow(
            id = e.contentId, type = e.type, name = e.title, poster = e.poster, background = e.background,
            imdbId = e.contentId.takeIf { it.startsWith("tt") }, addonBaseUrl = e.addonBaseUrl, addedAt = LiveTvClock.nowMs(),
        ), expectedProfile)
    }

    fun toggleFollow(f: CalendarFollow, expectedProfile: Int = LiveTvPreferences.activeProfile.value): Boolean {
        loadLists()
        if (expectedProfile != LiveTvPreferences.activeProfile.value) return false
        var on = false
        LiveTvPreferences.editCalendarFollows { raw ->
            if (expectedProfile != LiveTvPreferences.activeProfile.value) raw else CalendarFollows.toggle(raw, f).also { changed ->
                on = decodeFollows(changed).any { it.id == f.id }
            }
        }
        _follows.value = decodeFollows(LiveTvPreferences.calendarFollowsNow())
        if (f.isAiring) publishMovieChoices(expectedProfile) else refresh(force = false)
        return on
    }

    // ---- the bell on a show's page / in Live TV

    /** Is the show or movie with this id (Nuvio id or IMDb id) on your Calendar by bell? */
    fun isBellOn(id: String, imdb: String?): Boolean {
        loadLists()
        return _follows.value.any { !it.isAiring && (it.id == id || it.imdbId == id || (imdb != null && (it.id == imdb || it.imdbId == imdb))) }
    }

    /** Rings or silences the bell. Returns whether it's on now. */
    fun toggleBell(id: String, type: String, name: String, poster: String?, background: String?, imdb: String?): Boolean {
        loadLists()
        val existing = decodeFollows(LiveTvPreferences.calendarFollowsNow()).firstOrNull { !it.isAiring && (it.id == id || it.imdbId == id || (imdb != null && (it.id == imdb || it.imdbId == imdb))) }
        return toggleFollow(existing ?: CalendarFollow(id, type, name, poster, background, imdb ?: id.takeIf { it.startsWith("tt") }, null, LiveTvClock.nowMs()))
    }

    // ---- channels you told the Calendar to use ("Always use this channel")

    /** Saved picks: "show|<id>" -> channel key (for one show), or a squashed network name -> channel key. */
    val channelPicks: StateFlow<Map<String, String>> = LiveTvPreferences.calendarChannelPicks
        .map { raw ->
            runCatching {
                Json.parseToJsonElement(raw.ifBlank { "{}" }).jsonObject.mapValues { it.value.jsonPrimitive.content }
            }.getOrDefault(emptyMap())
        }
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    fun showPickKey(contentId: String) = "show|$contentId"
    fun pickKey(network: String?): String? = network?.let { LiveTvRepository.normalize(it) }?.takeIf { it.isNotEmpty() }
    fun savedKey(e: CalendarEntry): String? = channelPicks.value[showPickKey(e.contentId)] ?: pickKey(e.network)?.let { channelPicks.value[it] }

    private fun editPicks(change: (MutableMap<String, String>) -> Unit) {
        LiveTvPreferences.editCalendarChannelPicks { raw ->
            val m = runCatching {
                Json.parseToJsonElement(raw.ifBlank { "{}" }).jsonObject.mapValues { it.value.jsonPrimitive.content }.toMutableMap()
            }.getOrDefault(mutableMapOf())
            change(m)
            buildJsonObject { m.forEach { (k, v) -> put(k, v) } }.toString()
        }
    }

    /** "Always use this channel" for [e]'s show (null: forget it, for the show and its network). */
    fun setAlways(e: CalendarEntry, hit: CalendarGuideHit?) {
        val net = pickKey(e.network)
        val sk = showPickKey(e.contentId)
        editPicks { m ->
            if (hit == null) { m.remove(sk); if (net != null) m.remove(net) }
            else { m[sk] = hit.channelKey; if (net != null) m.remove(net) }
        }
    }

    fun forgetSaved(pickKey: String) = editPicks { it.remove(pickKey) }

    /** What's saved for [e], in words, and where it's kept (to forget it). Null: nothing saved. */
    fun savedChoice(e: CalendarEntry): Pair<String, String>? {
        val chans = LiveTvRepository.channels.value
        fun name(key: String) = chans.firstOrNull { it.key == key }?.name ?: "a channel no longer in your playlist"
        channelPicks.value[showPickKey(e.contentId)]?.let { return "Using ${name(it)} for ${e.title}" to showPickKey(e.contentId) }
        val k = pickKey(e.network) ?: return null
        val v = channelPicks.value[k] ?: return null
        return "Always using ${name(v)} for ${e.network}" to k
    }

    data class SavedChannel(val pickKey: String, val label: String, val forShow: Boolean, val channel: String)

    /** Every channel you've told the Calendar to use (Settings > Calendar > Saved Channels). */
    fun savedChannels(): List<SavedChannel> {
        val chans = LiveTvRepository.channels.value.associateBy { it.key }
        val names = (_state.value.entries + _airing.value.entries).associate { it.contentId to it.title } +
            _follows.value.associate { (it.imdbId ?: it.id) to it.name }
        return channelPicks.value.map { (k, v) ->
            val chText = chans[v]?.name ?: "a channel no longer in your playlist"
            if (k.startsWith("show|")) SavedChannel(k, names[k.removePrefix("show|")] ?: k.removePrefix("show|"), true, chText)
            else SavedChannel(k, k, false, chText)
        }.sortedWith(compareBy<SavedChannel> { it.forShow }.thenBy { it.label.lowercase() })
    }

    /** Takes a show or movie off the Calendar (it's also dropped from Following). */
    fun hide(e: CalendarEntry, expectedProfile: Int = LiveTvPreferences.activeProfile.value) {
        if (expectedProfile != LiveTvPreferences.activeProfile.value) return
        loadLists()
        val profile = expectedProfile
        val hiddenId = e.airingFollowId ?: e.contentId
        if (_hidden.value.none { it.id == hiddenId }) _hidden.value = _hidden.value + CalendarHidden(hiddenId, e.title)
        LiveTvPreferences.editCalendarFollows { raw ->
            if (profile != LiveTvPreferences.activeProfile.value) raw else CalendarFollows.merge(raw, decodeFollows(raw).filter { f ->
                if (e.airingFollowId != null) f.id != e.airingFollowId else f.isAiring || (f.id != e.contentId && f.imdbId != e.contentId)
            })
        }
        _follows.value = decodeFollows(LiveTvPreferences.calendarFollowsNow())
        saveLists(profile)
        if (e.airingFollowId != null) publishMovieChoices(profile) else refresh(force = false)
    }

    fun unhide(id: String) {
        loadLists()
        _hidden.value = _hidden.value.filter { it.id != id }
        saveLists()
        refresh(force = false)
    }

    /** Every show with a new episode on the day starting at [dayMs] (TV in your country, and streaming). */
    fun loadAiring(dayMs: Long = SportsDates.dayStart(0), force: Boolean = false) {
        val ticket = beginAiring(dayMs, force) ?: return
        airingJob?.cancel()
        airingJob = scope.launch {
            loadLists()
            val s = LiveTvPreferences.settings.value
            val list = try { CalendarSources.airingOn(dayMs, s.calendarCountry.ifBlank { "US" }) }
                catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
            if (list == null) {
                currentCoroutineContext().ensureActive()
                com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Calendar: couldn't get the shows airing that day")
                finishAiring(ticket, AiringToday(dayMs, emptyList(), false, "Couldn't get today's shows. Check your connection."))
                return@launch
            }
            val followed = _follows.value.flatMap { listOfNotNull(it.id, it.imdbId) }.toSet()
            val skipTypes = if (s.calendarSkipNewsTalk) setOf("News", "Talk Show", "Sports", "Panel Show") else emptySet()
            val hiddenIds = _hidden.value.map { it.id }.toSet()
            // Shows TVmaze has no IMDb id for (many news shows) are kept, under their TVmaze id.
            val entries = list.filter { (show, _) -> show.type !in skipTypes && (show.imdb ?: "tvmaze:${show.id}") !in hiddenIds }
                .groupBy { it.first.id }
                .mapNotNull { (_, eps) ->
                    val (show, e) = eps.first()
                    val lastNumber = eps.maxOf { it.second.number }
                    val local = CalendarAirTimes.local(e.airMs, show.zone, show.airTime, show.streaming)
                    val id = show.imdb ?: "tvmaze:${show.id}"
                    CalendarEntry(
                        key = "today|$id|${e.season}|${e.number}",
                        kind = CalendarKind.EPISODE,
                        contentId = id,
                        type = "series",
                        title = show.name,
                        poster = show.image,
                        background = show.backdrop ?: CalendarSources.knownBackdrop(id),
                        season = e.season,
                        episode = e.number,
                        lastEpisode = lastNumber.takeIf { eps.size > 1 && it > e.number },
                        episodeTitle = if (eps.size > 1) null else e.name,
                        episodeImage = e.image,
                        description = e.summary.takeIf { eps.size == 1 },
                        airMs = local,
                        listedAirMs = e.airMs, plainAirMs = local,
                        dayMs = local?.let { SportsDates.dayOf(it) } ?: e.dayMs ?: dayMs,
                        network = show.network,
                        streaming = show.streaming || e.airMs == null,
                        tags = buildList {
                            if (e.number == 1 && e.season == 1) add(CalendarTag.SERIES_PREMIERE)
                            else if (e.number == 1) add(CalendarTag.SEASON_PREMIERE)
                        },
                        reasons = if (id in followed) setOf(CalendarReason.AIRING_TODAY, CalendarReason.BELL) else setOf(CalendarReason.AIRING_TODAY),
                        runtimeMin = e.runtime,
                    )
                }
                .distinctBy { it.key }
                .sortedWith(compareBy<CalendarEntry> { it.streaming }.thenBy { it.airMs ?: Long.MAX_VALUE }.thenBy { it.title })
            currentCoroutineContext().ensureActive()
            finishAiring(ticket, AiringToday(dayMs, entries, false, null))
        }
    }

    /** Shows the saved dates at once, then looks up whatever is due again. [force] looks everything up again. */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun refresh(force: Boolean = false) {
        if (nuvioWatch == null) {
            NuvioCalendar.ensureSourcesLoaded()
            nuvioWatch = scope.launch {
                NuvioCalendar.series.map { list -> list.map { it.contentId to it.fetchedAt } }
                    .distinctUntilChanged().drop(1).debounce(5_000).collect { build(fetch = false, force = false) }
            }
        }
        if (job?.isActive == true && !force) return
        job = scope.launch {
            build(fetch = false, force = false)
            build(fetch = true, force = force)
        }
    }

    private class Candidate(
        val id: String,
        val type: String,
        val name: String,
        val poster: String?,
        val background: String?,
        val imdb: String?,
        val tmdb: Int?,
        val addonBaseUrl: String?,
        val reasons: MutableSet<CalendarReason>,
        val year: Int?,
        /** When you last watched it (for which shows come first). */
        val lastWatched: Long = 0L,
    )

    /** Episodes you've seen of each show: the furthest one, and every one marked watched. */
    private class Seen(val furthest: Pair<Int, Int>?, val watched: Set<Pair<Int, Int>>)

    private fun isSeries(type: String) = type.equals("series", true) || type.equals("tv", true) ||
        type.equals("show", true) || type.equals("anime", true)

    /** A show known only by its TVmaze id ("tvmaze:123", no IMDb id): it has no show page. */
    private fun tvmazeOf(id: String): Int? = if (id.startsWith("tvmaze:")) id.removePrefix("tvmaze:").toIntOrNull() else null

    private fun tmdbOf(id: String): Int? =
        if (id.startsWith("tmdb:")) id.removePrefix("tmdb:").substringBefore(':').toIntOrNull() else null

    private fun yearOf(s: String?): Int? = s?.let { Regex("(19|20)\\d{2}").find(it)?.value?.toIntOrNull() }

    private fun compare(a: Pair<Int, Int>, b: Pair<Int, Int>): Int =
        if (a.first != b.first) a.first.compareTo(b.first) else a.second.compareTo(b.second)

    /** Further than the next episode after [furthest] (the next season's first counts as next). */
    private fun isAhead(pos: Pair<Int, Int>, furthest: Pair<Int, Int>): Boolean {
        if (compare(pos, furthest) <= 0) return false
        if (pos.first == furthest.first && pos.second == furthest.second + 1) return false
        if (pos.first == furthest.first + 1 && pos.second == 1) return false
        return true
    }

    private suspend fun candidates(): List<Candidate> {
        loadLists()
        val out = LinkedHashMap<String, Candidate>()
        fun keyOf(id: String, imdb: String?) = imdb?.takeIf { it.startsWith("tt") } ?: id
        fun add(c: Candidate) {
            val k = keyOf(c.id, c.imdb)
            val old = out[k]
            if (old == null) out[k] = c
            else {
                old.reasons += c.reasons
                if (old.poster == null && c.poster != null) {
                    out[k] = Candidate(old.id, old.type, old.name, c.poster, old.background, old.imdb, old.tmdb, old.addonBaseUrl,
                        old.reasons, old.year, old.lastWatched)
                }
            }
        }
        for (f in _follows.value.filterNot { it.isAiring }) {
            add(Candidate(f.id, f.type, f.name, f.poster, f.background, f.imdbId ?: f.id.takeIf { it.startsWith("tt") }, tmdbOf(f.id),
                f.addonBaseUrl, mutableSetOf(CalendarReason.BELL), null))
        }
        for (e in LibraryRepository.uiState.value.items) {
            // Like Nuvio's Calendar: a show you've put on hold or dropped (Simkl) isn't followed.
            if (e.isPausedOrDropped()) continue
            val type = if (e.type.equals("movie", true)) "movie" else if (isSeries(e.type)) "series" else continue
            add(Candidate(e.id, type, e.name, e.poster, e.banner ?: e.landscapePoster, e.imdbId ?: e.id.takeIf { it.startsWith("tt") },
                e.tmdbId ?: tmdbOf(e.id), e.addonBaseUrl, mutableSetOf(CalendarReason.LIBRARY), yearOf(e.releaseInfo)))
        }
        // Every show in your watch history, however long ago: the ones between seasons are the
        // ones you most want to hear about. Ended shows simply have nothing coming.
        val progress = WatchProgressRepository.uiState.value
        progress.entries.filter { isSeries(it.parentMetaType) && it.parentMetaId !in progress.hiddenContentIds }
            .groupBy { it.parentMetaId }
            .forEach { (id, items) ->
                val p = items.maxBy { it.lastUpdatedEpochMs }
                add(Candidate(id, "series", p.title, p.poster, p.background, id.takeIf { it.startsWith("tt") }, tmdbOf(id), null,
                    mutableSetOf(CalendarReason.WATCHING), null, p.lastUpdatedEpochMs))
            }
        WatchedRepository.uiState.value.items.filter { it.season != null && isSeries(it.type) }
            .groupBy { it.id }
            .forEach { (id, items) ->
                val w = items.maxBy { it.markedAtEpochMs }
                add(Candidate(id, "series", w.name, w.poster, null, id.takeIf { it.startsWith("tt") }, tmdbOf(id), null,
                    mutableSetOf(CalendarReason.WATCHING), null, w.markedAtEpochMs))
            }
        // Everything Nuvio's own Calendar follows for you (your Trakt / Simkl / MDBList lists, Continue
        // Watching, upcoming premieres of Library shows), so both agree on what's followed.
        val nuvioTargets = kotlinx.coroutines.withTimeoutOrNull(10_000) { NuvioCalendar.targets.first() }.orEmpty()
        for (t in nuvioTargets) {
            add(Candidate(t.contentId, "series", t.name, t.poster, t.background, t.contentId.takeIf { it.startsWith("tt") }, tmdbOf(t.contentId),
                null, mutableSetOf(CalendarReason.LISTS), null))
        }
        val hiddenIds = _hidden.value.map { it.id }.toSet()
        return out.values.filter { it.id !in hiddenIds && (it.imdb == null || it.imdb !in hiddenIds) }
    }

    private fun seenEpisodes(): Map<String, Seen> {
        val furthest = HashMap<String, Pair<Int, Int>>()
        val marks = HashMap<String, MutableSet<Pair<Int, Int>>>()
        fun note(id: String, s: Int?, e: Int?, done: Boolean) {
            if (s == null || e == null) return
            val p = s to e
            val f = furthest[id]
            if (f == null || compare(p, f) > 0) furthest[id] = p
            if (done) marks.getOrPut(id) { HashSet() } += p
        }
        for (p in WatchProgressRepository.uiState.value.entries) {
            note(p.parentMetaId, p.seasonNumber, p.episodeNumber, p.isCompleted)
            // Movies watched: (0, 0).
            if (p.contentType.equals("movie", true) && p.isCompleted) marks.getOrPut(p.parentMetaId) { HashSet() } += (0 to 0)
        }
        for (w in WatchedRepository.uiState.value.items) {
            note(w.id, w.season, w.episode, true)
            if (w.type.equals("movie", true)) marks.getOrPut(w.id) { HashSet() } += (0 to 0)
        }
        return (furthest.keys + marks.keys).associateWith { Seen(furthest[it], marks[it].orEmpty()) }
    }

    private fun stale(d: CalendarSources.ShowData): Boolean {
        val now = LiveTvClock.nowMs()
        val age = now - d.fetchedAt
        val ended = d.show.status.equals("Ended", ignoreCase = true)
        // An episode out in the next day or so: checked more often (times and dates move).
        val soon = d.episodes.any { e ->
            val t = e.airMs ?: e.dayMs ?: return@any false
            kotlin.math.abs(t - now) < 36 * CalendarSources.HOUR
        }
        return when {
            ended -> age > 7 * CalendarSources.DAY
            soon -> age > 3 * CalendarSources.HOUR
            // Shows between seasons: once a day.
            else -> age > 20 * CalendarSources.HOUR
        }
    }

    private suspend fun build(fetch: Boolean, force: Boolean) = mutex.withLock {
        try { buildLocked(fetch, force) } catch (cancelled: CancellationException) { throw cancelled } catch (error: Exception) {
            com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Calendar: couldn't be made (${error.message?.take(120) ?: error::class.simpleName})")
            _state.value = _state.value.copy(loading = false, progress = null, problem = error.message)
        }
    }

    private suspend fun buildLocked(fetch: Boolean, force: Boolean) {
        val profile = LiveTvPreferences.activeProfile.value
        val s = LiveTvPreferences.settings.value
        val all = candidates()
        // What you're watching first, then your Library (newest first): a Library of hundreds of
        // titles doesn't mean hundreds of look-ups every time.
        val shows = all.filter { it.type == "series" }
            .sortedWith(compareByDescending<Candidate> { CalendarReason.BELL in it.reasons }.thenByDescending { CalendarReason.WATCHING in it.reasons }.thenByDescending { it.lastWatched })
            .take(MAX_SHOWS)
        autoShows.value = shows.filter { CalendarReason.BELL !in it.reasons }.map { c ->
            CalendarFollowing(
                CalendarFollow(id = c.imdb ?: c.id, type = "series", name = c.name, poster = c.poster, background = c.background,
                    imdbId = c.imdb, addonBaseUrl = c.addonBaseUrl),
                c.reasons.toSet(),
            )
        }
        val thisYear = SportsDates.localYearMonth().first
        val movies = all.filter { it.type == "movie" && (CalendarReason.BELL in it.reasons || it.year == null || it.year >= thisYear - 1) }.take(MAX_MOVIES)
        if (fetch) _state.value = _state.value.copy(loading = true, progress = 0 to (shows.size + movies.size), problem = null)
        val seen = seenEpisodes()
        val fromMs = SportsDates.dayStart(-30)
        val toMs = SportsDates.dayStart(121)
        val entries = ArrayList<CalendarEntry>()
        var done = 0
        // The same show can come in twice under different ids: each show is only taken once.
        val usedShows = HashSet<Int>()
        // Shows TVmaze had dates for (the rest get Nuvio's dates from your add-ons, below).
        val covered = HashSet<String>()
        for (c in shows) {
            currentCoroutineContext().ensureActive()
            val tvmId = tvmazeOf(c.id) ?: if (fetch) CalendarSources.tvmazeId(c.imdb, c.tmdb, c.name) else CalendarSources.knownTvmazeId(c.imdb, c.tmdb)
            if (tvmId != null && !usedShows.add(tvmId)) { done++; continue }
            var data = tvmId?.let { CalendarSources.cachedShow(it) }
            if (fetch && tvmId != null && (force || data == null || stale(data))) {
                data = CalendarSources.fetchShow(tvmId) ?: data
            }
            done++
            if (fetch && done % 5 == 0) _state.value = _state.value.copy(progress = done to (shows.size + movies.size))
            if (data == null) continue
            covered += c.id
            c.imdb?.let { covered += it }
            entries += episodesOf(c, data, seen[c.id] ?: c.imdb?.let { seen[it] }, s, fromMs, toMs)
        }
        // Shows TVmaze doesn't know (anime, many shows from outside the US, add-on-only ids): the
        // episode dates Nuvio's Calendar got from your add-ons (synced with your Nuvio account).
        val uncovered = shows.filter { it.id !in covered && (it.imdb == null || it.imdb !in covered) }
        if (uncovered.isNotEmpty()) {
            val nuvioSeries = kotlinx.coroutines.withTimeoutOrNull(5_000) { NuvioCalendar.series.first() }.orEmpty().associateBy { it.contentId }
            val asked = HashSet<String>()
            for (c in uncovered) {
                val series = nuvioSeries[c.id] ?: c.imdb?.let { nuvioSeries[it] }
                if (series == null) { asked += c.id; continue }
                entries += nuvioEpisodesOf(c, series, seen[c.id] ?: c.imdb?.let { seen[it] }, s, fromMs, toMs)
            }
            // Nuvio looks those up itself (only ones due again; it keeps its own schedule).
            if (fetch && asked.isNotEmpty()) NuvioCalendar.refresh(asked)
        }
        // Shows with no wide picture (TVmaze only had a poster): TMDB's, looked up once and kept.
        if (fetch) {
            val missing = entries.filter { it.kind == CalendarKind.EPISODE && it.background == null && it.contentId.startsWith("tt") }
                .map { it.contentId }.distinct().filter { !CalendarSources.backdropLooked(it) }.take(150)
            for (id in missing) runCatching { CalendarSources.showBackdrop(id) }
            if (missing.isNotEmpty()) {
                CalendarSources.saveBackdrops()
                for (i in entries.indices) {
                    val e = entries[i]
                    if (e.background == null) CalendarSources.knownBackdrop(e.contentId)?.let { entries[i] = e.copy(background = it) }
                }
            }
        }
        for (m in movies) {
            currentCoroutineContext().ensureActive()
            val dates = runCatching {
                CalendarSources.movieDates(m.imdb, m.tmdb, s.calendarCountry.ifBlank { "US" }, cachedOnly = !fetch)
            }.getOrNull()
            done++
            if (dates == null) continue
            entries += moviesOf(m, dates, seen[m.id] ?: m.imdb?.let { seen[it] }, fromMs, toMs)
        }
        CalendarSources.saveMovies()
        entries += savedAirings()
        // Never the same entry twice (its reasons are put together).
        val merged = entries.groupBy { it.key }.map { (_, same) ->
            if (same.size == 1) same[0] else same[0].copy(reasons = same.flatMap { it.reasons }.toSet())
        }
        val sorted = merged.sortedWith(compareBy<CalendarEntry> { it.dayMs }.thenBy { it.airMs ?: Long.MAX_VALUE }.thenBy { it.title })
        if (fetch) com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Calendar: ${shows.size} shows and ${movies.size} movies, ${sorted.map { it.dayMs }.distinct().size} dates")
        currentCoroutineContext().ensureActive()
        publishBase(profile, state = CalendarState(
            entries = sorted,
            loading = false,
            progress = null,
            updatedAt = if (fetch) LiveTvClock.nowMs() else _state.value.updatedAt.takeIf { it > 0 } ?: LiveTvClock.nowMs(),
            showCount = shows.size + movies.size,
        ))
    }

    private fun episodesOf(
        c: Candidate,
        d: CalendarSources.ShowData,
        seen: Seen?,
        s: LiveTvSettings,
        fromMs: Long,
        toMs: Long,
    ): List<CalendarEntry> {
        val now = LiveTvClock.nowMs()
        val eps = d.episodes.filter { e -> e.dayMs != null && e.dayMs >= fromMs && e.dayMs < toMs }
            .sortedWith(compareBy<CalendarSources.Episode> { it.season }.thenBy { it.number })
        if (eps.isEmpty()) return emptyList()
        val lastSeason = d.episodes.maxOfOrNull { it.season }
        val ended = d.show.status.equals("Ended", ignoreCase = true)
        // Several episodes out at once (a streaming season) make one entry.
        val groups = ArrayList<MutableList<CalendarSources.Episode>>()
        for (e in eps) {
            val g = groups.lastOrNull()
            val prev = g?.last()
            if (prev != null && prev.season == e.season && prev.dayMs == e.dayMs && prev.number + 1 == e.number &&
                (prev.airMs == e.airMs || d.show.streaming)
            ) g.add(e) else groups += mutableListOf(e)
        }
        val contentId = c.imdb ?: d.show.imdb ?: c.id
        return groups.map { g ->
            val e = g.first()
            val last = g.last()
            val tags = ArrayList<CalendarTag>()
            when {
                e.number == 1 && e.season == 1 -> tags += CalendarTag.SERIES_PREMIERE
                e.number == 1 -> tags += CalendarTag.SEASON_PREMIERE
            }
            val total = last.seasonEpisodes
            if (total != null && last.number >= total && !(e.number == 1 && g.size == 1 && total > 1)) {
                tags += if (ended && last.season == lastSeason) CalendarTag.SERIES_FINALE else CalendarTag.SEASON_FINALE
            }
            // West Coast: the delayed airing's time (see CalendarAirTimes).
            val local = CalendarAirTimes.local(e.airMs, d.show.zone, d.show.airTime, d.show.streaming)
            val aired = (local ?: e.dayMs!!) <= now
            val pos = e.season to e.number
            val watched = seen != null && (pos in seen.watched || (seen.furthest != null && compare(pos, seen.furthest) < 0))
            val fresh = aired && !watched && e.dayMs!! >= SportsDates.dayStart(-1)
            if (fresh) tags.add(0, CalendarTag.NEW)
            // Ahead of where you are: no title or picture (the next one you'd watch is fine).
            val spoiler = s.calendarHideSpoilers && seen?.furthest != null && !watched && isAhead(pos, seen.furthest)
            CalendarEntry(
                key = "ep|$contentId|${e.season}|${e.number}",
                kind = CalendarKind.EPISODE,
                contentId = contentId,
                type = "series",
                title = c.name.ifBlank { d.show.name },
                poster = c.poster ?: d.show.image,
                background = c.background ?: d.show.backdrop,
                addonBaseUrl = c.addonBaseUrl,
                season = e.season,
                episode = e.number,
                lastEpisode = last.number.takeIf { g.size > 1 },
                episodeTitle = if (g.size > 1) null else e.name,
                episodeImage = e.image,
                description = e.summary.takeIf { g.size == 1 },
                airMs = local,
                listedAirMs = e.airMs, plainAirMs = local,
                dayMs = local?.let { SportsDates.dayOf(it) } ?: e.dayMs!!,
                network = d.show.network,
                streaming = d.show.streaming || e.airMs == null,
                tags = tags,
                reasons = c.reasons.toSet(),
                watched = watched,
                spoiler = spoiler,
                runtimeMin = e.runtime,
            )
        }
    }

    /** A show's episodes from Nuvio's Calendar (dates from your add-ons): the day, and the time when one is given. */
    private fun nuvioEpisodesOf(
        c: Candidate,
        series: com.nuvio.app.features.calendar.CalendarSeries,
        seen: Seen?,
        s: LiveTvSettings,
        fromMs: Long,
        toMs: Long,
    ): List<CalendarEntry> {
        val now = LiveTvClock.nowMs()
        val yesterday = SportsDates.dayStart(-1)
        return series.episodes.mapNotNull { e ->
            if (e.season <= 0) return@mapNotNull null
            val (dayMs, airMs) = nuvioRelease(e.released) ?: return@mapNotNull null
            if (dayMs < fromMs || dayMs >= toMs) return@mapNotNull null
            val tags = ArrayList<CalendarTag>()
            when {
                e.episode == 1 && e.season == 1 -> tags += CalendarTag.SERIES_PREMIERE
                e.episode == 1 -> tags += CalendarTag.SEASON_PREMIERE
            }
            val pos = e.season to e.episode
            val watched = seen != null && (pos in seen.watched || (seen.furthest != null && compare(pos, seen.furthest) < 0))
            if ((airMs ?: dayMs) <= now && !watched && dayMs >= yesterday) tags.add(0, CalendarTag.NEW)
            val spoiler = s.calendarHideSpoilers && seen?.furthest != null && !watched && isAhead(pos, seen.furthest)
            val contentId = c.imdb ?: series.contentId
            CalendarEntry(
                key = "ep|$contentId|${e.season}|${e.episode}",
                kind = CalendarKind.EPISODE,
                contentId = contentId,
                type = "series",
                title = c.name.ifBlank { series.name },
                poster = c.poster ?: series.poster,
                background = c.background ?: series.background,
                addonBaseUrl = c.addonBaseUrl,
                season = e.season,
                episode = e.episode,
                episodeTitle = e.title,
                episodeImage = e.thumbnail,
                airMs = airMs,
                dayMs = dayMs,
                streaming = airMs == null,
                tags = tags,
                reasons = c.reasons.toSet(),
                watched = watched,
                spoiler = spoiler,
            )
        }.distinctBy { it.key }
    }

    /**
     * An add-on's release value: its day here (midnight on the device) and its time when it gives
     * a real one. A bare date, or midnight UTC (which add-ons use for "that day"), is the day alone.
     */
    private fun nuvioRelease(raw: String): Pair<Long, Long?>? {
        val v = raw.trim()
        if (v.length == 10) return SportsDates.localDateOf(v)?.let { it to null }
        val ms = com.nuvio.app.core.time.parseEpisodeReleaseEpochMs(v) ?: return null
        if (ms % DAY == 0L) return SportsDates.localDateOf(v.take(10))?.let { it to null }
        val local = com.nuvio.app.core.time.parseEpisodeReleaseLocalDate(v) ?: return null
        return SportsDates.localDateOf(local)?.let { it to ms }
    }

    private fun moviesOf(
        m: Candidate,
        dates: CalendarSources.MovieDates,
        seen: Seen?,
        fromMs: Long,
        toMs: Long,
    ): List<CalendarEntry> {
        val out = ArrayList<CalendarEntry>()
        val contentId = m.imdb ?: m.id
        val watched = seen?.watched?.contains(0 to 0) == true
        fun fmt(ms: Long) = SportsDates.shortDayLabel(ms).substringAfter(' ').let { d -> "${SportsDates.monthLabel(ms)} $d" }
        fun inWindow(ms: Long?) = ms != null && ms >= fromMs && ms < toMs
        fun entry(day: Long, tag: CalendarTag, note: String?) = CalendarEntry(
            key = "mv|$contentId|$tag", kind = CalendarKind.MOVIE, contentId = contentId, type = "movie",
            title = m.name.ifBlank { dates.title.orEmpty() }, poster = m.poster ?: dates.poster, background = m.background ?: dates.backdrop,
            description = dates.overview, addonBaseUrl = m.addonBaseUrl, dayMs = day, tags = listOf(tag), note = note,
            reasons = m.reasons.toSet(), watched = watched,
        )
        val home = dates.digitalMs
        if (inWindow(dates.theaterMs)) {
            out += entry(dates.theaterMs!!, CalendarTag.IN_THEATERS, home?.let { "At home ${fmt(it)}" } ?: "Not out to watch at home yet")
        }
        if (inWindow(home)) {
            out += entry(home!!, CalendarTag.AT_HOME, dates.theaterMs?.let { "In theaters ${fmt(it)}" })
        }
        if (home == null && inWindow(dates.discMs)) {
            out += entry(dates.discMs!!, CalendarTag.ON_DISC, dates.theaterMs?.let { "In theaters ${fmt(it)}" })
        }
        return out
    }
}
