package com.nuvio.app.features.livetv.calendar

import com.nuvio.app.features.livetv.data.CivilTime
import com.nuvio.app.features.livetv.data.LiveTvTimeZones

enum class CalendarKind { EPISODE, MOVIE, GAME }

/** Tags beside an entry. */
enum class CalendarTag(val label: String) {
    NEW("New"),
    SERIES_PREMIERE("Series premiere"),
    SEASON_PREMIERE("Season premiere"),
    SEASON_FINALE("Season finale"),
    SERIES_FINALE("Series finale"),
    IN_THEATERS("In theaters"),
    AT_HOME("At home"),
    ON_DISC("On disc"),
    ON_TV("On TV"),
}

/** Why an entry is on your Calendar. */
enum class CalendarReason { LIBRARY, WATCHING, BELL, AIRING_TODAY,
    /** Nuvio's own Calendar follows it (your Trakt / Simkl / MDBList lists, Continue Watching). */
    LISTS }

/**
 * A show (or movie) on the Calendar's Following tab: one whose bell you rang, or one followed for
 * you (what you're watching, your Library, your lists), and why.
 */
data class CalendarFollowing(val follow: CalendarFollow, val reasons: Set<CalendarReason>) {
    val bell: Boolean get() = CalendarReason.BELL in reasons

    /** Why it's followed, for its tile; null for a bell. */
    val why: String?
        get() = when {
            bell -> null
            CalendarReason.WATCHING in reasons -> "Watching"
            CalendarReason.LIBRARY in reasons -> "Library"
            CalendarReason.LISTS in reasons -> "Your lists"
            else -> null
        }
}

data class CalendarEntry(
    /** Unique per entry. */
    val key: String,
    val kind: CalendarKind,
    /** Nuvio's id for the show or movie (IMDb "tt…" when known). */
    val contentId: String,
    /** "series" or "movie". */
    val type: String,
    val title: String,
    val poster: String?,
    val background: String?,
    val addonBaseUrl: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    /** The last episode when several come out together (a whole season at once). */
    val lastEpisode: Int? = null,
    val episodeTitle: String? = null,
    val episodeImage: String? = null,
    /** When it airs for you (null: only the day is known). */
    val airMs: Long? = null,
    /** Midnight (device time) of the day it airs in your time zone. */
    val dayMs: Long,
    /** The network or streaming service. */
    val network: String? = null,
    /** On a streaming service (no air time). */
    val streaming: Boolean = false,
    val tags: List<CalendarTag> = emptyList(),
    /** Movies: the other release ("In theaters Oct 2"). */
    val note: String? = null,
    val reasons: Set<CalendarReason> = emptySet(),
    /** You've watched it. */
    val watched: Boolean = false,
    /** You haven't reached it yet: its title and picture are hidden. */
    val spoiler: Boolean = false,
    val runtimeMin: Int? = null,
    /** What it's about (the episode's summary, the movie's overview). */
    val description: String? = null,
    /** Games: the Sports event id (the row is drawn as a Sports game card). */
    val eventId: String? = null,
    /** The unmodified TVmaze instant, kept when display follows a selected guide channel. */
    val listedAirMs: Long? = null,
    /** The local delayed-feed fallback to restore when the guide no longer contains it. */
    val plainAirMs: Long? = null,
    /** Exact portable movie-airing follow identity; separate from its movie metadata id. */
    val airingFollowId: String? = null,
    val airingChannelKey: String? = null,
    val airingStopMs: Long? = null,
) {
    val followed: Boolean get() = CalendarReason.BELL in reasons

    val episodeCode: String?
        get() = if (season == null || episode == null) null else buildString {
            append("S$season · E$episode")
            if (lastEpisode != null && lastEpisode > episode) append("–E$lastEpisode")
        }

    /** Nuvio's id for this episode ("tt123:2:5"). */
    val videoId: String?
        get() = if (season != null && episode != null && contentId.startsWith("tt")) "$contentId:$season:$episode" else null
}

