package com.nuvio.app.features.livetv.data
import kotlinx.serialization.json.*

import com.nuvio.app.features.sharing.*


import com.nuvio.app.features.livetv.model.LiveTvClock
import com.nuvio.stalker.StalkerConfig
import com.nuvio.stalker.StalkerException
import com.nuvio.stalker.StalkerError
import com.nuvio.app.features.livetv.model.ChannelGroup
import com.nuvio.app.features.livetv.model.ChannelPlacement
import com.nuvio.app.features.livetv.model.ChannelSort
import com.nuvio.app.features.livetv.model.CustomGroup
import com.nuvio.app.features.livetv.model.EpgAssignment
import com.nuvio.app.features.livetv.model.EpgSource
import com.nuvio.app.features.livetv.model.LiveSubtitleAppearance
import com.nuvio.app.features.livetv.model.LiveTvSettings
import com.nuvio.app.features.livetv.model.LiveUserState
import com.nuvio.app.features.livetv.model.PlaylistAccount
import com.nuvio.app.features.livetv.model.PlaylistSource
import com.nuvio.app.features.livetv.model.Reminder
import com.nuvio.app.features.livetv.model.ZapMode
import com.nuvio.app.features.livetv.model.matchFrameRate
import com.nuvio.app.features.livetv.sports.retainMeasuredSportsFrameRate
import com.nuvio.app.features.livetv.calendar.CalendarPlanCommitResult
import com.nuvio.app.features.livetv.calendar.CalendarPlanRejection
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import com.nuvio.app.features.livetv.record.RecordingStorageSelection
import com.nuvio.app.features.livetv.record.NetworkFolderConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random

/**
 * One stored preference value. The same five kinds the TV app's DataStore holds, so a setup
 * saved on a TV (and synced through Google Drive) reads back with the same types here.
 */
sealed class PrefValue {
    data class Bool(val value: Boolean) : PrefValue()
    data class Int(val value: kotlin.Int) : PrefValue()
    data class Long(val value: kotlin.Long) : PrefValue()
    data class StringSet(val value: Set<String>) : PrefValue()
    data class Str(val value: String) : PrefValue()
    /** Original local value retained when it cannot be protected or opened; never portable. */
    data class UnavailableBackupSecret(val stored: String) : PrefValue() {
        override fun toString(): String = "UnavailableBackupSecret"
    }
}

/** Every key the TV app stores, by the exact DataStore name, so stored data is interchangeable. */
internal object LiveTvKeys {
    const val playlists = "playlists"
    const val epgs = "epg_sources"

    const val showInSidebar = "show_in_sidebar"
    const val showNames = "show_channel_names"
    const val showNumbers = "show_channel_numbers"
    const val markPlaying = "mark_playing_channel"
    const val showLogos = "show_channel_logos"
    const val showPreview = "show_preview"
    const val showDetails = "show_program_details"
    const val showFavGroup = "show_favorites_group"
    const val showRecentGroup = "show_recent_group"
    const val compactRows = "compact_rows"
    const val showProgramTimes = "show_program_times"
    const val showEpisodeNumbers = "show_episode_numbers"
    const val guideSize = "guide_size"
    const val epgOffset = "epg_offset_minutes"
    const val reverseZap = "reverse_zap"
    const val zapMode = "zap_mode"
    const val autoPlayLast = "auto_play_last"
    const val rememberGroup = "remember_group"
    const val fullscreenOnSelect = "fullscreen_on_select"
    const val bannerSeconds = "banner_seconds"
    const val playlistRefresh = "playlist_refresh_hours"
    const val epgRefresh = "epg_refresh_hours"
    const val showImportProgress = "show_import_progress"
    const val epgPast = "epg_past_hours"
    const val epgFuture = "epg_future_days"
    const val clock24 = "clock_24h"
    const val autoReconnect = "auto_reconnect"
    const val autoBackupChannel = "auto_backup_channel"
    const val hideStrayEntries = "hide_stray_entries"
    const val catchupCache = "phone_catchup_cache"
    const val channelSort = "channel_sort"
    const val groupDuplicateChannels = "group_duplicate_channels"
    const val guideFilterLanguage = "guide_filter_language"
    const val guideFilterIncludeUnknown = "guide_filter_include_unknown"
    const val guideFilterListings = "guide_filter_listings"
    const val solidHighlight = "solid_highlight"
    const val showInSearch = "show_in_search"
    const val guideSearchLive = "guide_search_live"
    const val guideSearchCatalog = "guide_search_catalog"
    const val guideSearchOnDemand = "guide_search_ondemand"
    const val vodSearchLive = "vod_search_live"
    const val vodSearchCatalog = "vod_search_catalog"
    const val vodSearchOnDemand = "vod_search_ondemand"
    const val showAllGroup = "show_all_group"
    const val resumeInPreview = "resume_in_preview"
    const val showGroupCounts = "show_group_counts"
    const val smallHeader = "small_header"
    const val aspectMode = "aspect_mode"
    const val sequentialNumbers = "sequential_numbers"
    const val overlayMode = "overlay_mode"
    const val startOnLiveTv = "start_on_live_tv"
    const val startPage = "start_page"
    const val openOn = "open_on"
    const val launcherCardShape = "launcher_card_shape"
    const val logoSourcesOff = "logo_sources_off"
    const val catchupPreferHls = "catchup_prefer_hls"
    const val phoneLogos = "phone_channel_logos"
    const val phoneNames = "phone_channel_names"
    const val phoneNumbers = "phone_channel_numbers"
    const val catchupShift = "catchup_shift_minutes"
    const val parentalPin = "parental_pin"
    const val lockAdultContent = "lock_adult_content"
    const val lockLogins = "lock_logins"
    /** The network folder (NAS / shared folder) set up on a TV for recordings, synced so the phone can watch them. */
    const val networkFolder = "network_folder"
    /**
     * This device's own network folder (JSON; "" = removed here), once one was saved here: kept
     * on this device only, so a phone reaching home through Tailscale and a TV on the home
     * network can each use their own address. Null: this device uses the synced one.
     */
    const val networkFolderOwn = "network_folder_own"
    const val showQualityBadges = "show_quality_badges"
    const val showFrameRate = "show_frame_rate"
    const val matchFrameRate = "match_frame_rate"
    const val frameRateMode = "frame_rate_mode"
    const val onDemandInSidebar = "on_demand_in_sidebar"
    const val onDemandEnabled = "on_demand_enabled"
    const val recordingsInSidebar = "recordings_in_sidebar"
    const val sideMenuOrder = "side_menu_order"
    const val sideMenuHidden = "side_menu_hidden"
    /** How the TV's menu looks (TV app only; the phone never writes these, they pass through untouched). */
    const val sideMenuLine = "side_menu_line"
    const val sideMenuFit = "side_menu_fit"
    const val calendarInMenu = "calendar_in_menu"
    const val calendarUpcomingRow = "calendar_upcoming_row"
    const val calendarNewEpisodeCards = "calendar_new_episode_cards"
    const val calendarHideSpoilers = "calendar_hide_spoilers"
    const val calendarCountry = "calendar_country"
    const val calendarSkipNewsTalk = "calendar_skip_news_talk"
    const val calendarView = "calendar_view"
    const val calendarOkAction = "calendar_ok_action"
    const val calendarHideWatched = "calendar_hide_watched"
    const val calendarSports = "calendar_sports"
    const val calendarFollows = "calendar_follows"
    const val calendarHiddenShows = "calendar_hidden_shows"
    const val calendarChannelPicks = "calendar_channel_picks"
    /** "Fix match" picks for recordings and On Demand titles (JSON object, same as the TV app). */
    const val titleMatchFixes = "title_match_fixes"
    /** Where you'd got to in each recording (JSON object, same as the TV app); see RecordingResume. */
    const val recordingWatched = "recording_watched"
    const val calendarPlans = "calendar_plans"
    const val onDemandInStreams = "on_demand_in_streams"
    const val onDemandStreamsPosition = "on_demand_streams_position"
    const val onDemandAutoPlay = "on_demand_auto_play"
    const val searchOrder = "search_order"
    const val searchPreview = "search_preview"
    const val onDemandAddonPosters = "on_demand_addon_posters"
    const val groupPlaylistHeadings = "group_playlist_headings"
    /** This device has had Group by Playlist turned on once (per device, never synced). */
    const val groupPlaylistTurnedOn = "group_playlist_turned_on_once"
    /** This device has shown the Multiview "how to use" tip once (per device, never synced). */
    const val multiviewHintShown = "multiview_hint_shown_once"
    /** This device has looked once for channels renamed before renames were followed (per device). */
    const val renamedChannelsChecked = "renamed_channels_checked"
    /** This device only: ids of playlists and guides removed here, not yet passed on by sync. */
    const val removedSources = "removed_sources"
    const val nameRemovals = "name_removals"
    const val cleanGroupNames = "clean_group_names"
    const val cleanVodGroupNames = "clean_vod_group_names"
    const val developerTools = "developer_tools"
    const val browseByChannelName = "browse_by_channel_name"
    const val showPlaylistInInfo = "show_playlist_in_info"
    const val showNowLine = "show_now_line"
    const val audioPassthrough = "audio_passthrough"
    const val showPosters = "show_posters"
    const val vodMergeDuplicates = "vod_merge_duplicates"
    const val vodHideNonEnglish = "vod_hide_non_english"
    const val backupGroupBy = "backup_group_by"
    const val backupSourceOrder = "backup_source_order"
    const val backupQualityOrder = "backup_quality_order"
    const val backupGroupOrder = "backup_group_order"
    const val vodDefaultSort = "vod_default_sort"
    const val onDemandPlayDirect = "on_demand_play_direct"
    const val onDemandArtworkSource = "phone_ondemand_artwork_source"
    val ARTWORK_SOURCES = setOf("TMDB", "ADDONS", "PROVIDER")
    const val recordingStorage = "phone_recording_storage"
    const val recordingSpaceRule = "recording_space_rule"
    const val recordingOptimization = "recording_optimization"
    const val showCommercialSkip = "phone_commercial_show_skip"
    const val autoSkipCommercials = "phone_commercial_auto_skip"
    const val detectCommercials = "phone_commercial_detect_new"
    const val recordingKeepDays = "phone_recording_keep_days"
    val RECORDING_RETENTION_DAYS = setOf(0, 3, 5, 7, 10, 14, 30)
    const val recordPre = "record_pre_minutes"
    const val recordPost = "record_post_minutes"
    const val recordSeriesKeep = "record_series_keep"
    const val vodSorts = "vod_sorts"
    const val vodTidy = "vod_tidy"
    const val vodTidyHidden = "vod_tidy_hidden"
    /** On Demand titles taken off Home's On Demand rows (their uids); they stay in On Demand. */
    const val vodHiddenHome = "vod_hidden_home"
    const val homeRowEnabled = "home_row_enabled"
    const val homeRowHiddenProfiles = "home_row_hidden_profiles"
    const val homeRowAboveContinueWatching = "home_row_above_cw"
    const val homeRowSource = "home_row_source"
    const val homeRowTitle = "home_row_title"
    const val homeRowSort = "home_row_sort"
    const val homeRowLimit = "home_row_limit"
    const val homeRowHidePlaceholders = "home_row_hide_placeholders"
    const val homeRowOpensGuide = "home_row_opens_guide"
    const val homeRowShowNext = "home_row_show_next"
    const val homeRowCompact = "home_row_compact"
    const val bufferSize = "buffer_size"
    const val adaptiveLiveBuffer = "adaptive_live_buffer"
    const val groupSort = "group_sort"
    const val timeshiftEnabled = "phone_timeshift_enabled"
    const val timeshiftMinutes = "phone_timeshift_minutes"
    const val rewindAlways = "phone_rewind_always"
    const val captionsByDefault = "captions_by_default"
    const val subtitleSizePercent = "subtitle_size_percent"
    const val subtitleVerticalOffsetPercent = "subtitle_vertical_offset_percent"
    const val clockMode = "clock_mode"
    const val playlistAccounts = "playlist_accounts"
    const val clockPosition = "clock_position"
    const val clockSize = "clock_size"
    const val clockOpacity = "clock_opacity"
    const val clockBackground = "clock_background"
    const val panelBackground = "panel_background"
    const val guideInfoBackground = "guide_info_background"
    const val guideBackdrop = "guide_backdrop"
    const val recentInPanel = "recent_in_panel"
    const val panelRow = "panel_row"
    const val channelSurf = "channel_surf"
    const val barHidden = "bar_hidden"
    const val guideInfoHidden = "guide_info_hidden"
    const val launcherRows = "launcher_rows"
    const val lockedGroups = "locked_groups"
    const val reminders = "reminders"
    /** Phone only (not a TV key): minutes before a show its reminder rings. */
    const val reminderLead = "reminder_lead_minutes"
    const val channelQuality = "channel_quality"
    const val channelAudio = "channel_audio"
    const val vodHiddenCategories = "vod_hidden_categories"
    const val vodGroupOrder = "vod_group_order"
    const val vodGroupNames = "vod_group_names"
    const val onDemandImports = "on_demand_imports"
    const val channelOrder = "channel_order"
    const val channelCopies = "channel_copies"

    const val hiddenChannels = "hidden_channels"
    const val hiddenGroups = "hidden_groups"
    /** Groups starred with "Add to favorite groups": listed first. Per profile, like the TV app. */
    const val favoriteGroups = "favorite_groups"
    // Favorites / your own groups arranged by hand while Name or Number sort is on.
    const val ownOrderLists = "own_order_lists"
    /** Playlists (their ids) a profile doesn't show ("Show on Profiles"); the playlists stay shared. */
    const val hiddenPlaylists = "hidden_playlists"
    const val favorites = "favorites"
    const val recent = "recent"
    const val lastChannel = "last_channel"
    const val previousChannel = "previous_channel"
    const val lastGroup = "last_group"
    const val channelNames = "channel_names"
    const val channelLogos = "channel_logos"
    const val channelNumbers = "channel_numbers"
    const val groupNames = "group_names"
    const val groupOrder = "group_order"
    const val customGroups = "custom_groups"
    const val epgOverrides = "epg_overrides"
    /** Channel key → PictureShape name, for channels set away from Auto. */
    const val pictureShapes = "picture_shapes"
    /** Sports: settings and channel fixes (shared by every profile), as JSON. */
    const val sports = "sports"
    /**
     * Sports on or off (Settings → Menu & Features), kept per profile like the other menu
     * choices. The shared Sports settings above still carry the first profile's choice, so
     * older versions and sync keep working; a profile with no copy here follows that one.
     */
    const val sportsInSidebar = "sports_in_sidebar"
    /** Sports: the teams, leagues and names you follow, and game reminders (per profile), as JSON. */
    const val sportsMine = "sports_mine"
    /** Home: the Live TV, Sports and On Demand rows added to Home (per profile), as JSON. Same as the TV app's. */
    const val homeRows = "home_live_rows"
    /** Home rows from a playlist's group show the playlist's name in their title. */
    const val homeRowPlaylistNames = "home_row_playlist_names"

    /** Separates the EPG source id from the channel id in a stored EPG assignment. */
    const val EPG_SEP = "\u0001"

    /** Per-device keys that sync never copies. */
    private val SYNC_EXCLUDED_BASE = setOf(
        "last_channel", "previous_channel", "last_group", "recent", "on_demand_imports",
        "channel_quality", "developer_tools", "recording_storage",
        "phone_channel_logos", "phone_channel_names", "phone_channel_numbers", adaptiveLiveBuffer, recordingOptimization
    )
    internal val PROFILE_SUFFIX = Regex("""_p\d+$""")

    /** These choices were previously unused on phones. New keys cannot inherit an old TV opt-in. */
    private val PHONE_ONLY_SETTINGS = setOf(networkFolderOwn, catchupCache, timeshiftEnabled, timeshiftMinutes, rewindAlways, recordingKeepDays, recordingStorage, "recording_storage", showCommercialSkip, autoSkipCommercials, detectCommercials)
    private fun nativeKey(key: String): String = key.replace(PROFILE_SUFFIX, "").substringBefore("_profile_")
        .removePrefix("mobile_setting_v1_layout_").removePrefix("mobile_setting_v1_")
        .removePrefix("tv_setting_v1_live_").removePrefix("tv_setting_v1_")
    fun isRecordingOptimizationKey(key: String): Boolean = nativeKey(key) == recordingOptimization
    fun isRecordingRetentionConsentKey(key: String): Boolean = nativeKey(key) == "recording_retention_confirmed_days"
    fun isDeviceLocalSettingKey(key: String): Boolean = nativeKey(key) in PHONE_ONLY_SETTINGS || isRecordingOptimizationKey(key) || isRecordingRetentionConsentKey(key)
    /** Also matches each profile's own copy ("recent_p2"). */
    val SYNC_EXCLUDED: Set<String> = object : AbstractSet<String>() {
        override val size get() = SYNC_EXCLUDED_BASE.size
        override fun iterator() = SYNC_EXCLUDED_BASE.iterator()
        override fun contains(element: String) = isDeviceLocalSettingKey(element) || element.replace(PROFILE_SUFFIX, "") in SYNC_EXCLUDED_BASE
    }

    fun seededKey(id: Int) = "profile_seeded_p$id"

    /** The menu choices were made per-profile later than the rest, so they have their own marker. */
    fun menuSeededKey(id: Int) = "profile_menu_seeded_p$id"

    /** Profiles kept matched ("1,3" per group, set up on the TV): each group shares one copy of its Live TV choices. */
    const val profileMatch = "profile_match_groups"
    val SEEDED = Regex("""^profile_seeded_p(\d+)$""")
}

// ---------- typed reads of a stored map ----------

internal fun Map<String, PrefValue>.bool(key: String): Boolean? = (this[key] as? PrefValue.Bool)?.value
internal fun Map<String, PrefValue>.int(key: String): Int? = (this[key] as? PrefValue.Int)?.value
internal fun Map<String, PrefValue>.long(key: String): Long? = (this[key] as? PrefValue.Long)?.value
internal fun Map<String, PrefValue>.str(key: String): String? = (this[key] as? PrefValue.Str)?.value
internal fun Map<String, PrefValue>.strSet(key: String): Set<String>? = (this[key] as? PrefValue.StringSet)?.value

internal operator fun MutableMap<String, PrefValue>.set(key: String, value: Boolean) { this[key] = PrefValue.Bool(value) }
internal operator fun MutableMap<String, PrefValue>.set(key: String, value: Int) { this[key] = PrefValue.Int(value) }
internal operator fun MutableMap<String, PrefValue>.set(key: String, value: Long) { this[key] = PrefValue.Long(value) }
internal operator fun MutableMap<String, PrefValue>.set(key: String, value: String) { this[key] = PrefValue.Str(value) }
internal operator fun MutableMap<String, PrefValue>.set(key: String, value: Set<String>) { this[key] = PrefValue.StringSet(value) }

// ---------- org.json-style lenient reads of kotlinx JSON ----------

internal val liveTvJson: Json = Json { ignoreUnknownKeys = true; isLenient = true }

internal fun JsonObject.optString(key: String, fallback: String = ""): String {
    val e = this[key] ?: return fallback
    return when (e) {
        is JsonNull -> fallback
        is JsonPrimitive -> e.content
        else -> e.toString()
    }
}

internal fun JsonObject.optBoolean(key: String, fallback: Boolean = false): Boolean {
    val p = this[key] as? JsonPrimitive ?: return fallback
    if (p is JsonNull) return fallback
    return when (p.content.lowercase()) {
        "true" -> true
        "false" -> false
        else -> fallback
    }
}

internal fun JsonObject.optLong(key: String, fallback: Long = 0L): Long {
    val p = this[key] as? JsonPrimitive ?: return fallback
    if (p is JsonNull) return fallback
    return p.content.toLongOrNull() ?: p.content.toDoubleOrNull()?.toLong() ?: fallback
}

