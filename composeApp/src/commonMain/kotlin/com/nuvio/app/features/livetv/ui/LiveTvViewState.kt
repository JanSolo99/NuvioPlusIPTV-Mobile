package com.nuvio.app.features.livetv.ui

import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.data.LiveTvRepository
import com.nuvio.app.features.livetv.model.ChannelGroup
import com.nuvio.app.features.livetv.model.ChannelPlacement
import com.nuvio.app.features.livetv.model.ChannelSort
import com.nuvio.app.features.livetv.model.CustomGroup
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.model.LiveTvSettings
import com.nuvio.app.features.livetv.model.LiveUserState
import com.nuvio.app.features.livetv.model.placedChannel
import com.nuvio.app.features.livetv.parental.ParentalControls
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** One group in the channel list, with its channels in display order. */
data class LiveGroupSection(
    val group: ChannelGroup,
    val channels: List<LiveChannel>,
)

/** The channel list as the Live TV tab shows it: groups in order, favorites first. */
internal data class LiveTvListState(
    val sections: List<LiveGroupSection> = emptyList(),
    /** Every channel that isn't hidden, sorted, for search and the guide. */
    val visible: List<LiveChannel> = emptyList(),
    val favoriteKeys: Set<String> = emptySet(),
    /** Your favorites in your order, also those whose own group is hidden (for Home's row). */
    val favorites: List<LiveChannel> = emptyList(),
    val customGroups: List<CustomGroup> = emptyList(),
    val hasSources: Boolean = false,
    /** Groups that need the parental PIN right now (their channels are left out of every list). */
    val lockedGroupIds: Set<String> = emptySet(),
    private val guideStations: GuideStations? = null,
    private val backupEligible: Set<String> = emptySet(),
    private val stationDisplay: List<LiveChannel>? = null,
    private val stationRaw: List<LiveChannel>? = null,
) {
    fun guideRows(channels: List<LiveChannel>): List<LiveChannel> =
        guideStations?.rows(channels, backupEligible) ?: channels

    /** Real grouped station membership, not name matching or a Sports-event surrogate. */
    fun stationAlternatives(key: String): List<LiveChannel> =
        guideStations?.alternatives(key, visible, backupEligible).orEmpty()

    fun hasStationSources(display: List<LiveChannel>, raw: List<LiveChannel>): Boolean =
        stationDisplay === display && stationRaw === raw
}

/**
 * Builds the grouped channel list from the repository's channels and your preferences, the TV
 * app's rules: hidden channels and groups left out, your own groups first, then the playlist's
 * groups in your order (or by name), channels sorted as the Channel Sort setting says (your
 * "Reorder channels" order shows with Playlist order).
 */
internal object LiveTvViewState {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val list: StateFlow<LiveTvListState> = combine(
        combine(LiveTvRepository.displayChannels, LiveTvRepository.channels) { display, raw -> display to raw },
        LiveTvPreferences.userState,
        LiveTvPreferences.settings,
        LiveTvPreferences.playlists,
        ParentalControls.unlocked,
    ) { (display, raw), user, s, playlists, unlocked ->
        val built = build(display, user, s, playlists.any { it.liveEnabled }, unlocked)
        if (!s.groupDuplicateChannels) built else groupedStations(built, display, raw, s, playlists.associate { it.id to it.name }, unlocked)
    }.stateIn(scope, SharingStarted.Eagerly, LiveTvListState())

    private data class StationInputs(
        val display: List<LiveChannel>,
        val raw: List<LiveChannel>,
        val settings: LiveTvSettings,
        val names: Map<String, String>,
    )

    private var stationsFor: StationInputs? = null
    private var stations: GuideStations? = null

    private fun groupedStations(
        state: LiveTvListState,
        display: List<LiveChannel>,
        raw: List<LiveChannel>,
        s: LiveTvSettings,
        names: Map<String, String>,
        unlocked: Set<String>,
    ): LiveTvListState {
        val known = stations?.takeIf {
            stationsFor?.let { it.display === display && it.raw === raw && it.settings == s && it.names == names } == true
        }
        val st = known ?: GuideStations.build(display, raw, s, names).also {
            stations = it
            stationsFor = StationInputs(display, raw, s, names)
        }
        if (st.isEmpty) return state
        // Copies from a hidden original group may exist in a custom group but not in Backups.
        // Leave those rows (and any channel blocked by the adult-name rule) available as they are.
        val backupEligible = state.visible.asSequence()
            .filterNot { s.lockAdultContent && ParentalControls.enabled(s) &&
                it.groupId !in unlocked && ParentalControls.isAdultChannel(it) }
            .mapTo(HashSet(), LiveChannel::key)
        return state.copy(
            sections = state.sections.map { sec ->
                val rows = st.rows(sec.channels, backupEligible)
                if (rows === sec.channels) sec else sec.copy(channels = rows, group = sec.group.copy(count = rows.size))
            },
            guideStations = st,
            stationDisplay = display,
            stationRaw = raw,
            backupEligible = backupEligible,
        )
    }

