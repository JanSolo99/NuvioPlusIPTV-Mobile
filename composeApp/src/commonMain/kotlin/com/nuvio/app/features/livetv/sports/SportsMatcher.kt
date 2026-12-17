package com.nuvio.app.features.livetv.sports

import com.nuvio.app.features.livetv.model.BackupOrder
import com.nuvio.app.features.livetv.data.CatchupUrlBuilder
import com.nuvio.app.features.livetv.data.EpgStore
import com.nuvio.app.features.livetv.model.EpgProgram
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.model.LiveTvClock
import com.nuvio.app.features.livetv.player.LiveTvCatchup
import com.nuvio.app.features.livetv.sports.SportsCatalog.hasWord
import com.nuvio.app.features.livetv.sports.SportsCatalog.norm
import kotlin.concurrent.Volatile

/**
 * Finds which of your channels show each game, in four ways (best first):
 *  1. your TV guide: a show around kick-off naming both teams (or the event),
 *  2. the channel's own name ("NFL 03: Bears @ Lions", common for event channels),
 *  3. the network ESPN lists (FOX, ESPN, TNT…) with a sports show on at the time,
 *  4. channels you picked yourself with Fix Match (and never the ones you said were wrong).
 * Works for any country: UK users get Sky Sports / TNT Sports from their own guide.
 */
internal class SportsMatcher(private val db: GuideSearch = GuideSearch.Store) {

    class Input(
        val events: List<SportsEvent>,
        /** Channels you can see (not hidden, not locked). */
        val channels: List<LiveChannel>,
        /** Channel key -> picture quality seen ("4K", "FHD", "HD", "SD"). */
        val quality: Map<String, String>,
        /** Your guide time shift (Live TV settings), in ms: the database keeps the guide's own times. */
        val shiftMs: Long,
        val settings: SportsSettings,
        val now: Long,
        /** Nobody is on the Sports page: take short breaks while reading the guide so the phone stays smooth. */
        val gentle: Boolean = false,
        /** False: only names, listed networks and your picks (quick channels before the guide search). */
        val readGuide: Boolean = true,
        /** Networks are only looked at for games starting before this (quick channels: games on now or soon; names are looked for in every game). */
        val networksUntil: Long = Long.MAX_VALUE,
        /** Restrict this search to one event. Peer tournaments still disambiguate generic listings. */
        val onlyEventId: String? = null,
        /** Keep these events' explicit searches effective during later automatic rounds. */
        val requestedIds: Set<String> = emptySet(),
        val excludedGuideTitles: SportsGuideTitleExclusions = SportsGuideTitleExclusions(emptyList()),
        val channelRanking: BackupOrder.Ranking? = null,
        /** [channels] by key, when the caller already has it (saves building another one each search). */
        val byKey: Map<String, LiveChannel>? = null,
    )

    class Result(val matches: Map<String, List<ChannelMatch>>, val summary: String)

    private class Found(val key: String, var score: Int, var how: String, var program: EpgProgram?)

    /** Disc golf is its own sport: its events keep their matches, and no other event takes its shows. */
    private fun isDiscGolf(ev: SportsEvent): Boolean =
        hasWord(norm(ev.title), "disc golf") || ev.leagueId.contains("disc", ignoreCase = true)

    /** Runs [block] over the channels (in list order) whose name has one of [tokens] as a word. */
    private inline fun forNamed(
        index: Map<String, List<Int>>,
        tokens: Set<String>,
        names: List<Pair<LiveChannel, String>>,
        block: (LiveChannel, String) -> Unit
    ) {
        val hits = HashSet<Int>()
        for (tok in tokens) index[tok]?.let { hits.addAll(it) }
        for (i in hits.sorted()) {
            val (ch, nn) = names[i]
            block(ch, nn)
        }
    }

    /** Channel names worked out once per channel list and kept between searches (they rarely change). */
    private class NameData(
        val fingerprint: Long,
        val names: List<Pair<LiveChannel, String>>,
        val tokenIndex: Map<String, List<Int>>,
        val discNames: Set<String>
    )
    @Volatile private var nameData: NameData? = null

    private fun nameData(channels: List<LiveChannel>): NameData {
        // The channel list is rebuilt for every search, so it's recognised by its contents.
        var fp = channels.size.toLong()
        for (ch in channels) fp = fp * 31 + ch.key.hashCode() * 17L + ch.name.hashCode()
        nameData?.let { if (it.fingerprint == fp) return it }
        // Separator "channels" ("##### USA SPORTS #####", "==== UK ====") are never a game's channel.
        // No minimum length any more: short real names ("FS1", "TNT", "TSN1", "ESPN") used to be
        // dropped here and could never be found by channel-name or network matching. isBanner()
        // alone still catches separator rows (it needs a run of symbols, or mostly-symbol text).
        val names = channels.mapNotNull { ch ->
            if (isBanner(ch.name)) null
            else ch to norm(ch.name.replace("+", " plus ").replace("@", " at "))
        }
        // Channel names by word, so a game's channels are found without going through every channel.
        val tokenIndex = HashMap<String, MutableList<Int>>()
        names.forEachIndexed { i, (_, nn) ->
            nn.split(' ').filter { it.isNotEmpty() }.distinct().forEach { tok -> tokenIndex.getOrPut(tok) { ArrayList() }.add(i) }
        }
        val discNames = names.filter { (_, nn) -> hasWord(nn, "disc golf") }.mapTo(HashSet()) { it.first.key }
        return NameData(fp, names, tokenIndex, discNames).also { nameData = it }
    }