internal fun JsonObject.optInt(key: String, fallback: Int = 0): Int {
    val p = this[key] as? JsonPrimitive ?: return fallback
    if (p is JsonNull) return fallback
    return p.content.toIntOrNull() ?: p.content.toDoubleOrNull()?.toInt() ?: fallback
}

internal fun JsonObject.optJSONObject(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.optJSONArray(key: String): JsonArray? = this[key] as? JsonArray

/** A JSON array element as a string, the way JSONArray.getString reads it. */
internal fun JsonElement.asString(): String = when (this) {
    is JsonNull -> ""
    is JsonPrimitive -> content
    else -> toString()
}

internal fun JsonArray.strings(): List<String> = map { it.asString() }

internal fun parseObject(raw: String): JsonObject = liveTvJson.parseToJsonElement(raw) as JsonObject
internal fun parseArray(raw: String): JsonArray = liveTvJson.parseToJsonElement(raw) as JsonArray


/**
 * The JSON shapes the TV app stores its lists and maps in, kept identical so a synced setup
 * decodes the same on both. org.json's lenient reads (a number where a string was expected, a
 * missing field) are matched by the opt* helpers below.
 */
internal object LiveTvCodec {
    // ---- playlists / guides

    fun decodePlaylists(raw: String?): List<PlaylistSource> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            parseArray(raw).mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                PlaylistSource(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    url = o.optString("url"),
                    enabled = o.optBoolean("enabled", true),
                    userAgent = o.optString("userAgent"),
                    fallbackUserAgent = o.optString("fallbackUserAgent"),
                    useEmbeddedEpg = o.optBoolean("useEmbeddedEpg", true),
                    xtreamServer = o.optString("xtreamServer"),
                    xtreamUsername = o.optString("xtreamUsername"),
                    xtreamPassword = o.optString("xtreamPassword"),
                    lastUpdatedMs = o.optLong("lastUpdatedMs"),
                    lastError = o.optString("lastError").ifBlank { null },
                    channelCount = o.optInt("channelCount"),
                    // Logins from before On Demand existed stay off until you switch them on.
                    importVod = o.optBoolean("importVod", false),
                    importLive = o.optBoolean("importLive", true),
                    streamFormat = o.optString("streamFormat").ifBlank { "auto" },
                    serverTimezone = o.optString("serverTimezone"),
                    catchupTimezone = o.optString("catchupTimezone"),
                    catchupNoHlsSince = o.optLong("catchupNoHlsSince", 0L),
                    catchupFormat = o.optString("catchupFormat"),
                    logoSource = o.optString("logoSource").ifBlank { "playlist" },
                    guideShiftMinutes = o.optInt("guideShiftMinutes"),
                    catchupShiftMinutes = o.optInt("catchupShiftMinutes"),
                    providerKind = o.optString("sourceType").ifBlank { o.optString("providerKind") }.ifBlank {
                        if ((o["stalkerConfig"] != null && o["stalkerConfig"] !is JsonNull) || (o["stalker"] != null && o["stalker"] !is JsonNull)) "stalker" else ""
                    },
                    stalker = ((o["stalkerConfig"] ?: o["stalker"]) as? JsonObject)?.let(StalkerConfig::fromJson),
                    guidesOff = o.optJSONArray("guidesOff")?.strings()?.toSet().orEmpty(),
                    linkServer = o.optString("linkServer"),
                    linkUsername = o.optString("linkUsername"),
                    linkPassword = o.optString("linkPassword"),
                    vodInPlaylist = o.optBoolean("vodInPlaylist", false),
                    vodSwitchSet = o.optBoolean("vodSwitchSet", false),
                    addonType = o.optString("addonType"),
                    addonCatalog = o.optString("addonCatalog"),
                    guideNameMatch = o.optBoolean("guideNameMatch", true)
                )
            }
        }.getOrDefault(emptyList())
    }

    fun encodePlaylists(list: List<PlaylistSource>): String = buildJsonArray {
        list.forEach { s ->
            add(buildJsonObject {
                put("id", s.id); put("name", s.name); put("url", s.url)
                put("enabled", s.enabled); put("userAgent", s.userAgent)
                put("fallbackUserAgent", s.fallbackUserAgent)
                put("useEmbeddedEpg", s.useEmbeddedEpg)
                put("xtreamServer", s.xtreamServer); put("xtreamUsername", s.xtreamUsername)
                put("xtreamPassword", s.xtreamPassword)
                if (s.guidesOff.isNotEmpty()) put("guidesOff", buildJsonArray { s.guidesOff.sorted().forEach { add(it) } })
                put("linkServer", s.linkServer); put("linkUsername", s.linkUsername)
                put("linkPassword", s.linkPassword); put("vodInPlaylist", s.vodInPlaylist)
                put("vodSwitchSet", s.vodSwitchSet)
                put("lastUpdatedMs", s.lastUpdatedMs); put("lastError", s.lastError ?: "")
                put("channelCount", s.channelCount)
                put("importVod", s.importVod)
                put("importLive", s.importLive)
                put("streamFormat", s.streamFormat)
                put("serverTimezone", s.serverTimezone)
                put("catchupTimezone", s.catchupTimezone)
                put("catchupNoHlsSince", s.catchupNoHlsSince)
                if (s.catchupFormat.isNotBlank()) put("catchupFormat", s.catchupFormat)
                put("logoSource", s.logoSource)
                put("guideShiftMinutes", s.guideShiftMinutes)
                put("catchupShiftMinutes", s.catchupShiftMinutes)
                if (s.isStalker || s.providerKind.isNotBlank()) put("sourceType", if (s.isStalker) "stalker" else s.providerKind)
                s.stalker?.let { put("stalkerConfig", it.toJson()) }
                if (s.addonCatalog.isNotBlank()) { put("addonType", s.addonType); put("addonCatalog", s.addonCatalog) }
                if (!s.guideNameMatch) put("guideNameMatch", false)
            })
        }
    }.toString()

    fun decodeEpgs(raw: String?): List<EpgSource> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            parseArray(raw).map { e ->
                val o = e as JsonObject
                EpgSource(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    url = o.optString("url"),
                    enabled = o.optBoolean("enabled", true),
                    lastUpdatedMs = o.optLong("lastUpdatedMs"),
                    lastError = o.optString("lastError").ifBlank { null },
                    programCount = o.optInt("programCount"),
                    shiftMinutes = o.optInt("shiftMinutes"),
                    userAgent = o.optString("userAgent"),
                    fallbackUserAgent = o.optString("fallbackUserAgent")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun encodeEpgs(list: List<EpgSource>): String = buildJsonArray {
        list.forEach { s ->
            add(buildJsonObject {
                put("id", s.id); put("name", s.name); put("url", s.url)
                put("enabled", s.enabled); put("lastUpdatedMs", s.lastUpdatedMs)
                put("lastError", s.lastError ?: ""); put("programCount", s.programCount)
                put("shiftMinutes", s.shiftMinutes)
                put("userAgent", s.userAgent); put("fallbackUserAgent", s.fallbackUserAgent)
            })
        }
    }.toString()

    // ---- lists and maps

    fun decodeStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { parseArray(raw).strings() }.getOrDefault(emptyList())
    }

    fun encodeStringList(list: List<String>): String = buildJsonArray { list.forEach { add(it) } }.toString()

    fun decodeListMap(raw: String?): Map<String, List<String>> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val o = parseObject(raw)
            o.keys.associateWith { k -> (o[k] as? JsonArray)?.strings() ?: emptyList() }
        }.getOrDefault(emptyMap())
    }

    fun encodeListMap(map: Map<String, List<String>>): String = buildJsonObject {
        map.forEach { (k, v) -> put(k, buildJsonArray { v.forEach { add(it) } }) }
    }.toString()

    fun decodeStringMap(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val o = parseObject(raw)
            o.keys.associateWith { o.optString(it) }
        }.getOrDefault(emptyMap())
    }

    fun encodeStringMap(map: Map<String, String>): String = buildJsonObject {
        map.forEach { (k, v) -> put(k, v) }
    }.toString()

    fun decodeCustomGroups(raw: String?): List<CustomGroup> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            parseArray(raw).map { e ->
                val o = e as JsonObject
                CustomGroup(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    channelKeys = o.optJSONArray("keys")?.strings() ?: emptyList()
                )
            }
        }.getOrDefault(emptyList())
    }

    fun encodeCustomGroups(list: List<CustomGroup>): String = buildJsonArray {
        list.forEach { g ->
            add(buildJsonObject {
                put("id", g.id); put("name", g.name)
                put("keys", buildJsonArray { g.channelKeys.forEach { add(it) } })
            })
        }
    }.toString()

    fun decodeReminders(raw: String?): List<Reminder> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            parseArray(raw).map { e ->
                val o = e as JsonObject
                Reminder(o.optString("k"), o.optString("c"), o.optString("t"), o.optLong("s"))
            }
        }.getOrDefault(emptyList())
    }

    fun encodeReminders(list: List<Reminder>): String = buildJsonArray {
        list.forEach {
            add(buildJsonObject { put("k", it.channelKey); put("c", it.channelName); put("t", it.title); put("s", it.startMs) })
        }
    }.toString()

    fun decodeAccounts(raw: String?): Map<String, PlaylistAccount> {
        val out = HashMap<String, PlaylistAccount>()
        if (raw.isNullOrBlank()) return out
        runCatching {
            val o = parseObject(raw)
            o.keys.forEach { id ->
                val a = o.optJSONObject(id) ?: return@forEach
                out[id] = PlaylistAccount(
                    expiresAtMs = a.optLong("exp"),
                    status = a.optString("status"),
                    maxConnections = a.optInt("max"),
                    activeConnections = a.optInt("active"),
                    checkedAtMs = a.optLong("checked")
                )
            }
        }
        return out
    }

    fun encodeAccounts(map: Map<String, PlaylistAccount>): String = buildJsonObject {
        map.forEach { (id, a) ->
            put(id, buildJsonObject {
                put("exp", a.expiresAtMs); put("status", a.status)
                put("max", a.maxConnections); put("active", a.activeConnections); put("checked", a.checkedAtMs)
            })
        }
    }.toString()
}

/**
 * Live TV's stored data: playlists, guides, settings and what you've done with channels, held
 * in memory and persisted through lambdas the platform installs (see [installPersistence]), the
 * way [com.nuvio.app.features.autosync.AutoSyncPreferencesRepository] does.
 *
 * Two maps, like the TV app's two DataStores: the main one (synced between devices) and a
 * per-device one for small, often-written, this-device-only data (quality badges, account
 * details, On Demand import times, sources removed here).
 *
 * Open so a test can work on a store of its own; the app uses [LiveTvPreferences].
 */
internal open class LiveTvPreferencesStore {
    internal open val usesPlatformVpnBackup: Boolean get() = false
    internal var readPlatformSettings: () -> Map<String, PrefValue> = { emptyMap() }
    internal var restorePlatformSettings: (Map<String, PrefValue>) -> Unit = {}
    internal var ownsPlatformSetting: (String) -> Boolean = { false }
    private val platformChanges = MutableStateFlow(0L)
    fun platformSettingsChanged() = platformChanges.update { it + 1 }

    private val lock = SynchronizedObject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _data = MutableStateFlow<Map<String, PrefValue>>(emptyMap())
    private val _device = MutableStateFlow<Map<String, PrefValue>>(emptyMap())
    private val _profile = MutableStateFlow(1)
    private val _profileGeneration = MutableStateFlow(0L)
    internal val activeProfileGeneration: Long get() = _profileGeneration.value
    internal val activeProfileGenerationFlow: StateFlow<Long> = _profileGeneration.asStateFlow()

    /** Everything in the main store, by key (for sync and tests). */
    val rawData: StateFlow<Map<String, PrefValue>> = _data.asStateFlow()

    /** The per-device store. */
    val rawDevice: StateFlow<Map<String, PrefValue>> = _device.asStateFlow()

    private var savePersisted: ((Map<String, PrefValue>) -> Unit)? = null
    private var saveDevicePersisted: ((Map<String, PrefValue>) -> Unit)? = null
    private var saveAcknowledged: ((Map<String, PrefValue>, () -> Boolean) -> Boolean)? = null

    /**
     * Installs how the two maps are loaded and saved. Loading happens right away (the stored
     * data isn't profile-dependent); every edit afterwards hands the whole map to [save].
     */
    fun installPersistence(
        load: () -> Map<String, PrefValue>?,
        save: (Map<String, PrefValue>) -> Unit,
        loadDevice: () -> Map<String, PrefValue>? = { null },
        saveDevice: (Map<String, PrefValue>) -> Unit = {},
        saveAcknowledged: ((Map<String, PrefValue>, () -> Boolean) -> Boolean)? = null,
    ) {
        synchronized(lock) {
            savePersisted = save
            saveDevicePersisted = saveDevice
            this.saveAcknowledged = saveAcknowledged
            _data.value = load()?.toMap() ?: emptyMap()
            _device.value = loadDevice()?.toMap() ?: emptyMap()
        }
        // Preserve the network destination already used by an older phone installation.
        // Only local disk loading can do this: a shared folder alone or a restored TV drive
        // choice cannot opt the phone into a new destination.
        edit { p ->
            if (!p.containsKey(LiveTvKeys.recordingStorage) && p.str("recording_storage") == RecordingStorageSelection.NETWORK &&
                NetworkFolderConfig.fromJson(p.str(LiveTvKeys.networkFolderOwn)) != null
            ) p[LiveTvKeys.recordingStorage] = RecordingStorageSelection.NETWORK
        }
        val migratedLayout = "mobile_setup_layout_migrated"
        if (_device.value.bool(migratedLayout) != true) {
            editImported { p -> rememberChangedLayout(p, emptyMap(), migrating = true) }
            editDevice { it[migratedLayout] = true }
        }
        // A profile chosen before the saved data was loaded gets its first-time copy now.
        runCatching { seedProfile(_profile.value) }
        runCatching { turnOnPlaylistGroupsOnce() }
        runCatching { moveTimeShiftsToSources() }
        // Once, after updating: forget the "HLS doesn't work here" learned before (one failed
        // replay was enough, and it never wore off), so stuck devices get HLS back.
        runCatching {
            val relearn = "catchup_hls_relearn_1"
            if (_device.value.bool(relearn) != true) {
                forgetLearnedCatchupHls(null)
                editDevice { it[relearn] = true }
            }
        }
    }

    /**
     * The old Guide Time Shift and Catch-Up Time Shift (one value for everything, set on the TV
     * app) moved onto each playlist and guide source, which now have their own, as the TV app
     * does. A source that already has its own shift keeps it. Then the old values go back to 0,
     * so nothing is moved twice. Runs on loading and after a setup is synced or restored.
     */
    fun moveTimeShiftsToSources(): Boolean {
        var moved = false
        edit { p -> moved = moveTimeShifts(p) }
        return moved
    }

    internal fun moveTimeShifts(p: MutableMap<String, PrefValue>): Boolean {
        val guide = p.int(LiveTvKeys.epgOffset) ?: 0
        val catchup = p.int(LiveTvKeys.catchupShift) ?: 0
        if (guide == 0 && catchup == 0) return false
        val playlists = LiveTvCodec.decodePlaylists(p.str(LiveTvKeys.playlists))
        if (playlists.isNotEmpty()) {
            p[LiveTvKeys.playlists] = LiveTvCodec.encodePlaylists(playlists.map {
                it.copy(
                    guideShiftMinutes = if (it.guideShiftMinutes == 0) guide else it.guideShiftMinutes,
                    catchupShiftMinutes = if (it.catchupShiftMinutes == 0) catchup else it.catchupShiftMinutes,
                )
            })
        }
        val epgs = LiveTvCodec.decodeEpgs(p.str(LiveTvKeys.epgs))
        if (epgs.isNotEmpty() && guide != 0) {
            p[LiveTvKeys.epgs] = LiveTvCodec.encodeEpgs(epgs.map { if (it.shiftMinutes == 0) it.copy(shiftMinutes = guide) else it })
        }
        p[LiveTvKeys.epgOffset] = 0
        p[LiveTvKeys.catchupShift] = 0
        return true
    }

    /** Which Nuvio profile's favorites, recents and so on are in use (see [onProfileChanged]). */
    val activeProfile: StateFlow<Int> = _profile.asStateFlow()

    // ---------- Nuvio profiles ----------
    // Favorites, recents, hidden and arranged groups/channels, reminders and On Demand's hidden
    // categories and order are kept per Nuvio profile. Playlists, guides, settings, renames,
    // channel numbers, EPG choices and parental locks stay shared by every profile.
    // The first profile uses the original keys (so nothing moves for it); the others use the same
    // names with "_p<id>" on the end, the same way the TV app does.

    private val currentProfile: Int get() = _profile.value

    private val personalStringKeys: List<String> = listOf(
        LiveTvKeys.favorites, LiveTvKeys.recent, LiveTvKeys.lastChannel, LiveTvKeys.previousChannel, LiveTvKeys.lastGroup,
        LiveTvKeys.groupOrder, LiveTvKeys.customGroups, LiveTvKeys.channelOrder, LiveTvKeys.channelCopies, LiveTvKeys.reminders,
        LiveTvKeys.vodGroupOrder, LiveTvKeys.vodSorts, LiveTvKeys.vodTidy, LiveTvKeys.sportsMine, LiveTvKeys.homeRows
    )
    private val personalSetKeys: List<String> = listOf(
        LiveTvKeys.hiddenChannels, LiveTvKeys.hiddenGroups, LiveTvKeys.vodHiddenCategories,
        LiveTvKeys.favoriteGroups, LiveTvKeys.ownOrderLists, LiveTvKeys.hiddenPlaylists, LiveTvKeys.vodTidyHidden, LiveTvKeys.vodHiddenHome
    )

    /**
     * The Menu & Features choices (Settings → Menu & Features), kept per profile: which pages are
     * on, their order, the page the app opens on, and how the menu looks. The first profile keeps
     * the original keys; the others use "<key>_p<id>". Sports on/off is [LiveTvKeys.sportsInSidebar].
     * How the TV's menu looks ([LiveTvKeys.sideMenuLine], [LiveTvKeys.sideMenuFit]) is not a phone
     * setting; those keys are listed so each profile's copy is seeded and matched like the TV app's,
     * and they pass through the phone untouched.
     */
    private val menuBoolKeys: List<String> = listOf(
        LiveTvKeys.showInSidebar, LiveTvKeys.onDemandEnabled, LiveTvKeys.onDemandInSidebar, LiveTvKeys.recordingsInSidebar,
        LiveTvKeys.calendarInMenu, LiveTvKeys.sideMenuLine, LiveTvKeys.sideMenuFit
    )
    private val menuStringKeys: List<String> = listOf(
        LiveTvKeys.sideMenuOrder, LiveTvKeys.openOn, LiveTvKeys.sideMenuHidden
    )

    /**
     * Where profile [id] keeps [key]. Profiles matched on the TV keep their matched choices in
     * their group's one shared copy (under the group's lowest profile), the same as the TV app;
     * history and reminders stay each profile's own.
     */
    private fun my(key: String, id: Int = currentProfile, g: MatchGroups = groupsOf(_data.value)): String =
        SharingLiveRouting.key(key,id,own(key,if(key in matchedKeys) g.owner(id) else id))

    /** Profile [id]'s own copy of [key]. */
    private fun own(key: String, id: Int): String = if (id <= 1) key else "${key}_p$id"