/** A show (or movie) you follow: it's on the Calendar whether or not it's in your Library. */
data class CalendarFollow(
    /** Nuvio's id for it (usually the IMDb id, "tt…"). */
    val id: String,
    /** "series" or "movie". */
    val type: String,
    val name: String,
    val poster: String? = null,
    val background: String? = null,
    val imdbId: String? = null,
    val addonBaseUrl: String? = null,
    val addedAt: Long = 0L,
    val channelKey: String? = null,
    val channelName: String? = null,
    val startMs: Long = 0L,
    val stopMs: Long = 0L,
) {
    val isAiring: Boolean get() = type == "airing"
    companion object {
        fun airingId(channelKey: String, startMs: Long) = "air|$channelKey|$startMs"
    }
}

internal val CalendarEntry.sourceAirMs: Long? get() = listedAirMs ?: airMs
internal val CalendarEntry.noGuideAirMs: Long? get() = plainAirMs ?: airMs

/** A show taken off the Calendar. */
data class CalendarHidden(val id: String, val name: String)

/** Airing today: every show with a new episode on one day. */
data class AiringToday(
    val dayMs: Long? = null,
    val entries: List<CalendarEntry> = emptyList(),
    val loading: Boolean = false,
    val problem: String? = null,
)

/** What the Calendar shows. */
data class CalendarState(
    val entries: List<CalendarEntry> = emptyList(),
    /** Still looking up shows. */
    val loading: Boolean = false,
    /** Shows looked up so far / in all (while loading). */
    val progress: Pair<Int, Int>? = null,
    val updatedAt: Long = 0L,
    /** Shows and movies on the Calendar. */
    val showCount: Int = 0,
    val problem: String? = null,
)

/**
 * US networks air prime time at the same clock time on the East and West Coasts (the West gets a
 * delayed feed), but TVmaze gives the East Coast moment. On a phone set to Pacific (or Alaska /
 * Hawaii) time, a show listed for 8 pm Eastern is shown at 8 pm local; on Mountain time at 7 pm
 * ("8/7c"). Central and Eastern are left as they are.
 */
object CalendarAirTimes {
    private const val EASTERN = "America/New_York"
    private const val HOUR = 3_600_000L

    /** Hours to take off the listed clock time (0 = Pacific or further west, 1 = Mountain), or null: no change. */
    fun westShiftHours(now: Long, deviceZone: String = LiveTvTimeZones.SYSTEM): Int? {
        // The standard (winter) offset of the phone's zone: the smaller of its January and July offsets.
        val t = CivilTime.at(now, deviceZone)
        val jan = LiveTvTimeZones.offsetMs(deviceZone, CivilTime.toEpochMs(t.year, 1, 15, 12, 0, 0, LiveTvTimeZones.UTC))
        val jul = LiveTvTimeZones.offsetMs(deviceZone, CivilTime.toEpochMs(t.year, 7, 15, 12, 0, 0, LiveTvTimeZones.UTC))
        val std = minOf(jan, jul) / HOUR
        return when {
            std in -11L..-8L -> 0
            std == -7L -> 1
            else -> null
        }
    }

    /**
     * The time [listedMs] airs here: the same clock time (less the west shift) when the show is on
     * an East Coast network, otherwise [listedMs] as it is.
     */
    fun local(listedMs: Long?, networkZone: String?, streaming: Boolean): Long? = local(listedMs, networkZone, null, streaming)

    fun local(listedMs: Long?, networkZone: String?, scheduleTime: String?, streaming: Boolean,
        deviceZone: String = LiveTvTimeZones.SYSTEM): Long? {
        if (listedMs == null || streaming) return listedMs
        val shift = westShiftHours(listedMs, deviceZone) ?: return listedMs
        val east = CivilTime.at(listedMs, EASTERN)
        val isEast = if (!networkZone.isNullOrBlank()) {
            networkZone.startsWith("America/") && LiveTvTimeZones.isKnown(networkZone) &&
                LiveTvTimeZones.offsetMs(networkZone, listedMs) == LiveTvTimeZones.offsetMs(EASTERN, listedMs)
        } else {
            val parts = scheduleTime?.split(':')
            parts?.size == 2 && parts[0].toIntOrNull() == east.hour && parts[1].toIntOrNull() == east.minute
        }
        if (!isEast) return listedMs
        return CivilTime.toEpochMs(east.year, east.month, east.day, east.hour - shift, east.minute, east.second, deviceZone)
    }
}