    fun match(input: Input): Result {
        val byKey = input.byKey ?: input.channels.associateBy { it.key }
        val rank = preferenceRank(input.settings)
        // Resolve each channel at most once across the games and broadcasts in this pass.
        val qualities = HashMap<String, SportsChannelQuality>()
        fun quality(ch: LiveChannel) = qualities.getOrPut(ch.key) {
            sportsChannelQuality(ch.name, input.quality[ch.key]) ?: UNKNOWN_QUALITY
        }
        val tStart = LiveTvClock.nowMs()
        val nd0 = nameData(input.channels)
        val names = nd0.names
        val tokenIndex = nd0.tokenIndex
        val discNames = nd0.discNames
        val discIds = input.events.filter { isDiscGolf(it) }.mapTo(HashSet()) { it.id }
        val found = HashMap<String, HashMap<String, Found>>()
        fun add(eventId: String, key: String, score: Int, how: String, program: EpgProgram?) {
            if (key !in byKey || score <= 0) return
            // A quick match can have guide cards from a round that began before the rule changed.
            if (how.startsWith("Guide: ") && program != null && input.excludedGuideTitles.matches(program.title)) return
            val m = found.getOrPut(eventId) { HashMap() }
            val cur = m[key]
            if (cur == null || score > cur.score) m[key] = Found(key, score, how, program ?: cur?.program)
            else if (cur.program == null && program != null) cur.program = program
        }

        // Events that run for days (a golf tournament, an F1 weekend from practice to the race) have
        // no single start time: while they're on, treat them as starting now.
        fun multiDay(ev: SportsEvent) = !ev.hasTime && ev.endMs != null
        // Race weekends now carry each session's own time, but are still named only by the
        // competition ("Formula 1", "Grand Prix"), so they're matched the same careful way.
        fun raceWeekend(ev: SportsEvent) = ev.source == EventSource.ESPN &&
            SportsCatalog.league(ev.leagueId)?.let { it.kind == LeagueKind.EVENT && it.sport == Sport.RACING } == true
        // Their ids: with no start time of their own, only a show that names the competition ("Formula 1",
        // "Grand Prix"…) counts, not one that merely shares a word or two with the title ("United States").
        val noStart = HashSet<String>()
        val events = input.events.mapNotNull { ev ->
            when {
                ev.hasTime -> ev
                !multiDay(ev) -> ev.takeIf { ev.id == input.onlyEventId || ev.id in input.requestedIds }
                // The feed's end date is the start of the last day (Sunday 00:00): the event runs through that day.
                ev.endMs!! + 24 * HOUR < input.now -> null
                ev.startMs >= input.now -> ev
                else -> ev.copy(startMs = input.now)
            }?.also { if (!ev.hasTime || raceWeekend(ev)) noStart.add(ev.id) }
        }
        val selected = input.onlyEventId?.let { id -> events.firstOrNull { it.id == id && it.state != GameState.OFF } }
        val wanted = if (input.onlyEventId != null) listOfNotNull(selected) else events.filter { ev ->
            ev.state != GameState.OFF && (ev.id in input.requestedIds || ev.startMs in (input.now - 8 * HOUR)..(input.now + AHEAD_MS))
        }
        val explicit = wanted.filter { it.id == input.onlyEventId || it.id in input.requestedIds }.mapTo(HashSet()) { it.id }
        // A channel you picked yourself shows straight away, however far off the game is (the
        // search above only looks a couple of days ahead).
        val picked = events.filter { ev ->
            (input.onlyEventId == null || ev.id == input.onlyEventId) && ev.state != GameState.OFF && ev.startMs >= input.now - 8 * HOUR &&
                (ev.id in input.settings.eventChannels || ev.leagueId in input.settings.leagueChannels ||
                    (input.settings.teamChannels.isNotEmpty() && ev.sides.any { teamChannelKey(ev.leagueId, it.team.id) in input.settings.teamChannels }))
        }
        val byId = (wanted + picked).associateBy { it.id }
        var byGuide = 0; var byName = 0; var byNetwork = 0

        // Shows found in the guide already know their channels.
        val guideWanted = wanted.filter { it.source == EventSource.GUIDE }
        guideWanted.filterNot { it.id in explicit }.forEach { ev ->
            ev.guideHits.forEach { (key, p) -> add(ev.id, key, 100, "Guide: ${p.title}", p) }
        }
        // A race, show or fight night from a schedule (TheSportsDB's "Portugal Sprint Race") also
        // gets the channels of a guide listing of the same competition that's on air when it
        // starts ("MOTOGP | ROUND 21 | PORTUGAL" on an event channel all day, or TNT Sports 2's
        // coverage): the two cards are one weekend, and the schedule's card used to show none.
        if (guideWanted.isNotEmpty()) {
            val guideByLeague = guideWanted.groupBy { it.leagueId }
            for (ev in wanted) {
                if (ev.source == EventSource.GUIDE || !ev.hasTime || ev.home != null || ev.away != null) continue
                if (SportsCatalog.league(ev.leagueId)?.kind != LeagueKind.EVENT) continue
                for (g in guideByLeague[ev.leagueId].orEmpty()) for ((key, p) in g.guideHits) {
                    if (ev.startMs >= p.startMs - 15 * MINUTE && ev.startMs < p.stopMs)
                        add(ev.id, key, 95, "Guide: ${p.title}", p)
                }
            }
        }

        val teamEvents = wanted.filter { it.source != EventSource.GUIDE || it.id in explicit }
        // Fights found in the guide ("Boxing : Canelo Alvarez vs. Christian Mbilli") are also looked
        // for by channel name: their event channels ("Canelo v Mbilli") usually have no listings.
        val guideFights = wanted.filter { ev ->
            ev.id !in explicit && ev.source == EventSource.GUIDE && SportsCatalog.league(ev.leagueId)?.sport == Sport.FIGHTING &&
                SportsCatalog.fightSides(ev.title) != null
        }
        val peers = if (selected != null && selected.id in noStart) events.filter { ev ->
            ev.id in noStart && ev.state != GameState.OFF &&
                ev.startMs <= (selected.endMs ?: selected.startMs) + 24 * HOUR &&
                selected.startMs <= (ev.endMs ?: ev.startMs) + 24 * HOUR
        } else wanted
        val multiEvents = peers.filter { it.id in noStart && it.source != EventSource.GUIDE }
        val terms = (teamEvents + guideFights + multiEvents).distinctBy { it.id }.associate { ev -> ev.id to termsFor(ev) }

        // Tournaments and race weekends running at the same time (several tennis events, two golf
        // tours): a channel or show that just says "Tennis" or "Golf" can't tell them apart.
        // Each one's own words ("basel", "bermuda") pick it out; the competition's words only
        // count when no other event running now uses them.
        val specific: Map<String, Set<String>> = multiEvents.associate { ev ->
            val league = terms[ev.id]?.leagueWords.orEmpty().flatMap { it.split(' ') }.toSet()
            ev.id to norm(ev.title).trim().split(' ')
                .filter { it.length >= 4 && it.any { c -> c.isLetter() } && it !in GENERIC_TOURNAMENT_WORDS && it !in league }
                .toSet()
        }
        val leagueWordUse = HashMap<String, Int>()
        multiEvents.forEach { ev -> terms[ev.id]?.leagueWords.orEmpty().toSet().forEach { leagueWordUse[it] = (leagueWordUse[it] ?: 0) + 1 } }
        fun specificHits(evId: String, text: String) = specific[evId].orEmpty().count { hasWord(text, it) }
        // A word usually too common to tell events apart ("Finals", "Masters") that only one event
        // running now has in its name picks that one out ("WTA Finals" while five other WTA events
        // are on), when the show also names that event's own competition ("WTA", not just "Tennis").
        val ownLeague: Map<String, Set<String>> = multiEvents.associate { ev ->
            ev.id to terms[ev.id]?.leagueWords.orEmpty().filter { w ->
                multiEvents.none { o -> o.leagueId != ev.leagueId && w in terms[o.id]?.leagueWords.orEmpty() }
            }.toSet()
        }
        val titleWordUse = HashMap<String, Int>()
        multiEvents.forEach { ev -> norm(ev.title).trim().split(' ').toSet().forEach { titleWordUse[it] = (titleWordUse[it] ?: 0) + 1 } }
        val rare: Map<String, Set<String>> = multiEvents.associate { ev ->
            ev.id to norm(ev.title).trim().split(' ').filter { it in RARE_TOURNAMENT_WORDS && titleWordUse[it] == 1 }.toSet()
        }
        fun rareHit(evId: String, text: String) =
            rare[evId].orEmpty().any { hasWord(text, it) } && ownLeague[evId].orEmpty().any { hasWord(text, it) }
        /** The competition named by a word only this event uses ("pga tour" while the DP World Tour is on too). */
        fun distinctLeague(evId: String, text: String) = terms[evId]?.leagueWords.orEmpty()
            .any { it != "grand prix" && (leagueWordUse[it] ?: 0) <= 1 && hasWord(text, it) }
        /** The text names another event of the same kind running now ("Vienna" for the Basel tournament). */
        fun namesOther(evId: String, text: String): Boolean {
            val mine = terms[evId]?.leagueWords.orEmpty().toSet()
            return multiEvents.any { o ->
                o.id != evId && terms[o.id]?.leagueWords.orEmpty().any { it in mine } && specificHits(o.id, text) > 0
            }
        }

        // ---- 1. The guide, a half-hour slot at a time.
        // The guide is read once for all the slots (it used to be searched again for every slot,
        // which on a slower phone took minutes); each show is checked against every slot's words as it goes by.
        // Prelims and the main card can air on different channels several hours apart.
        val cardSearch = teamEvents.filter { it.id in explicit && SportsCatalog.league(it.leagueId)?.sport == Sport.FIGHTING }.associate { ev ->
            ev.id to UFC_CARD.find(norm(ev.title))?.value
        }
        val guideSlots = teamEvents.groupBy { it.startMs / (30 * MINUTE) }.values.mapNotNull { slot ->
            val slotStart = slot.minOf { it.startMs }
            val slotEnd = slot.maxOf { it.startMs }
            val fightSlot = slot.any { it.id in cardSearch }
            val words = slot.flatMap { ev ->
                val guideTitle = if (ev.source == EventSource.GUIDE) norm(cleanTitle(ev.title)).trim() else null
                terms[ev.id]?.sqlWords.orEmpty().filter { it.length >= 3 } + listOfNotNull(cardSearch[ev.id], guideTitle)
            }.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            if (words.isEmpty()) null
            else GuideSlot(
                slot = slot,
                fromMs = slotStart - (if (fightSlot) 6 * HOUR else 100 * MINUTE) - input.shiftMs,
                toMs = slotEnd + (if (fightSlot) 6 * HOUR else 70 * MINUTE) - input.shiftMs,
                minStopMs = slotStart + (if (fightSlot) -6 * HOUR else 10 * MINUTE) - input.shiftMs,
                words = words
            )
        }
        val slotHits = if (!input.readGuide) guideSlots.map { emptyList() }
            else if (input.onlyEventId != null) guideHitsBySlot(guideSlots, input.gentle, requireComplete = true)
            else runCatching { guideHitsBySlot(guideSlots, input.gentle) }.getOrDefault(guideSlots.map { emptyList() })
        // A show's cleaned-up text, worked out once however many half-hours and channels it turns up in
        // (null: studio shows, replays and the like, which never count). Kept by a 64-bit fingerprint of
        // its title, description and category, so the memo holds the results, not the original text.
        val textNone = ShowText("", "", false)
        val showTexts = HashMap<Long, ShowText>()
        fun showText(p: EpgProgram): ShowText? {
            val desc = p.description.orEmpty()
            val key = (((p.title.hashCode().toLong() shl 32) or (desc.hashCode().toLong() and 0xFFFFFFFFL)) * 1_000_003L) +
                p.category.orEmpty().hashCode()
            showTexts[key]?.let { return if (it === textNone) null else it }
            var out: ShowText? = null
            // The guide's own label for studio shows and replays, when it has one.
            val cat = norm(p.category.orEmpty())
            if (!(hasWord(cat, "sports non event") || hasWord(cat, "classic sport event"))) {
                // Many guides put the match-up in the episode title ("MLB Baseball" / "Cubs at
                // Cardinals"); it's the first line of the description here: read it with the title.
                val sub = if ('\n' in desc) desc.substringBefore('\n').takeIf { it.length <= 90 } else null
                val nt = norm(p.title + (sub?.let { " $it" } ?: ""))
                if (!SportsCatalog.NOT_LIVE_WORDS.any { hasWord(nt, it) }) {
                    val nd = norm(desc)
                    out = ShowText(nt, nd, hasWord(nt, "disc golf") || hasWord(nd, "disc golf"))
                }
            }
            if (showTexts.size < 150_000) showTexts[key] = out ?: textNone
            return out
        }
        guideSlots.forEachIndexed { slotIndex, gs ->
            val slot = gs.slot
            val hits = slotHits[slotIndex]
            if (hits.isEmpty()) return@forEachIndexed
            val prepared = hits.mapNotNull { (key, p0) ->
                val ch = byKey[key] ?: return@mapNotNull null
                val p = if (input.shiftMs == 0L) p0 else p0.copy(startMs = p0.startMs + input.shiftMs, stopMs = p0.stopMs + input.shiftMs)
                if (input.excludedGuideTitles.matches(p.title) || fillerOrLoop(ch, p)) return@mapNotNull null
                val text = showText(p) ?: return@mapNotNull null
                Triple(key, p, text)
            }
            for (ev in slot) {
                val t = terms[ev.id] ?: continue
                // What this game's words make of each different show's text (the same show is on many channels).
                val scores = HashMap<ShowText, Int>()
                for ((key, p, text) in prepared) {
                    val nt = text.nt
                    val nd = text.nd
                    // Disc golf shows never count for regular golf.
                    if (ev.id !in discIds && text.discGolf) continue
                    val inSlot = p.startMs <= ev.startMs + 60 * MINUTE &&
                        p.stopMs >= ev.startMs + 15 * MINUTE && (cardSearch.isEmpty() || p.startMs >= ev.startMs - 100 * MINUTE)
                    val card = cardSearch[ev.id]
                    if (otherNumberedCard(card, nt)) continue
                    if (ev.id in cardSearch && FIGHT_STUDIO.any { hasWord(nt, it) }) continue
                    val sameCard = card != null && (hasWord(nt, card) ||
                        (hasWord(nd, card) && FIGHT_BROADCAST.any { hasWord(nt, it) }))
                    val sameFight = ev.id in cardSearch && t.fightA.any { hasWord(nt, it) || hasWord(nd, it) } &&
                        t.fightB.any { hasWord(nt, it) || hasWord(nd, it) }
                    if (!inSlot && (!(sameCard || sameFight) || p.startMs !in (ev.startMs - 6 * HOUR)..(ev.startMs + 6 * HOUR))) continue
                    val exactGuideTitle = ev.source == EventSource.GUIDE && norm(cleanTitle(p.title)) == norm(cleanTitle(ev.title))
                    var score = if (sameCard || exactGuideTitle) 100 else scores.getOrPut(text) { t.scoreText(nt, nd) }
                    if (ev.source == EventSource.GUIDE && !exactGuideTitle && !sameCard && !sameFight) continue
                    // No start time (a race weekend, a tournament): a show on now that names this
                    // event, or the competition when nothing else of its kind is on.
                    if (ev.id in noStart) {
                        val hits = specificHits(ev.id, nt) + specificHits(ev.id, nd)
                        if (!t.namesLeague(nt, nd) && hits < 2) continue
                        when {
                            score > 0 -> Unit
                            hits >= 1 -> score = 88
                            namesOther(ev.id, nt) || namesOther(ev.id, nd) -> continue
                            rareHit(ev.id, nt) -> score = 75
                            distinctLeague(ev.id, nt) || distinctLeague(ev.id, nd) -> score = 70
                            else -> continue
                        }
                    }
                    if (score <= 0) continue
                    // Pre-game shows often start an hour early on the same channel; much earlier or later is less likely the game.
                    if (p.startMs < ev.startMs - 80 * MINUTE || p.startMs > ev.startMs + 25 * MINUTE) score -= 10
                    add(ev.id, key, score, "Guide: ${p.title}", p)
                }
            }
        }
        byGuide = found.size
        val tGuide = LiveTvClock.nowMs()

        // ---- 2. The channel's own name.
        for (ev in teamEvents + guideFights) {
            if (ev.id !in explicit && ev.state == GameState.POST && ev.startMs < input.now - 5 * HOUR) continue
            val t = terms[ev.id] ?: continue
            val discEvent = ev.id in discIds
            // Only channels whose name has one of the game's words can match: look at those, not
            // all of them (with tens of thousands of channels, every game against every channel took minutes).
            forNamed(tokenIndex, t.anchorTokens(), names) { ch, nn ->
                if (!discEvent && ch.key in discNames) return@forNamed
                val card = cardSearch[ev.id]
                if (ev.id in cardSearch && nonFightBroadcast(nn)) return@forNamed
                val namedCard = if (card == null) null else UFC_CARD.find(nn)?.value
                if (namedCard != null && namedCard != card) return@forNamed
                if (namedCard != null || t.inName(nn)) { add(ev.id, ch.key, 95, "Channel name", null); byName++ }
                // A channel named for the event ("Tennis: Swiss Indoors Basel") or for the competition
                // ("Sky Sports F1") when nothing else of its kind is on.
                else if (ev.id in noStart) {
                    val hits = specificHits(ev.id, nn)
                    when {
                        (hits >= 1 && t.leagueInName(nn)) || hits >= 2 -> { add(ev.id, ch.key, 90, "Channel name", null); byName++ }
                        !namesOther(ev.id, nn) && rareHit(ev.id, nn) -> { add(ev.id, ch.key, 85, "Channel name", null); byName++ }
                        !namesOther(ev.id, nn) && distinctLeague(ev.id, nn) -> { add(ev.id, ch.key, 78, "Channel name", null); byName++ }
                    }
                }
            }
        }

        val tNames = LiveTvClock.nowMs()

        // ---- 3. The network ESPN lists, with a sports show on at the time.
        val networkEvents = teamEvents.filter { it.broadcasts.isNotEmpty() && (it.id in explicit || it.startMs > input.now - 5 * HOUR) && it.startMs <= input.networksUntil }
        val byPreference = compareByDescending<Triple<LiveChannel, Int, EpgProgram?>> { rank(it.first) }
        val networkOrder = if (input.settings.bestChannelFirst) {
            byPreference.thenByDescending { quality(it.first).height }.thenByDescending { quality(it.first).frameRate }
        } else {
            byPreference.thenByDescending {
                qualityRank(input.quality[it.first.key]?.let(::matchQualityTier) ?: nameQuality(it.first.name))
            }
        }
        val candidates = HashMap<String, List<LiveChannel>>()
        networkEvents.flatMap { it.broadcasts }.map { networkKey(it) }.distinct().forEach { n ->
            val mapped = NETWORKS[n]
            // A network not on the hand-built list is usually a regional sports network (ESPN's
            // broadcasts say "Bally Sports Detroit", "FanDuel Sports Network - Detroit", "NESN",
            // "MSG Network"...). Requiring the whole phrase, as one unit, almost never matches a
            // real channel name; requiring every distinctive word in it (dropping "sports",
            // "network" and the like) does, and needs no per-network brand list to keep working
            // through a rebrand.
            val words = if (mapped == null) n.split(' ').filter { it.length >= 3 && it !in GENERIC_NETWORK_WORDS } else emptyList()
            val pats = mapped ?: (words.ifEmpty { listOf(n).filter { it.length >= 3 } })
            if (pats.isEmpty()) return@forEach
            val not = NETWORK_NOT[n].orEmpty()
            val list = ArrayList<LiveChannel>()
            val anchors = pats.mapNotNull { it.trim().substringBefore(' ').takeIf { w -> w.isNotEmpty() } }.toSet()
            forNamed(tokenIndex, anchors, names) { ch, nn ->
                val isMatch = if (mapped != null) pats.any { hasWord(nn, it) } else pats.all { hasWord(nn, it) }
                if (isMatch && not.none { hasWord(nn, it) }) list += ch
            }
            candidates[n] = list
        }
        // What's on now, as text to compare with: worked out once per channel and slot, not again for
        // every game, network and sport word (a network like ESPN is on hundreds of channels).
        class NowText(val show: String, val title: String, val disc: Boolean)
        val sportyByLeague = HashMap<String, List<String>>()
        networkEvents.groupBy { it.startMs / (30 * MINUTE) }.forEach { (_, slot) ->
            val nowTexts = HashMap<String, NowText>()
            fun nowTextOf(key: String, p: EpgProgram): NowText = nowTexts.getOrPut(key) {
                val show = norm(p.title + " " + (p.episode ?: ""))
                NowText(show, norm(p.title), hasWord(show, "disc golf"))
            }
            val at = slot.minOf { it.startMs } + 20 * MINUTE
            // Your own channel for a network counts even when no channel is named like it (Sky
            // Sports F1 for "Apple TV"): nothing to look through, but the pick still applies.
            for (ev in slot) for (b in ev.broadcasts) {
                input.settings.networkChannels[networkKey(b)]?.let { key -> add(ev.id, key, 75, "Your channel for $b", null) }
            }
            val keys = slot.flatMap { ev -> ev.broadcasts.flatMap { candidates[networkKey(it)].orEmpty() } }.map { it.key }.distinct()
            if (keys.isEmpty()) return@forEach
            val onNow: Map<String, EpgProgram?> = runCatching {
                db.showsOnAt(at - input.shiftMs, keys)
                    .mapValues { (_, p) -> p?.let { it.copy(startMs = it.startMs + input.shiftMs, stopMs = it.stopMs + input.shiftMs) } }
            }.getOrElse { if (input.onlyEventId != null) throw it else emptyMap() }
            for (ev in slot) {
                val league = SportsCatalog.league(ev.leagueId) ?: continue
                val sporty = sportyByLeague.getOrPut(league.id) { (league.guideWords + SPORT_WORDS).map { norm(it).trim() } }
                for (b in ev.broadcasts) {
                    val n = networkKey(b)
                    input.settings.networkChannels[n]?.let { key -> add(ev.id, key, 75, "Your channel for $b", onNow[key]) }
                    // No start time (a race weekend, a tournament): the network's listing says nothing about what's on now.
                    if (ev.id in noStart) continue
                    val national = n in NATIONAL
                    val ranked = candidates[n].orEmpty()
                        .map { ch ->
                            val p = onNow[ch.key]
                            val nowText = p?.let { nowTextOf(ch.key, it) }
                            val showText = nowText?.show
                            val score = when {
                                ev.id !in discIds && nowText != null && nowText.disc -> 0
                                ev.id in cardSearch && (nonFightBroadcast(norm(ch.name)) || showText?.let(::nonFightBroadcast) == true) -> 0
                                otherNumberedCard(cardSearch[ev.id], norm(ch.name)) || otherNumberedCard(cardSearch[ev.id], showText) -> 0
                                p == null -> if (keys.size < 400 && national) 45 else 0
                                input.excludedGuideTitles.matches(p.title) -> 0
                                // The guide says it's a different game: not this one.
                                terms[ev.id]?.otherGame(showText!!) == true -> 0
                                sporty.any { hasWord(nowText!!.title, it) } && SportsCatalog.NOT_LIVE_WORDS.none { hasWord(nowText!!.title, it) } ->
                                    if (national) 62 else 52
                                else -> 0
                            }
                            Triple(ch, score, p)
                        }
                        .filter { it.second > 0 }
                        .sortedWith(networkOrder)
                    // Keep alternate providers and qualities, giving the viewer's preferences a
                    // chance to keep a channel before applying the per-network limit.
                    val limit = if (national) 8 else 12
                    val chosen = if (ranked.size <= limit) ranked else
                        input.channelRanking?.sorted(ranked, { it.first }) { sportsQualityTier(quality(it.first).height) } ?: ranked
                    chosen.take(limit)
                        .forEach { (ch, score, p) -> add(ev.id, ch.key, score, "$b listed by ESPN", p); byNetwork++ }
                }
            }
        }

        // ---- 4. Your own fixes: this game, then every game of a team.
        for (ev in byId.values) {
            input.settings.eventChannels[ev.id]?.substringBeforeLast('|')?.let { add(ev.id, it, 200, "Your pick", null) }
            // Your channel for the whole competition (every Formula 1 round, every PGA Tour event).
            input.settings.leagueChannels[ev.leagueId]?.let { add(ev.id, it, 140, "Your channel for ${SportsCatalog.league(ev.leagueId)?.name ?: "this competition"}", null) }
            if (input.settings.teamChannels.isNotEmpty()) for (side in ev.sides) {
                input.settings.teamChannels[teamChannelKey(ev.leagueId, side.team.id)]?.let { add(ev.id, it, 150, "Your channel for ${side.team.name}", null) }
            }
        }

        val out = HashMap<String, List<ChannelMatch>>()
        for ((eventId, m) in found) {
            val ev = byId[eventId] ?: continue
            val list = m.values
                .filter { "$eventId|${it.key}" !in input.settings.blocked }
                .mapNotNull { f ->
                    val ch = byKey[f.key] ?: return@mapNotNull null
                    ChannelMatch(
                        channel = ch,
                        score = f.score,
                        how = f.how,
                        program = f.program,
                        quality = quality(ch).label.ifEmpty { null },
                        catchup = if (ch.stalker != null) {
                            // The Sports action only uses the guide program when it covers this
                            // start; a synthetic event program has no portal archive identity.
                            f.program?.takeIf { it.startMs <= ev.startMs + 30 * MINUTE }
                                ?.let { LiveTvCatchup.isReplayable(ch, it, input.now) } == true
                        } else {
                            ch.catchup != null && CatchupUrlBuilder.isAvailable(ch.catchup, f.program?.startMs ?: ev.startMs, input.now)
                        }
                    )
                }
            if (list.isEmpty()) continue
            // Every channel the guide has for it (FHD/HD/SD copies are folded into one row on the
            // game page, other regions under "+ N from other regions"), so nothing the guide shows
            // is left out. 40 is only a guard against a runaway list; it costs no extra searching.
            val ranked = orderedMatches(list, input.settings.bestChannelFirst, rank) { quality(it.channel) }
            if (input.channelRanking != null && ranked.size > 40) {
                val kept = orderSportsMatches(ranked, input.channelRanking) { quality(it.channel).height }
                    .take(40).mapTo(HashSet()) { it.channel.key }
                out[eventId] = ranked.filter { it.channel.key in kept }
            } else out[eventId] = ranked.take(40)
        }
        // Events that run for days (golf, race weekends): what was looked for and found, for the report.
        val multi = teamEvents.filter { it.id in noStart }.joinToString(" | ") { ev ->
            val t = terms[ev.id]
            "${ev.title.take(32)}: looked for ${t?.leagueWords?.joinToString("/")}, " +
                "channels named like that ${names.count { (_, nn) -> t?.leagueInName(nn) == true }}, channels found (names + guide) ${out[ev.id]?.size ?: 0}"
        }
        val tEnd = LiveTvClock.nowMs()
        val summary = "Sports: ${wanted.size} games and events in the next day or so · channels found for ${out.size} " +
            "(guide $byGuide, channel names $byName, networks $byNetwork) · ${input.channels.size} channels searched in " +
            "${(tEnd - tStart) / 1000} s (guide ${(tGuide - tStart) / 1000}, names ${(tNames - tGuide) / 1000}, networks ${(tEnd - tNames) / 1000})" +
            (if (multi.isNotEmpty()) " · multi-day: $multi" else "")
        return Result(out, summary)
    }

