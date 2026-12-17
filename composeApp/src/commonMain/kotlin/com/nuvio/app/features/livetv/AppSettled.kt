package com.nuvio.app.features.livetv

import com.nuvio.app.features.livetv.model.LiveTvClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * When the app's first screen was drawn, so start-up reads (the saved channel list and guide,
 * the other leagues' saved scores) can wait until it's on screen instead of slowing it down.
 */
internal object AppSettled {
    /** [LiveTvClock.nowMs] when the first screen was drawn; 0 until then. */
    private val drawnAt = MutableStateFlow(0L)

    /** The app started: the fallback when the first screen is never marked drawn. */
    private var startedAt = 0L

    /** Called as Live TV starts with the app. */
    fun noteStarted() {
        if (startedAt == 0L) startedAt = LiveTvClock.nowMs()
    }

    fun markDrawn() {
        if (drawnAt.value == 0L) drawnAt.value = LiveTvClock.nowMs()
    }

    /** True once the first screen has been drawn [afterMs] ago, or, when it never is, [fallbackMs] after the app started. */
    fun settledFor(afterMs: Long, fallbackMs: Long): Boolean {
        val now = LiveTvClock.nowMs()
        val drawn = drawnAt.value
        if (drawn > 0L) return now - drawn >= afterMs
        noteStarted()
        return now - startedAt >= fallbackMs
    }

    /** Waits until the first screen has been drawn, at most [maxWaitMs]. */
    suspend fun awaitDrawn(maxWaitMs: Long) {
        withTimeoutOrNull(maxWaitMs) { drawnAt.first { it > 0L } }
    }
}