    /** The choices matched profiles share (the same list as the TV app). */
    private val matchedKeys: Set<String> = setOf(
        LiveTvKeys.favorites, LiveTvKeys.groupOrder, LiveTvKeys.customGroups, LiveTvKeys.channelOrder,
        LiveTvKeys.channelCopies, LiveTvKeys.vodGroupOrder, LiveTvKeys.vodSorts, LiveTvKeys.vodTidy, LiveTvKeys.vodTidyHidden, LiveTvKeys.vodHiddenHome, LiveTvKeys.sportsMine, LiveTvKeys.homeRows,
        LiveTvKeys.hiddenChannels, LiveTvKeys.hiddenGroups, LiveTvKeys.vodHiddenCategories,
        LiveTvKeys.favoriteGroups, LiveTvKeys.ownOrderLists, LiveTvKeys.hiddenPlaylists,
        LiveTvKeys.calendarFollows, LiveTvKeys.calendarHiddenShows
    ) + menuBoolKeys + menuStringKeys + LiveTvKeys.sportsInSidebar

    /** Groups of matched profiles. A profile in no group is its own owner. */
    private class MatchGroups(val groups: List<Set<Int>>) {
        fun groupOf(id: Int): Set<Int>? = groups.firstOrNull { id in it }
        fun owner(id: Int): Int = groupOf(id)?.minOrNull() ?: id
    }

    private val noMatches = MatchGroups(emptyList())
    private var matchMemoRaw: Set<String>? = null
    private var matchMemo: MatchGroups = noMatches
    private val matchLock = SynchronizedObject()

    private fun groupsOf(p: Map<String, PrefValue>): MatchGroups {
        val raw = p.strSet(LiveTvKeys.profileMatch)
        synchronized(matchLock) {
            if (raw == matchMemoRaw) return matchMemo
            val g = if (raw.isNullOrEmpty()) noMatches else MatchGroups(
                raw.mapNotNull { e -> e.split(',').mapNotNull { it.trim().toIntOrNull() }.toSet().takeIf { it.size >= 2 } }
            )
            matchMemoRaw = raw
            matchMemo = g
            return g
        }
    }

    private fun encodeMatch(groups: List<Set<Int>>): Set<String> =
        groups.filter { it.size >= 2 }.map { g -> g.sorted().joinToString(",") }.toSet()

    /**
     * The stored data as profile [id] sees it: its own copies of the personal keys put in place
     * of the first profile's. A profile that hasn't been set up yet sees the first profile's.
     */
    private fun profileView(original: Map<String, PrefValue>, id: Int): Map<String, PrefValue> {
        val p = sharingProject(original,id)
        if (id <= 1) return p
        val g = groupsOf(p)
        val seeded = p.bool(LiveTvKeys.seededKey(id)) == true || g.groupOf(id) != null
        val m = p.toMutableMap()
        (personalStringKeys + personalSetKeys).forEach { k ->
            val own = p[my(k, id, g)]
            if (own != null) m[k] = own else if (seeded) m.remove(k)
        }
        return m
    }

    /**
     * The Menu & Features choices are per Nuvio profile. The first profile keeps the original keys.
     * A profile that hasn't made its own choice yet sees the first profile's, so nothing changes
     * for people who already set their menu up. Matched profiles share their group's one copy.
     */
    private fun withMyMenu(p: Map<String, PrefValue>, id: Int): Map<String, PrefValue> {
        val g = groupsOf(p)
        var m: MutableMap<String, PrefValue>? = null
        fun mut(): MutableMap<String, PrefValue> = m ?: p.toMutableMap().also { m = it }
        menuBoolKeys.forEach { k -> p[my(k, id, g)]?.let { mut()[k] = it } }
        menuStringKeys.forEach { k -> p[my(k, id, g)]?.let { mut()[k] = it } }
        return m ?: p
    }

    /** Sports on/off as the shared Sports settings say (the first profile's choice; on when never set). */
    private fun sportsFlagFromJson(raw: String?): Boolean =
        runCatching { parseObject(raw ?: "{}").optBoolean("showInSidebar", true) }.getOrDefault(true)

    /** The shared Sports settings with their on/off set to [on] (everything else untouched). */
    private fun withSportsFlag(raw: String?, on: Boolean): String =
        runCatching { JsonObject(parseObject(raw ?: "{}") + ("showInSidebar" to JsonPrimitive(on))).toString() }.getOrDefault(raw ?: "{}")

    /** Sports on/off for profile [id]: its own copy when it has one, else the shared choice. */
    private fun sportsFlagFor(p: Map<String, PrefValue>, id: Int): Boolean =
        p.bool(my(LiveTvKeys.sportsInSidebar, id, groupsOf(p))) ?: sportsFlagFromJson(p.str(LiveTvKeys.sports))

    /**
     * The first time a profile uses Live TV, it starts with a copy of the first profile's
     * favorites, hidden groups and so on; from then on each profile changes only its own.
     */
    private fun seedProfile(id: Int) {
        if (id <= 1) return
        edit { p ->
            if (groupsOf(p).groupOf(id) != null) return@edit
            if (p.bool(LiveTvKeys.seededKey(id)) != true) {
                (personalStringKeys + personalSetKeys).forEach { k -> if (p[my(k, id)] == null) p[k]?.let { p[my(k, id)] = it } }
                p[LiveTvKeys.seededKey(id)] = true
            }
            // Menu & Features choices became per-profile later: profiles set up before that still
            // start from today's shared menu, so nobody's menu changes on update.
            if (p.bool(LiveTvKeys.menuSeededKey(id)) != true) {
                menuBoolKeys.forEach { k -> if (p[own(k, id)] == null) p[k]?.let { p[own(k, id)] = it } }
                menuStringKeys.forEach { k -> if (p[own(k, id)] == null) p[k]?.let { p[own(k, id)] = it } }
                if (p[own(LiveTvKeys.sportsInSidebar, id)] == null) p[own(LiveTvKeys.sportsInSidebar, id)] = sportsFlagFromJson(p.str(LiveTvKeys.sports))
                p[LiveTvKeys.menuSeededKey(id)] = true
            }
        }
    }

    /** Tells the store which Nuvio profile is active now (the first profile is 1). */
    fun onProfileChanged(id: Int) = synchronized(lock) {
        if (_profile.value == id) return@synchronized
        runCatching { seedProfile(id) }
        _profileGeneration.value += 1
        _profile.value = id
    }

    /** What "Copy Settings" carries from one profile to another (history and reminders stay). */
    private val copiedStringKeys: List<String> = listOf(
        LiveTvKeys.favorites, LiveTvKeys.groupOrder, LiveTvKeys.customGroups, LiveTvKeys.channelOrder,
        LiveTvKeys.channelCopies, LiveTvKeys.vodGroupOrder, LiveTvKeys.vodSorts, LiveTvKeys.vodTidy,
        LiveTvKeys.sportsMine, LiveTvKeys.homeRows
    )
    private val copiedCalendarKeys: List<String> = listOf(
        LiveTvKeys.calendarFollows, LiveTvKeys.calendarHiddenShows
    )

    /**
     * Writes profile [from]'s Live TV choices (as [before] shows them to it) into profile [to]'s own
     * copy: favorites, custom groups, group and channel order, hidden groups and channels, On
     * Demand's order and hidden categories, Sports follows, Calendar shows and menu pages.
     */
    private fun writeChoices(p: MutableMap<String, PrefValue>, before: Map<String, PrefValue>, from: Int, to: Int) {
        val src = profileView(before, from)
        copiedStringKeys.forEach { k ->
            val v = src[k]
            if (v != null) p[own(k, to)] = v else p.remove(own(k, to))
        }
        personalSetKeys.forEach { k ->
            val v = src[k]
            if (v != null) p[own(k, to)] = v else p.remove(own(k, to))
        }
        copiedCalendarKeys.forEach { k ->
            val v = mineOrShared(before, k, from)
            if (v.isNotEmpty()) p[own(k, to)] = v else p.remove(own(k, to))
        }
        // The whole Menu & Features setup goes too: which pages are on, their order, the page
        // the app opens on, how the menu looks, and Sports on/off.
        val menuSrc = readSettings(withMyMenu(before, from))
        p[own(LiveTvKeys.showInSidebar, to)] = menuSrc.showInSidebar
        p[own(LiveTvKeys.onDemandEnabled, to)] = menuSrc.onDemandEnabled
        p[own(LiveTvKeys.onDemandInSidebar, to)] = menuSrc.onDemandInSidebar
        p[own(LiveTvKeys.recordingsInSidebar, to)] = menuSrc.recordingsInSidebar
        p[own(LiveTvKeys.calendarInMenu, to)] = menuSrc.calendarInMenu
        p[own(LiveTvKeys.sideMenuOrder, to)] = menuSrc.sideMenuOrder
        p[own(LiveTvKeys.openOn, to)] = menuSrc.openOn
        p[own(LiveTvKeys.sideMenuHidden, to)] = menuSrc.sideMenuHidden
        // How the TV's menu looks is not a phone setting, so there is no phone value to read:
        // the source's stored choice (or the first profile's, when it never chose) goes as-is.
        val g = groupsOf(before)
        listOf(LiveTvKeys.sideMenuLine, LiveTvKeys.sideMenuFit).forEach { k ->
            val v = before[my(k, from, g)] ?: before[k]
            if (v != null) p[own(k, to)] = v else p.remove(own(k, to))
        }
        p[own(LiveTvKeys.sportsInSidebar, to)] = sportsFlagFor(before, from)
        if (to > 1) {
            p[LiveTvKeys.seededKey(to)] = true
            p[LiveTvKeys.menuSeededKey(to)] = true
        }
    }

    /** The Live TV home row shows for each of [targets] exactly when it shows for [sourceId]. */
    private fun followHomeRow(p: MutableMap<String, PrefValue>, sourceId: Int, targets: Set<Int>) {
        // The same fallback readSettings uses: before per-profile choices existed, turning the
        // row off was done from the main profile, so it stays off there only.
        val rowHidden = p.strSet(LiveTvKeys.homeRowHiddenProfiles)
            ?: if (p.bool(LiveTvKeys.homeRowEnabled) == false) setOf("1") else emptySet()
        val names = targets.map { it.toString() }.toSet()
        p[LiveTvKeys.homeRowHiddenProfiles] =
            if (sourceId.toString() in rowHidden) rowHidden + names else rowHidden - names
    }

    /**
     * Profile [targetId] gets profile [sourceId]'s Live TV choices and home row, once. Watch history
     * and reminders are kept. Playlists, guides and settings are already shared by every profile.
     * A matched target changes its whole group's shared copy.
     */
    fun copyProfileChoices(sourceId: Int, targetId: Int) {
        if (sourceId == targetId) return
        edit { p ->
            val before = p.toMap()
            val g = groupsOf(before)
            if (g.owner(sourceId) == g.owner(targetId)) return@edit
            writeChoices(p, before, sourceId, g.owner(targetId))
            followHomeRow(p, sourceId, g.groupOf(targetId) ?: setOf(targetId))
        }
    }

    /** Groups of profiles kept matched (each set has two or more profiles). */
    val profileMatchGroups: Flow<List<Set<Int>>> = _data
        .map { groupsOf(it).groups }
        .distinctUntilChanged()

    /**
     * [targetId] takes [sourceId]'s Live TV choices and stays matched with it (and with anyone
     * either was already matched with) from now on. The group keeps one copy of its choices;
     * the other members' old copies are removed. History and reminders stay each profile's own.
     */
    fun matchProfiles(sourceId: Int, targetId: Int) {
        if (sourceId == targetId) return
        edit { p ->
            val before = p.toMap()
            val g = groupsOf(before)
            val a = g.groupOf(sourceId) ?: setOf(sourceId)
            val b = g.groupOf(targetId) ?: setOf(targetId)
            val merged = a + b
            val owner = merged.min()
            writeChoices(p, before, sourceId, owner)
            (merged - owner).forEach { m ->
                (copiedStringKeys + copiedCalendarKeys + menuStringKeys).forEach { k -> p.remove(own(k, m)) }
                personalSetKeys.forEach { k -> p.remove(own(k, m)) }
                (menuBoolKeys + LiveTvKeys.sportsInSidebar).forEach { k -> p.remove(own(k, m)) }
                if (m > 1) {
                    p[LiveTvKeys.seededKey(m)] = true
                    p[LiveTvKeys.menuSeededKey(m)] = true
                }
            }
            followHomeRow(p, sourceId, merged)
            p[LiveTvKeys.profileMatch] = encodeMatch(g.groups.filterNot { it == a || it == b } + listOf(merged))
        }
    }

    /**
     * Profile [id] stops matching. With [keepCopy] it keeps a copy of the group's current choices
     * (nothing is lost); a deleted profile doesn't. The rest of the group stays matched.
     */
    fun stopMatching(id: Int, keepCopy: Boolean = true) {
        edit { p ->
            val before = p.toMap()
            val g = groupsOf(before)
            val group = g.groupOf(id) ?: return@edit
            val owner = group.min()
            val rest = group - id
            if (rest.isNotEmpty()) {
                val newOwner = rest.min()
                if (newOwner != owner) writeChoices(p, before, owner, newOwner)
            }
            if (keepCopy && id != owner) writeChoices(p, before, owner, id)
            p[LiveTvKeys.profileMatch] = encodeMatch(g.groups.filterNot { it == group } + listOf(rest))
        }
        // Not keeping a copy means the profile itself is going away: take its own copies out too.
        if (!keepCopy) forgetProfile(id)
    }

    /** Takes out everything kept for profile [id] alone (its own copies and set-up markers). */
    fun forgetProfile(id: Int) {
        if (id <= 1) return
        editImported { p ->
            p.keys.filter {it.endsWith("_p$id") || it.startsWith(SharingTransfer.PREFIX+"mobile_p$id/")}.forEach(p::remove)
            personalStringKeys.forEach { p.remove(own(it, id)) }
            personalSetKeys.forEach { p.remove(own(it, id)) }
            copiedCalendarKeys.forEach { p.remove(own(it, id)) }
            menuStringKeys.forEach { p.remove(own(it, id)) }
            menuBoolKeys.forEach { p.remove(own(it, id)) }
            p.remove(own(LiveTvKeys.sportsInSidebar, id))
            p.remove(LiveTvKeys.seededKey(id))
            p.remove(LiveTvKeys.menuSeededKey(id))
        }
        // The phone keeps no start-page cache per profile (the TV app clears its own in
        // forgetProfile), so there is nothing else to take out here.
    }

    /**
     * Group by Playlist, switched on once for everyone (people with several playlists kept asking
     * where it was): the first time this version starts on a device. Turned off after that, it
     * stays off: this device remembers it's been done (kept per device, not synced).
     */
    private fun turnOnPlaylistGroupsOnce() {
        if (_device.value.bool(LiveTvKeys.groupPlaylistTurnedOn) == true) return
        editImported { it[LiveTvKeys.groupPlaylistHeadings] = true }
        editDevice { it[LiveTvKeys.groupPlaylistTurnedOn] = true }
    }

    private fun sharingEncoded(p: Map<String,PrefValue>,keys:Set<String>?=null): Map<String,kotlinx.serialization.json.JsonElement> = p.mapNotNull { (k,v) ->
        if(keys!=null && k !in keys) return@mapNotNull null
        val raw: Any = when(v) { is PrefValue.Bool -> v.value; is PrefValue.Int -> v.value; is PrefValue.Long -> v.value; is PrefValue.Str -> v.value; is PrefValue.StringSet -> v.value; else -> return@mapNotNull null }
        k to SharingValue.encode(raw)
    }.toMap()
    private fun sharingDecoded(e: kotlinx.serialization.json.JsonElement): PrefValue? {
        val o=e as? JsonObject ?: return null; val v=o["v"] ?: return null
        return when(o["t"]?.jsonPrimitive?.content) {
            "b" -> PrefValue.Bool(v.jsonPrimitive.boolean)
            "i" -> PrefValue.Int(v.jsonPrimitive.int)
            "l" -> PrefValue.Long(v.jsonPrimitive.long)
            "str" -> PrefValue.Str(v.jsonPrimitive.content)
            "s" -> PrefValue.StringSet(v.jsonArray.map { it.jsonPrimitive.content }.toSet())
            else -> null
        }
    }
    private fun sharingProject(raw: Map<String,PrefValue>,id: Int): Map<String,PrefValue> {
        if(SharingPolicy.current.allProfiles.isEmpty() && SharingPolicy.current.individual.isEmpty()) return raw
        val keys=SharingLiveRouting.keys(id)
        if(keys.isEmpty()) return raw
        val out=raw.toMutableMap(); val encoded=sharingEncoded(raw,keys)
        val projected=SharingLiveMap.project(encoded,id)
        for(key in encoded.keys + projected.keys) { val v=projected[key]?.let(::sharingDecoded); if(v==null) out.remove(key) else out[key]=v }
        return out
    }
    internal fun sharingRead(profile: Int,fields: List<SharingField>): Map<String,kotlinx.serialization.json.JsonElement> {
        if(fields.isEmpty()) return emptyMap()
        val visible=sharingEncoded(withMyMenu(profileView(_data.value,profile),profile),fields.mapTo(HashSet()) {it.key})
        return fields.groupBy {it.key}.flatMap { (key,group) -> SharingSnapshot.readMany(visible[key],group).entries.map {it.toPair()} }.toMap()
    }
    internal fun sharingWrite(profile: Int,fields: List<SharingField>,values: Map<String,kotlinx.serialization.json.JsonElement>,guard:()->Unit={},shared:Boolean=false) = editImported { p ->
        guard()
        for((key,group) in fields.groupBy { it.key }) {
            val at=SharingLiveRouting.slot(key,profile,if(shared) SharingScope.ALL_PROFILES else SharingScope.THIS_PROFILE)
            val old=sharingEncoded(p)[at]
            val next=SharingSnapshot.patch(old,group,values)?.let(::sharingDecoded)
            if(next==null) p.remove(at) else p[at]=next
        }
    }

    // ---------- editing ----------

    /** Changes the main store atomically and saves it. */
    fun edit(block: (MutableMap<String, PrefValue>) -> Unit) {
        if (!SharingCatalog.byOwner["live"].orEmpty().any { it.defaultAllProfiles && SharingPolicy.current.isExplicit(it,currentProfile) }) {
            editImported { updated -> block(updated); rememberChangedLayout(updated,_data.value) }
            return
        }
        editImported { updated ->
            val raw = updated.toMap()
            val keys=SharingLiveRouting.keys(currentProfile)
            val visible=sharingProject(raw,currentProfile)
            val edited=visible.toMutableMap()
            block(edited)
            val routed=SharingLiveMap.route(sharingEncoded(raw,keys),sharingEncoded(visible,keys),sharingEncoded(edited,keys),currentProfile)
            updated.clear();updated.putAll(edited)
            for(key in keys) {
                val value=routed[key]?.let(::sharingDecoded)
                if(value==null) updated.remove(key) else updated[key]=value
            }
            rememberChangedLayout(updated, raw)
        }
    }

    // Raw layout keys in older backups also belong to the TV. Only changes made here, or
    // an explicit mobile alias from another phone, may establish a mobile layout preference.
    private fun rememberChangedLayout(updated: MutableMap<String, PrefValue>, old: Map<String, PrefValue>, migrating: Boolean = false) {
        val aliases = mutableMapOf<String, PrefValue>()
        for ((key, value) in updated) {
            if (old[key] == value || !MobileSetupSettings.isLocalLayout(key, settingDefaults)) continue
            if ((old[key] ?: settingDefaults[key.replace(LiveTvKeys.PROFILE_SUFFIX, "")]) == value) continue
            if (migrating && key == LiveTvKeys.groupPlaylistHeadings && value == PrefValue.Bool(true)) continue
            aliases[MobileSetupSettings.LAYOUT + key] = value
        }
        updated.putAll(aliases)
    }

    internal fun editImported(block: (MutableMap<String, PrefValue>) -> Unit) {
        synchronized(lock) {
            val m = _data.value.toMutableMap()
            block(m)
            // An unrelated edit or an older backup must not erase an unreadable opaque secret.
            _data.value.forEach { (key, value) ->
                if (value is PrefValue.UnavailableBackupSecret && key !in m) m[key] = value
            }
            if (m != _data.value) {
                // A failed protected backup write must leave the last saved setup exportable.
                savePersisted?.invoke(m)
                _data.value = m
            }
        }
    }

