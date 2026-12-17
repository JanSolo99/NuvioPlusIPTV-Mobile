package com.nuvio.app.features.livetv.record

import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.data.liveTvJson
import com.nuvio.app.features.livetv.model.LiveTvClock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Where you'd got to in each recording, the same on every TV and phone on the account.
 *
 * Kept in Live TV's synced settings ("recording_watched", the same format as the TV app): a JSON object
 * from recording id to "position,length,time", "W,time" (watched) or "X,time" (cleared, kept so the
 * clearing syncs too). The time is when the entry last changed; when devices combine, the later one wins.
 */
internal object RecordingResume {
    internal data class Spot(val positionMs: Long, val durationMs: Long, val watched: Boolean) {
        /** Started but not finished. */
        val inProgress: Boolean get() = !watched && positionMs > 0 && durationMs > 0
        /** How far through, 0..1. */
        val fraction: Float get() = if (durationMs > 0) (positionMs.toDouble() / durationMs).toFloat().coerceIn(0f, 1f) else 0f
        /** Whole minutes left, at least one. */
        val minutesLeft: Int get() = ((durationMs - positionMs) / 60_000L).toInt().coerceAtLeast(1)
    }

    private const val WATCHED = "W"
    private const val CLEARED = "X"
    /** Near the end counts as watched. */
    private const val END_MARGIN_MS = 60_000L
    /** A playing position is saved at most this often (each save goes out with the next sync). */
    private const val POSITION_EVERY_MS = 60_000L
    private const val FORGET_CLEARED_AFTER_MS = 90L * 24 * 3600 * 1000

    private val lastPositionWrite = HashMap<String, Long>()

    /** Every recording's spot (watched ones included); recordings never opened aren't in it. */
    val spots: Flow<Map<String, Spot>> = LiveTvPreferences.recordingWatched.map(::parseAll).distinctUntilChanged()

    fun spotNow(recordingId: String): Spot? = parse(entries(LiveTvPreferences.recordingWatchedNow())[recordingId])

    /** Where to start playing: the saved position, or the beginning when none (or watched). */
    fun resumePositionMs(recordingId: String): Long =
        spotNow(recordingId)?.takeIf { it.inProgress && it.positionMs >= 5_000L }?.positionMs ?: 0L

    /** Called while a recording plays; [final] when playback stops or pauses. */
    fun note(recordingId: String, positionMs: Long, durationMs: Long, ended: Boolean, final: Boolean) {
        if (recordingId.isBlank() || positionMs < 1_000L) return
        val now = LiveTvClock.nowMs()
        val done = ended || (durationMs > 0 && positionMs >= durationMs - END_MARGIN_MS)
        if (!done && !final) {
            val last = lastPositionWrite[recordingId] ?: 0L
            if (now - last < POSITION_EVERY_MS) return
        }
        if (!done && durationMs <= 0) return
        lastPositionWrite[recordingId] = now
        put(recordingId, if (done) "$WATCHED,$now" else "$positionMs,$durationMs,$now")
    }

    fun markWatched(recordingId: String) = put(recordingId, "$WATCHED,${LiveTvClock.nowMs()}")

    fun markUnwatched(recordingId: String) = put(recordingId, "$CLEARED,${LiveTvClock.nowMs()}")

    private fun put(recordingId: String, value: String) {
        LiveTvPreferences.editRecordingWatched { raw ->
            val now = LiveTvClock.nowMs()
            val out = LinkedHashMap(entries(raw))
            out[recordingId] = value
            // Cleared entries stop being kept after a while (they only exist so the clearing syncs).
            out.entries.removeAll { (_, v) -> v.substringBefore(',') == CLEARED && now - stamp(v) > FORGET_CLEARED_AFTER_MS }
            JsonObject(out.mapValues { JsonPrimitive(it.value) }).toString()
        }
    }

    private fun entries(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val obj = runCatching { liveTvJson.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return emptyMap()
        return obj.mapNotNull { (id, v) -> (v as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }?.let { id to it } }.toMap()
    }

    private fun parseAll(raw: String): Map<String, Spot> =
        entries(raw).mapNotNull { (id, v) -> parse(v)?.let { id to it } }.toMap()

    /** Null for a cleared entry or one that can't be read. */
    private fun parse(value: String?): Spot? {
        val p = value?.split(',') ?: return null
        return when (p[0]) {
            WATCHED -> Spot(0L, 0L, watched = true)
            CLEARED -> null
            else -> {
                val pos = p[0].toLongOrNull() ?: return null
                Spot(pos, p.getOrNull(1)?.toLongOrNull() ?: 0L, watched = false)
            }
        }
    }

    /** When an entry last changed (0 for any without a time). */
    private fun stamp(v: String): Long {
        val p = v.split(',')
        val needed = if (p[0] == WATCHED || p[0] == CLEARED) 2 else 3
        return if (p.size >= needed) p[needed - 1].toLongOrNull() ?: 0L else 0L
    }
}