    /**
     * Shows in the guide for sports ESPN doesn't cover (darts, snooker, rugby…) and names you
     * follow: live shows on [dayStart, dayEnd) whose title says so.
     */
    fun guideCandidates(
        dayStart: Long,
        dayEnd: Long,
        leagues: List<League>,
        followedWords: List<String>,
        channels: Map<String, LiveChannel>,
        shiftMs: Long
    ): List<GuideCandidate> {
        val leagueWords = leagues.flatMap { l -> l.guideWords.map { it to l } }
        val hits = ArrayList<Pair<String, EpgProgram>>()
        runCatching {
            if (leagueWords.isNotEmpty()) hits += db.findByWords(dayStart - shiftMs, dayEnd - shiftMs, dayStart - shiftMs, leagueWords.map { it.first }, inDescription = false)
            if (followedWords.isNotEmpty()) hits += db.findByWords(dayStart - shiftMs, dayEnd - shiftMs, dayStart - shiftMs, followedWords, inDescription = true)
        }
        val candidates = ArrayList<GuideCandidate>()
        val seen = HashSet<String>()
        for ((key, p0) in hits) {
            val ch = channels[key] ?: continue
            if (!seen.add("$key|${p0.startMs}")) continue
            val p = if (shiftMs == 0L) p0 else p0.copy(startMs = p0.startMs + shiftMs, stopMs = p0.stopMs + shiftMs)
            val nt = norm(p.title)
            val nd = norm(p.description.orEmpty())
            if (SportsCatalog.NOT_LIVE_WORDS.any { hasWord(nt, it) }) continue
            val league = leagueWords.firstOrNull { (w, _) -> hasWord(nt, norm(w).trim()) }?.second
            // 24/7 and loop channels ("NETFLIX WWE", a movie channel called "… NXT"): not live sport.
            if (fillerOrLoop(ch, p)) continue
            // Wrestling words turn up in other shows' titles ("RuPaul's Drag Race - Lip Sync
            // Smackdown", "The Goldbergs - WrestleMania"): the title must start with the show's
            // name, or name the promotion (WWE, AEW, TNA).
            if (league?.sport == Sport.WRESTLING && !wrestlingTitle(cleanTitle(p.title), league)) continue
            // Looks back and talk shows ("WWE's Greatest Moments", "The Deal With…"): never live.
            if (league?.sport == Sport.WRESTLING && SportsCatalog.WRESTLING_NOT_LIVE.any { hasWord(nt, norm(it).trim()) }) continue
            val saysLive = isLive(nt, nd)
            // Wrestling's weekly shows are live without the guide saying so, but not on a channel
            // named after the show or league (those run old shows all day), and only when the
            // title names a real show or big event (Raw, SmackDown, WrestleMania…), not just "WWE".
            if (!saysLive && (league?.liveByDefault != true || league.guideWords.any { hasWord(nameNorm(ch.name), norm(it).trim()) } ||
                    !SportsCatalog.wrestlingLiveShow(nt))) continue
            val word = followedWords.firstOrNull { w -> hasWord(nt, norm(w).trim()) || hasWord(nd, norm(w).trim()) }
            if (league == null && word == null) continue
            val clean = cleanTitle(p.title)
            val g = norm(clean).trim() + "|" + (p.startMs / (15 * MINUTE))
            candidates += GuideCandidate(g, key, p, league, word)
        }
        return candidates
    }