    /** Changes the per-device store atomically and saves it. */
    fun editDevice(block: (MutableMap<String, PrefValue>) -> Unit) {
        val saved: Map<String, PrefValue>? = synchronized(lock) {
            val m = _device.value.toMutableMap()
            block(m)
            if (m == _device.value) null else { _device.value = m; m }
        }
        if (saved != null) saveDevicePersisted?.invoke(saved)
    }

    /**
     * Takes out everything kept for channels and groups of playlists that no longer exist: hidden
     * groups and channels, favorites, recents, custom groups' channels, channel copies and orders,
     * group order, reminders, renames and per-channel choices, for every profile. Deleting a
     * playlist used to leave all of it behind (hidden groups still listed in Settings, custom
     * groups counting channels that were gone). Same keys as the TV app, so a setup synced from
     * a TV is cleaned the same way.
     *
     * Only what clearly belongs to a deleted playlist goes: channel keys start with the
     * playlist's id ("<id>|…") and its group ids with "<id>::" when there is more than one
     * playlist. Group names without a playlist id (a single playlist's) can't be told apart and
     * are left alone. Returns how many entries were taken out.
     */
    /** A playlist id (they are random UUIDs). */
    private val PLAYLIST_ID = Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")

    fun forgetDeletedPlaylists(existingIds: Set<String>): Int {
        var removed = 0
        fun deadOwner(owner: String) = owner.isNotEmpty() && owner !in existingIds && PLAYLIST_ID.matches(owner)
        fun deadChannel(key: String) = deadOwner(key.substringBefore('|', ""))
        fun deadGroup(id: String) = deadOwner(id.substringBefore("::", ""))
        fun <T> keep(list: List<T>, dead: (T) -> Boolean): List<T> = list.filterNot(dead).also { removed += list.size - it.size }
        edit { p ->
            removed = 0
            for ((name, value) in p.toList()) {
                val base = name.replace(LiveTvKeys.PROFILE_SUFFIX, "")
                if (value is PrefValue.StringSet) {
                    val dead: (String) -> Boolean = when (base) {
                        "hidden_channels" -> ::deadChannel
                        "hidden_groups", "locked_groups", "favorite_groups" -> ::deadGroup
                        "collapsed_playlists", "hidden_playlists" -> ::deadOwner
                        else -> continue
                    }
                    val set = value.value.toList()
                    val kept = keep(set, dead)
                    if (kept.size != set.size) p[name] = kept.toSet()
                    continue
                }
                val raw = (value as? PrefValue.Str)?.value ?: continue
                when (base) {
                    "favorites", "recent" -> {
                        val list = LiveTvCodec.decodeStringList(raw)
                        val kept = keep(list, ::deadChannel)
                        if (kept.size != list.size) p[name] = LiveTvCodec.encodeStringList(kept)
                    }
                    "group_order" -> {
                        val list = LiveTvCodec.decodeStringList(raw)
                        val kept = keep(list, ::deadGroup)
                        if (kept.size != list.size) p[name] = LiveTvCodec.encodeStringList(kept)
                    }
                    "last_channel", "previous_channel" -> if (deadChannel(raw)) { p.remove(name); removed++ }
                    "last_group" -> if (deadGroup(raw)) { p.remove(name); removed++ }
                    "custom_groups" -> {
                        val groups = LiveTvCodec.decodeCustomGroups(raw)
                        val before = removed
                        val kept = groups.map { g -> g.copy(channelKeys = keep(g.channelKeys, ::deadChannel)) }
                        if (removed != before) p[name] = LiveTvCodec.encodeCustomGroups(kept)
                    }
                    "channel_order", "channel_copies" -> {
                        val map = LiveTvCodec.decodeListMap(raw)
                        val before = removed
                        val kept = LinkedHashMap<String, List<String>>()
                        map.forEach { (groupId, keys) ->
                            if (deadGroup(groupId)) removed++ else kept[groupId] = keep(keys, ::deadChannel)
                        }
                        if (removed != before) p[name] = LiveTvCodec.encodeListMap(kept)
                    }
                    "recent_groups" -> {
                        val map = LiveTvCodec.decodeStringMap(raw)
                        val kept = map.filterNot { (k, v) -> deadChannel(k) || deadGroup(v) }
                        if (kept.size != map.size) { removed += map.size - kept.size; p[name] = LiveTvCodec.encodeStringMap(kept) }
                    }
                    "group_names" -> {
                        val map = LiveTvCodec.decodeStringMap(raw)
                        val kept = map.filterKeys { !deadGroup(it) }
                        if (kept.size != map.size) { removed += map.size - kept.size; p[name] = LiveTvCodec.encodeStringMap(kept) }
                    }
                    "channel_names", "channel_logos", "channel_numbers", "epg_overrides", "picture_shapes",
                    "channel_quality", "channel_audio", "channel_captions" -> {
                        val map = LiveTvCodec.decodeStringMap(raw)
                        val kept = map.filterKeys { !deadChannel(it) }
                        if (kept.size != map.size) { removed += map.size - kept.size; p[name] = LiveTvCodec.encodeStringMap(kept) }
                    }
                    "reminders" -> {
                        val list = LiveTvCodec.decodeReminders(raw)
                        val kept = keep(list) { deadChannel(it.channelKey) }
                        if (kept.size != list.size) p[name] = LiveTvCodec.encodeReminders(kept)
                    }
                }
            }
        }
        return removed
    }

    // ---------- reading ----------

    val playlists: StateFlow<List<PlaylistSource>> = _data
        .map { LiveTvCodec.decodePlaylists(it.str(LiveTvKeys.playlists)) }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    val epgSources: StateFlow<List<EpgSource>> = _data
        .map { LiveTvCodec.decodeEpgs(it.str(LiveTvKeys.epgs)) }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    fun currentPlaylists(): List<PlaylistSource> = LiveTvCodec.decodePlaylists(_data.value.str(LiveTvKeys.playlists))
    fun currentEpgSources(): List<EpgSource> = LiveTvCodec.decodeEpgs(_data.value.str(LiveTvKeys.epgs))
    fun currentSettings(): LiveTvSettings = readSettings(withMyMenu(_data.value, currentProfile))

