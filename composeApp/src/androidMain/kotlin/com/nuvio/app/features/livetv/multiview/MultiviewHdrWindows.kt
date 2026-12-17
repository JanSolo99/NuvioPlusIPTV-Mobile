package com.nuvio.app.features.livetv.multiview

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.nuvio.app.features.livetv.model.LiveTvLoadReport

/**
 * HDR panes in Multiview (as on the TV). A pane drawn on a texture can't show HDR, so an HDR
 * channel looks dark there. An expanded HDR pane always plays in a video window (only one picture
 * is big then). In the grid, video windows are tried with care: one HDR pane first, watched for
 * a black or choppy picture; if it plays well, this phone lets up to [MAX_GRID_WINDOWS] HDR panes
 * use one, and if not, it never tries again. The verdict is remembered between visits.
 * Normal (non-HDR) panes never change. Main thread only.
 */
@OptIn(UnstableApi::class)
internal object MultiviewHdrWindows {
    private const val PREFS = "livetv_multiview_hdr"
    private const val KEY_VERDICT = "grid_window_verdict"
    private const val MAX_GRID_WINDOWS = 2
    private const val TICK_MS = 1_000L
    /** Playing time after which frames made but none shown means a black picture with sound. */
    private const val BLACK_MS = 3_000L
    /** Playing time the trial watches before it decides the picture is smooth enough. */
    private const val DECIDE_MS = 10_000L

    private val main = Handler(Looper.getMainLooper())
    private val panes = LinkedHashSet<AndroidMultiviewPlayer>()
    private var verdict: Boolean? = null
    private var verdictRead = false
    private var context: Context? = null

    private var trialPane: AndroidMultiviewPlayer? = null
    private var trialCounters: androidx.media3.exoplayer.DecoderCounters? = null
    private var startShown = 0
    private var startSkipped = 0
    private var lastShown = 0
    private var lastSkipped = 0
    private var playedMs = 0L
    private var ticking = false
    private val tick = object : Runnable {
        override fun run() {
            ticking = false
            checkTrial()
            if (trialPane != null && !ticking) { ticking = true; main.postDelayed(this, TICK_MS) }
        }
    }

    private fun verdict(): Boolean? {
        if (!verdictRead) {
            verdictRead = true
            verdict = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.let { p ->
                if (p.contains(KEY_VERDICT)) p.getBoolean(KEY_VERDICT, false) else null
            }
        }
        return verdict
    }

    fun register(player: AndroidMultiviewPlayer, appContext: Context) {
        context = appContext
        panes += player
        update()
    }

    fun unregister(player: AndroidMultiviewPlayer) {
        panes -= player
        player.setGridWindow(false)
        update()
    }

    /** Works out again which HDR panes get a video window in the grid (call on any pane change). */
    fun update() {
        val eligible = panes.filter { it.mayUseGridWindow() }
        val windows: List<AndroidMultiviewPlayer> = when (verdict()) {
            false -> emptyList()
            true -> eligible.take(MAX_GRID_WINDOWS)
            null -> eligible.take(1)
        }
        val trial = if (verdict() == null) windows.firstOrNull() else null
        if (trial !== trialPane) {
            trialPane = trial
            trialCounters = null
            playedMs = 0L
            if (trial != null) {
                LiveTvLoadReport.add(
                    "Multiview: trying the phone's video window for ${trial.channelName()} (HDR) in the grid; " +
                        "if the picture goes black or choppy it will switch back on its own"
                )
                if (!ticking) { ticking = true; main.postDelayed(tick, TICK_MS) }
            }
        }
        panes.forEach { it.setGridWindow(it in windows) }
    }

    /** Looks at the trial pane once a second while it plays; only playing time counts. */
    private fun checkTrial() {
        val pane = trialPane ?: return
        val player = pane.playingEngine() ?: return
        val counters = player.videoDecoderCounters ?: return
        counters.ensureUpdated()
        if (counters !== trialCounters) {
            trialCounters = counters
            startShown = counters.renderedOutputBufferCount
            startSkipped = counters.droppedBufferCount
            lastShown = startShown
            lastSkipped = startSkipped
            playedMs = 0L
            return
        }
        // A second with no frames at all (buffering) is not playing time.
        if (counters.renderedOutputBufferCount == lastShown && counters.droppedBufferCount == lastSkipped) return
        lastShown = counters.renderedOutputBufferCount
        lastSkipped = counters.droppedBufferCount
        playedMs += TICK_MS
        val shown = (counters.renderedOutputBufferCount - startShown).coerceAtLeast(0)
        val skipped = (counters.droppedBufferCount - startSkipped).coerceAtLeast(0)
        if (shown == 0 && skipped == 0) return
        if (shown == 0 && playedMs >= BLACK_MS) return finish(pane, passed = false, shown = 0, black = true)
        if (playedMs < DECIDE_MS) return
        val rate = player.videoFormat?.frameRate?.takeIf { it > 0f }
        val perSecond = shown * 1000f / playedMs
        val choppy = (rate != null && perSecond < rate * 0.8f) || (rate == null && perSecond < 22f) || skipped > shown / 20
        finish(pane, passed = !choppy, shown = shown, black = false)
    }

    private fun finish(pane: AndroidMultiviewPlayer, passed: Boolean, shown: Int, black: Boolean) {
        val name = pane.channelName()
        verdict = passed
        verdictRead = true
        context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putBoolean(KEY_VERDICT, passed)?.apply()
        val perSecond = if (playedMs > 0L) Math.round(shown * 1000f / playedMs) else 0
        LiveTvLoadReport.add(
            when {
                passed -> "Multiview: $name (HDR) plays smoothly in the phone's video window; HDR panes in the grid will use video windows"
                black -> "Multiview: $name (HDR) showed no picture in the phone's video window; switched back and remembered for this phone"
                else -> "Multiview: $name (HDR) was choppy in the phone's video window (showed $perSecond frames a second); switched back and remembered for this phone"
            }
        )
        trialPane = null
        trialCounters = null
        update()
    }
}