    class GuideCandidate(val group: String, val channel: String, val program: EpgProgram, val league: League?, val word: String?)

    /** Group only surviving airings, so hidden copies cannot donate their time, channel or description. */
    fun guideEvents(candidates: List<GuideCandidate>, excluded: SportsGuideTitleExclusions, now: Long): List<SportsEvent> {
        val groups = candidates.asSequence().filterNot { excluded.matches(it.program.title) }.groupBy { it.group }
        return mergeSameSession(groups.map { (g, list) ->
            val p = list.first().program
            val league = list.firstNotNullOfOrNull { it.league }
            val word = list.firstNotNullOfOrNull { it.word }
            SportsEvent(
                id = "guide:" + g.hashCode().toUInt().toString(16) + ":" + (p.startMs / 60_000),
                leagueId = league?.id ?: OTHER_ID,
                startMs = p.startMs,
                hasTime = true,
                state = when {
                    now >= p.stopMs -> GameState.POST
                    now >= p.startMs -> GameState.LIVE
                    else -> GameState.PRE
                },
                title = cleanTitle(p.title),
                subtitle = p.description?.takeIf { it.isNotBlank() }?.let { d -> d.take(140) + if (d.length > 140) "…" else "" },
                status = null,
                away = null, home = null,
                source = EventSource.GUIDE,
                guideHits = list.map { it.channel to it.program },
                endMs = p.stopMs,
                word = word
            )
        }, now)
    }

    /**
     * One session listed under different names by different channels ("MotoGP: Malaysia
     * Warm-Up", "MotoGP - Malaysia Practice 3", "(L) MotoGP Malaysia: Warm Up, Round 20"):
     * one entry with every channel. Same sport, on at the same time, and the titles share a
     * word that isn't the sport's own or a session word (here "Malaysia"), so two different
     * games on at once ("Wigan v Leeds", "Hull v Warrington") stay separate. Wrestling has its
     * own merging (SportsRepository) and names you follow are left as they are.
     *
     * Event sports (snooker, darts, golf…) are often listed with nothing but the sport and the
     * tournament ("Snooker: UK Championship", "World Snooker Tour - UK Championship"), which
     * leaves no word to compare. Those plain listings, on at the same time, are one event; a
     * plain one also joins a named one when that's the only one of the sport on then.
     */
    private fun mergeSameSession(events: List<SportsEvent>, now: Long): List<SportsEvent> {
        if (events.size < 2) return events
        class Run(val league: League, first: SportsEvent) {
            val items = arrayListOf(first)
            val words = HashSet(sessionWords(first.title, league))
            var end = first.endMs ?: first.startMs
        }
        val out = ArrayList<SportsEvent>(events.size)
        val runs = ArrayList<Run>()
        for (ev in events.sortedBy { it.startMs }) {
            val league = SportsCatalog.league(ev.leagueId)
            if (league == null || ev.word != null || league.sport == Sport.WRESTLING) { out += ev; continue }
            val words = sessionWords(ev.title, league)
            fun onWith(r: Run) = r.league.id == league.id &&
                (ev.startMs < r.end || ev.startMs - r.items.first().startMs <= 30 * MINUTE) &&
                ev.startMs - r.items.first().startMs <= 60 * MINUTE
            val run = if (words.isNotEmpty()) runs.firstOrNull { r -> onWith(r) && words.any { it in r.words } }
            else if (league.kind != LeagueKind.EVENT) null
            else runs.firstOrNull { r -> onWith(r) && r.words.isEmpty() }
                ?: runs.filter { r -> onWith(r) }.singleOrNull()
            if (run == null) {
                runs += Run(league, ev)
            } else {
                run.items += ev
                run.words += words
                run.end = maxOf(run.end, ev.endMs ?: ev.startMs)
            }
        }
        for (r in runs) {
            if (r.items.size == 1) { out += r.items.first(); continue }
            // The first listing (earliest, then by name) names it, so its id stays the same
            // between updates (a channel you picked for it is kept).
            val first = r.items.minWith(compareBy<SportsEvent>({ it.startMs }, { it.title }))
            val start = r.items.minOf { it.startMs }
            val end = r.items.mapNotNull { it.endMs }.maxOrNull()
            out += first.copy(
                startMs = start,
                endMs = end,
                state = when {
                    end != null && now >= end -> GameState.POST
                    now >= start -> GameState.LIVE
                    else -> GameState.PRE
                },
                subtitle = first.subtitle ?: r.items.firstNotNullOfOrNull { it.subtitle },
                guideHits = r.items.flatMap { it.guideHits }.distinctBy { (key, p) -> key + "|" + p.startMs }
            )
        }
        return out.sortedBy { it.startMs }
    }