    val settings: StateFlow<LiveTvSettings> = combine(_data, _profile, SharingPolicy.state) { p, id, _ -> readSettings(withMyMenu(sharingProject(p,id), id)) }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, LiveTvSettings())

    val subtitleAppearance: Flow<LiveSubtitleAppearance> = settings.map { it.subtitleAppearance }.distinctUntilChanged()

    private fun readSettings(p: Map<String, PrefValue>): LiveTvSettings {
        val d = LiveTvSettings()
        return LiveTvSettings(
            showInSidebar = p.bool(LiveTvKeys.showInSidebar) ?: d.showInSidebar,
            showChannelNames = p.bool(LiveTvKeys.showNames) ?: d.showChannelNames,
            showChannelNumbers = p.bool(LiveTvKeys.showNumbers) ?: d.showChannelNumbers,
            markPlayingChannel = p.bool(LiveTvKeys.markPlaying) ?: d.markPlayingChannel,
            showChannelLogos = p.bool(LiveTvKeys.showLogos) ?: d.showChannelLogos,
            showPreview = p.bool(LiveTvKeys.showPreview) ?: d.showPreview,
            showProgramDetails = p.bool(LiveTvKeys.showDetails) ?: d.showProgramDetails,
            showFavoritesGroup = p.bool(LiveTvKeys.showFavGroup) ?: d.showFavoritesGroup,
            showRecentGroup = p.bool(LiveTvKeys.showRecentGroup) ?: d.showRecentGroup,
            compactRows = p.bool(LiveTvKeys.compactRows) ?: d.compactRows,
            showProgramTimes = p.bool(LiveTvKeys.showProgramTimes) ?: d.showProgramTimes,
            showEpisodeNumbers = p.bool(LiveTvKeys.showEpisodeNumbers) ?: d.showEpisodeNumbers,
            guideSize = p.str(LiveTvKeys.guideSize) ?: d.guideSize,
            epgOffsetMinutes = p.int(LiveTvKeys.epgOffset) ?: d.epgOffsetMinutes,
            reverseZap = p.bool(LiveTvKeys.reverseZap) ?: d.reverseZap,
            zapMode = p.str(LiveTvKeys.zapMode)?.let { v -> ZapMode.entries.firstOrNull { it.name == v } } ?: d.zapMode,
            autoPlayLastChannel = p.bool(LiveTvKeys.autoPlayLast) ?: d.autoPlayLastChannel,
            rememberLastGroup = p.bool(LiveTvKeys.rememberGroup) ?: d.rememberLastGroup,
            openFullscreenOnSelect = p.bool(LiveTvKeys.fullscreenOnSelect) ?: d.openFullscreenOnSelect,
            infoBannerSeconds = p.int(LiveTvKeys.bannerSeconds) ?: d.infoBannerSeconds,
            playlistRefreshHours = p.int(LiveTvKeys.playlistRefresh) ?: d.playlistRefreshHours,
            epgRefreshHours = p.int(LiveTvKeys.epgRefresh) ?: d.epgRefreshHours,
            epgPastHours = p.int(LiveTvKeys.epgPast) ?: d.epgPastHours,
            epgFutureDays = p.int(LiveTvKeys.epgFuture) ?: d.epgFutureDays,
            use24HourClock = p.bool(LiveTvKeys.clock24) ?: d.use24HourClock,
            autoReconnect = p.bool(LiveTvKeys.autoReconnect) ?: d.autoReconnect,
            autoBackupChannel = p.bool(LiveTvKeys.autoBackupChannel) ?: d.autoBackupChannel,
            hideStrayEntries = p.bool(LiveTvKeys.hideStrayEntries) ?: d.hideStrayEntries,
            catchupCache = p.bool(LiveTvKeys.catchupCache) ?: d.catchupCache,
            channelSort = p.str(LiveTvKeys.channelSort)?.let { v -> ChannelSort.entries.firstOrNull { it.name == v } } ?: d.channelSort,
            groupDuplicateChannels = p.bool(LiveTvKeys.groupDuplicateChannels) ?: d.groupDuplicateChannels,
            guideFilterLanguage = p.str(LiveTvKeys.guideFilterLanguage) ?: d.guideFilterLanguage,
            guideFilterIncludeUnknown = p.bool(LiveTvKeys.guideFilterIncludeUnknown) ?: d.guideFilterIncludeUnknown,
            guideFilterListings = p.str(LiveTvKeys.guideFilterListings) ?: d.guideFilterListings,
            solidHighlight = p.bool(LiveTvKeys.solidHighlight) ?: d.solidHighlight,
            showInSearch = p.bool(LiveTvKeys.showInSearch) ?: d.showInSearch,
            guideSearchLive = p.bool(LiveTvKeys.guideSearchLive) ?: d.guideSearchLive,
            guideSearchCatalog = p.bool(LiveTvKeys.guideSearchCatalog) ?: d.guideSearchCatalog,
            guideSearchOnDemand = p.bool(LiveTvKeys.guideSearchOnDemand) ?: d.guideSearchOnDemand,
            onDemandSearchLive = p.bool(LiveTvKeys.vodSearchLive) ?: d.onDemandSearchLive,
            onDemandSearchCatalog = p.bool(LiveTvKeys.vodSearchCatalog) ?: d.onDemandSearchCatalog,
            onDemandSearchOnDemand = p.bool(LiveTvKeys.vodSearchOnDemand) ?: d.onDemandSearchOnDemand,
            onDemandPlayDirect = p.bool(LiveTvKeys.onDemandPlayDirect) ?: d.onDemandPlayDirect,
            onDemandArtworkSource = p.str(LiveTvKeys.onDemandArtworkSource)?.takeIf { it in LiveTvKeys.ARTWORK_SOURCES } ?: d.onDemandArtworkSource,
            showAllChannelsGroup = p.bool(LiveTvKeys.showAllGroup) ?: d.showAllChannelsGroup,
            resumeLastInPreview = p.bool(LiveTvKeys.resumeInPreview) ?: d.resumeLastInPreview,
            showGroupCounts = p.bool(LiveTvKeys.showGroupCounts) ?: d.showGroupCounts,
            smallHeader = p.bool(LiveTvKeys.smallHeader) ?: d.smallHeader,
            aspectMode = p.str(LiveTvKeys.aspectMode) ?: d.aspectMode,
            sequentialNumbers = p.bool(LiveTvKeys.sequentialNumbers) ?: d.sequentialNumbers,
            overlayMode = p.bool(LiveTvKeys.overlayMode) ?: d.overlayMode,
            startOnLiveTv = p.bool(LiveTvKeys.startOnLiveTv) ?: d.startOnLiveTv,
            startPage = p.str(LiveTvKeys.startPage) ?: d.startPage,
            openOn = p.str(LiveTvKeys.openOn) ?: d.openOn,
            launcherCardShape = p.str(LiveTvKeys.launcherCardShape) ?: d.launcherCardShape,
            logoSourcesOff = p.str(LiveTvKeys.logoSourcesOff) ?: d.logoSourcesOff,
            catchupPreferHls = p.bool(LiveTvKeys.catchupPreferHls) ?: d.catchupPreferHls,
            phoneChannelLogos = p.bool(LiveTvKeys.phoneLogos) ?: d.phoneChannelLogos,
            phoneChannelNames = p.bool(LiveTvKeys.phoneNames) ?: d.phoneChannelNames,
            phoneChannelNumbers = p.bool(LiveTvKeys.phoneNumbers) ?: d.phoneChannelNumbers,
            catchupShiftMinutes = p.int(LiveTvKeys.catchupShift) ?: d.catchupShiftMinutes,
            parentalPin = p.str(LiveTvKeys.parentalPin) ?: d.parentalPin,
            lockAdultContent = p.bool(LiveTvKeys.lockAdultContent) ?: d.lockAdultContent,
            lockLogins = p.bool(LiveTvKeys.lockLogins) ?: d.lockLogins,
            showQualityBadges = p.bool(LiveTvKeys.showQualityBadges) ?: d.showQualityBadges,
            showFrameRate = p.bool(LiveTvKeys.showFrameRate) ?: d.showFrameRate,
            // Before the three choices it was on or off; on worked like "On start/stop".
            frameRateMode = p.str(LiveTvKeys.frameRateMode) ?: if (p.bool(LiveTvKeys.matchFrameRate) == true) "START_STOP" else d.frameRateMode,
            onDemandInSidebar = p.bool(LiveTvKeys.onDemandInSidebar) ?: d.onDemandInSidebar,
            onDemandEnabled = p.bool(LiveTvKeys.onDemandEnabled) ?: d.onDemandEnabled,
            recordingsInSidebar = p.bool(LiveTvKeys.recordingsInSidebar) ?: d.recordingsInSidebar,
            sideMenuOrder = p.str(LiveTvKeys.sideMenuOrder) ?: d.sideMenuOrder,
            sideMenuHidden = p.str(LiveTvKeys.sideMenuHidden) ?: d.sideMenuHidden,
            calendarInMenu = p.bool(LiveTvKeys.calendarInMenu) ?: d.calendarInMenu,
            calendarUpcomingRow = p.bool(LiveTvKeys.calendarUpcomingRow) ?: d.calendarUpcomingRow,
            calendarNewEpisodeCards = p.bool(LiveTvKeys.calendarNewEpisodeCards) ?: d.calendarNewEpisodeCards,
            calendarHideSpoilers = p.bool(LiveTvKeys.calendarHideSpoilers) ?: d.calendarHideSpoilers,
            calendarCountry = p.str(LiveTvKeys.calendarCountry) ?: d.calendarCountry,
            calendarSkipNewsTalk = p.bool(LiveTvKeys.calendarSkipNewsTalk) ?: d.calendarSkipNewsTalk,
            calendarView = p.str(LiveTvKeys.calendarView) ?: d.calendarView,
            calendarOkAction = p.str(LiveTvKeys.calendarOkAction) ?: d.calendarOkAction,
            calendarHideWatched = p.bool(LiveTvKeys.calendarHideWatched) ?: d.calendarHideWatched,
            calendarSports = p.bool(LiveTvKeys.calendarSports) ?: d.calendarSports,
            onDemandInStreams = p.bool(LiveTvKeys.onDemandInStreams) ?: d.onDemandInStreams,
            homeRowPlaylistNames = p.bool(LiveTvKeys.homeRowPlaylistNames) ?: d.homeRowPlaylistNames,
            onDemandStreamsPosition = p.str(LiveTvKeys.onDemandStreamsPosition) ?: d.onDemandStreamsPosition,
            onDemandAutoPlay = p.bool(LiveTvKeys.onDemandAutoPlay) ?: d.onDemandAutoPlay,
            searchOrder = p.str(LiveTvKeys.searchOrder) ?: d.searchOrder,
            searchPreview = p.bool(LiveTvKeys.searchPreview) ?: d.searchPreview,
            onDemandAddonPosters = p.bool(LiveTvKeys.onDemandAddonPosters) ?: d.onDemandAddonPosters,
            groupPlaylistHeadings = p.bool(LiveTvKeys.groupPlaylistHeadings) ?: d.groupPlaylistHeadings,
            nameRemovals = p.str(LiveTvKeys.nameRemovals) ?: d.nameRemovals,
            cleanGroupNames = p.bool(LiveTvKeys.cleanGroupNames) ?: d.cleanGroupNames,
            cleanVodGroupNames = p.bool(LiveTvKeys.cleanVodGroupNames) ?: d.cleanVodGroupNames,
            developerTools = p.bool(LiveTvKeys.developerTools) ?: d.developerTools,
            browseByChannelName = p.bool(LiveTvKeys.browseByChannelName) ?: d.browseByChannelName,
            showPlaylistInInfo = p.bool(LiveTvKeys.showPlaylistInInfo) ?: d.showPlaylistInInfo,
            showNowLine = p.bool(LiveTvKeys.showNowLine) ?: d.showNowLine,
            audioPassthrough = p.bool(LiveTvKeys.audioPassthrough) ?: d.audioPassthrough,
            showPosters = p.bool(LiveTvKeys.showPosters) ?: d.showPosters,
            vodMergeDuplicates = p.bool(LiveTvKeys.vodMergeDuplicates) ?: d.vodMergeDuplicates,
            vodHideNonEnglish = p.bool(LiveTvKeys.vodHideNonEnglish) ?: d.vodHideNonEnglish,
            backupGroupBy = p.str(LiveTvKeys.backupGroupBy) ?: d.backupGroupBy,
            backupSourceOrder = p.str(LiveTvKeys.backupSourceOrder) ?: d.backupSourceOrder,
            backupQualityOrder = p.str(LiveTvKeys.backupQualityOrder) ?: d.backupQualityOrder,
            backupGroupOrder = p.str(LiveTvKeys.backupGroupOrder) ?: d.backupGroupOrder,
            vodDefaultSort = p.str(LiveTvKeys.vodDefaultSort) ?: d.vodDefaultSort,
            recordingStorage = RecordingStorageSelection.normalize(p.str(LiveTvKeys.recordingStorage)),
            recordingSpaceRule = p.str(LiveTvKeys.recordingSpaceRule) ?: d.recordingSpaceRule,
            recordingOptimization = p.str(LiveTvKeys.recordingOptimization)?.takeIf { it == "HEVC" } ?: "OFF",
            showCommercialSkip = p.bool(LiveTvKeys.showCommercialSkip) ?: false,
            autoSkipCommercials = p.bool(LiveTvKeys.autoSkipCommercials) ?: false,
            detectCommercials = p.bool(LiveTvKeys.detectCommercials) ?: false,
            recordingKeepDays = p.int(LiveTvKeys.recordingKeepDays)?.takeIf { it in LiveTvKeys.RECORDING_RETENTION_DAYS } ?: 0,
            recordPreMinutes = p.int(LiveTvKeys.recordPre) ?: d.recordPreMinutes,
            recordPostMinutes = p.int(LiveTvKeys.recordPost) ?: d.recordPostMinutes,
            recordSeriesKeep = p.int(LiveTvKeys.recordSeriesKeep) ?: d.recordSeriesKeep,
            // The row used to be on/off for the whole app. Turned off before (with no per-profile
            // choice saved yet): that was done from the main profile, so it stays off there only.
            homeRowEnabled = true,
            homeRowHiddenProfiles = p.strSet(LiveTvKeys.homeRowHiddenProfiles)?.mapNotNull { it.toIntOrNull() }?.toSet()
                ?: if (p.bool(LiveTvKeys.homeRowEnabled) == false) setOf(1) else emptySet(),
            homeRowAboveContinueWatching = p.bool(LiveTvKeys.homeRowAboveContinueWatching) ?: d.homeRowAboveContinueWatching,
            homeRowSource = p.str(LiveTvKeys.homeRowSource) ?: d.homeRowSource,
            homeRowTitle = p.str(LiveTvKeys.homeRowTitle) ?: d.homeRowTitle,
            homeRowSort = p.str(LiveTvKeys.homeRowSort) ?: d.homeRowSort,
            homeRowLimit = p.int(LiveTvKeys.homeRowLimit) ?: d.homeRowLimit,
            homeRowHidePlaceholders = p.bool(LiveTvKeys.homeRowHidePlaceholders) ?: d.homeRowHidePlaceholders,
            homeRowOpensGuide = p.bool(LiveTvKeys.homeRowOpensGuide) ?: d.homeRowOpensGuide,
            homeRowShowNext = p.bool(LiveTvKeys.homeRowShowNext) ?: d.homeRowShowNext,
            homeRowCompact = p.bool(LiveTvKeys.homeRowCompact) ?: d.homeRowCompact,
            bufferSize = p.str(LiveTvKeys.bufferSize) ?: d.bufferSize,
            adaptiveLiveBufferEnabled = p.bool(LiveTvKeys.adaptiveLiveBuffer) ?: d.adaptiveLiveBufferEnabled,
            groupSort = p.str(LiveTvKeys.groupSort) ?: d.groupSort,
            timeshiftEnabled = p.bool(LiveTvKeys.timeshiftEnabled) ?: d.timeshiftEnabled,
            timeshiftMinutes = (p.int(LiveTvKeys.timeshiftMinutes) ?: d.timeshiftMinutes).coerceIn(1, 30),
            rewindAlways = p.bool(LiveTvKeys.rewindAlways) ?: d.rewindAlways,
            captionsByDefault = p.bool(LiveTvKeys.captionsByDefault) ?: d.captionsByDefault,
            subtitleAppearance = LiveSubtitleAppearance(
                sizePercent = p.int(LiveTvKeys.subtitleSizePercent) ?: d.subtitleAppearance.sizePercent,
                verticalOffsetPercent = p.int(LiveTvKeys.subtitleVerticalOffsetPercent)
                    ?: d.subtitleAppearance.verticalOffsetPercent,
            ).clamped(),
            clockMode = p.str(LiveTvKeys.clockMode) ?: d.clockMode,
            clockPosition = p.str(LiveTvKeys.clockPosition) ?: d.clockPosition,
            clockSize = p.str(LiveTvKeys.clockSize) ?: d.clockSize,
            clockOpacity = p.int(LiveTvKeys.clockOpacity) ?: d.clockOpacity,
            clockBackground = p.bool(LiveTvKeys.clockBackground) ?: d.clockBackground,
            panelBackground = p.str(LiveTvKeys.panelBackground) ?: d.panelBackground,
            guideInfoBackground = p.str(LiveTvKeys.guideInfoBackground) ?: d.guideInfoBackground,
            guideBackdrop = p.str(LiveTvKeys.guideBackdrop) ?: d.guideBackdrop,
            recentInPanel = p.bool(LiveTvKeys.recentInPanel) ?: d.recentInPanel,
            // Before the choice existed it was an on / off switch for Recent.
            panelRow = p.str(LiveTvKeys.panelRow) ?: if (p.bool(LiveTvKeys.recentInPanel) == false) "OFF" else d.panelRow,
            channelSurf = p.bool(LiveTvKeys.channelSurf) ?: d.channelSurf,
            barHidden = p.str(LiveTvKeys.barHidden) ?: d.barHidden,
            guideInfoHidden = p.str(LiveTvKeys.guideInfoHidden) ?: d.guideInfoHidden,
            launcherRows = p.str(LiveTvKeys.launcherRows) ?: d.launcherRows,
            showImportProgress = p.bool(LiveTvKeys.showImportProgress) ?: d.showImportProgress
        )
    }

    /**
     * Channels and groups hidden in every profile that uses Live TV. No one sees them, so the
     * guide doesn't need their listings.
     */
    val hiddenEverywhere: StateFlow<HiddenEverywhere> = _data.map { p ->
        val ids = listOf(1) + p.keys.mapNotNull { k ->
            LiveTvKeys.SEEDED.find(k)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { p.bool(k) == true }
        }
        HiddenEverywhere(ids.distinct().map { id ->
            val v = profileView(p, id)
            val hiddenGroups = v.strSet(LiveTvKeys.hiddenGroups) ?: emptySet()
            // Channels this profile still shows somewhere else: in Favorites, in a group of its
            // own, or copied into another group. Their own group being hidden doesn't hide them.
            // Kept by the original channel's tag: listings are stored per original channel.
            val kept = HashSet<String>()
            LiveTvCodec.decodeStringList(v.str(LiveTvKeys.favorites)).forEach { kept += ChannelPlacement.baseKeyOf(it) }
            LiveTvCodec.decodeCustomGroups(v.str(LiveTvKeys.customGroups)).forEach { g ->
                if (g.id !in hiddenGroups) g.channelKeys.forEach { kept += ChannelPlacement.baseKeyOf(it) }
            }
            LiveTvCodec.decodeListMap(v.str(LiveTvKeys.channelCopies)).forEach { (groupId, keys) ->
                if (groupId !in hiddenGroups) keys.forEach { kept += ChannelPlacement.baseKeyOf(it) }
            }
            HiddenView(v.strSet(LiveTvKeys.hiddenChannels) ?: emptySet(), hiddenGroups, kept)
        })
    }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, HiddenEverywhere(emptyList()))

    fun currentHiddenEverywhere(): HiddenEverywhere = hiddenEverywhere.value

    /**
     * Old name -> current name of a playlist's built-in guide (older phone versions named it
     * differently from the TV), so channels matched to it by hand keep their guide. Filled in by
     * the repository from the current built-in guides.
     */
    private val guideIdAliases = MutableStateFlow<Map<String, String>>(emptyMap())

    fun setGuideIdAliases(aliases: Map<String, String>) { guideIdAliases.value = aliases }

    private fun LiveUserState.withGuideAliases(aliases: Map<String, String>): LiveUserState {
        if (aliases.isEmpty() || epgOverrides.values.none { it.sourceId in aliases }) return this
        return copy(epgOverrides = epgOverrides.mapValues { (_, a) -> aliases[a.sourceId]?.let { a.copy(sourceId = it) } ?: a })
    }

    val userState: StateFlow<LiveUserState> = combine(_data, _device, _profile, guideIdAliases) { p0, d, id, aliases ->
        readUserState(p0, d, id).withGuideAliases(aliases)
    }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, LiveUserState())

    fun currentUserState(): LiveUserState = readUserState(_data.value, _device.value, currentProfile).withGuideAliases(guideIdAliases.value)

    private fun readUserState(p0: Map<String, PrefValue>, d: Map<String, PrefValue>, id: Int): LiveUserState {
        val p = profileView(p0, id)
        return LiveUserState(
            hiddenChannels = p.strSet(LiveTvKeys.hiddenChannels) ?: emptySet(),
            hiddenGroups = p.strSet(LiveTvKeys.hiddenGroups) ?: emptySet(),
            hiddenPlaylists = p.strSet(LiveTvKeys.hiddenPlaylists) ?: emptySet(),
            favoriteGroups = p.strSet(LiveTvKeys.favoriteGroups) ?: emptySet(),
            ownOrderLists = p.strSet(LiveTvKeys.ownOrderLists) ?: emptySet(),
            favorites = LiveTvCodec.decodeStringList(p.str(LiveTvKeys.favorites)),
            recent = LiveTvCodec.decodeStringList(p.str(LiveTvKeys.recent)),
            lastChannelKey = p.str(LiveTvKeys.lastChannel),
            previousChannelKey = p.str(LiveTvKeys.previousChannel),
            lastGroupId = p.str(LiveTvKeys.lastGroup),
            channelNames = LiveTvCodec.decodeStringMap(p.str(LiveTvKeys.channelNames)),
            channelLogos = LiveTvCodec.decodeStringMap(p.str(LiveTvKeys.channelLogos)),
            channelNumbers = LiveTvCodec.decodeStringMap(p.str(LiveTvKeys.channelNumbers))
                .mapNotNull { (k, v) -> v.toIntOrNull()?.let { k to it } }.toMap(),
            groupNames = LiveTvCodec.decodeStringMap(p.str(LiveTvKeys.groupNames)),
            groupOrder = LiveTvCodec.decodeStringList(p.str(LiveTvKeys.groupOrder)),
            customGroups = LiveTvCodec.decodeCustomGroups(p.str(LiveTvKeys.customGroups)),
            epgOverrides = LiveTvCodec.decodeStringMap(p.str(LiveTvKeys.epgOverrides)).mapNotNull { (k, v) ->
                val parts = v.split(LiveTvKeys.EPG_SEP, limit = 2)
                if (parts.size == 2) k to EpgAssignment(parts[0], parts[1]) else null
            }.toMap(),
            channelOrder = LiveTvCodec.decodeListMap(p.str(LiveTvKeys.channelOrder)),
            channelCopies = LiveTvCodec.decodeListMap(p.str(LiveTvKeys.channelCopies)),
            lockedGroups = p.strSet(LiveTvKeys.lockedGroups) ?: emptySet(),
            reminders = LiveTvCodec.decodeReminders(p.str(LiveTvKeys.reminders)),
            channelQuality = LiveTvCodec.decodeStringMap(d.str(LiveTvKeys.channelQuality) ?: p.str(LiveTvKeys.channelQuality)),
            channelAudio = LiveTvCodec.decodeStringMap(p.str(LiveTvKeys.channelAudio)),
            vodHiddenCategories = p.strSet(LiveTvKeys.vodHiddenCategories) ?: emptySet(),
            vodGroupOrder = LiveTvCodec.decodeStringList(p.str(LiveTvKeys.vodGroupOrder)),
            vodGroupNames = LiveTvCodec.decodeStringMap(p.str(LiveTvKeys.vodGroupNames)),
            vodSorts = LiveTvCodec.decodeStringMap(p.str(LiveTvKeys.vodSorts)),
            vodTidy = p.str(LiveTvKeys.vodTidy) == "1",
            vodTidyHidden = p.strSet(LiveTvKeys.vodTidyHidden) ?: emptySet(),
            vodHiddenHome = p.strSet(LiveTvKeys.vodHiddenHome) ?: emptySet(),
        )
    }

    // ---------- sources ----------

    /** Serializes a completed snapshot's publication with every source edit or restore. */
    fun <T> withCurrentPlaylist(source: PlaylistSource, publish: () -> T): T = synchronized(lock) {
        val current = currentPlaylists().firstOrNull { it.id == source.id }
        if (current == null || !current.enabled || !current.sameConnection(source) ||
            current.importLive != source.importLive || current.importVod != source.importVod ||
            current.useEmbeddedEpg != source.useEmbeddedEpg) throw StalkerException(StalkerError.STALE_SESSION)
        publish()
    }

    fun updatePlaylists(transform: (List<PlaylistSource>) -> List<PlaylistSource>) {
        var removed = emptySet<String>()
        edit { p ->
            val before = LiveTvCodec.decodePlaylists(p.str(LiveTvKeys.playlists))
            val after = transform(before)
            removed = before.map { it.id }.toSet() - after.map { it.id }.toSet()
            p[LiveTvKeys.playlists] = LiveTvCodec.encodePlaylists(after)
        }
        noteRemovedSources(removed)
    }

    fun updateEpgSources(transform: (List<EpgSource>) -> List<EpgSource>) {
        var removed = emptySet<String>()
        edit { p ->
            val before = LiveTvCodec.decodeEpgs(p.str(LiveTvKeys.epgs))
            val after = transform(before)
            removed = before.map { it.id }.toSet() - after.map { it.id }.toSet()
            p[LiveTvKeys.epgs] = LiveTvCodec.encodeEpgs(after)
        }
        noteRemovedSources(removed)
    }

    // Playlists and guides removed on this device (by you), until sync has passed that on. Sync
    // only takes a source out of the saved copy when it's listed here, so a device that simply
    // never had a playlist (or lost it) can't delete it from your other devices.
    private fun noteRemovedSources(ids: Set<String>) {
        val clean = ids.filter { it.isNotBlank() }
        if (clean.isEmpty()) return
        editDevice { it[LiveTvKeys.removedSources] = (it.strSet(LiveTvKeys.removedSources) ?: emptySet()) + clean }
    }

    fun removedSourceIds(): Set<String> = _device.value.strSet(LiveTvKeys.removedSources) ?: emptySet()

    fun forgetRemovedSources(ids: Set<String>) {
        if (ids.isEmpty()) return
        editDevice { it[LiveTvKeys.removedSources] = (it.strSet(LiveTvKeys.removedSources) ?: emptySet()) - ids }
    }

    // ---------- calendar (synced with the rest of Live TV's settings) ----------

    // Each Nuvio profile has its own followed and hidden shows, the same as on the TV: the first profile
    // keeps the original keys; another profile starts with an empty list of its own.
    private fun mineOrShared(p: Map<String, PrefValue>, key: String, id: Int): String =
        p.str(my(key, id, groupsOf(p))) ?: ""

    val calendarFollows: Flow<String> = combine(_data, _profile) { p, id -> mineOrShared(p, LiveTvKeys.calendarFollows, id) }.distinctUntilChanged()
    fun calendarFollowsNow(): String = mineOrShared(_data.value, LiveTvKeys.calendarFollows, currentProfile)
    fun editCalendarFollows(transform: (String) -> String) = edit {
        it[my(LiveTvKeys.calendarFollows)] = transform(mineOrShared(it, LiveTvKeys.calendarFollows, currentProfile))
    }

    val calendarHiddenShows: Flow<String> = combine(_data, _profile) { p, id -> mineOrShared(p, LiveTvKeys.calendarHiddenShows, id) }.distinctUntilChanged()
    fun calendarHiddenShowsNow(): String = mineOrShared(_data.value, LiveTvKeys.calendarHiddenShows, currentProfile)
    fun editCalendarHiddenShows(transform: (String) -> String) = edit {
        it[my(LiveTvKeys.calendarHiddenShows)] = transform(mineOrShared(it, LiveTvKeys.calendarHiddenShows, currentProfile))
    }

    val calendarChannelPicks: Flow<String> = _data.map { it.str(LiveTvKeys.calendarChannelPicks) ?: "" }.distinctUntilChanged()
    fun editCalendarChannelPicks(transform: (String) -> String) = edit { it[LiveTvKeys.calendarChannelPicks] = transform(it.str(LiveTvKeys.calendarChannelPicks) ?: "") }

    val titleMatchFixes: Flow<String> = _data.map { it.str(LiveTvKeys.titleMatchFixes) ?: "" }.distinctUntilChanged()
    fun titleMatchFixesNow(): String = _data.value.str(LiveTvKeys.titleMatchFixes) ?: ""
    fun editTitleMatchFixes(transform: (String) -> String) = edit { it[LiveTvKeys.titleMatchFixes] = transform(it.str(LiveTvKeys.titleMatchFixes) ?: "") }

    val recordingWatched: Flow<String> = _data.map { it.str(LiveTvKeys.recordingWatched) ?: "" }.distinctUntilChanged()
    fun recordingWatchedNow(): String = _data.value.str(LiveTvKeys.recordingWatched) ?: ""
    fun editRecordingWatched(transform: (String) -> String) = edit {
        val before = it.str(LiveTvKeys.recordingWatched) ?: ""
        val after = transform(before)
        if (after != before) it[LiveTvKeys.recordingWatched] = after
    }

    val calendarPlans: Flow<String> = _data.map { it.str(LiveTvKeys.calendarPlans) ?: "" }.distinctUntilChanged()
    fun editCalendarPlans(transform: (String) -> String) = edit { it[LiveTvKeys.calendarPlans] = transform(it.str(LiveTvKeys.calendarPlans) ?: "") }

    // ---------- settings ----------

    fun updateSettings(transform: (LiveTvSettings) -> LiveTvSettings) {
        edit { p ->
            val before = readSettings(withMyMenu(p, currentProfile))
            val after = transform(before)
            if (before.copy(recordingOptimization = after.recordingOptimization,
                    showCommercialSkip = after.showCommercialSkip, autoSkipCommercials = after.autoSkipCommercials,
                    detectCommercials = after.detectCommercials,
                    recordingKeepDays = after.recordingKeepDays, recordingStorage = after.recordingStorage,
                    timeshiftEnabled = after.timeshiftEnabled, timeshiftMinutes = after.timeshiftMinutes,
                    rewindAlways = after.rewindAlways, catchupCache = after.catchupCache) == after) {
                p[LiveTvKeys.recordingOptimization] = if (after.recordingOptimization == "HEVC") "HEVC" else "OFF"
                p[LiveTvKeys.showCommercialSkip] = after.showCommercialSkip
                p[LiveTvKeys.autoSkipCommercials] = after.autoSkipCommercials
                p[LiveTvKeys.detectCommercials] = after.detectCommercials
                p[LiveTvKeys.recordingKeepDays] = after.recordingKeepDays.takeIf { it in LiveTvKeys.RECORDING_RETENTION_DAYS } ?: 0
                p[LiveTvKeys.recordingStorage] = RecordingStorageSelection.normalize(after.recordingStorage)
                p[LiveTvKeys.timeshiftEnabled] = after.timeshiftEnabled
                p[LiveTvKeys.timeshiftMinutes] = after.timeshiftMinutes.coerceIn(1, 30)
                p[LiveTvKeys.rewindAlways] = after.rewindAlways
                p[LiveTvKeys.catchupCache] = after.catchupCache
            } else writeSettings(p, after)
        }
    }

    /** Only an explicit choice on this phone can activate a recording destination. */
    fun setRecordingStorageChoice(value: String) = edit { p ->
        p[LiveTvKeys.recordingStorage] = RecordingStorageSelection.normalize(value)
    }

    /** A queued folder-picker result cannot change another profile's global device choice. */
    fun setRecordingStorageChoice(expectedProfile: Int, value: String, current: () -> Boolean = { true }): Boolean = synchronized(lock) {
        if (expectedProfile <= 0 || _profile.value != expectedProfile || !runCatching(current).getOrDefault(false)) return@synchronized false
        val normalized = RecordingStorageSelection.normalize(value)
        if (value.isNotEmpty() && normalized.isEmpty()) return@synchronized false
        edit { p -> p[LiveTvKeys.recordingStorage] = normalized }
        true
    }

    internal val settingDefaults by lazy { mutableMapOf<String, PrefValue>().also { writeSettings(it, LiveTvSettings(), forDefaults = true) }.toMap() }

    private fun writeSettings(p: MutableMap<String, PrefValue>, s: LiveTvSettings, forDefaults: Boolean = false) {
        // Menu & Features choices belong to the profile in use (matched profiles: their group's
        // one copy). Every other setting stays shared, exactly as before. A menu choice is only
        // written to a profile's own copy when it changed, so saving some other setting never
        // freezes today's menu into that profile or touches another profile's menu. (The defaults
        // map above is always built as the first profile's, so it holds every key.)
        val menuOwner = if (forDefaults) 1 else groupsOf(p).owner(currentProfile)
        val seenMenu = readSettings(withMyMenu(p, currentProfile))
        fun putMenuBool(k: String, v: Boolean, seen: Boolean) {
            if (menuOwner <= 1) p[k] = v else if (v != seen) p[own(k, menuOwner)] = v
        }
        fun putMenuString(k: String, v: String, seen: String) {
            if (menuOwner <= 1) p[k] = v else if (v != seen) p[own(k, menuOwner)] = v
        }
        putMenuBool(LiveTvKeys.showInSidebar, s.showInSidebar, seenMenu.showInSidebar)
        p[LiveTvKeys.showNames] = s.showChannelNames
        p[LiveTvKeys.showNumbers] = s.showChannelNumbers
        p[LiveTvKeys.markPlaying] = s.markPlayingChannel
        p[LiveTvKeys.showLogos] = s.showChannelLogos
        p[LiveTvKeys.showPreview] = s.showPreview
        p[LiveTvKeys.showDetails] = s.showProgramDetails
        p[LiveTvKeys.showFavGroup] = s.showFavoritesGroup
        p[LiveTvKeys.showRecentGroup] = s.showRecentGroup
        p[LiveTvKeys.compactRows] = s.compactRows
        p[LiveTvKeys.showProgramTimes] = s.showProgramTimes
        p[LiveTvKeys.showEpisodeNumbers] = s.showEpisodeNumbers
        p[LiveTvKeys.guideSize] = s.guideSize
        p[LiveTvKeys.epgOffset] = s.epgOffsetMinutes
        p[LiveTvKeys.reverseZap] = s.reverseZap
        p[LiveTvKeys.zapMode] = s.zapMode.name
        p[LiveTvKeys.autoPlayLast] = s.autoPlayLastChannel
        p[LiveTvKeys.rememberGroup] = s.rememberLastGroup
        p[LiveTvKeys.fullscreenOnSelect] = s.openFullscreenOnSelect
        p[LiveTvKeys.bannerSeconds] = s.infoBannerSeconds
        p[LiveTvKeys.playlistRefresh] = s.playlistRefreshHours
        p[LiveTvKeys.epgRefresh] = s.epgRefreshHours
        p[LiveTvKeys.epgPast] = s.epgPastHours
        p[LiveTvKeys.epgFuture] = s.epgFutureDays
        p[LiveTvKeys.clock24] = s.use24HourClock
        p[LiveTvKeys.autoReconnect] = s.autoReconnect
        p[LiveTvKeys.autoBackupChannel] = s.autoBackupChannel
        p[LiveTvKeys.hideStrayEntries] = s.hideStrayEntries
        p[LiveTvKeys.catchupCache] = s.catchupCache
        p[LiveTvKeys.channelSort] = s.channelSort.name
        p[LiveTvKeys.groupDuplicateChannels] = s.groupDuplicateChannels
        p[LiveTvKeys.guideFilterLanguage] = s.guideFilterLanguage
        p[LiveTvKeys.guideFilterIncludeUnknown] = s.guideFilterIncludeUnknown
        p[LiveTvKeys.guideFilterListings] = s.guideFilterListings
        p[LiveTvKeys.solidHighlight] = s.solidHighlight
        p[LiveTvKeys.showInSearch] = s.showInSearch
        p[LiveTvKeys.guideSearchLive] = s.guideSearchLive
        p[LiveTvKeys.guideSearchCatalog] = s.guideSearchCatalog
        p[LiveTvKeys.guideSearchOnDemand] = s.guideSearchOnDemand
        p[LiveTvKeys.vodSearchLive] = s.onDemandSearchLive
        p[LiveTvKeys.vodSearchCatalog] = s.onDemandSearchCatalog
        p[LiveTvKeys.vodSearchOnDemand] = s.onDemandSearchOnDemand
        p[LiveTvKeys.onDemandPlayDirect] = s.onDemandPlayDirect
        p[LiveTvKeys.onDemandArtworkSource] = s.onDemandArtworkSource.takeIf { it in LiveTvKeys.ARTWORK_SOURCES } ?: "TMDB"
        p[LiveTvKeys.showAllGroup] = s.showAllChannelsGroup
        p[LiveTvKeys.resumeInPreview] = s.resumeLastInPreview
        p[LiveTvKeys.showGroupCounts] = s.showGroupCounts
        p[LiveTvKeys.smallHeader] = s.smallHeader
        p[LiveTvKeys.aspectMode] = s.aspectMode
        p[LiveTvKeys.sequentialNumbers] = s.sequentialNumbers
        p[LiveTvKeys.overlayMode] = s.overlayMode
        p[LiveTvKeys.startOnLiveTv] = s.startOnLiveTv
        p[LiveTvKeys.startPage] = s.startPage
        putMenuString(LiveTvKeys.openOn, s.openOn, seenMenu.openOn)
        p[LiveTvKeys.launcherCardShape] = s.launcherCardShape
        p[LiveTvKeys.logoSourcesOff] = s.logoSourcesOff
        p[LiveTvKeys.catchupPreferHls] = s.catchupPreferHls
        p[LiveTvKeys.phoneLogos] = s.phoneChannelLogos
        p[LiveTvKeys.phoneNames] = s.phoneChannelNames
        p[LiveTvKeys.phoneNumbers] = s.phoneChannelNumbers
        p[LiveTvKeys.catchupShift] = s.catchupShiftMinutes
        p[LiveTvKeys.parentalPin] = s.parentalPin
        p[LiveTvKeys.lockAdultContent] = s.lockAdultContent
        p[LiveTvKeys.lockLogins] = s.lockLogins
        p[LiveTvKeys.showQualityBadges] = s.showQualityBadges
        p[LiveTvKeys.showFrameRate] = s.showFrameRate
        p[LiveTvKeys.frameRateMode] = s.frameRateMode
        p[LiveTvKeys.matchFrameRate] = s.matchFrameRate
        putMenuBool(LiveTvKeys.onDemandInSidebar, s.onDemandInSidebar, seenMenu.onDemandInSidebar)
        putMenuBool(LiveTvKeys.onDemandEnabled, s.onDemandEnabled, seenMenu.onDemandEnabled)
        putMenuBool(LiveTvKeys.recordingsInSidebar, s.recordingsInSidebar, seenMenu.recordingsInSidebar)
        putMenuString(LiveTvKeys.sideMenuOrder, s.sideMenuOrder, seenMenu.sideMenuOrder)
        putMenuString(LiveTvKeys.sideMenuHidden, s.sideMenuHidden, seenMenu.sideMenuHidden)
        putMenuBool(LiveTvKeys.calendarInMenu, s.calendarInMenu, seenMenu.calendarInMenu)
        // How the TV's menu looks (side_menu_line, side_menu_fit) is not a phone setting: those
        // keys are never written here, so a TV's choices pass through untouched.
        p[LiveTvKeys.calendarUpcomingRow] = s.calendarUpcomingRow
        p[LiveTvKeys.calendarNewEpisodeCards] = s.calendarNewEpisodeCards
        p[LiveTvKeys.calendarHideSpoilers] = s.calendarHideSpoilers
        p[LiveTvKeys.calendarCountry] = s.calendarCountry
        p[LiveTvKeys.calendarSkipNewsTalk] = s.calendarSkipNewsTalk
        p[LiveTvKeys.calendarView] = s.calendarView
        p[LiveTvKeys.calendarOkAction] = s.calendarOkAction
        p[LiveTvKeys.calendarHideWatched] = s.calendarHideWatched
        p[LiveTvKeys.calendarSports] = s.calendarSports
        p[LiveTvKeys.onDemandInStreams] = s.onDemandInStreams
        p[LiveTvKeys.homeRowPlaylistNames] = s.homeRowPlaylistNames
        p[LiveTvKeys.onDemandStreamsPosition] = s.onDemandStreamsPosition
        p[LiveTvKeys.onDemandAutoPlay] = s.onDemandAutoPlay
        p[LiveTvKeys.searchOrder] = s.searchOrder
        p[LiveTvKeys.searchPreview] = s.searchPreview
        p[LiveTvKeys.onDemandAddonPosters] = s.onDemandAddonPosters
        p[LiveTvKeys.groupPlaylistHeadings] = s.groupPlaylistHeadings
        p[LiveTvKeys.nameRemovals] = s.nameRemovals
        p[LiveTvKeys.cleanGroupNames] = s.cleanGroupNames
        p[LiveTvKeys.cleanVodGroupNames] = s.cleanVodGroupNames
        p[LiveTvKeys.developerTools] = s.developerTools
        p[LiveTvKeys.browseByChannelName] = s.browseByChannelName
        p[LiveTvKeys.showPlaylistInInfo] = s.showPlaylistInInfo
        p[LiveTvKeys.showNowLine] = s.showNowLine
        p[LiveTvKeys.audioPassthrough] = s.audioPassthrough
        p[LiveTvKeys.showPosters] = s.showPosters
        p[LiveTvKeys.vodMergeDuplicates] = s.vodMergeDuplicates
        p[LiveTvKeys.vodHideNonEnglish] = s.vodHideNonEnglish
        p[LiveTvKeys.backupGroupBy] = s.backupGroupBy
        p[LiveTvKeys.backupSourceOrder] = s.backupSourceOrder
        p[LiveTvKeys.backupQualityOrder] = s.backupQualityOrder
        p[LiveTvKeys.backupGroupOrder] = s.backupGroupOrder
        p[LiveTvKeys.vodDefaultSort] = s.vodDefaultSort
        p[LiveTvKeys.recordingStorage] = RecordingStorageSelection.normalize(s.recordingStorage)
        p[LiveTvKeys.recordingSpaceRule] = s.recordingSpaceRule
        p[LiveTvKeys.recordingOptimization] = if (s.recordingOptimization == "HEVC") "HEVC" else "OFF"
        p[LiveTvKeys.showCommercialSkip] = s.showCommercialSkip
        p[LiveTvKeys.autoSkipCommercials] = s.autoSkipCommercials
        p[LiveTvKeys.detectCommercials] = s.detectCommercials
        p[LiveTvKeys.recordingKeepDays] = s.recordingKeepDays.takeIf { it in LiveTvKeys.RECORDING_RETENTION_DAYS } ?: 0
        p[LiveTvKeys.recordPre] = s.recordPreMinutes
        p[LiveTvKeys.recordPost] = s.recordPostMinutes
        p[LiveTvKeys.recordSeriesKeep] = s.recordSeriesKeep
        p[LiveTvKeys.homeRowEnabled] = s.homeRowEnabled
        p[LiveTvKeys.homeRowHiddenProfiles] = s.homeRowHiddenProfiles.map { it.toString() }.toSet()
        // Matched profiles show or hide the Live TV home row together, as on the TV.
        groupsOf(p).groupOf(currentProfile)?.let { group ->
            val others = (group - currentProfile).map { it.toString() }.toSet()
            val rowHidden = p.strSet(LiveTvKeys.homeRowHiddenProfiles).orEmpty()
            p[LiveTvKeys.homeRowHiddenProfiles] =
                if (currentProfile.toString() in rowHidden) rowHidden + others else rowHidden - others
        }
        p[LiveTvKeys.homeRowAboveContinueWatching] = s.homeRowAboveContinueWatching
        p[LiveTvKeys.homeRowSource] = s.homeRowSource
        p[LiveTvKeys.homeRowTitle] = s.homeRowTitle
        p[LiveTvKeys.homeRowSort] = s.homeRowSort
        p[LiveTvKeys.homeRowLimit] = s.homeRowLimit
        p[LiveTvKeys.homeRowHidePlaceholders] = s.homeRowHidePlaceholders
        p[LiveTvKeys.homeRowOpensGuide] = s.homeRowOpensGuide
        p[LiveTvKeys.homeRowShowNext] = s.homeRowShowNext
        p[LiveTvKeys.homeRowCompact] = s.homeRowCompact
        p[LiveTvKeys.bufferSize] = s.bufferSize
        p[LiveTvKeys.adaptiveLiveBuffer] = s.adaptiveLiveBufferEnabled
        p[LiveTvKeys.groupSort] = s.groupSort
        p[LiveTvKeys.timeshiftEnabled] = s.timeshiftEnabled
        p[LiveTvKeys.timeshiftMinutes] = s.timeshiftMinutes.coerceIn(1, 30)
        p[LiveTvKeys.rewindAlways] = s.rewindAlways
        p[LiveTvKeys.captionsByDefault] = s.captionsByDefault
        val subtitleAppearance = s.subtitleAppearance.clamped()
        p[LiveTvKeys.subtitleSizePercent] = subtitleAppearance.sizePercent
        p[LiveTvKeys.subtitleVerticalOffsetPercent] = subtitleAppearance.verticalOffsetPercent
        p[LiveTvKeys.clockMode] = s.clockMode
        p[LiveTvKeys.clockPosition] = s.clockPosition
        p[LiveTvKeys.clockSize] = s.clockSize
        p[LiveTvKeys.clockOpacity] = s.clockOpacity
        p[LiveTvKeys.clockBackground] = s.clockBackground
        p[LiveTvKeys.panelBackground] = s.panelBackground
        p[LiveTvKeys.guideInfoBackground] = s.guideInfoBackground
        p[LiveTvKeys.guideBackdrop] = s.guideBackdrop
        p[LiveTvKeys.recentInPanel] = s.recentInPanel
        p[LiveTvKeys.panelRow] = s.panelRow
        p[LiveTvKeys.channelSurf] = s.channelSurf
        p[LiveTvKeys.barHidden] = s.barHidden
        p[LiveTvKeys.guideInfoHidden] = s.guideInfoHidden
        p[LiveTvKeys.launcherRows] = s.launcherRows
        p[LiveTvKeys.showImportProgress] = s.showImportProgress
    }

    // ---------- channel management ----------

    private fun editStringMap(key: String, block: (MutableMap<String, String>) -> Unit) = edit { p ->
        val m = LiveTvCodec.decodeStringMap(p.str(key)).toMutableMap()
        block(m)
        p[key] = LiveTvCodec.encodeStringMap(m)
    }

    fun setChannelName(key: String, name: String?) = editStringMap(LiveTvKeys.channelNames) { m ->
        if (name.isNullOrBlank()) m.remove(key) else m[key] = name.trim()
    }

    /** The logo picked for a channel ("Change Logo"); null puts its own back. */
    fun setChannelLogo(key: String, url: String?) = editStringMap(LiveTvKeys.channelLogos) { m ->
        if (url.isNullOrBlank()) m.remove(key) else m[key] = url.trim()
    }

    fun setChannelNumber(key: String, number: Int?) = editStringMap(LiveTvKeys.channelNumbers) { m ->
        if (number == null) m.remove(key) else m[key] = number.toString()
    }

    fun setGroupName(groupId: String, name: String?) {
        if (groupId.startsWith(ChannelGroup.CUSTOM_PREFIX)) {
            updateCustomGroups { list -> list.map { if (it.id == groupId && !name.isNullOrBlank()) it.copy(name = name.trim()) else it } }
            return
        }
        editStringMap(LiveTvKeys.groupNames) { m -> if (name.isNullOrBlank()) m.remove(groupId) else m[groupId] = name.trim() }
    }

    /** Moves [groupId] within [currentOrder] (the order currently shown) and saves the result. */
    fun moveGroup(groupId: String, delta: Int, currentOrder: List<String>) {
        val order = currentOrder.toMutableList()
        val i = order.indexOf(groupId)
        if (i < 0) return
        order.removeAt(i)
        order.add((i + delta).coerceIn(0, order.size), groupId)
        edit { it[my(LiveTvKeys.groupOrder)] = LiveTvCodec.encodeStringList(order) }
    }

    /** Saves the whole group order at once (drag to reorder): "my order" from then on. */
    fun setGroupOrder(ids: List<String>) = edit { p ->
        p[my(LiveTvKeys.groupOrder)] = LiveTvCodec.encodeStringList(ids)
        if (p.str(LiveTvKeys.groupSort) != "custom") p[LiveTvKeys.groupSort] = "custom"
    }

    fun createCustomGroup(name: String): String {
        val id = ChannelGroup.CUSTOM_PREFIX + randomId(8)
        updateCustomGroups { it + CustomGroup(id, name.trim().ifBlank { "My group" }) }
        return id
    }

    fun deleteCustomGroup(groupId: String) = updateCustomGroups { list -> list.filterNot { it.id == groupId } }

    fun addToCustomGroup(groupId: String, key: String) = updateCustomGroups { list ->
        // A channel in one of your own groups is a spot of its own, with its own tag.
        val spot = ChannelPlacement.keyFor(key, groupId)
        list.map { if (it.id == groupId && spot !in it.channelKeys) it.copy(channelKeys = it.channelKeys + spot) else it }
    }

    fun removeFromCustomGroup(groupId: String, key: String) = updateCustomGroups { list ->
        val spot = ChannelPlacement.keyFor(key, groupId)
        list.map { if (it.id == groupId) it.copy(channelKeys = it.channelKeys - spot - key) else it }
    }

    fun moveInCustomGroup(groupId: String, key: String, delta: Int) = updateCustomGroups { list ->
        list.map { g ->
            if (g.id != groupId) return@map g
            val keys = g.channelKeys.toMutableList()
            val spot = ChannelPlacement.keyFor(key, groupId)
            val i = keys.indexOf(spot).takeIf { it >= 0 } ?: keys.indexOf(key)
            if (i < 0) return@map g
            val moved = keys.removeAt(i)
            keys.add((i + delta).coerceIn(0, keys.size), moved)
            g.copy(channelKeys = keys)
        }
    }

    fun setEpgOverride(key: String, assignment: EpgAssignment?) = editStringMap(LiveTvKeys.epgOverrides) { m ->
        if (assignment == null) m.remove(key) else m[key] = assignment.sourceId + LiveTvKeys.EPG_SEP + assignment.xmltvId
    }

    fun clearEpgOverrides() = edit { it[LiveTvKeys.epgOverrides] = LiveTvCodec.encodeStringMap(emptyMap()) }

    /** Picture shape chosen per channel (channels left on Auto aren't listed). */
    val pictureShapes: Flow<Map<String, String>> = _data.map { LiveTvCodec.decodeStringMap(it.str(LiveTvKeys.pictureShapes)) }

    /** [shapeName] "AUTO" forgets the channel's pick. */
    fun setPictureShape(key: String, shapeName: String) = editStringMap(LiveTvKeys.pictureShapes) { m ->
        // A stream choice, shared by every spot the channel appears in: kept on the original.
        val base = ChannelPlacement.baseKeyOf(key)
        if (shapeName == "AUTO") m.remove(base) else m[base] = shapeName
    }

    // ---------- Network folder (set up on a TV, for recordings) ----------

    /**
     * The network folder this device uses, as JSON (the TV app's format): its own one once it was
     * saved here, else the synced one. "" when it was removed; null when never set up.
     */
    val networkFolderJson: Flow<String?> = _data.map { networkFolderOf(it) }.distinctUntilChanged()

    fun currentNetworkFolderJson(): String? = networkFolderOf(_data.value)

    private fun networkFolderOf(m: Map<String, PrefValue>): String? =
        m.str(LiveTvKeys.networkFolderOwn) ?: m.str(LiveTvKeys.networkFolder)

    /**
     * Saves the folder on this device only ([json] "" removes it here). The synced copy is only
     * there to start new devices off: the first folder saved anywhere goes into it, and removing
     * the folder it holds empties it. Another device's address never replaces this one's.
     */
    fun setNetworkFolderJson(json: String, portableJson: String = json) = edit { m ->
        val synced = m.str(LiveTvKeys.networkFolder)
        val before = networkFolderOf(m)
        m[LiveTvKeys.networkFolderOwn] = json
        if (json.isNotBlank()) {
            if (synced.isNullOrBlank()) m[LiveTvKeys.networkFolder] = portableJson
        } else if (!synced.isNullOrBlank() && sameNetworkFolder(synced, before)) {
            m[LiveTvKeys.networkFolder] = ""
        }
    }

    /** Change only this device's route to the current share. */
    fun selectNetworkFolderLocation(away: Boolean) = edit { m ->
        val folder = NetworkFolderConfig.fromJson(networkFolderOf(m)) ?: return@edit
        if (folder.awayHost.isBlank() || folder.awaySelected == away) return@edit
        m[LiveTvKeys.networkFolderOwn] = folder.copy(useAway = away).toJson()
    }

    /** The same shared folder (address, share and folder; the login can differ). */
    private fun sameNetworkFolder(a: String?, b: String?): Boolean {
        fun key(s: String?): String? = runCatching {
            val o = parseObject(s ?: return null)
            listOf("host", "share", "path").joinToString("|") { o.optString(it).trim().lowercase() }
        }.getOrNull()
        val ka = key(a)
        return ka != null && ka == key(b)
    }

    // ---------- Sports ----------

    fun sportsSettingsNow(): String? = _data.value.str(LiveTvKeys.sports)

    val sportsSettingsJson: Flow<String?> = _data.map { it.str(LiveTvKeys.sports) }.distinctUntilChanged()

    /**
     * Sports on/off for the profile in use (Settings → Menu & Features): its own copy when it has
     * one, null when it hasn't chosen yet (then the shared Sports settings' choice stands).
     */
    val sportsShowInSidebar: Flow<Boolean?> = combine(_data, _profile) { p, id ->
        p.bool(my(LiveTvKeys.sportsInSidebar, id, groupsOf(p)))
    }.distinctUntilChanged()

    /** Sports on/off for the profile in use, right now (its own copy, else the shared choice). */
    fun sportsShowInSidebarNow(): Boolean = sportsFlagFor(_data.value, currentProfile)

    /** Sports on/off for the profile in use (matched profiles: their group's one copy). */
    fun setSportsShowInSidebar(on: Boolean) = edit { p ->
        val owner = groupsOf(p).owner(currentProfile)
        p[own(LiveTvKeys.sportsInSidebar, owner)] = on
        // The first profile's choice also stays in the shared Sports settings, where older
        // versions and sync read it.
        if (owner <= 1) p[LiveTvKeys.sports] = withSportsFlag(p.str(LiveTvKeys.sports), on)
    }

    val sportsMineJson: Flow<String?> = combine(_data, _profile) { p, id -> profileView(p, id).str(LiveTvKeys.sportsMine) }
        .distinctUntilChanged()

    fun editSportsSettings(transform: (String?) -> String) = edit { p ->
        val before = p.str(LiveTvKeys.sports)
        val after = transform(before)
        val owner = groupsOf(p).owner(currentProfile)
        if (owner <= 1) {
            // The first profile: the shared settings are its copy; its own on/off follows them.
            p[LiveTvKeys.sports] = after
            p[LiveTvKeys.sportsInSidebar] = sportsFlagFromJson(after)
        } else {
            // Other profiles: the shared settings keep the first profile's on/off. If this
            // edit changed the on/off, that change is this profile's own choice. The change
            // is measured against this profile's own on/off before the edit (the edit starts
            // from what this profile sees), not the shared settings' on/off.
            val newFlag = sportsFlagFromJson(after)
            if (newFlag != sportsFlagFor(p, currentProfile)) p[own(LiveTvKeys.sportsInSidebar, owner)] = newFlag
            p[LiveTvKeys.sports] = withSportsFlag(after, sportsFlagFromJson(before))
        }
    }

    fun editSportsMine(transform: (String?) -> String) = edit { p ->
        val id = currentProfile
        p[my(LiveTvKeys.sportsMine, id)] = transform(profileView(p, id).str(LiveTvKeys.sportsMine))
    }

    // ---------- Home rows ----------

    /** This profile's Live TV, Sports and On Demand rows on Home, as JSON (the TV app's format). */
    val homeRowsJson: Flow<String?> = combine(_data, _profile) { p, id -> profileView(p, id).str(LiveTvKeys.homeRows) }
        .distinctUntilChanged()

    fun editHomeRows(transform: (String?) -> String) = edit { p ->
        val id = currentProfile
        p[my(LiveTvKeys.homeRows, id)] = transform(profileView(p, id).str(LiveTvKeys.homeRows))
    }

    fun editHomeRows(expectedProfile: Int, transform: (String?) -> String): Boolean {
        var accepted = false
        edit { p ->
            if (expectedProfile <= 0 || currentProfile != expectedProfile) return@edit
            val destination = my(LiveTvKeys.homeRows, expectedProfile, groupsOf(p))
            p[destination] = transform(profileView(p, expectedProfile).str(LiveTvKeys.homeRows))
            accepted = true
        }
        return accepted
    }

    // ---------- parental controls, reminders, quality, On Demand ----------

    fun setGroupLocked(groupId: String, locked: Boolean) = edit { p ->
        val cur = p.strSet(LiveTvKeys.lockedGroups) ?: emptySet()
        p[LiveTvKeys.lockedGroups] = if (locked) cur + groupId else cur - groupId
    }

    internal fun ensureCalendarReminder(
        expectedProfile: Int,
        reminder: Reminder,
        current: () -> Boolean,
    ): CalendarPlanCommitResult = synchronized(lock) {
        // A reminder is about the show on the stream, whichever spot it was set from.
        val reminder = reminder.copy(channelKey = ChannelPlacement.baseKeyOf(reminder.channelKey))
        fun rejected(reason: CalendarPlanRejection) = CalendarPlanCommitResult.Rejected(reason)
        fun isCurrent() = expectedProfile > 0 && _profile.value == expectedProfile &&
            runCatching(current).getOrDefault(false)
        if (!isCurrent()) return@synchronized rejected(CalendarPlanRejection.STALE)
        if (reminder.channelKey.isBlank() || reminder.channelKey.length > 8192 ||
            reminder.channelName.isBlank() || reminder.channelName.length > 2048 ||
            reminder.title.isBlank() || reminder.title.length > 4096
        ) return@synchronized rejected(CalendarPlanRejection.UNAVAILABLE)
        if (reminder.startMs <= LiveTvClock.nowMs()) return@synchronized rejected(CalendarPlanRejection.PAST)
        val data = _data.value
        val key = my(LiveTvKeys.reminders, expectedProfile, groupsOf(data))
        val raw = data.str(key)
        if ((raw?.length ?: 0) > 4 * 1024 * 1024) return@synchronized rejected(CalendarPlanRejection.LIMIT)
        // Preserve unknown fields in existing entries. A corrupt list must not be decoded as
        // an empty list and replaced by this one reminder.
        val entries = runCatching {
            if (raw.isNullOrBlank()) emptyList() else parseArray(raw).map { element ->
                val entry = element as JsonObject
                check((entry["k"] as? JsonPrimitive)?.isString == true && entry.optString("k").isNotBlank())
                val at = (entry["s"] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()
                check(at != null && at > 0)
                entry
            }
        }.getOrElse { return@synchronized rejected(CalendarPlanRejection.WRITE_FAILED) }
        val persist = saveAcknowledged ?: return@synchronized rejected(CalendarPlanRejection.UNAVAILABLE)
        val id = "${reminder.channelKey}|${reminder.startMs}"
        if (entries.any { it.optString("k") == reminder.channelKey && it.optLong("s") == reminder.startMs }) {
            // Direct reminders and sync use apply(). An existing definition still needs this
            // operation's disk acknowledgment before a plan can arm it and consume its intent.
            return@synchronized if (runCatching { persist(data, ::isCurrent) }.getOrDefault(false)) {
                CalendarPlanCommitResult.AlreadyPresent(id)
            } else rejected(CalendarPlanRejection.WRITE_FAILED)
        }
        if (entries.size >= 4096) return@synchronized rejected(CalendarPlanRejection.LIMIT)
        val entry = buildJsonObject {
            put("k", reminder.channelKey); put("c", reminder.channelName)
            put("t", reminder.title); put("s", reminder.startMs)
        }
        val candidate = data + (key to PrefValue.Str(JsonArray((entries + entry).sortedBy { it.optLong("s") }).toString()))
        if (!runCatching { persist(candidate, ::isCurrent) }.getOrDefault(false)) {
            return@synchronized rejected(CalendarPlanRejection.WRITE_FAILED)
        }
        _data.value = candidate
        CalendarPlanCommitResult.Created(id)
    }

    fun addReminder(r: Reminder) = edit { p ->
        // A reminder is about the show on the stream, whichever spot it was set from.
        val base = r.copy(channelKey = ChannelPlacement.baseKeyOf(r.channelKey))
        val cur = LiveTvCodec.decodeReminders(p.str(my(LiveTvKeys.reminders))).filterNot { it.channelKey == base.channelKey && it.startMs == base.startMs }
        p[my(LiveTvKeys.reminders)] = LiveTvCodec.encodeReminders((cur + base).sortedBy { it.startMs })
    }

    fun removeReminder(channelKey: String, startMs: Long) = edit { p ->
        val base = ChannelPlacement.baseKeyOf(channelKey)
        p[my(LiveTvKeys.reminders)] = LiveTvCodec.encodeReminders(
            LiveTvCodec.decodeReminders(p.str(my(LiveTvKeys.reminders))).filterNot { it.channelKey == base && it.startMs == startMs }
        )
    }

    /** Minutes before a show its reminder rings (0 = at the start). */
    val reminderLeadMinutes: StateFlow<Int> = _data.map { it.int(LiveTvKeys.reminderLead) ?: DEFAULT_REMINDER_LEAD }
        .distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, DEFAULT_REMINDER_LEAD)

    fun setReminderLeadMinutes(minutes: Int) = edit { it[LiveTvKeys.reminderLead] = minutes.coerceIn(0, 120) }

    /** Drops reminders for shows that started more than [graceMs] ago. */
    fun pruneReminders(now: Long, graceMs: Long = 30 * 60_000L) = edit { p ->
        val cur = LiveTvCodec.decodeReminders(p.str(my(LiveTvKeys.reminders)))
        val kept = cur.filter { it.startMs + graceMs > now }
        if (kept.size != cur.size) p[my(LiveTvKeys.reminders)] = LiveTvCodec.encodeReminders(kept)
    }

    /** The audio track picked on a channel, used every time it plays (null forgets it). */
    fun setChannelAudio(key: String, audio: String?) = editStringMap(LiveTvKeys.channelAudio) { m ->
        // A stream choice, shared by every spot the channel appears in: kept on the original.
        val base = ChannelPlacement.baseKeyOf(key)
        if (audio == null) m.remove(base) else m[base] = audio
    }

    /**
     * The kind of catch-up link each playlist answers (see LiveTvPlayback.catchupForms), kept on
     * this device across restarts. Device only (never synced): it's about this device's
     * connection to the provider. Without it, the first replay after every restart went through
     * every kind of link again.
     */
    fun catchupLinkForms(): Map<String, String> =
        runCatching { LiveTvCodec.decodeStringMap(_device.value.str(CATCHUP_LINKS_KEY)) }.getOrDefault(emptyMap())

    fun setCatchupLinkForm(playlistId: String, form: String) {
        editDevice { p ->
            val m = LiveTvCodec.decodeStringMap(p.str(CATCHUP_LINKS_KEY)).toMutableMap()
            if (m[playlistId] == form) return@editDevice
            m[playlistId] = form
            p[CATCHUP_LINKS_KEY] = LiveTvCodec.encodeStringMap(m)
        }
    }

    /**
     * Forgets what was learned about HLS catch-up (the "HLS failed here" time and a remembered
     * plain HLS/TS link kind) for one playlist, or every playlist when [playlistId] is null.
     * Other link kinds (php, other clock…) are kept: they're about how the provider's links look.
     */
    fun forgetLearnedCatchupHls(playlistId: String?) {
        editDevice { p ->
            val m = LiveTvCodec.decodeStringMap(p.str(CATCHUP_LINKS_KEY)).toMutableMap()
            val drop = m.filter { (id, form) -> (playlistId == null || id == playlistId) && (form.startsWith("hls") || form.startsWith("ts")) }.keys
            if (drop.isNotEmpty()) {
                drop.forEach { m.remove(it) }
                p[CATCHUP_LINKS_KEY] = LiveTvCodec.encodeStringMap(m)
            }
        }
        if (currentPlaylists().any { (playlistId == null || it.id == playlistId) && it.catchupNoHlsSince != 0L }) updatePlaylists { l ->
            l.map { if ((playlistId == null || it.id == playlistId) && it.catchupNoHlsSince != 0L) it.copy(catchupNoHlsSince = 0L) else it }
        }
    }

    private val CATCHUP_LINKS_KEY = "catchup_links"

    /**
     * Audio sync per Live TV channel (channel key -> the player's audio delay in ms), set from the
     * player's audio delay control while a channel plays. Device only (never synced): it depends on
     * this device's speakers or headphones as much as on the provider.
     */
    fun channelAudioSyncMs(channelKey: String): Int? =
        runCatching { LiveTvCodec.decodeStringMap(_device.value.str(AUDIO_SYNC_KEY))[ChannelPlacement.baseKeyOf(channelKey)]?.toIntOrNull() }.getOrNull()

    fun setChannelAudioSync(channelKey: String, ms: Int) {
        // A stream choice, shared by every spot the channel appears in: kept on the original.
        val base = ChannelPlacement.baseKeyOf(channelKey)
        editDevice { p ->
            val m = LiveTvCodec.decodeStringMap(p.str(AUDIO_SYNC_KEY)).toMutableMap()
            if (ms == 0) { if (m.remove(base) == null) return@editDevice } else {
                if (m[base] == ms.toString()) return@editDevice
                m[base] = ms.toString()
            }
            p[AUDIO_SYNC_KEY] = LiveTvCodec.encodeStringMap(m)
        }
    }

    /** How many channels have their own audio sync, and clearing them all (Live TV settings). */
    fun channelAudioSyncCount(): Int = runCatching { LiveTvCodec.decodeStringMap(_device.value.str(AUDIO_SYNC_KEY)).size }.getOrDefault(0)

    fun clearChannelAudioSync() { editDevice { it.remove(AUDIO_SYNC_KEY) } }

    private val AUDIO_SYNC_KEY = "channel_audio_sync"

    fun setChannelQuality(key: String, quality: String) {
        // A stream choice, shared by every spot the channel appears in: kept on the original.
        val base = ChannelPlacement.baseKeyOf(key)
        // Older versions kept these in the main settings: move them over once.
        val legacy = _data.value.str(LiveTvKeys.channelQuality)
        if (legacy != null) edit { it.remove(LiveTvKeys.channelQuality) }
        editDevice { p ->
            val m = LiveTvCodec.decodeStringMap(p.str(LiveTvKeys.channelQuality) ?: legacy).toMutableMap()
            val saved = retainMeasuredSportsFrameRate(m[base], quality)
            if (m[base] == saved && p[LiveTvKeys.channelQuality] != null) return@editDevice
            m[base] = saved
            p[LiveTvKeys.channelQuality] = LiveTvCodec.encodeStringMap(m)
        }
    }

    /** On Demand: one category's sort (null = back to the default sort). */
    fun setVodSort(uid: String, sort: String?) = edit { p ->
        val m = LiveTvCodec.decodeStringMap(profileView(p, currentProfile).str(LiveTvKeys.vodSorts)).toMutableMap()
        if (sort == null) m.remove(uid) else m[uid] = sort
        p[my(LiveTvKeys.vodSorts)] = LiveTvCodec.encodeStringMap(m)
    }

    /** On Demand: every category's sort at once (Manage VOD Groups → Done). */
    fun setVodSorts(sorts: Map<String, String>) = edit { p -> p[my(LiveTvKeys.vodSorts)] = LiveTvCodec.encodeStringMap(sorts) }

    /** Manage VOD Groups: which groups show, their order and names, saved together (Done). */
    fun setVodTidy(on: Boolean) = edit { p ->
        if (on) p[my(LiveTvKeys.vodTidy)] = "1" else p.remove(my(LiveTvKeys.vodTidy))
    }

    /** Home's "Remove from Home" on an On Demand card: the title stops showing on Home (it stays in On Demand). */
    fun hideVodOnHome(uid: String) = edit { p ->
        p[my(LiveTvKeys.vodHiddenHome)] = (p.strSet(my(LiveTvKeys.vodHiddenHome)) ?: emptySet()) + uid
    }

    fun setVodTidyHidden(hidden: Set<String>) = edit { p ->
        if (hidden.isEmpty()) p.remove(my(LiveTvKeys.vodTidyHidden)) else p[my(LiveTvKeys.vodTidyHidden)] = hidden
    }

    fun saveVodGroups(hidden: Set<String>, order: List<String>, names: Map<String, String>) = edit { p ->
        p[my(LiveTvKeys.vodHiddenCategories)] = hidden
        p[my(LiveTvKeys.vodGroupOrder)] = LiveTvCodec.encodeStringList(order)
        p[LiveTvKeys.vodGroupNames] = LiveTvCodec.encodeStringMap(names.filterValues { it.isNotBlank() })
    }

    fun updateVodHiddenCategories(show: Set<String>, hide: Set<String>) = edit { p ->
        val cur = p.strSet(my(LiveTvKeys.vodHiddenCategories)) ?: emptySet()
        p[my(LiveTvKeys.vodHiddenCategories)] = (cur - show) + hide
    }

    fun clearVodHiddenCategories() = edit { it[my(LiveTvKeys.vodHiddenCategories)] = emptySet<String>() }

    /** Account details per playlist (expiry, connections), as the provider last reported them. */
    val playlistAccounts: StateFlow<Map<String, PlaylistAccount>> = _device
        .map { LiveTvCodec.decodeAccounts(it.str(LiveTvKeys.playlistAccounts)) }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    fun setPlaylistAccount(playlistId: String, a: PlaylistAccount?) = editDevice { p ->
        val m = LiveTvCodec.decodeAccounts(p.str(LiveTvKeys.playlistAccounts)).toMutableMap()
        if (a == null) m.remove(playlistId) else m[playlistId] = a
        p[LiveTvKeys.playlistAccounts] = LiveTvCodec.encodeAccounts(m)
    }

    /** When each provider's On Demand catalog was last imported (per device, not synced). */
    fun onDemandImportTimes(): Map<String, Long> =
        LiveTvCodec.decodeStringMap(_device.value.str(LiveTvKeys.onDemandImports) ?: _data.value.str(LiveTvKeys.onDemandImports))
            .mapValues { it.value.toLongOrNull() ?: 0L }

    fun setOnDemandImportTime(playlistId: String, time: Long) {
        val legacy = _data.value.str(LiveTvKeys.onDemandImports)
        if (legacy != null) edit { it.remove(LiveTvKeys.onDemandImports) }
        editDevice { p ->
            val m = LiveTvCodec.decodeStringMap(p.str(LiveTvKeys.onDemandImports) ?: legacy).toMutableMap()
            m[playlistId] = time.toString()
            p[LiveTvKeys.onDemandImports] = LiveTvCodec.encodeStringMap(m)
        }
    }

    // ---------- ordering and copies ----------

    /** Saves the order of a playlist group or All channels (Reorder channels). */
    fun setChannelOrder(groupId: String, keys: List<String>) = edit { p ->
        val m = LiveTvCodec.decodeListMap(p.str(my(LiveTvKeys.channelOrder))).toMutableMap()
        m[groupId] = keys
        p[my(LiveTvKeys.channelOrder)] = LiveTvCodec.encodeListMap(m)
    }

    fun setFavoritesOrder(keys: List<String>) = edit { p ->
        val cur = LiveTvCodec.decodeStringList(p.str(my(LiveTvKeys.favorites)))
        // Keep any favorites that weren't in the list (e.g. hidden ones) at the end.
        p[my(LiveTvKeys.favorites)] = LiveTvCodec.encodeStringList(keys.filter { it in cur } + cur.filter { it !in keys })
    }

    fun setCustomGroupOrder(groupId: String, keys: List<String>) = updateCustomGroups { list ->
        list.map { g ->
            if (g.id != groupId) g
            else g.copy(channelKeys = keys.filter { it in g.channelKeys } + g.channelKeys.filter { it !in keys })
        }
    }

    /** Copies a channel into another playlist group (it stays in its own group too). */
    fun copyChannel(groupId: String, key: String) = edit { p ->
        val m = LiveTvCodec.decodeListMap(p.str(my(LiveTvKeys.channelCopies))).toMutableMap()
        val cur = m[groupId].orEmpty()
        // The copy gets its own tag for its spot in this group (see ChannelPlacement).
        val spot = ChannelPlacement.keyFor(key, groupId)
        if (spot !in cur) m[groupId] = cur + spot
        p[my(LiveTvKeys.channelCopies)] = LiveTvCodec.encodeListMap(m)
    }

    fun removeChannelCopy(groupId: String, key: String) = edit { p ->
        val m = LiveTvCodec.decodeListMap(p.str(my(LiveTvKeys.channelCopies))).toMutableMap()
        val spot = ChannelPlacement.keyFor(key, groupId)
        m[groupId] = m[groupId].orEmpty() - spot - key
        if (m[groupId].isNullOrEmpty()) m.remove(groupId)
        p[my(LiveTvKeys.channelCopies)] = LiveTvCodec.encodeListMap(m)
    }

    fun resetChannelOrder() = edit { it[my(LiveTvKeys.channelOrder)] = LiveTvCodec.encodeListMap(emptyMap()) }

    fun clearChannelCopies() = edit { it[my(LiveTvKeys.channelCopies)] = LiveTvCodec.encodeListMap(emptyMap()) }

    fun resetChannelEdits() = edit {
        it[LiveTvKeys.channelNames] = LiveTvCodec.encodeStringMap(emptyMap())
        it[LiveTvKeys.channelNumbers] = LiveTvCodec.encodeStringMap(emptyMap())
    }

    fun resetGroupEdits() = edit {
        it[LiveTvKeys.groupNames] = LiveTvCodec.encodeStringMap(emptyMap())
        it[my(LiveTvKeys.groupOrder)] = LiveTvCodec.encodeStringList(emptyList())
    }

    private fun updateCustomGroups(transform: (List<CustomGroup>) -> List<CustomGroup>) = edit { p ->
        p[my(LiveTvKeys.customGroups)] = LiveTvCodec.encodeCustomGroups(transform(LiveTvCodec.decodeCustomGroups(p.str(my(LiveTvKeys.customGroups)))))
    }

    // ---------- per-channel state ----------

    fun setChannelHidden(key: String, hidden: Boolean) = edit { p ->
        val cur = p.strSet(my(LiveTvKeys.hiddenChannels)) ?: emptySet()
        p[my(LiveTvKeys.hiddenChannels)] = if (hidden) cur + key else cur - key
    }

    /** Applies a batch of group show/hide changes at once (Manage visibility for groups). */
    fun updateHiddenGroups(show: Set<String>, hide: Set<String>) = edit { p ->
        val cur = p.strSet(my(LiveTvKeys.hiddenGroups)) ?: emptySet()
        p[my(LiveTvKeys.hiddenGroups)] = (cur - show) + hide
    }

    /** Applies a batch of show/hide changes at once (Manage visibility). */
    fun updateHiddenChannels(show: Set<String>, hide: Set<String>) = edit { p ->
        val cur = p.strSet(my(LiveTvKeys.hiddenChannels)) ?: emptySet()
        p[my(LiveTvKeys.hiddenChannels)] = (cur - show) + hide
    }

    fun clearHiddenChannels() = edit { it[my(LiveTvKeys.hiddenChannels)] = emptySet<String>() }

    fun setGroupHidden(groupId: String, hidden: Boolean) = edit { p ->
        val cur = p.strSet(my(LiveTvKeys.hiddenGroups)) ?: emptySet()
        p[my(LiveTvKeys.hiddenGroups)] = if (hidden) cur + groupId else cur - groupId
    }

    fun clearHiddenGroups() = edit { it[my(LiveTvKeys.hiddenGroups)] = emptySet<String>() }

    /** Playlists profile [profileId] doesn't show ("Show on Profiles"). */
    fun hiddenPlaylistsOf(profileId: Int): Set<String> =
        profileView(_data.value, profileId).strSet(LiveTvKeys.hiddenPlaylists) ?: emptySet()

    /** Shows or hides playlist [playlistId] on profile [profileId] (profiles kept matched change together). */
    fun setPlaylistShownOn(playlistId: String, profileId: Int, shown: Boolean) {
        if (playlistId.isBlank()) return
        if (profileId > 1) seedProfile(profileId)
        edit { p ->
            val cur = profileView(p, profileId).strSet(LiveTvKeys.hiddenPlaylists) ?: emptySet()
            p[my(LiveTvKeys.hiddenPlaylists, profileId)] = if (shown) cur - playlistId else cur + playlistId
        }
    }

    /** Shows playlist [playlistId] on the profile in use (for when it's hidden there with no other profiles to pick). */
    fun showPlaylistOnThisProfile(playlistId: String) = setPlaylistShownOn(playlistId, currentProfile, true)

    /** Favorites (or one of your own groups) now keeps your hand-made order even with Name / Number sort. */
    fun markOwnOrder(listId: String) = edit { p ->
        val cur = p.strSet(my(LiveTvKeys.ownOrderLists)) ?: emptySet()
        if (listId !in cur) p[my(LiveTvKeys.ownOrderLists)] = cur + listId
    }

    /** Stars a group (or takes the star off), for this profile. */
    fun setGroupFavorite(groupId: String, favorite: Boolean) = edit { p ->
        val cur = p.strSet(my(LiveTvKeys.favoriteGroups)) ?: emptySet()
        p[my(LiveTvKeys.favoriteGroups)] = if (favorite) cur + groupId else cur - groupId
    }

    fun toggleFavorite(key: String) = edit { p ->
        val cur = LiveTvCodec.decodeStringList(p.str(my(LiveTvKeys.favorites)))
        p[my(LiveTvKeys.favorites)] = LiveTvCodec.encodeStringList(if (key in cur) cur - key else cur + key)
    }

    /**
     * Pick favorites (several at once): of [inList], exactly [chosen] are favorites afterwards.
     * One save; favorites outside [inList] keep their place, new ones go at the end in list order.
     */
    fun setFavoritesIn(inList: List<String>, chosen: Set<String>) = edit { p ->
        val cur = LiveTvCodec.decodeStringList(p.str(my(LiveTvKeys.favorites)))
        val inSet = inList.toHashSet()
        val kept = cur.filter { it !in inSet || it in chosen }
        val keptSet = kept.toHashSet()
        p[my(LiveTvKeys.favorites)] = LiveTvCodec.encodeStringList(kept + inList.filter { it in chosen && it !in keptSet }.distinct())
    }

    fun moveFavorite(key: String, delta: Int) = edit { p ->
        val cur = LiveTvCodec.decodeStringList(p.str(my(LiveTvKeys.favorites))).toMutableList()
        val idx = cur.indexOf(key)
        if (idx < 0) return@edit
        val target = (idx + delta).coerceIn(0, cur.lastIndex)
        cur.removeAt(idx)
        cur.add(target, key)
        p[my(LiveTvKeys.favorites)] = LiveTvCodec.encodeStringList(cur)
    }

    fun clearFavorites() = edit { it[my(LiveTvKeys.favorites)] = LiveTvCodec.encodeStringList(emptyList()) }

    // ---------- Channels renamed in the playlist ----------
    // Everything kept per channel key, in every profile: favorites, recents, last channels,
    // hidden channels, groups you made, channel order and copies, reminders, and the per-channel
    // renames, logos, numbers, guide choices, picture shapes, audio and quality.

    private val keyLists = setOf(LiveTvKeys.favorites, LiveTvKeys.recent)
    private val keySingles = setOf(LiveTvKeys.lastChannel, LiveTvKeys.previousChannel)
    private val keyListMaps = setOf(LiveTvKeys.channelOrder, LiveTvKeys.channelCopies)
    private val keyMaps = setOf(
        LiveTvKeys.channelNames, LiveTvKeys.channelLogos, LiveTvKeys.channelNumbers, LiveTvKeys.epgOverrides,
        LiveTvKeys.pictureShapes, LiveTvKeys.channelAudio, LiveTvKeys.channelQuality
    )

    fun renamedChannelsChecked(): Boolean = _device.value.bool(LiveTvKeys.renamedChannelsChecked) == true

    fun setRenamedChannelsChecked() = editDevice { it[LiveTvKeys.renamedChannelsChecked] = true }

    /** Every channel key something is saved for (see above). Copies count as their original. */
    fun channelKeysInUse(): Set<String> {
        val out = HashSet<String>()
        fun collect(p: Map<String, PrefValue>) = p.forEach { (k, v) ->
            val base = k.replace(LiveTvKeys.PROFILE_SUFFIX, "")
            if (v is PrefValue.StringSet) {
                if (base == LiveTvKeys.hiddenChannels) v.value.forEach { out += ChannelPlacement.baseKeyOf(it) }
                return@forEach
            }
            val raw = (v as? PrefValue.Str)?.value ?: return@forEach
            when (base) {
                in keyLists -> LiveTvCodec.decodeStringList(raw).forEach { out += ChannelPlacement.baseKeyOf(it) }
                in keySingles -> raw.takeIf { it.isNotEmpty() }?.let { out += ChannelPlacement.baseKeyOf(it) }
                LiveTvKeys.customGroups -> LiveTvCodec.decodeCustomGroups(raw).forEach { g -> g.channelKeys.forEach { out += ChannelPlacement.baseKeyOf(it) } }
                in keyListMaps -> LiveTvCodec.decodeListMap(raw).values.forEach { list -> list.forEach { out += ChannelPlacement.baseKeyOf(it) } }
                LiveTvKeys.reminders -> LiveTvCodec.decodeReminders(raw).forEach { out += ChannelPlacement.baseKeyOf(it.channelKey) }
                in keyMaps -> LiveTvCodec.decodeStringMap(raw).keys.forEach { out += ChannelPlacement.baseKeyOf(it) }
            }
        }
        collect(_data.value)
        collect(_device.value)
        return out
    }

    /**
     * Moves everything saved for each old key ([moves]: old → new) to the new key, in every
     * profile, in one save. Where the new key already has its own value, that one is kept.
     */
    fun moveChannelKeys(moves: Map<String, String>) {
        if (moves.isEmpty()) return
        // A copy's tag moves with its original: same spot, new original tag.
        fun m(k: String): String {
            val group = ChannelPlacement.groupOf(k)
            return if (group != null) moves[ChannelPlacement.baseKeyOf(k)]?.let { ChannelPlacement.keyFor(it, group) } ?: k
                else moves[k] ?: k
        }
        fun movedKey(k: String): Boolean = m(k) != k
        fun <V> moveMap(map: Map<String, V>): Map<String, V> {
            val out = LinkedHashMap<String, V>()
            map.forEach { (k, v) -> if (!movedKey(k)) out[k] = v }
            map.forEach { (k, v) -> if (movedKey(k)) { val nk = m(k); if (nk !in out) out[nk] = v } }
            return out
        }
        fun moveIn(p: MutableMap<String, PrefValue>) {
            p.entries.toList().forEach { (k, v) ->
                val base = k.replace(LiveTvKeys.PROFILE_SUFFIX, "")
                if (v is PrefValue.StringSet) {
                    if (base != LiveTvKeys.hiddenChannels || v.value.none { movedKey(it) }) return@forEach
                    p[k] = v.value.mapTo(LinkedHashSet(), ::m)
                    return@forEach
                }
                val raw = (v as? PrefValue.Str)?.value ?: return@forEach
                // Only saved again when one of the moved keys is really in it.
                val moved: String? = when (base) {
                    in keyLists -> LiveTvCodec.decodeStringList(raw).takeIf { l -> l.any { movedKey(it) } }
                        ?.let { l -> LiveTvCodec.encodeStringList(l.map(::m).distinct()) }
                    in keySingles -> raw.takeIf { movedKey(it) }?.let { m(it) }
                    LiveTvKeys.customGroups -> LiveTvCodec.decodeCustomGroups(raw).takeIf { l -> l.any { g -> g.channelKeys.any { movedKey(it) } } }
                        ?.let { l -> LiveTvCodec.encodeCustomGroups(l.map { g -> g.copy(channelKeys = g.channelKeys.map(::m).distinct()) }) }
                    in keyListMaps -> LiveTvCodec.decodeListMap(raw).takeIf { mp -> mp.values.any { l -> l.any { movedKey(it) } } }
                        ?.let { mp -> LiveTvCodec.encodeListMap(mp.mapValues { (_, l) -> l.map(::m).distinct() }) }
                    LiveTvKeys.reminders -> LiveTvCodec.decodeReminders(raw).takeIf { l -> l.any { movedKey(it.channelKey) } }
                        ?.let { l -> LiveTvCodec.encodeReminders(l.map { it.copy(channelKey = m(it.channelKey)) }) }
                    in keyMaps -> LiveTvCodec.decodeStringMap(raw).takeIf { mp -> mp.keys.any { movedKey(it) } }
                        ?.let { mp -> LiveTvCodec.encodeStringMap(moveMap(mp)) }
                    else -> null
                }
                if (moved != null) p[k] = moved
            }
        }
        edit { moveIn(it) }
        editDevice { moveIn(it) }
    }

    /**
     * Copies made before they had tags of their own (saved as the original channel's tag)
     * are given their spot tags (see ChannelPlacement), in every profile: copies into
     * playlist groups, channels in groups of your own, and the saved order of a group a
     * copy sits in. A channel that was hidden stays hidden in every spot it was hidden
     * from (its new copy spots are hidden too, only for copies converted here, so nothing
     * reappears and a spot shown again by hand stays shown). Favorites, renames, numbers,
     * logos and guide choices stay on the original, which copies fall back to. Safe to run
     * again: spots already converted are left as they are. Returns how many spots changed.
     */
    fun convertCopiesToPlacements(channels: List<com.nuvio.app.features.livetv.model.LiveChannel>): Int {
        val homeGroupOf = channels.associate { it.key to it.groupId }
        var changed = 0
        edit { p ->
            val suffixes = p.keys.map { name -> LiveTvKeys.PROFILE_SUFFIX.find(name)?.value ?: "" }.distinct()
            for (suffix in suffixes) {
                val copiesName = LiveTvKeys.channelCopies + suffix
                val customName = LiveTvKeys.customGroups + suffix
                val orderName = LiveTvKeys.channelOrder + suffix
                val hiddenName = LiveTvKeys.hiddenChannels + suffix
                val copies = LiveTvCodec.decodeListMap(p.str(copiesName))
                val custom = LiveTvCodec.decodeCustomGroups(p.str(customName))
                if (copies.isEmpty() && custom.isEmpty()) continue
                // Spots converted in this run: (group id, original tag).
                val convertedNow = HashSet<Pair<String, String>>()
                val newCopies = copies.mapValues { (groupId, keys) ->
                    keys.map { k ->
                        if (ChannelPlacement.isPlacement(k)) k
                        else ChannelPlacement.keyFor(k, groupId).also { convertedNow += groupId to k; changed++ }
                    }
                }
                val newCustom = custom.map { g ->
                    g.copy(channelKeys = g.channelKeys.map { k ->
                        if (ChannelPlacement.isPlacement(k)) k
                        else ChannelPlacement.keyFor(k, g.id).also { convertedNow += g.id to k; changed++ }
                    })
                }
                if (newCopies != copies) p[copiesName] = LiveTvCodec.encodeListMap(newCopies)
                if (newCustom != custom) p[customName] = LiveTvCodec.encodeCustomGroups(newCustom)
                // A hidden original hid its copies too: keep those spots hidden (converted ones only).
                val hidden = p.strSet(hiddenName)
                if (!hidden.isNullOrEmpty() && convertedNow.isNotEmpty()) {
                    val added = convertedNow.filter { it.second in hidden }
                        .map { ChannelPlacement.keyFor(it.second, it.first) }
                    if (added.isNotEmpty()) p[hiddenName] = hidden + added
                }
                // Saved group order: a copy's place in its group keeps its place under its new tag.
                val order = LiveTvCodec.decodeListMap(p.str(orderName))
                if (order.isNotEmpty()) {
                    val newOrder = order.mapValues { (groupId, keys) ->
                        keys.map { k ->
                            if (ChannelPlacement.isPlacement(k)) k
                            else {
                                val spot = ChannelPlacement.keyFor(k, groupId)
                                if (spot in newCopies[groupId].orEmpty() && homeGroupOf[k] != groupId) spot else k
                            }
                        }
                    }
                    if (newOrder != order) p[orderName] = LiveTvCodec.encodeListMap(newOrder)
                }
            }
        }
        return changed
    }

    fun clearRecent() = edit { it[my(LiveTvKeys.recent)] = LiveTvCodec.encodeStringList(emptyList()) }

    /** Takes one channel out of Recently watched. */
    fun removeRecent(key: String) = edit { p ->
        val base = ChannelPlacement.baseKeyOf(key)
        p[my(LiveTvKeys.recent)] = LiveTvCodec.encodeStringList(
            LiveTvCodec.decodeStringList(p.str(my(LiveTvKeys.recent))).filter { it != base && it != key })
    }

    /** [addToRecent] false: adult channels, which never go in Recently watched. */
    fun recordWatched(key: String, addToRecent: Boolean = true) = edit { p ->
        // Last/previous/recent are kept on the original channel, whichever spot was watched.
        val base = ChannelPlacement.baseKeyOf(key)
        val last = p.str(my(LiveTvKeys.lastChannel))
        if (last != null && last != base) p[my(LiveTvKeys.previousChannel)] = last
        p[my(LiveTvKeys.lastChannel)] = base
        if (addToRecent) {
            val recent = LiveTvCodec.decodeStringList(p.str(my(LiveTvKeys.recent))).filter { it != base }
            p[my(LiveTvKeys.recent)] = LiveTvCodec.encodeStringList((listOf(base) + recent).take(30))
        }
    }

    fun setLastGroup(groupId: String) = edit { it[my(LiveTvKeys.lastGroup)] = groupId }

    // ---------- sync ----------

    /** Fires whenever anything in Live TV's stored data changes. */
    val changes: Flow<Unit> = combine(
        _data.map { data -> data.filterKeys { !LiveTvKeys.isDeviceLocalSettingKey(it) } }.distinctUntilChanged(),
        platformChanges,
    ) { _, _ -> }

    private fun randomId(length: Int): String {
        val alphabet = "0123456789abcdef"
        return buildString(length) { repeat(length) { append(alphabet[Random.nextInt(alphabet.length)]) } }
    }
}

/** The app's Live TV preferences. */
internal object LiveTvPreferences : LiveTvPreferencesStore() {
    override val usesPlatformVpnBackup: Boolean get() = true
}

internal const val DEFAULT_REMINDER_LEAD = 1

/** One profile's hidden channels and groups, and the channels it shows elsewhere anyway. */
data class HiddenView(val channels: Set<String>, val groups: Set<String>, val kept: Set<String> = emptySet())

/** Each profile's hidden channels and hidden groups (see [LiveTvPreferencesStore.hiddenEverywhere]). */
data class HiddenEverywhere(private val views: List<HiddenView>) {
    /**
     * True when no profile shows this channel (hidden itself, or its group is). A channel in
     * Favorites, in a group you made, or copied into another group is shown: its listings are
     * kept even when its own group is hidden.
     */
    fun hides(channelKey: String, groupId: String): Boolean =
        views.isNotEmpty() && views.all { v ->
            channelKey !in v.kept && (channelKey in v.channels || groupId in v.groups)
        }
}