    fun build(channels: List<LiveChannel>, user: LiveUserState, s: LiveTvSettings, hasSources: Boolean, unlocked: Set<String> = emptySet()): LiveTvListState {
        // A playlist this profile doesn't show ("Show on Profiles") supplies nothing, your own groups included.
        val ownChannels = if (user.hiddenPlaylists.isEmpty()) channels else channels.filter { !user.hidesPlaylistOf(it) }
        // Nothing hidden or locked (the usual case): the same list is passed on, not copied again.
        val shown = ownChannels.filterOrSame { it.key !in user.hiddenChannels && it.groupId !in user.hiddenGroups }
        // Parental controls: channels in locked groups stay out of every list until unlocked.
        val parental = ParentalControls.enabled(s)
        fun locked(id: String, name: String): Boolean =
            parental && id !in unlocked && (id in user.lockedGroups || (s.lockAdultContent && ParentalControls.isAdult(name)))
        val lockedIds = HashSet<String>()
        val lockedTitles = LinkedHashMap<String, String>()
        if (parental) {
            val seenGroups = HashSet<String>()
            shown.forEach { c -> if (seenGroups.add(c.groupId) && locked(c.groupId, c.group)) { lockedIds += c.groupId; lockedTitles[c.groupId] = c.group } }
        }
        user.customGroups.forEach { g -> if (g.id !in user.hiddenGroups && locked(g.id, g.name)) { lockedIds += g.id; lockedTitles[g.id] = g.name } }
        val visible = if (lockedIds.isEmpty()) shown else shown.filterOrSame { it.groupId !in lockedIds }
        val byKey = visible.associateBy { it.key }
        // Every channel from a playlist this profile shows, for building copy spots: a spot can
        // show even when the channel's own group (or its home spot) is hidden.
        // Only built when something needs it (favorites from a hidden group, copied channels).
        val pool by lazy(LazyThreadSafetyMode.NONE) { ownChannels.associateBy { it.key } }
        // What your own groups can show: also channels whose playlist group is hidden (hiding a
        // group only hides that group). Channels in a locked group stay out.
        val hiddenLocked = run {
            val out = HashSet<String>()
            if (parental && user.hiddenGroups.isNotEmpty()) {
                val seen = HashSet<String>()
                ownChannels.forEach { c -> if (c.groupId in user.hiddenGroups && seen.add(c.groupId) && locked(c.groupId, c.group)) out += c.groupId }
            }
            out
        }
        // A favorite stays in Favorites when its group is hidden (hiding a group only hides the
        // group, like your own groups). Hidden channels and parental-locked groups still keep it out.
        fun lockedGroup(id: String?) = id != null && (id in lockedIds || id in hiddenLocked)
        val favorites = user.favorites.mapNotNull { k ->
            if (k in user.hiddenChannels) return@mapNotNull null
            if (ChannelPlacement.isPlacement(k)) {
                val base = pool[ChannelPlacement.baseKeyOf(k)] ?: return@mapNotNull null
                val g = ChannelPlacement.groupOf(k)
                if (lockedGroup(g) || lockedGroup(base.groupId) || base.key in user.hiddenChannels) null
                else placedChannel(base, k, user)
            } else byKey[k] ?: pool[k]?.takeIf { !lockedGroup(it.groupId) }
        }
        // Adult channels never show in Recently watched.
        val recent = user.recent.mapNotNull { byKey[it] }.filterNot { ParentalControls.isAdultChannel(it) }

        fun sorted(list: List<LiveChannel>): List<LiveChannel> = when (s.channelSort) {
            ChannelSort.PLAYLIST -> list
            ChannelSort.NUMBER -> list.sortedBy { it.number }
            ChannelSort.NAME -> ChannelNameSort.sort(list)
        }

        // Your "Reorder channels" order shows with Playlist order; Name and Number sort every group.
        fun ordered(groupId: String, list: List<LiveChannel>): List<LiveChannel> {
            val order = user.channelOrder[groupId]?.takeIf { s.channelSort == ChannelSort.PLAYLIST } ?: return sorted(list)
            val here = list.associateBy { it.key }
            val placed = order.mapNotNull { here[it] }
            val placedKeys = placed.mapTo(HashSet()) { it.key }
            return placed + sorted(list.filter { it.key !in placedKeys })
        }

        // Favorites follow Name / Number sort, until you arrange them by hand (then your order stays).
        // The Home row's Favorites use the same order.
        val shownFavorites = if (ChannelGroup.FAVORITES in user.ownOrderLists) favorites else sorted(favorites)

        val sections = ArrayList<LiveGroupSection>()
        if (s.showFavoritesGroup && favorites.isNotEmpty()) {
            sections += LiveGroupSection(ChannelGroup(ChannelGroup.FAVORITES, "Favorites", favorites.size, special = true), shownFavorites)
        }
        if (s.showRecentGroup && recent.isNotEmpty()) {
            sections += LiveGroupSection(ChannelGroup(ChannelGroup.RECENT, "Recently watched", recent.size, special = true), recent)
        }

        val regular = ArrayList<LiveGroupSection>()
        val custom = user.customGroups.filter { it.id !in user.hiddenGroups }
        custom.forEach { g ->
            if (g.id in lockedIds) { regular += LiveGroupSection(ChannelGroup(g.id, g.name, 0, locked = true), emptyList()); return@forEach }
            // Your own groups work like Favorites: sorted, or your order once you've arranged them.
            val list = g.channelKeys.mapNotNull { spot ->
                pool[ChannelPlacement.baseKeyOf(spot)]
                    ?.takeIf { it.groupId !in lockedIds && it.groupId !in hiddenLocked }
                    ?.let { placedChannel(it, spot, user) }
            }.filter { it.key !in user.hiddenChannels }
                .let { if (g.id in user.ownOrderLists) it else sorted(it) }
            regular += LiveGroupSection(ChannelGroup(g.id, g.name, list.size), list)
        }
        // Locked playlist groups keep their place in the list, with nothing inside until unlocked.
        val lockedSource = HashMap<String, String>()
        shown.forEach { c -> if (c.groupId in lockedIds && c.groupId !in lockedSource) lockedSource[c.groupId] = c.sourceId }
        lockedTitles.forEach { (id, title) ->
            if (!id.startsWith(ChannelGroup.CUSTOM_PREFIX)) regular += LiveGroupSection(ChannelGroup(id, user.groupNames[id] ?: title, 0, sourceId = lockedSource[id], locked = true), emptyList())
        }
        val playlistGroups = LinkedHashMap<String, Pair<String, ArrayList<LiveChannel>>>()
        visible.forEach { c ->
            val cur = playlistGroups.getOrPut(c.groupId) { c.group to ArrayList() }
            cur.second += c
        }
        val groupSource = HashMap<String, String>()
        visible.forEach { c -> if (c.groupId !in groupSource) groupSource[c.groupId] = c.sourceId }
        // Each playlist's groups in the provider's own order where it gave one (Xtream logins),
        // not the order their channels happen to come in. Groups it didn't name follow.
        val providerRanks = com.nuvio.app.features.livetv.model.PlaylistGroupOrder.ranks
        val sourceIndex = HashMap<String, Int>().also { m -> visible.forEach { c -> if (c.sourceId !in m) m[c.sourceId] = m.size } }
        val playlistGroupList = if (providerRanks.isEmpty()) playlistGroups.entries.toList()
        else playlistGroups.entries.sortedWith(
            compareBy({ sourceIndex[groupSource[it.key]] ?: Int.MAX_VALUE }, { providerRanks[it.key] ?: Int.MAX_VALUE })
        )
        playlistGroupList.forEach { (id, v) ->
            val own = v.second
            val ownKeys = own.mapTo(HashSet()) { it.key }
            val copies = user.channelCopies[id].orEmpty().mapNotNull { spot ->
                if (spot in user.hiddenChannels) return@mapNotNull null
                val base = pool[ChannelPlacement.baseKeyOf(spot)] ?: return@mapNotNull null
                // A locked (parental) or hidden home group still keeps its channels out, copy spots
                // included, as before: hiding a group hides that group's channels everywhere.
                if (base.key in ownKeys || base.groupId in lockedIds || base.groupId in user.hiddenGroups) null else placedChannel(base, spot, user)
            }
            val list = ordered(id, own + copies).distinctBy { it.key }
            regular += LiveGroupSection(ChannelGroup(id, v.first, list.size, sourceId = groupSource[id]), list)
        }
        val orderIndex = user.groupOrder.withIndex().associate { (i, id) -> id to i }
        val playlistIndex = HashMap<String, Int>().also { m -> visible.forEach { c -> if (c.sourceId !in m) m[c.sourceId] = m.size } }
        val orderedRegular = when (s.groupSort) {
            "playlist" -> regular
            "name" -> regular.sortedWith(
                compareBy<LiveGroupSection>(
                    { g -> if (g.group.sourceId == null) -1 else if (s.groupPlaylistHeadings) playlistIndex[g.group.sourceId] ?: Int.MAX_VALUE else 0 },
                    { g -> g.group.title.lowercase() }
                )
            )
            // Your order (Reorder groups). A group you haven't placed yet (e.g. one just added in
            // the playlist) goes right after the group above it in the playlist.
            else -> if (orderIndex.isEmpty()) regular else {
                val result = regular.filter { it.group.id in orderIndex }.sortedBy { orderIndex[it.group.id] }.toMutableList()
                regular.forEachIndexed { i, g ->
                    if (g.group.id !in orderIndex) {
                        val above = if (i > 0) result.indexOfFirst { it.group.id == regular[i - 1].group.id } else -1
                        result.add(above + 1, g)
                    }
                }
                result
            }
        }
        // Favorite groups (starred) go to the top, above every other group, in the same order.
        sections += if (user.favoriteGroups.isEmpty()) orderedRegular else {
            val (fav, rest) = orderedRegular.partition { it.group.id in user.favoriteGroups }
            fav.map { it.copy(group = it.group.copy(favorite = true)) } + rest
        }
        val numbered = if (s.sequentialNumbers) {
            sections.map { sec -> sec.copy(channels = sec.channels.mapIndexed { i, c -> c.copy(number = i + 1) }) }
        } else sections
        return LiveTvListState(
            sections = numbered,
            // Adult channels stay out of search while adult content is locked.
            visible = sorted(if (parental && s.lockAdultContent) visible.filterNot { ParentalControls.isAdultChannel(it) } else visible),
            favoriteKeys = user.favorites.toHashSet(),
            favorites = shownFavorites,
            customGroups = custom,
            hasSources = hasSources,
            lockedGroupIds = lockedIds,
        )
    }