    /** A title's words that tell one session or game from another (not the sport's own words, session words or numbers). */
    private fun sessionWords(title: String, league: League): Set<String> {
        val own = league.guideWords.flatMapTo(HashSet()) { norm(it).trim().split(' ') }
        return norm(title).trim().split(' ').filterTo(HashSet()) { w ->
            w.length >= 3 && w.any { it.isLetter() } && w !in own && w !in GENERIC_TOURNAMENT_WORDS && w !in SESSION_WORDS
        }
    }

    // ------------------------------------------------------------------ the guide, read once

    /** One half-hour of games: its guide window and every word its games are looked for by. */
    /** A guide show's title (with the match-up line some guides put first in the description) and description, cleaned up for matching. */
    private class ShowText(val nt: String, val nd: String, val discGolf: Boolean)

    private class GuideSlot(
        val slot: List<SportsEvent>,
        val fromMs: Long,
        val toMs: Long,
        val minStopMs: Long,
        val words: Set<String>
    )

    /**
     * The guide shows for each slot, in the same order as [slots]: shows starting in the slot's window
     * (and still on at its minimum stop time) whose title or description has one of its words.
     * One pass over the guide for all slots; a show is split into words once and looked up, rather
     * than every show being compared with every word for every slot. With [gentle], a short pause
     * every so often so the screen and video keep priority on slower phones.
     */
    private fun guideHitsBySlot(slots: List<GuideSlot>, gentle: Boolean, requireComplete: Boolean = false): List<List<Pair<String, EpgProgram>>> {
        if (slots.size <= 1) return guideHitsBySlotOnce(slots, gentle, requireComplete)
        // Half-hours far apart (a game now and one tomorrow evening, with everything in between
        // unchanged) are read as separate stretches: one read from the first to the last used to
        // go through the whole guide in between for nothing. Each half-hour only uses shows inside
        // its own window, so what's found is the same.
        val order = slots.indices.sortedBy { slots[it].fromMs }
        val groups = ArrayList<MutableList<Int>>()
        var groupTo = Long.MIN_VALUE
        for (i in order) {
            val s = slots[i]
            if (groups.isEmpty() || s.fromMs > groupTo + 2 * 60 * MINUTE) { groups += mutableListOf(i); groupTo = s.toMs }
            else { groups.last() += i; groupTo = maxOf(groupTo, s.toMs) }
        }
        if (groups.size == 1) return guideHitsBySlotOnce(slots, gentle, requireComplete)
        val out = arrayOfNulls<List<Pair<String, EpgProgram>>>(slots.size)
        for (g in groups) {
            val got = guideHitsBySlotOnce(g.map { slots[it] }, gentle, requireComplete)
            g.forEachIndexed { j, i -> out[i] = got[j] }
        }
        return out.map { it.orEmpty() }
    }

    private fun guideHitsBySlotOnce(slots: List<GuideSlot>, gentle: Boolean, requireComplete: Boolean): List<List<Pair<String, EpgProgram>>> {
        val out = List(slots.size) { ArrayList<Pair<String, EpgProgram>>() }
        if (slots.isEmpty()) return out
        // Every word looked for, by its first word, so a show only needs checking against the few that start like one of its own words.
        val wordIndex = SportsGuideWords(slots.flatMapTo(HashSet<String>()) { it.words })
        val seen = List(slots.size) { HashSet<String>() }
        // Quiet reading: every 1000 shows, rest about as long as the last stretch of work took (at
        // most 80 ms), so the search uses about half a core instead of a whole one while nobody waits on it.
        var rows = 0
        var since = kotlin.time.TimeSource.Monotonic.markNow()
        // A guide repeats itself: the same show (title and description) is on many channels and
        // times, so what its text matched is worked out once. Keyed by a 64-bit fingerprint of the
        // text, so no text is kept.
        val none = HashSet<String>()
        val memo = HashMap<Long, HashSet<String>>()
        fun matchedFor(title: String, descr: String?): Set<String>? {
            val key = (title.hashCode().toLong() shl 32) or ((descr?.hashCode() ?: 0).toLong() and 0xFFFFFFFFL)
            memo[key]?.let { return if (it === none) null else it }
            val m = wordIndex.matched(norm(title), if (descr.isNullOrEmpty()) "" else norm(descr))
            if (memo.size < GUIDE_MEMO_MAX) memo[key] = m ?: none
            return m
        }
        db.scanListings(slots.minOf { it.fromMs }, slots.maxOf { it.toMs }, slots.minOf { it.minStopMs }, requireComplete) { ch, start, stop, title, descr, cat ->
            if (gentle && ++rows % 1000 == 0) {
                SportsPlatform.pause(since.elapsedNow().inWholeMilliseconds.coerceIn(3L, 80L))
                since = kotlin.time.TimeSource.Monotonic.markNow()
            }
            val m = matchedFor(title, descr) ?: return@scanListings
            for (i in slots.indices) {
                val s = slots[i]
                if (start < s.fromMs || start >= s.toMs || stop <= s.minStopMs) continue
                if (s.words.none { it in m }) continue
                if (!seen[i].add("$ch|$start")) continue
                out[i] += ch to EpgProgram(startMs = start, stopMs = stop, title = title, description = descr, category = cat)
            }
        }
        return out
    }

    // ------------------------------------------------------------------ how a game is named

    private class Terms(
        val a: List<String>, val aWeak: List<String>,
        val b: List<String>, val bWeak: List<String>,
        val abbrA: String?, val abbrB: String?,
        val leagueWords: List<String>,
        val eventWords: List<String>,
        val sqlWords: List<String>,
        /** A fight's two sides ("canelo", "alvarez" / "mbilli"): a show or channel naming both is it. */
        val fightA: List<String> = emptyList(),
        val fightB: List<String> = emptyList()
    ) {
        private fun any(text: String, list: List<String>) = list.any { hasWord(text, it) }

        fun scoreText(nt: String, nd: String): Int {
            val base = baseScore(nt, nd)
            if (fightA.isEmpty() || fightB.isEmpty()) return base
            val aT = any(nt, fightA); val bT = any(nt, fightB)
            val fight = when {
                aT && bT -> 100
                (aT || any(nd, fightA)) && (bT || any(nd, fightB)) -> 85
                else -> 0
            }
            return maxOf(base, fight)
        }

        private fun baseScore(nt: String, nd: String): Int {
            if (a.isNotEmpty() && b.isNotEmpty()) {
                val aT = any(nt, a); val bT = any(nt, b)
                val aW = any(nt, aWeak); val bW = any(nt, bWeak)
                val aD = any(nd, a); val bD = any(nd, b)
                return when {
                    aT && bT -> 100
                    (aT && bW) || (bT && aW) -> 90
                    (aT || aD) && (bT || bD) -> 82
                    (aT || bT) && any(nt, leagueWords) -> 58
                    else -> 0
                }
            }
            val ew = eventWords.count { hasWord(nt, it) || hasWord(nd, it) }
            val lw = any(nt, leagueWords)
            return when {
                lw && ew > 0 -> 92
                ew >= 2 -> 75
                ew > 0 && any(nd, leagueWords) -> 70
                else -> 0
            }
        }

        /** The show names a game ("Bills at Raiders", "Juventus vs. Lazio") that isn't this one. */
        fun otherGame(text: String): Boolean {
            if (a.isEmpty() || b.isEmpty()) return false
            val us = any(text, a) || any(text, aWeak) || any(text, b) || any(text, bWeak) ||
                listOfNotNull(abbrA, abbrB).any { it.length >= 2 && hasWord(text, it) }
            if (us) return false
            return MATCHUP.containsMatchIn(text)
        }

        /** The show's title or description names the competition itself ("Formula 1", "Grand Prix"). */
        fun namesLeague(nt: String, nd: String): Boolean = leagueWords.any { hasWord(nt, it) || hasWord(nd, it) }

        /** The first word of every name this game looks for in a channel's name (to find those channels quickly). */
        fun anchorTokens(): Set<String> {
            val out = HashSet<String>()
            for (l in listOf(a, b, leagueWords, eventWords)) for (term in l) {
                term.trim().substringBefore(' ').takeIf { it.isNotEmpty() }?.let { out.add(it) }
            }
            abbrA?.let { out.add(it) }
            abbrB?.let { out.add(it) }
            out.addAll(fightA)
            out.addAll(fightB)
            return out
        }

        /** The channel's own name carries the competition's name ("Sky Sports F1", "Formula 1 HD"). */
        fun leagueInName(nn: String): Boolean = leagueWords.any { it.length >= 2 && it != "grand prix" && hasWord(nn, it) }

        fun inName(nn: String): Boolean {
            // An event channel named for the fight ("03 - (HD) Canelo v Mbilli"): both fighters.
            if (fightA.isNotEmpty() && fightB.isNotEmpty() && any(nn, fightA) && any(nn, fightB)) return true
            if (a.isNotEmpty() && b.isNotEmpty()) {
                if (any(nn, a) && any(nn, b)) return true
                val x = abbrA ?: return false
                val y = abbrB ?: return false
                return listOf("$x $y", "$x at $y", "$x vs $y", "$x v $y", "$y $x", "$y vs $x", "$y v $x", "$y at $x").any { hasWord(nn, it) }
            }
            return eventWords.isNotEmpty() && any(nn, leagueWords) && eventWords.count { hasWord(nn, it) } >= 1
        }
    }

