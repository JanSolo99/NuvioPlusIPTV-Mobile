package com.nuvio.app.features.livetv.sports

import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.sports.probe.SportsChannelChecks
import com.nuvio.app.features.livetv.sports.probe.SportsProbeStatus
import com.nuvio.app.features.livetv.sports.probe.sportsProbeSupported
import com.nuvio.app.features.livetv.ui.sports.SportsActions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.livetv_sports_autoplay_checking
import nuvio.composeapp.generated.resources.livetv_sports_autoplay_finding
import nuvio.composeapp.generated.resources.livetv_sports_autoplay_pick_source
import org.jetbrains.compose.resources.getString

/** What tapping a live game does (Settings › Live TV › Sports › Game Autoplay), as on the TV. */
enum class SportsAutoplayMode { OFF, IMMEDIATE, CHECK }

internal object SportsAutoplay {
    const val DEFAULT_CHECKS = 3
    private const val PER_STREAM_MS = 7_000L
    val checkChoices = listOf(1, 2, 3, 4, 5)

    fun checkCount(count: Int): Int = count.takeIf { it in checkChoices } ?: DEFAULT_CHECKS

    private fun checkWindow(count: Int): Long = minOf(20_000L, PER_STREAM_MS * count.coerceIn(1, checkChoices.last()) + 1_000L)

    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private var job: Job? = null

    /** A game card was tapped: its page, or with Game Autoplay on and the game live, play it. */
    fun selectGame(ev: SportsEvent, actions: SportsActions) {
        val mode = SportsRepository.settings.value.gameAutoplay
        if (mode == SportsAutoplayMode.OFF || ev.state != GameState.LIVE) {
            actions.onOpenGame(ev)
            return
        }
        start(ev, actions, mode, pageMatches = null)
    }

    /** The game page's Watch button: the first channel, or the best one that works with Check streams first. */
    fun watch(ev: SportsEvent, actions: SportsActions, pageMatches: List<ChannelMatch>) {
        if (SportsRepository.settings.value.gameAutoplay != SportsAutoplayMode.CHECK) {
            pageMatches.firstOrNull()?.let { actions.onPlay(it.channel, ev.title) }
            return
        }
        start(ev, actions, SportsAutoplayMode.CHECK, pageMatches)
    }

    private fun start(ev: SportsEvent, actions: SportsActions, mode: SportsAutoplayMode, pageMatches: List<ChannelMatch>?) {
        job?.cancel()
        job = scope.launch {
            val profile = LiveTvPreferences.activeProfile.value
            val candidates = (pageMatches ?: SportsRepository.matches.value[ev.id].orEmpty())
                .map { it.channel }
                .filter { it.sourceId != SportsVideos.SOURCE_ID }
                .distinctBy { it.key }
                .filter { SportsChannelChecks.mayPreview(ev.id, profile, it) }
            val picked = when {
                candidates.isEmpty() -> null
                mode == SportsAutoplayMode.CHECK && sportsProbeSupported -> checkFirst(ev, profile, candidates, onPage = pageMatches != null)
                else -> candidates.first()
            }
            if (picked != null && LiveTvPreferences.activeProfile.value == profile) {
                actions.onPlay(picked, ev.title)
                return@launch
            }
            // Nothing confirmed: choose from the game's channels.
            if (candidates.isNotEmpty()) NuvioToastController.show(getString(Res.string.livetv_sports_autoplay_pick_source))
            if (pageMatches == null) actions.onOpenGame(ev)
            // No channel found for it yet: its page looks for one right away, and the game you
            // asked for plays as soon as its channel turns up (while its page is still open).
            if (candidates.isEmpty() && pageMatches == null) {
                NuvioToastController.show(getString(Res.string.livetv_sports_autoplay_finding))
                val found = withTimeoutOrNull(FIND_WAIT_MS) {
                    SportsRepository.matches.first { !it[ev.id].isNullOrEmpty() }
                }?.get(ev.id).orEmpty()
                if (found.isNotEmpty() && SportsRepository.isGameOpen(ev.id) && LiveTvPreferences.activeProfile.value == profile) {
                    start(ev, actions, mode, found)
                }
            }
        }
    }

    /** How long a game asked for with no channel yet waits for one to be found. */
    private const val FIND_WAIT_MS = 10 * 60_000L

    /** Checks the top few streams (in the game's channel order) and returns the first that works. */
    private suspend fun checkFirst(ev: SportsEvent, profile: Int, ranked: List<LiveChannel>, onPage: Boolean): LiveChannel? {
        val limit = checkCount(SportsRepository.settings.value.gameAutoplayChecks)
        val checked = ranked.take(limit)
        val keys = checked.map { it.key }
        NuvioToastController.show(getString(Res.string.livetv_sports_autoplay_checking))
        // The game page already runs checks for this game; a card tap opens them just for this.
        val opened = !onPage || !SportsChannelChecks.owns(ev.id)
        if (opened) SportsChannelChecks.open(ev.id, profile, checked, allowDuringPlayback = false)
        try {
            SportsChannelChecks.recheck(ev.id, profile)
            val done = setOf(SportsProbeStatus.WORKING, SportsProbeStatus.UNAVAILABLE, SportsProbeStatus.UNVERIFIED,
                SportsProbeStatus.PROTECTED, SportsProbeStatus.DEFERRED)
            val results = withTimeoutOrNull(checkWindow(limit)) {
                SportsChannelChecks.results.first { r ->
                    // Stop as soon as the best-ranked stream that can still win is confirmed working.
                    val firstOpen = keys.firstOrNull { r[it]?.status != SportsProbeStatus.UNAVAILABLE && r[it]?.status != SportsProbeStatus.PROTECTED }
                    (firstOpen != null && r[firstOpen]?.status == SportsProbeStatus.WORKING) || keys.all { r[it]?.status in done }
                }
            } ?: SportsChannelChecks.results.value
            SportsChannelChecks.stopAndJoin(ev.id)
            return checked.firstOrNull { results[it.key]?.status == SportsProbeStatus.WORKING && SportsChannelChecks.mayPreview(ev.id, profile, it) }
        } finally {
            if (opened) SportsChannelChecks.close(ev.id)
            else SportsChannelChecks.resume(ev.id)
        }
    }
}