    /** Channels whose name or number matches [query], from the visible list. */
    /**
     * Every channel whose name (or number) matches, best match first: the exact name, then names
     * that start with it, then a word that starts with it, then the rest. At the same match,
     * names A to Z, and each name's copies best quality first (4K, FHD, HD, no tag, SD, backups).
     */
    fun search(visible: List<LiveChannel>, query: String): List<LiveChannel> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val matched = visible.filter { it.name.contains(q, ignoreCase = true) || it.number.toString() == q }
        if (matched.size < 2) return matched
        val tiers = HashMap<String, Int>(matched.size)
        val clean = HashMap<String, String>(matched.size)
        for (c in matched) {
            tiers[c.key] = if (c.number.toString() == q) 0 else nameMatchTier(c.name, q)
            clean[c.key] = cleanChannelName(c.name)
        }
        return matched.sortedWith(compareBy<LiveChannel>({ tiers[it.key] ?: 3 }, { clean[it.key].orEmpty() }, { qualityRank(it.name) }))
    }

    /** Words after a channel's name that only say which copy it is (its quality). */
    private val QUALITY_WORDS = setOf("hd", "fhd", "uhd", "sd", "4k", "hevc", "h265", "backup", "1080p", "720p")

    /** The channel's name without its region prefix and quality tags: "US: TNT HD" -> "tnt". */
    private fun cleanWords(name: String): List<String> =
        name.substringAfterLast(':').substringAfterLast('|').trim().lowercase()
            .split(' ', '-', '_').filter { it.isNotEmpty() && it !in QUALITY_WORDS }

    private fun cleanChannelName(name: String): String = cleanWords(name).joinToString(" ")

    /** How good this copy is, best first: 4K, then FHD, HD, no tag, SD, and backups last. */
    private fun qualityRank(name: String): Int {
        val words = name.lowercase().split(' ', '-', '_', '|', ':', '(', ')', '[', ']').filter { it.isNotEmpty() }.toSet()
        return when {
            "backup" in words -> 5
            words.any { it == "4k" || it == "uhd" || it == "2160p" } -> 0
            words.any { it == "fhd" || it == "1080p" } -> 1
            words.any { it == "hd" || it == "720p" || it == "hevc" || it == "h265" } -> 2
            "sd" in words -> 4
            else -> 3
        }
    }

    /** 0 = the channel's name is exactly [q], 1 = starts with it, 2 = a word in it starts with it, 3 = contains it. */
    private fun nameMatchTier(name: String, q: String): Int {
        val words = cleanWords(name)
        val clean = words.joinToString(" ")
        // Quality words typed in the search ("tnt hd") are dropped like the ones in channel names.
        val query = q.lowercase().split(' ').filter { it.isNotEmpty() && it !in QUALITY_WORDS }.joinToString(" ")
            .ifEmpty { q.lowercase() }
        return when {
            clean == query -> 0
            clean.startsWith(query) -> 1
            words.any { it.startsWith(query) } -> 2
            else -> 3
        }
    }
}

/** [filter], but the list itself when every item passes (no copy of a huge channel list). */
internal inline fun <T> List<T>.filterOrSame(keep: (T) -> Boolean): List<T> {
    val firstOut = indexOfFirst { !keep(it) }
    if (firstOut < 0) return this
    val out = ArrayList<T>(size - 1)
    for (i in 0 until firstOut) out += this[i]
    for (i in firstOut + 1 until size) this[i].let { if (keep(it)) out += it }
    return out
}