    /** A wrestling show's own title: starts with one of the league's names, or names the promotion. */
    private fun wrestlingTitle(title: String, league: League): Boolean {
        val t = norm(title)
        if (listOf("wwe", "aew", "tna", "njpw", "all elite wrestling", "impact wrestling").any { hasWord(t, it) }) return true
        val start = t.trim()
        return league.guideWords.any { w ->
            val n = norm(w).trim()
            start == n || start.startsWith("$n ") || start.startsWith("friday night $n") || start.startsWith("monday night $n")
        }
    }

    /** A channel name without "US:" and quality words, for comparing with show titles. */
    private fun nameNorm(name: String): String =
        norm(name.replace(NAME_PREFIX, "")).replace(NAME_NOISE, " ").replace(Regex(" +"), " ")

    /**
     * Not a real broadcast of a game or show: a 24/7 channel, a block of 6 hours or more, or a
     * listing that's just the channel's own name ("CINE PRO NXT" on CINE PRO NXT).
     */
    private fun fillerOrLoop(ch: LiveChannel, p: EpgProgram): Boolean {
        if (is247(ch)) return true
        if (p.stopMs - p.startMs >= 6 * HOUR) return true
        val t = nameNorm(cleanTitle(p.title)).trim()
        val c = nameNorm(ch.name).trim()
        if (t.isEmpty() || c.isEmpty()) return t.isEmpty()
        if (t == c) return true
        // A team's own channel ("ATLANTA HAWKS") showing its game ("Atlanta Hawks @ Orlando
        // Magic"): a real game, not the channel's name repeated.
        if (MATCHUP.containsMatchIn(" " + norm(p.title.replace("@", " at ")).trim() + " ")) return false
        // The listing repeats the whole (multi-word) channel name: filler ("CINE PRO NXT").
        return c.contains(' ') && c.length >= 8 && " $t ".contains(" $c ")
    }

    private fun termsFor(ev: SportsEvent): Terms {
        val league = SportsCatalog.league(ev.leagueId)
        val leagueWords = league?.guideWords.orEmpty().map { norm(it).trim() }.filter { it.length >= 2 }
        val away = ev.away
        val home = ev.home
        if (league != null && away != null && home != null) {
            val (a, aw) = SportsCatalog.teamNames(away.team, league)
            val (b, bw) = SportsCatalog.teamNames(home.team, league)
            fun ab(t: TeamInfo) = norm(t.abbr).trim().takeIf { it.length in 2..4 }
            return Terms(a, aw, b, bw, ab(away.team), ab(home.team), leagueWords, emptyList(), (a + b).distinct())
        }
        // A wrestling show: its own name ("RAW #1743" -> "raw", "SmackDown", "NXT"), so a channel
        // called "LIVE EVENT 01 - WWE Monday Night RAW" is found.
        if (league?.sport == Sport.WRESTLING) {
            val show = norm(wrestlingHeadline(ev.title)).trim()
            val words = listOf(show).filter { it.length >= 3 }
            if (words.isNotEmpty()) return Terms(emptyList(), emptyList(), emptyList(), emptyList(), null, null, leagueWords, words, (words + leagueWords).distinct())
        }
        // One event (a race, a fight card, a tournament): its own words ("mexico city", "pantoja").
        val core = norm(ev.title).trim()
            .split(" vs ", " v ", " at ")
            .flatMap { part -> listOf(part.trim()) + part.trim().split(' ').filter { it.length >= 5 } }
            .map { it.trim() }
            .filter { it.length >= 4 && it !in GENERIC_EVENT_WORDS && leagueWords.none { lw -> lw == it } }
            .distinct()
            .take(8)
        // A fight ("Canelo Álvarez vs Christian Mbilli"): event channels are named after the two
        // fighters and rarely say "Boxing", so naming both is enough.
        val fight = if (league?.sport == Sport.FIGHTING) SportsCatalog.fightSides(ev.title) else null
        return Terms(
            emptyList(), emptyList(), emptyList(), emptyList(), null, null, leagueWords, core,
            (core + leagueWords + fight?.first.orEmpty() + fight?.second.orEmpty()).filter { it.length >= 3 }.distinct(),
            fightA = fight?.first.orEmpty(),
            fightB = fight?.second.orEmpty()
        )
    }

