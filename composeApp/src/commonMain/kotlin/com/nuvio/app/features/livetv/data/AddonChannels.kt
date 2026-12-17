package com.nuvio.app.features.livetv.data

import com.nuvio.app.features.addons.AddonCatalog
import com.nuvio.app.features.addons.ManagedAddon
import com.nuvio.app.core.network.API_RESPONSE_MAX_BYTES
import com.nuvio.app.features.addons.httpGetRawForPlaylistRefresh
import com.nuvio.app.features.addons.httpRequestRaw
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.model.LiveTvClock
import com.nuvio.app.features.livetv.model.LiveTvLoadReport
import com.nuvio.app.features.livetv.model.PlaylistSource
import io.ktor.http.decodeURLQueryComponent
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Channel lists from installed add-ons (CNCVerse Bridge's "Clown IPTV", "EasyPlay Live TV"…),
 * used as playlists in Live TV.
 *
 * An add-on doesn't hand out channel links up front: it gives a list of channels, and the links
 * for one channel only when asked. So the saved playlist holds an [isRef] placeholder for each
 * channel ("addon-ref:…", what to ask the add-on for), and the player, Multiview and recordings
 * ask for the real link right before they open it ([pick]).
 */
object AddonChannels {
    private const val PREFIX = "addon-ref:"

    /** At most this many channels from one list (a runaway add-on can't fill the phone's memory). */
    private const val MAX_CHANNELS = 30_000
    /** Pages read per group (or per list, when it has no groups): enough for a 30,000 list at 200 a page. */
    private const val MAX_PAGES = 150
    /** Channels asked for per page from add-ons whose lists take a "limit" (PenguPlay's 200 otherwise). */
    private const val PAGE_LIMIT = 2000
    /**
     * Channels asked for per page of a list's own guide: guide pages carry each channel's shows
     * too (several times bigger than list pages), so fewer at once keeps each page well under the
     * download cap and small enough for low-memory phones (PenguPlay: ~11,700 channels with a guide).
     */
    private const val GUIDE_PAGE_LIMIT = 1000
    /**
     * Background requests (lists, guides) to one add-on server per minute. Add-ons on the internet
     * limit how often they're asked (PenguPlay: 15 a minute); this stays under that and leaves room
     * for tuning channels, which never wait. Add-ons on this device or the home network aren't paced.
     */
    private const val BACKGROUND_PER_MINUTE = 12
    /** Groups read at the same time: quick, without swamping an add-on running on this device. */
    private const val PARALLEL = 4
    /** How long a channel's links are reused (switching back, retrying) before asking again. */
    private const val LINKS_TTL_MS = 3 * 60_000L

    private val TYPES = setOf("tv", "channel", "channels", "live")
    private val NOT_CHANNELS = listOf("highlight", "replay", "recap", "catchup", "catch-up", "vod", "movie", "series")
    // "Support us" / donation entries in a stream list aren't the channel.
    private val NOT_A_STREAM = Regex("(?i)support us|donat|buy me a coffee|patreon|ko-fi")
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** One channel list an add-on offers, as shown when adding one. */
    data class ListChoice(val addon: ManagedAddon, val catalog: AddonCatalog) {
        val listName: String get() = cleanName(catalog.name).ifBlank { catalog.id }
        val addonName: String get() = addon.displayTitle
    }

    /** A channel's link, as the add-on gave it. */
    data class Link(val url: String, val headers: Map<String, String>)

    /** The add-on couldn't be reached, or had no link for the channel. Its message is shown as is. */
    class AddonLinkException(message: String) : Exception(message)

    // ------------------------------------------------------------------ which lists

    /**
     * The channel lists the installed add-ons offer: lists of live TV channels ("tv" or "channel"
     * type) that can be read without filling anything in (a country to pick from is fine, it
     * becomes the groups). Replay and highlight lists are left out: those are videos, not channels.
     */
    fun channelLists(addons: List<ManagedAddon>): List<ListChoice> = addons.flatMap { a ->
        a.manifest?.catalogs.orEmpty().filter { isChannelList(it) }.map { ListChoice(a, it) }
    }

    fun isChannelList(c: AddonCatalog): Boolean {
        if (c.type.lowercase() !in TYPES) return false
        if (c.extra.any { it.isRequired && !it.name.equals("genre", true) && !it.name.equals("skip", true) }) return false
        val t = (c.id + " " + c.name).lowercase()
        return NOT_CHANNELS.none { t.contains(it) }
    }

    /** "Clown IPTV (tv)" → "Clown IPTV"; emoji and symbols at the start dropped ("⚡SportzX…"). */
    fun cleanName(name: String): String = name
        .replace(Regex("\\s*\\((tv|channel|channels|live)\\)\\s*$", RegexOption.IGNORE_CASE), "")
        .replace(Regex("^[^\\p{L}\\p{N}]+"), "")
        .trim()

    /** The same add-on, whether its address was saved with "/manifest.json" or without (the TV app saves it without). */
    fun sameAddon(a: String, b: String): Boolean = split(a) == split(b)

    // ------------------------------------------------------------------ finding a list again

    /** Where a list is found now, when its saved address or id stopped working. */
    data class Moved(val url: String, val type: String, val catalog: String)

    /**
     * Finds a list again after an update failed because the add-on changed: a new address (an
     * add-on reinstalled with new settings, like PenguPlay's) or a list renamed inside it. Looks in
     * the saved add-on first, then in the installed add-ons: the one offering the same list, then
     * the same add-on. Returns null when it isn't anywhere else, or nothing changed.
     */
    suspend fun relocate(pl: PlaylistSource, installed: List<ManagedAddon>): Moved? {
        val oldManifest = try { fetch(manifestUrl(pl.url)) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { null }
        oldManifest?.let { m ->
            findCatalog(m, pl)?.let { c ->
                val moved = Moved(pl.url, c.str("type").orEmpty(), c.str("id").orEmpty())
                return moved.takeIf { it.catalog != pl.addonCatalog || !it.type.equals(pl.addonType, true) }
            }
        }
        val oldId = oldManifest?.str("id")?.trim()?.ifBlank { null }
        val host = hostOf(split(pl.url).first)
        fun rank(a: ManagedAddon): Int = when {
            a.manifest?.catalogs.orEmpty().any { it.id == pl.addonCatalog && it.type.equals(pl.addonType, true) } -> 0
            oldId != null && a.manifest?.id == oldId -> 1
            hostOf(split(a.manifestUrl).first) == host -> 2
            else -> 9
        }
        val candidates = installed
            .filter { it.enabled && !sameAddon(it.manifestUrl, pl.url) && rank(it) < 9 }
            .sortedBy { rank(it) }
            .take(3)
        for (a in candidates) {
            val m = try { fetch(manifestUrl(a.manifestUrl)) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { null } ?: continue
            findCatalog(m, pl)?.let { c -> return Moved(a.manifestUrl, c.str("type").orEmpty(), c.str("id").orEmpty()) }
        }
        return null
    }

    /**
     * The list in [manifest]: same id and type, else a channel list with the same name. (Never just
     * "the other list": a list that's really gone mustn't quietly turn into a different one.)
     */
    private fun findCatalog(manifest: JsonObject, pl: PlaylistSource): JsonObject? {
        val all = (manifest["catalogs"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        all.firstOrNull { it.str("id") == pl.addonCatalog && it.str("type").equals(pl.addonType, true) }?.let { return it }
        val name = cleanName(pl.name)
        return all.filter { isChannelList(it) }.firstOrNull { cleanName(it.str("name").orEmpty()).equals(name, true) }
    }

    /** [isChannelList] for a list as the add-on's details describe it. */
    private fun isChannelList(c: JsonObject): Boolean {
        if (c.str("type").orEmpty().lowercase() !in TYPES) return false
        (c["extra"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.forEach { e ->
            val n = e.str("name").orEmpty()
            val required = (e["isRequired"] as? JsonPrimitive)?.contentOrNull == "true"
            if (required && !n.equals("genre", true) && !n.equals("skip", true)) return false
        }
        (c["extraRequired"] as? JsonArray).orEmpty().forEach { r ->
            val n = (r as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (!n.equals("genre", true) && !n.equals("skip", true)) return false
        }
        val t = (c.str("id").orEmpty() + " " + c.str("name").orEmpty()).lowercase()
        return NOT_CHANNELS.none { t.contains(it) }
    }

    // ------------------------------------------------------------------ reading a list

    private data class Meta(val id: String, val type: String, val name: String, val logo: String?, val genre: String?)

    /** What [download] found: the groups in the add-on's order, and whether the list brings its own guide. */
    class Downloaded(val order: List<String>, val guide: Boolean)

    /**
     * The list's channels as M3U lines (handed to [emit] one by one), in the add-on's group
     * order, which is also returned. Groups come from the list's own choices (countries,
     * "24/7"…); a list without them is one group, named after the channels' own genre when they
     * say one. Throws when nothing could be read at all. Also says whether the list brings its
     * own guide.
     */
    suspend fun download(pl: PlaylistSource, emit: (String) -> Unit): Downloaded {
        val manifest = try { fetch(manifestUrl(pl.url)) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) {
            LiveTvLoadReport.add("Add-on list \"${pl.name}\": the add-on's details couldn't be read (${reason(e)})")
            throw unreachable(pl.name, e)
        }
        val catalog = (manifest["catalogs"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .firstOrNull { it.str("id") == pl.addonCatalog && it.str("type").equals(pl.addonType, true) }
            ?: throw AddonLinkException("The add-on no longer offers \"${pl.name}\". It may have been changed or removed.")
        val genres = genreOptions(catalog)
        val limit = pageLimit(catalog)
        val totalLock = Mutex()
        var seenTotal = HashSet<String>()
        var failures = 0
        var firstError: Throwable? = null
        val gate = Semaphore(PARALLEL)
        var groups: List<Pair<String, List<Meta>>> = coroutineScope {
            (genres.ifEmpty { listOf<String?>(null) }).map { genre ->
                async {
                    gate.withPermit {
                        val result = try {
                            Result.success(readAll(pl, genre, seenTotal, totalLock, limit = limit))
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            Result.failure(e)
                        }
                        result.exceptionOrNull()?.let { e -> totalLock.withLock { failures++; if (firstError == null) firstError = e } }
                        (genre ?: "") to result.getOrDefault(emptyList())
                    }
                }
            }.awaitAll()
        }
        firstError?.let {
            LiveTvLoadReport.add("Add-on list \"${pl.name}\": $failures of ${genres.size.coerceAtLeast(1)} request(s) failed (${reason(it)})")
        }
        // Nothing came back the usual way, but the list can also be asked for one day (lists with
        // their own guide, like PenguPlay's "Channels - TV"): that answer lists the same channels.
        if (groups.all { it.second.isEmpty() } && "date" in extraNames(catalog)) {
            seenTotal = HashSet()
            val byDay = try {
                Result.success(readAll(pl, null, seenTotal, totalLock, date = utcDate(LiveTvClock.nowMs()), limit = limit))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
            val metas = byDay.getOrDefault(emptyList())
            LiveTvLoadReport.add("Add-on list \"${pl.name}\": asked for today's list instead: " +
                (byDay.exceptionOrNull()?.let { "failed too (${reason(it)})" } ?: "${metas.size} channels"))
            if (metas.isNotEmpty()) {
                groups = listOf("" to metas)
                failures = 0
            } else if (byDay.isFailure) failures++
        }
        if (groups.all { it.second.isEmpty() } && failures > 0) throw unreachable(pl.name, firstError)
        val order = ArrayList<String>()
        var count = 0
        emit("#EXTM3U")
        for ((genre, metas) in groups) {
            for (m in metas) {
                val group = genre.ifBlank { m.genre ?: pl.name }
                if (group !in order) order += group
                val line = StringBuilder("#EXTINF:-1 tvg-name=\"").append(attr(m.name)).append('"')
                m.logo?.let { line.append(" tvg-logo=\"").append(attr(it)).append('"') }
                line.append(" group-title=\"").append(attr(group)).append('"')
                line.append(',').append(m.name.replace('\n', ' ').replace('\r', ' '))
                emit(line.toString())
                emit(ref(pl.url, m.type.ifBlank { pl.addonType }, m.id))
                count++
            }
        }
        LiveTvLoadReport.add("Add-on list \"${pl.name}\": $count channels in ${order.size} group(s)" +
            (if (failures > 0) ", $failures group(s) couldn't be read" else ""))
        val guide = hasGuide(manifest, catalog)
        if (guide) LiveTvLoadReport.add("Add-on list \"${pl.name}\": brings its own guide")
        return Downloaded(order, guide)
    }

    private fun genreOptions(catalog: JsonObject): List<String> {
        (catalog["extra"] as? JsonArray)?.mapNotNull { it as? JsonObject }?.forEach { e ->
            if (!e.str("name").equals("genre", true)) return@forEach
            return (e["options"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.ifBlank { null } }.distinct()
        }
        // Older add-ons list their genres as "genres" next to "extraSupported".
        val supported = (catalog["extraSupported"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        if (supported.none { it.equals("genre", true) }) return emptyList()
        return (catalog["genres"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.ifBlank { null } }.distinct()
    }

    /** Every page of one group (or of the whole list): until a page is empty or brings nothing new. */
    private suspend fun readAll(
        pl: PlaylistSource, genre: String?, seenTotal: MutableSet<String>, totalLock: Mutex,
        date: String? = null, limit: Int? = null
    ): List<Meta> {
        val list = ArrayList<Meta>()
        val seen = HashSet<String>()
        var skip = 0
        for (page in 0 until MAX_PAGES) {
            val extra = buildList {
                genre?.let { add("genre" to it) }
                date?.let { add("date" to it) }
                if (skip > 0 || limit != null) add("skip" to skip.toString())
                limit?.let { add("limit" to it.toString()) }
            }
            val obj = try { fetch(catalogUrl(pl.url, pl.addonType, pl.addonCatalog, extra)) } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (page == 0) throw e
                // A later page that fails: keep the channels already read instead of losing the whole list.
                LiveTvLoadReport.add("Add-on list \"${pl.name}\"${genre?.let { " ($it)" } ?: ""}: page ${page + 1} couldn't be read (${reason(e)}); kept the ${list.size} channels read before it")
                break
            }
            val metas = (obj["metas"] as? JsonArray) ?: (obj["metasDetailed"] as? JsonArray) ?: JsonArray(emptyList())
            var added = 0
            var full = false
            for (el in metas) {
                val m = el as? JsonObject ?: continue
                val id = m.str("id")?.trim()?.ifBlank { null } ?: continue
                val name = m.str("name")?.trim()?.ifBlank { null } ?: continue
                if (!seen.add(id)) continue
                added++
                full = totalLock.withLock {
                    if (seenTotal.size >= MAX_CHANNELS) true else { seenTotal += id; false }
                }
                if (full) break
                val logo = (m.str("logo")?.ifBlank { null } ?: m.str("poster"))?.trim()
                    ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                val ownGenre = ((m["genres"] as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull?.trim()?.ifBlank { null }
                list += Meta(id, m.str("type")?.trim().orEmpty(), name, logo, ownGenre)
            }
            if (metas.isEmpty() || added == 0 || full) break
            skip += metas.size
        }
        return list
    }

    // ------------------------------------------------------------------ the add-on's own guide

    /** Days asked for at most (an add-on usually has a day or two, a few have a week). */
    private const val MAX_GUIDE_DAYS = 9
    /** Pages read per day, for guides that come in pages (30,000 channels at 200 a page). */
    private const val MAX_GUIDE_PAGES = 150
    private const val DAY_MS = 24 * 60 * 60_000L

    /**
     * Whether a list brings its own guide (Stremio's native EPG): the add-on says it provides one
     * and the list can be asked for a day ("date"). Its channels then get their listings from the
     * add-on itself, matched by the channel's own id rather than by name.
     */
    private fun hasGuide(manifest: JsonObject, catalog: JsonObject): Boolean {
        val hint = ((manifest["behaviorHints"] as? JsonObject)?.get("epgProvider") as? JsonPrimitive)?.contentOrNull
        if (!hint.equals("true", true)) return false
        return "date" in extraNames(catalog)
    }

    /** Channels to ask for per page: lots at once when the list takes a "limit", else the add-on's own page size. */
    private fun pageLimit(catalog: JsonObject): Int? = if ("limit" in extraNames(catalog)) PAGE_LIMIT else null

    private fun extraNames(catalog: JsonObject): Set<String> {
        val names = HashSet<String>()
        (catalog["extra"] as? JsonArray)?.forEach { e -> (e as? JsonObject)?.str("name")?.lowercase()?.let { names += it } }
        (catalog["extraSupported"] as? JsonArray)?.forEach { e -> (e as? JsonPrimitive)?.contentOrNull?.lowercase()?.let { names += it } }
        return names
    }

    /** The add-on's id for an add-on channel (what its guide lists the channel under), or null. */
    fun channelId(url: String?): String? = if (isRef(url)) decode(url!!)?.id else null

    private class Show(val start: Long, val stop: Long, val title: String, val desc: String?, val category: String?, val image: String?)

    /**
     * The list's own guide as XMLTV lines (handed to [emit]), so it goes through the same storage
     * and matching as any guide. Each day between [fromMs] and [toMs] is asked for (Stremio's
     * days are UTC days); shows are listed under the channel's own add-on id. Returns how many
     * shows were written. Throws when the add-on couldn't be reached at all.
     */
    suspend fun writeGuide(pl: PlaylistSource, fromMs: Long, toMs: Long, emit: (String) -> Unit): Int {
        val manifest = try { fetch(manifestUrl(pl.url)) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { throw unreachable(pl.name, e) }
        val catalog = (manifest["catalogs"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .firstOrNull { it.str("id") == pl.addonCatalog && it.str("type").equals(pl.addonType, true) }
            ?: throw AddonLinkException("The add-on no longer offers \"${pl.name}\". It may have been changed or removed.")
        val limit = pageLimit(catalog)?.let { GUIDE_PAGE_LIMIT }
        // Add-on guides hold today and the days ahead, not weeks back: start no earlier than yesterday,
        // so a long "past hours" setting doesn't use up the days asked for on days that are empty.
        val startMs = maxOf(fromMs, LiveTvClock.nowMs() - DAY_MS)
        var d = startMs - startMs.mod(DAY_MS)
        val channels = LinkedHashMap<String, Pair<String, String?>>()
        val shows = HashMap<String, MutableMap<Long, Show>>()
        var answered = 0
        var lastError: Throwable? = null
        var emptyAhead = 0
        var days = 0
        while (d < toMs && days < MAX_GUIDE_DAYS) {
            val date = utcDate(d)
            val before = shows.values.sumOf { it.size }
            var skip = 0
            var gotDay = false
            // A day's guide can come in pages like the list (PenguPlay: 200 channels a page), even
            // when the add-on doesn't say so: asked until a page is empty, repeats or fails.
            val dayIds = HashSet<String>()
            for (page in 0 until MAX_GUIDE_PAGES) {
                val extra = buildList {
                    add("date" to date)
                    if (skip > 0 || limit != null) add("skip" to skip.toString())
                    limit?.let { add("limit" to it.toString()) }
                }
                val obj = try {
                    fetch(catalogUrl(pl.url, pl.addonType, pl.addonCatalog, extra))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    lastError = e
                    if (page > 0) LiveTvLoadReport.add("Add-on guide \"${pl.name}\" $date: page ${page + 1} couldn't be read (${reason(e)}); kept the pages before it")
                    break
                }
                gotDay = true
                val metas = (obj["metasDetailed"] as? JsonArray) ?: (obj["metas"] as? JsonArray) ?: JsonArray(emptyList())
                if (metas.isEmpty()) break
                var newIds = 0
                for (el in metas) {
                    val m = el as? JsonObject ?: continue
                    val id = m.str("id")?.trim()?.ifBlank { null } ?: continue
                    if (dayIds.add(id)) newIds++
                    if (id !in channels) channels[id] = m.str("name")?.trim().orEmpty() to
                        (m.str("logo")?.ifBlank { null } ?: m.str("poster"))?.trim()?.ifBlank { null }
                    val videos = m["videos"] as? JsonArray ?: continue
                    val list = shows.getOrPut(id) { HashMap() }
                    for (vEl in videos) {
                        val v = vEl as? JsonObject ?: continue
                        val start = time(v["startTime"]) ?: continue
                        val stop = time(v["endTime"]) ?: continue
                        if (stop <= start) continue
                        val title = (v.str("title")?.trim()?.ifBlank { null } ?: v.str("name")?.trim()?.ifBlank { null }) ?: continue
                        list[start] = Show(
                            start, stop, title,
                            (v.str("overview")?.trim()?.ifBlank { null } ?: v.str("description")?.trim()?.ifBlank { null }),
                            ((v["genres"] as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull?.trim()?.ifBlank { null },
                            v.str("thumbnail")?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                        )
                    }
                }
                if (newIds == 0) break
                skip += metas.size
            }
            if (gotDay) answered++
            // Past today, two days in a row with nothing: the add-on's guide ends there.
            val added = shows.values.sumOf { it.size } - before
            if (d > LiveTvClock.nowMs() && added == 0) { if (++emptyAhead >= 2) break } else emptyAhead = 0
            d += DAY_MS
            days++
        }
        if (answered == 0) {
            LiveTvLoadReport.add("Add-on guide \"${pl.name}\": no day could be read (${lastError?.let { reason(it) } ?: "no answer"})")
            throw unreachable(pl.name, lastError)
        }
        var count = 0
        emit("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<tv>\n")
        for ((id, info) in channels) {
            val sb = StringBuilder("<channel id=\"").append(xml(id)).append("\"><display-name>").append(xml(info.first.ifBlank { id })).append("</display-name>")
            info.second?.takeIf { it.startsWith("http://") || it.startsWith("https://") }?.let { sb.append("<icon src=\"").append(xml(it)).append("\"/>") }
            emit(sb.append("</channel>\n").toString())
        }
        for ((id, list) in shows) for (s in list.values.sortedBy { it.start }) {
            val sb = StringBuilder("<programme channel=\"").append(xml(id)).append("\" start=\"").append(xmltvTime(s.start))
                .append("\" stop=\"").append(xmltvTime(s.stop)).append("\"><title>").append(xml(s.title)).append("</title>")
            s.desc?.let { sb.append("<desc>").append(xml(it)).append("</desc>") }
            s.category?.let { sb.append("<category>").append(xml(it)).append("</category>") }
            s.image?.let { sb.append("<icon src=\"").append(xml(it)).append("\"/>") }
            emit(sb.append("</programme>\n").toString())
            count++
        }
        emit("</tv>\n")
        LiveTvLoadReport.add("Add-on guide \"${pl.name}\": $count shows for ${shows.count { it.value.isNotEmpty() }} of ${channels.size} channels over $answered day(s)")
        return count
    }

    private fun xml(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        .replace('\n', ' ').replace('\r', ' ')

    private val ISO = Regex("""^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2})(?::(\d{2}))?(?:[.,]\d+)?\s*(Z|[+-]\d{2}:?\d{2})?$""", RegexOption.IGNORE_CASE)

    /** An ISO 8601 time ("2026-09-12T18:00:00.000Z", "…+01:00"; UTC when it has no offset) or epoch time (seconds or ms). */
    private fun time(el: kotlinx.serialization.json.JsonElement?): Long? {
        val raw = (el as? JsonPrimitive)?.contentOrNull?.trim()?.ifBlank { null } ?: return null
        raw.toLongOrNull()?.let { return if (it < 100_000_000_000L) it * 1000 else it }
        val m = ISO.matchEntire(raw) ?: return null
        val g = m.groupValues
        val zone = g[7].let { z -> if (z.isEmpty() || z.equals("Z", true)) "+0000" else z.replace(":", "") }
        return XmltvParser.parseTime("${g[1]}${g[2]}${g[3]}${g[4]}${g[5]}${g[6].ifEmpty { "00" }} $zone")
    }

    /** Year, month, day (UTC) for a time. */
    private fun civil(ms: Long): Triple<Int, Int, Int> {
        val z = ms.floorDiv(DAY_MS) + 719_468
        val era = (if (z >= 0) z else z - 146_096) / 146_097
        val doe = z - era * 146_097
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val day = (doy - (153 * mp + 2) / 5 + 1).toInt()
        val month = (if (mp < 10) mp + 3 else mp - 9).toInt()
        val year = (yoe + era * 400 + (if (month <= 2) 1 else 0)).toInt()
        return Triple(year, month, day)
    }

    private fun two(n: Int) = n.toString().padStart(2, '0')

    private fun utcDate(ms: Long): String = civil(ms).let { (y, m, d) -> "$y-${two(m)}-${two(d)}" }

    private fun xmltvTime(ms: Long): String {
        val (y, mo, d) = civil(ms)
        val secs = ms.mod(DAY_MS) / 1000
        return "$y${two(mo)}${two(d)}${two((secs / 3600).toInt())}${two(((secs / 60) % 60).toInt())}${two((secs % 60).toInt())} +0000"
    }

    // ------------------------------------------------------------------ links

    fun isRef(url: String?): Boolean = url?.startsWith(PREFIX) == true

    private data class Ref(val base: String, val type: String, val id: String)

    // Parts are encoded, so the "/" between them can't be mistaken for one inside a part (and
    // there's no "|", which playlists use to add headers to a link).
    private fun ref(base: String, type: String, id: String): String =
        PREFIX + listOf(base, type, id).joinToString("/") { it.encodeURLParameter() }

    private fun decode(url: String): Ref? = runCatching {
        val parts = url.removePrefix(PREFIX).split('/')
        if (parts.size != 3) return null
        Ref(parts[0].decodeURLQueryComponent(), parts[1].decodeURLQueryComponent(), parts[2].decodeURLQueryComponent())
    }.getOrNull()

    private class Cached(val at: Long, val links: List<Link>)
    private val cacheLock = Mutex()
    private val cache = HashMap<String, Cached>()

    /**
     * The link to open for an add-on channel: its first one, or on a later try ([attempt]) the
     * next one, so a dead link doesn't stop the channel. Asked again once every link was tried or
     * the answer is a few minutes old. Throws [AddonLinkException] with a message to show.
     */
    suspend fun pick(channel: LiveChannel, attempt: Int = 0): Link {
        val r = decode(channel.url) ?: throw AddonLinkException("This channel's add-on details are damaged. Update the playlist.")
        val now = LiveTvClock.nowMs()
        val cached = cacheLock.withLock { cache[channel.url] }?.takeIf { now - it.at < LINKS_TTL_MS && attempt < it.links.size }
        val links = cached?.links ?: fetchLinks(r, channel.sourceName.ifBlank { "this add-on" }).also { found ->
            cacheLock.withLock {
                if (cache.size > 300) cache.clear()
                cache[channel.url] = Cached(now, found)
            }
        }
        if (links.isEmpty()) throw AddonLinkException("${channel.name} has no link at the moment. Try again later or pick another channel.")
        return links[attempt.coerceAtLeast(0) % links.size]
    }

    /** How many links the add-on gave for a channel the last time it was asked (0: not asked lately). */
    suspend fun knownLinks(channel: LiveChannel): Int = cacheLock.withLock { cache[channel.url]?.links?.size ?: 0 }

    /** Forget a channel's links (they all failed): the next try asks the add-on again. */
    suspend fun forget(channel: LiveChannel) { cacheLock.withLock { cache.remove(channel.url) } }

    private suspend fun fetchLinks(r: Ref, listName: String): List<Link> {
        val (path, query) = split(r.base)
        val url = "$path/stream/${enc(r.type)}/${enc(r.id)}.json$query"
        val obj = try { fetch(url, background = false) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { throw unreachable(listName, e) }
        return (obj["streams"] as? JsonArray).orEmpty().mapNotNull { el ->
            val s = el as? JsonObject ?: return@mapNotNull null
            val link = s.str("url")?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return@mapNotNull null
            val info = listOfNotNull(s.str("name"), s.str("title"), s.str("description")).joinToString(" ")
            if (NOT_A_STREAM.containsMatchIn(info)) return@mapNotNull null
            val headers = (((s["behaviorHints"] as? JsonObject)?.get("proxyHeaders") as? JsonObject)?.get("request") as? JsonObject)
                ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { k to it } }?.toMap().orEmpty()
            Link(link, headers)
        }.distinctBy { it.url }
    }

    /** The message for a link that couldn't be got (the player and Multiview show it). */
    fun failureMessage(e: Throwable, channel: LiveChannel): String =
        (e as? AddonLinkException)?.message ?: unreachable(channel.sourceName.ifBlank { "this add-on" }, e).message.orEmpty()

    /** Why a request to an add-on failed, in a few words for the report. */
    private fun reason(e: Throwable): String {
        val kind = e::class.simpleName.orEmpty()
        return when {
            e is TooManyRequests -> "asked too often"
            kind.contains("Timeout", true) || kind.contains("InterruptedIO") -> "no answer in time"
            kind.contains("Connect") -> "couldn't connect"
            kind.contains("UnknownHost") -> "address not found"
            e is kotlinx.serialization.SerializationException -> "answer wasn't readable"
            else -> e.message?.takeIf { it.isNotBlank() }?.take(120) ?: kind
        }
    }

    private fun unreachable(listName: String, cause: Throwable?): AddonLinkException {
        if (cause is AddonLinkException) return cause
        return AddonLinkException("Couldn't reach the add-on for $listName. If it's an app on this device (like CNCVerse Bridge), make sure it's running, then try again.")
    }

    // ------------------------------------------------------------------ addresses

    /** The add-on's address without "/manifest.json", and its "?…" part (some add-ons keep settings there). */
    private fun split(baseUrl: String): Pair<String, String> {
        val clean = baseUrl.trim().trimEnd('/')
        val q = clean.indexOf('?')
        var path = if (q >= 0) clean.substring(0, q).trimEnd('/') else clean
        if (path.endsWith("/manifest.json", true)) path = path.dropLast("/manifest.json".length)
        return path to (if (q >= 0) clean.substring(q) else "")
    }

    private fun manifestUrl(base: String): String = split(base).let { (p, q) -> "$p/manifest.json$q" }

    private fun catalogUrl(base: String, type: String, id: String, extra: List<Pair<String, String>>): String {
        val (path, query) = split(base)
        val args = if (extra.isEmpty()) "" else "/" + extra.joinToString("&") { enc(it.first) + "=" + enc(it.second) }
        return "$path/catalog/${enc(type)}/${enc(id)}$args.json$query"
    }

    private fun enc(s: String): String = s.encodeURLParameter()

    private fun attr(s: String): String = s.replace('"', '\'').replace('\n', ' ').replace('\r', ' ')

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    // ------------------------------------------------------------------ pacing

    /** The add-on said it's being asked too often ("too many requests"). */
    private class TooManyRequests(val retryAfterSec: Long?) : Exception("HTTP 429")

    private val paceLock = Mutex()
    /** Request times per add-on server (last minute), and when a server that said "too many" may be asked again. */
    private val recent = HashMap<String, ArrayDeque<Long>>()
    private val holdUntil = HashMap<String, Long>()
    private val gates = HashMap<String, Mutex>()

    private fun hostOf(url: String): String =
        runCatching { io.ktor.http.Url(url).host.lowercase() }.getOrNull()?.ifBlank { null } ?: url

    /** An add-on on this device or the home network (CNCVerse Bridge…): asked as fast as it answers. */
    private fun isLocal(host: String): Boolean =
        host == "localhost" || host == "::1" || host.startsWith("127.") || host.startsWith("10.") ||
            host.startsWith("192.168.") || Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(host) || host.endsWith(".local")

    private fun prune(q: ArrayDeque<Long>, now: Long) { while (q.isNotEmpty() && now - q.first() >= 60_000L) q.removeFirst() }

    /** Waits until a background request to [host] keeps it under its limit, then counts it. */
    private suspend fun pace(host: String) {
        if (isLocal(host)) return
        val gate = paceLock.withLock { gates.getOrPut(host) { Mutex() } }
        gate.withLock {
            while (true) {
                val wait = paceLock.withLock {
                    val now = LiveTvClock.nowMs()
                    val hold = (holdUntil[host] ?: 0L) - now
                    if (hold > 0) return@withLock hold
                    val q = recent.getOrPut(host) { ArrayDeque() }
                    prune(q, now)
                    if (q.size < BACKGROUND_PER_MINUTE) { q.addLast(now); 0L } else q.first() + 60_000L - now + 50
                }
                if (wait <= 0) return
                kotlinx.coroutines.delay(wait)
            }
        }
    }

    /**
     * One request to an add-on. Background ones (lists, guides) are paced per server, wait and
     * try again when the add-on says "too many requests", and try once more after any other
     * failure (some add-ons miss the odd request). Tuning a channel ([background] false) never waits.
     */
    private suspend fun fetch(url: String, background: Boolean = true): JsonObject {
        val host = hostOf(url)
        var busyTries = 0
        var retried = false
        while (true) {
            if (background) pace(host) else paceLock.withLock {
                val now = LiveTvClock.nowMs()
                recent.getOrPut(host) { ArrayDeque() }.also { prune(it, now) }.addLast(now)
            }
            try {
                return getJson(url, playlistRefresh = background)
            } catch (e: TooManyRequests) {
                val wait = (e.retryAfterSec ?: 20L).coerceIn(5L, 60L) * 1000L
                paceLock.withLock { holdUntil[host] = LiveTvClock.nowMs() + wait }
                if (!background || ++busyTries > 3) throw e
                LiveTvLoadReport.add("Add-on at $host: asked too often, waiting ${wait / 1000} s")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!background || retried) throw e
                retried = true
                kotlinx.coroutines.delay(3_000L)
            }
        }
    }

    private suspend fun getJson(url: String, playlistRefresh: Boolean): JsonObject {
        val headers = mapOf("Accept" to "application/json")
        val r = if (playlistRefresh) httpGetRawForPlaylistRefresh(url, headers, API_RESPONSE_MAX_BYTES)
        else httpRequestRaw(method = "GET", url = url, headers = headers, body = "", maxResponseBodyBytes = API_RESPONSE_MAX_BYTES)
        if (r.status == 429) {
            val after = r.headers.entries.firstOrNull { it.key.equals("Retry-After", true) }?.value?.trim()?.toLongOrNull()
            throw TooManyRequests(after)
        }
        if (r.status !in 200..299) throw IllegalStateException("HTTP ${r.status}")
        if (r.body.isBlank()) throw IllegalStateException("Empty response")
        return json.parseToJsonElement(r.body).jsonObject
    }
}