    companion object {
        /** Most different shows remembered during one guide read (a guide has about a quarter as many as it has rows). */
        private const val GUIDE_MEMO_MAX = 200_000
        private val FIGHT_STUDIO = listOf("countdown", "weigh in", "weigh ins", "press conference", "post show", "post fight show", "preview")
        private fun nonFightBroadcast(text: String): Boolean =
            FIGHT_STUDIO.any { hasWord(text, it) } || SportsCatalog.NOT_LIVE_WORDS.any { hasWord(text, it) }

        private val FIGHT_BROADCAST = listOf("ufc", "mma", "mixed martial arts", "prelims", "preliminary", "undercard", "main card")
        private val UFC_CARD = Regex("""\bufc [0-9]{1,4}\b""")
        private fun otherNumberedCard(wanted: String?, text: String?): Boolean {
            if (wanted == null || text == null) return false
            return UFC_CARD.find(text)?.value?.let { it != wanted } == true
        }

        private const val MINUTE = 60_000L
        private const val HOUR = 60 * MINUTE
        /** How far ahead games are looked for in your channels (most guides cover 2–3 days). */
        const val AHEAD_MS = 56 * HOUR

        private val NAME_PREFIX = Regex("""^\s*[A-Za-z]{2,3}\s*[:|\-]\s*""")
        private val TWENTY_FOUR_SEVEN = Regex("""(?i)\b24\s*[/\\|\-x]?\s*7\b""")

        /** A 24/7 channel (by its name, its group, or the playlist's own names kept in its key). */
        fun is247(channel: LiveChannel): Boolean =
            TWENTY_FOUR_SEVEN.containsMatchIn(channel.name) || TWENTY_FOUR_SEVEN.containsMatchIn(channel.group) ||
                TWENTY_FOUR_SEVEN.containsMatchIn(channel.key) || TWENTY_FOUR_SEVEN.containsMatchIn(channel.groupId) ||
                (channel.tvgName?.let { TWENTY_FOUR_SEVEN.containsMatchIn(it) } ?: false)
        private val NAME_NOISE = Regex(""" (fhd|uhd|hd|sd|4k|hevc|raw|backup|vip) """)

        /** Shows found in the guide for a followed name that isn't one of the listed sports. */
        const val OTHER_ID = "guide/other"

        /** Words in a show's title that name its session, not which one it is. */
        private val SESSION_WORDS = setOf(
            "warm", "practise", "session", "day", "night", "coverage", "from", "with", "matches", "match",
            "game", "games", "league", "super", "premier", "full", "main", "event", "stage", "leg", "heat", "heats",
            "pre", "post", "show", "build", "studio", "uncut", "only", "action", "free"
        )

        /** Words too common to tell one tournament or race from another ("Hall of Fame Open" is hall/fame, never open). */
        private val GENERIC_TOURNAMENT_WORDS = setOf(
            "atp", "wta", "tour", "tennis", "golf", "open", "cup", "championship", "championships", "masters",
            "classic", "international", "invitational", "presented", "the", "for", "and", "ladies", "mens", "womens",
            "grand", "prix", "race", "series", "world", "trophy", "tournament", "challenger", "final", "finals",
            "round", "qualifying", "practice", "sprint", "week", "weekend", "live", "season", "formula", "edition"
        )

        /** Of those, the ones that pick out one event when no other event running now has them in its name (see `rareHit`). */
        private val RARE_TOURNAMENT_WORDS = setOf(
            "final", "finals", "masters", "championship", "championships", "classic", "invitational",
            "cup", "trophy", "challenger", "international", "open"
        )

        private val BANNER_RUN = Regex("([#=*~_▬━─•■◆★|\\-])\\1{2,}")

        /** A separator in the channel list ("##### USA SPORTS #####", "▬▬ UK ▬▬"), not a channel. */
        fun isBanner(name: String): Boolean {
            if (BANNER_RUN.containsMatchIn(name)) return true
            val letters = name.count { it.isLetterOrDigit() }
            return name.length >= 6 && letters * 10 < name.length * 4
        }

        private val GENERIC_EVENT_WORDS = setOf(
            "grand prix", "grand", "prix", "championship", "championships", "open", "classic", "tour", "the", "final",
            "finals", "race", "series", "invitational", "masters", "trophy", "fight night", "night", "main card", "prelims"
        )

        /** Words that make a show on a sports network look like a game (not news or a talk show). */
        private val SPORT_WORDS = listOf(
            "football", "basketball", "hockey", "baseball", "soccer", "game", "live", "ncaa", "college", "sports",
            "nfl", "nba", "nhl", "mlb", "mls", "playoff", "playoffs", "bowl", "series"
        )

        private fun isLive(nt: String, nd: String): Boolean =
            nt.startsWith(" live ") || hasWord(nt, "live") || nd.startsWith(" live ") ||
                hasWord(nd, "live coverage") || hasWord(nd, "live action") || hasWord(nd, "coverage of")

        /** "x at y", "x vs y", "x v y" in a show title (text already through norm). */
        private val MATCHUP = Regex("""\s(?:at|vs|v|versus)\s""")

        private val LIVE_PREFIX = Regex("""^\s*(?:live\s*[:\-–|]?\s*)""", RegexOption.IGNORE_CASE)
        // Guides mark first showings: "New: AEW Collision", "AEW Collision (New)", "… - NEW". Only
        // with the colon, dash or brackets ("New England Patriots" and "New York" stay as they are).
        private val NEW_PREFIX = Regex("""^\s*\(?new\)?\s*[:\-–|]\s*""", RegexOption.IGNORE_CASE)
        private val NEW_SUFFIX = Regex("""\s*(?:\(new\)|\[new]|[\-–|]\s*new)\s*$""", RegexOption.IGNORE_CASE)
        fun cleanTitle(t: String): String {
            var s = SportsCatalog.withoutSmallMarks(t)
            repeat(2) { s = s.replace(LIVE_PREFIX, "").replace(NEW_PREFIX, "").replace(NEW_SUFFIX, "").trim() }
            return s.ifBlank { t }
        }

        /** A network as we key it ("ESPN+" -> "espn plus", "USA Net" -> "usa net"). */
        fun networkKey(name: String): String = norm(name.replace("+", " plus ")).trim()

        /** Networks that show the same thing everywhere (no local stations). */
        private val NATIONAL = setOf(
            "espn", "espn2", "espnu", "espnews", "espn plus", "espn deportes", "fs1", "fs2", "nfl net", "nfl network", "nfln",
            "nba tv", "nhl net", "nhl network", "mlb net", "mlb network", "tnt", "tbs", "trutv", "usa net", "usa network",
            "cbssn", "cbs sports network", "btn", "big ten network", "secn", "sec network", "accn", "acc network",
            "golf", "golf channel", "tennis channel", "fox deportes", "tudn", "univision", "telemundo", "universo", "peacock",
            "prime video", "paramount plus", "apple tv", "netflix", "bein sports", "nbcsn", "mlb tv", "max", "truetv",
            // UK, Canada, Australia: these don't vary by local market the way US RSNs do.
            "sky sports", "sky sports main event", "sky sports football", "sky sports premier league", "sky sports arena",
            "tnt sports", "dazn", "itv", "itv1", "itv4", "bbc", "bbc one", "bbc two", "bbc iplayer",
            "tsn", "sportsnet", "sportsnet one", "ctv", "cbc",
            "fox sports australia", "kayo", "stan sport", "seven", "nine", "optus sport"
        )

        /** Words a network's own name is never worth searching on (too common to mean anything alone). */
        private val GENERIC_NETWORK_WORDS = setOf("sports", "network", "tv", "channel", "the", "regional", "home", "plus")

        /** How each network appears in channel names. */
        private val NETWORKS: Map<String, List<String>> = mapOf(
            "fox" to listOf("fox"),
            "cbs" to listOf("cbs"),
            "nbc" to listOf("nbc"),
            "abc" to listOf("abc"),
            "espn" to listOf("espn"),
            "espn2" to listOf("espn2", "espn 2"),
            "espnu" to listOf("espnu", "espn u"),
            "espnews" to listOf("espnews", "espn news"),
            "espn plus" to listOf("espn plus"),
            "espn deportes" to listOf("espn deportes"),
            "fs1" to listOf("fs1", "fox sports 1"),
            "fs2" to listOf("fs2", "fox sports 2"),
            "nfl net" to listOf("nfl network", "nfl net", "nfln"),
            "nfl network" to listOf("nfl network", "nfl net", "nfln"),
            "nfln" to listOf("nfl network", "nfl net", "nfln"),
            "nba tv" to listOf("nba tv", "nbatv"),
            "nhl net" to listOf("nhl network", "nhl net"),
            "nhl network" to listOf("nhl network", "nhl net"),
            "mlb net" to listOf("mlb network", "mlb net"),
            "mlb network" to listOf("mlb network", "mlb net"),
            "tnt" to listOf("tnt"),
            "tbs" to listOf("tbs"),
            "trutv" to listOf("trutv", "tru tv"),
            "usa net" to listOf("usa network", "usa net"),
            "usa network" to listOf("usa network", "usa net"),
            "cbssn" to listOf("cbs sports network", "cbssn", "cbs sports net"),
            "cbs sports network" to listOf("cbs sports network", "cbssn", "cbs sports net"),
            "btn" to listOf("big ten network", "btn", "big ten"),
            "big ten network" to listOf("big ten network", "btn", "big ten"),
            "secn" to listOf("sec network", "secn"),
            "sec network" to listOf("sec network", "secn"),
            "accn" to listOf("acc network", "accn"),
            "acc network" to listOf("acc network", "accn"),
            "golf" to listOf("golf channel", "golf"),
            "golf channel" to listOf("golf channel", "golf"),
            "tennis channel" to listOf("tennis channel"),
            "fox deportes" to listOf("fox deportes"),
            "tudn" to listOf("tudn"),
            "univision" to listOf("univision"),
            "telemundo" to listOf("telemundo"),
            "universo" to listOf("universo"),
            "peacock" to listOf("peacock"),
            "prime video" to listOf("prime video", "amazon prime"),
            "paramount plus" to listOf("paramount plus", "paramount"),
            "apple tv" to listOf("apple tv", "mls season pass"),
            "netflix" to listOf("netflix"),
            "bein sports" to listOf("bein sports", "bein"),
            "max" to listOf("max", "hbo max"),
            // ---- UK
            "sky sports" to listOf("sky sports"),
            "sky sports main event" to listOf("sky sports main event", "sky sports 1"),
            "sky sports football" to listOf("sky sports football"),
            "sky sports premier league" to listOf("sky sports premier league", "sky sports prem"),
            "sky sports arena" to listOf("sky sports arena"),
            "sky sports racing" to listOf("sky sports racing"),
            "sky sports f1" to listOf("sky sports f1", "sky sports formula 1"),
            "sky sports cricket" to listOf("sky sports cricket"),
            "sky sports golf" to listOf("sky sports golf"),
            "sky sports tennis" to listOf("sky sports tennis"),
            "tnt sports" to listOf("tnt sports"),
            "tnt sports 1" to listOf("tnt sports 1"),
            "tnt sports 2" to listOf("tnt sports 2"),
            "dazn" to listOf("dazn"),
            "itv" to listOf("itv1", "itv"),
            "itv4" to listOf("itv4"),
            "bbc" to listOf("bbc one", "bbc two", "bbc"),
            "bbc iplayer" to listOf("bbc iplayer", "bbc one", "bbc two"),
            // ---- Canada
            "tsn" to listOf("tsn"),
            "sportsnet" to listOf("sportsnet"),
            "sportsnet one" to listOf("sportsnet one"),
            "ctv" to listOf("ctv"),
            "cbc" to listOf("cbc"),
            // ---- Australia
            "fox sports australia" to listOf("fox sports", "foxsports"),
            "kayo" to listOf("kayo"),
            "stan sport" to listOf("stan sport"),
            "seven" to listOf("channel 7", "seven network", "7mate"),
            "nine" to listOf("channel 9", "nine network", "9gem"),
            "optus sport" to listOf("optus sport"),
            // ---- bein sports numbered variants (ESPN lists these for several international competitions)
            "bein sports 1" to listOf("bein sports 1", "bein 1"),
            "bein sports 2" to listOf("bein sports 2", "bein 2"),
            "bein sports 3" to listOf("bein sports 3", "bein 3")
        )

        /** Channel-name words that rule a channel out for that network (FOX News isn't FOX). */
        private val NETWORK_NOT: Map<String, List<String>> = mapOf(
            "fox" to listOf("news", "business", "deportes", "sports 1", "sports 2", "fs1", "fs2", "soccer", "weather", "life", "kids", "movies", "classics", "comedy", "nation", "family", "crime", "reality"),
            "cbs" to listOf("news", "sports", "cbssn", "golazo", "reality", "drama", "action"),
            "nbc" to listOf("news", "nbcsn", "sports", "universo", "golf"),
            "abc" to listOf("news", "family", "kids", "me", "australia"),
            "espn" to listOf("2", "u", "news", "deportes", "classic", "plus", "espn2", "espnu", "espnews"),
            "tnt" to listOf("sports 1", "sports 2", "sports 3", "sports 4", "sports 5", "drama", "series", "film", "comedy"),
            "tbs" to listOf("news"),
            "max" to listOf("cinemax", "maximum", "maxx", "movies"),
            "golf" to listOf("tv"),
            "paramount plus" to listOf("network", "comedy"),
            "itv" to listOf("itv2", "itv3", "itv4", "itvbe"),
            "bbc" to listOf("news", "parliament", "alba", "four"),
            "seven" to listOf("news", "mate extra"),
            "nine" to listOf("news", "gem extra")
        )

        fun nameQuality(name: String): String? {
            val n = norm(name)
            return when {
                listOf("4k", "uhd", "2160", "2160p").any { hasWord(n, it) } -> "4K"
                listOf("fhd", "1080", "1080p", "1080i").any { hasWord(n, it) } -> "FHD"
                listOf("hd", "720", "720p").any { hasWord(n, it) } -> "HD"
                listOf("sd", "480", "576").any { hasWord(n, it) } -> "SD"
                else -> null
            }
        }

        fun qualityRank(q: String?): Int = when (q) {
            "4K" -> 4; "FHD" -> 3; "HD" -> 2; "SD" -> 1; else -> 2
        }

        private val UNKNOWN_QUALITY = SportsChannelQuality(0, 0f, "", SportsQualitySource.PROVIDER)

        /** Your own region's words, as channel names and groups use them ("UK: TNT Sports 1", group "UK | Sports"). */
        internal val REGION_WORDS = mapOf(
            "UK" to listOf("uk", "gb", "united kingdom", "britain", "england", "scotland"),
            "IE" to listOf("ie", "ireland", "irish", "irl", "eir"),
            "US" to listOf("us", "usa", "united states"),
            "CA" to listOf("ca", "canada", "can"),
            "AU" to listOf("au", "aus", "australia", "nz", "new zealand")
        )

        /**
         * How much a channel is preferred for any game: 2 in a group you chose (Sports settings),
         * 1 from your own region (its group or the start of its name says so), else 0.
         */
        /** Words that mark a channel's language, at the start of its name or in its group ("ES: ESPN", "Deportes | Spanish"). */
        private val LANGUAGE_WORDS = mapOf(
            "es" to listOf("es", "esp", "spain", "spanish", "espanol", "latino", "latin", "latam", "mx", "mexico", "argentina", "deportes"),
            "fr" to listOf("fr", "fra", "france", "french", "francais"),
            "de" to listOf("de", "ger", "germany", "german", "deutsch", "deutschland"),
            "it" to listOf("it", "ita", "italy", "italia", "italian", "italiano"),
            "pt" to listOf("pt", "por", "portugal", "portuguese", "br", "brasil", "brazil"),
            "nl" to listOf("nl", "netherlands", "dutch", "nederland"),
            "pl" to listOf("pl", "poland", "polish", "polska"),
            "tr" to listOf("tr", "turkey", "turkish", "turkiye"),
            "ar" to listOf("arabic", "arab", "mena"),
            "ru" to listOf("ru", "russia", "russian")
        )
        private val LANGUAGE_TAG = Regex("[\\[(]([A-Za-z]{2,3})[\\])]")

        /** The language a channel's name or group says it's in, if any. */
        private fun channelLanguage(ch: LiveChannel): String? {
            val prefix = if (ch.name.contains(':') || ch.name.contains('|'))
                norm(ch.name.substringBefore(':').substringBefore('|').take(16)) else " "
            val tags = norm(LANGUAGE_TAG.findAll(ch.name).joinToString(" ") { it.groupValues[1] })
            val group = norm(ch.group.substringBefore('|').substringBefore(':'))
            return LANGUAGE_WORDS.entries.firstOrNull { (_, w) ->
                w.any { hasWord(prefix, it) || hasWord(tags, it) || (it.length > 3 && hasWord(group, it)) }
            }?.key
        }

        /**
         * Where a channel says it's from: a language other than English ("lang:es", from its
         * name or group: "ES: ESPN", "USA | Latino"), else a region ("UK", "US", "IE", "CA", "AU",
         * from its group, the start of its name, or a tag like "[UK]"). Null when it doesn't say.
         */
        fun channelRegionCode(ch: LiveChannel): String? {
            channelLanguage(ch)?.let { return "lang:$it" }
            val prefix = if (ch.name.contains(':') || ch.name.contains('|'))
                norm(ch.name.substringBefore(':').substringBefore('|').take(16)) else " "
            val tags = norm(LANGUAGE_TAG.findAll(ch.name).joinToString(" ") { it.groupValues[1] })
            val group = norm(ch.group)
            return REGION_WORDS.entries.firstOrNull { (_, w) ->
                w.any { hasWord(prefix, it) || hasWord(tags, it) || hasWord(group, it) }
            }?.key
        }

        /** Words that only say which copy of a channel it is (its quality, a backup feed). */
        private val COPY_WORDS = setOf(
            "4k", "uhd", "2160", "2160p", "fhd", "1080", "1080p", "1080i", "hd", "720", "720p", "sd", "480", "576",
            "hevc", "h265", "h264", "50fps", "60fps", "fps", "backup", "alt"
        )

        /** The same channel's copies (ESPN FHD, ESPN HD, ESPN SD) share this; other regions' don't. */
        fun copyKey(ch: LiveChannel): String =
            norm(ch.name.replace("+", " plus ")).split(' ').filter { it.isNotEmpty() && it !in COPY_WORDS }.joinToString(" ")

        /**
         * [list] (in order) with each channel's copies together: one entry per channel, the first
         * copy in the list leading (or [playingKey]'s, while it plays).
         */
        fun groupCopies(list: List<ChannelMatch>, playingKey: String? = null): List<List<ChannelMatch>> {
            val groups = LinkedHashMap<String, MutableList<ChannelMatch>>()
            list.forEach { m -> groups.getOrPut(copyKey(m.channel).ifBlank { m.channel.key }) { ArrayList() } += m }
            return groups.values.map { g ->
                val i = g.indexOfFirst { it.channel.key == playingKey }
                if (i > 0) listOf(g[i]) + g.filterIndexed { j, _ -> j != i } else g
            }
        }

        fun preferenceRank(settings: SportsSettings): (LiveChannel) -> Int {
            val groups = settings.preferredGroups.map { it.lowercase().trim() }.toSet()
            val words = REGION_WORDS[SportsCatalog.regionOf(settings)].orEmpty()
            // Channels in another language than the TV's go below the rest (a Spanish feed of the
            // game isn't what most English speakers want first). Your own groups still come first.
            val myLanguage = SportsPlatform.languageCode()
            return { ch ->
                when {
                    groups.isNotEmpty() && ch.group.lowercase().trim() in groups -> 2
                    channelLanguage(ch)?.let { it != myLanguage } == true -> -1
                    words.isNotEmpty() && (
                        norm(ch.group).let { g -> words.any { hasWord(g, it) } } ||
                            norm(ch.name.substringBefore(':').substringBefore('|').take(16)).let { n ->
                                (ch.name.contains(':') || ch.name.contains('|')) && words.any { hasWord(n, it) }
                            }
                        ) -> 1
                    else -> 0
                }
            }
        }

        fun sortMatches(list: List<ChannelMatch>, bestFirst: Boolean, rank: (LiveChannel) -> Int = { 0 }): List<ChannelMatch> {
            val qualities = if (bestFirst) list.associate { it.channel.key to sportsChannelQuality(it.channel.name, it.quality) } else emptyMap()
            return orderedMatches(list, bestFirst, rank) { qualities[it.channel.key] ?: UNKNOWN_QUALITY }
        }

        private fun orderedMatches(
            list: List<ChannelMatch>, bestFirst: Boolean, rank: (LiveChannel) -> Int, quality: (ChannelMatch) -> SportsChannelQuality,
        ): List<ChannelMatch> {
            fun band(score: Int) = when {
                score >= 150 -> 3
                score >= 80 -> 2
                score >= 55 -> 1
                else -> 0
            }
            // Your own picks first; then your groups and region; then how sure and how good.
            return if (bestFirst) list.sortedWith(
                compareByDescending<ChannelMatch> { if (band(it.score) == 3) 1 else 0 }
                    .thenByDescending { rank(it.channel) }
                    .thenByDescending { band(it.score) }
                    .thenByDescending { quality(it).height }
                    .thenByDescending { quality(it).frameRate }
                    .thenByDescending { it.score }
                    .thenBy { it.channel.name.length }
            ) else list.sortedWith(
                compareByDescending<ChannelMatch> { if (band(it.score) == 3) 1 else 0 }
                    .thenByDescending { rank(it.channel) }
                    .thenByDescending { it.score }
                    .thenBy { it.channel.number }
            )
        }
    }
}

/** The key a team's own channel is saved under: the same club or country in every competition. */
internal fun teamChannelKey(leagueId: String, teamId: String): String = SportsCatalog.teamFamily(leagueId) + "|" + teamId

/** The guide reads the matcher needs (so a test can hand it a list instead of the database). */
internal interface GuideSearch {
    fun findByWords(fromMs: Long, toMs: Long, minStopMs: Long, words: Collection<String>, inDescription: Boolean = true): List<Pair<String, EpgProgram>>
    fun range(fromMs: Long, toMs: Long, light: Boolean, channels: Collection<String>): Map<String, List<EpgProgram>>

    /** The show on at [at] on each of [channels] (null when nothing is on). */
    fun showsOnAt(at: Long, channels: Collection<String>): Map<String, EpgProgram?> =
        range(at, at + 1, light = true, channels = channels).mapValues { (_, l) -> l.firstOrNull() }

    /** Every listing starting in [fromMs, toMs) and still on after [minStopMs], one at a time, in a single pass. */
    fun scanListings(fromMs: Long, toMs: Long, minStopMs: Long, requireComplete: Boolean = false, onRow: (ch: String, start: Long, stop: Long, title: String, descr: String?, cat: String?) -> Unit)

    /** The stored guide. */
    object Store : GuideSearch {
        override fun findByWords(fromMs: Long, toMs: Long, minStopMs: Long, words: Collection<String>, inDescription: Boolean) =
            EpgStore.findByWords(fromMs, toMs, minStopMs, words, inDescription)
        override fun range(fromMs: Long, toMs: Long, light: Boolean, channels: Collection<String>) =
            EpgStore.range(fromMs, toMs, light, channels)
        // Two indexed rows a channel, instead of the 8 hours before [at] for every candidate channel.
        override fun showsOnAt(at: Long, channels: Collection<String>): Map<String, EpgProgram?> =
            runCatching { EpgStore.nowNext(channels, at).mapValues { it.value.now } }
                .getOrElse { range(at, at + 1, light = true, channels = channels).mapValues { (_, l) -> l.firstOrNull() } }
        override fun scanListings(fromMs: Long, toMs: Long, minStopMs: Long, requireComplete: Boolean, onRow: (String, Long, Long, String, String?, String?) -> Unit) =
            EpgStore.scanListings(fromMs, toMs, minStopMs, requireComplete, onRow)
    }

    /** A guide held in memory (tests). */
    class InMemory(private val programs: Map<String, List<EpgProgram>>) : GuideSearch {
        override fun findByWords(fromMs: Long, toMs: Long, minStopMs: Long, words: Collection<String>, inDescription: Boolean): List<Pair<String, EpgProgram>> {
            val clean = words.map { it.trim().lowercase() }.filter { it.length >= 3 }.distinct()
            if (clean.isEmpty()) return emptyList()
            val out = ArrayList<Pair<String, EpgProgram>>()
            programs.forEach { (ch, list) ->
                list.forEach { p ->
                    if (p.startMs < fromMs || p.startMs >= toMs || p.stopMs <= minStopMs) return@forEach
                    val text = (p.title + if (inDescription) " " + p.description.orEmpty() else "").lowercase()
                    if (clean.any { it in text }) out += ch to p
                }
            }
            return out
        }
        override fun scanListings(fromMs: Long, toMs: Long, minStopMs: Long, requireComplete: Boolean, onRow: (String, Long, Long, String, String?, String?) -> Unit) {
            programs.forEach { (ch, list) ->
                list.forEach { p ->
                    if (p.startMs < fromMs || p.startMs >= toMs || p.stopMs <= minStopMs) return@forEach
                    onRow(ch, p.startMs, p.stopMs, p.title, p.description, p.category)
                }
            }
        }
        override fun range(fromMs: Long, toMs: Long, light: Boolean, channels: Collection<String>): Map<String, List<EpgProgram>> =
            channels.distinct().associateWith { ch -> programs[ch].orEmpty().filter { it.startMs < toMs && it.stopMs > fromMs } }.filterValues { it.isNotEmpty() }
    }
}
