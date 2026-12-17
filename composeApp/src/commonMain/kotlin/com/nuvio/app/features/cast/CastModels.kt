package com.nuvio.app.features.cast

import kotlinx.coroutines.flow.StateFlow

/** How the phone talks to a TV: Google Cast (Chromecast, Google TV) or DLNA / UPnP (smart TVs, Fire TV receiver apps). */
enum class CastProtocol { GoogleCast, Dlna }

data class CastDevice(
    val id: String,
    val name: String,
    val protocol: CastProtocol,
    /** Model or maker, when the device says it. */
    val detail: String? = null,
)

/** What the TV is asked to play. The TV fetches [url] itself, so it must be reachable from the TV. */
data class CastMedia(
    val url: String,
    val title: String,
    val subtitle: String? = null,
    val posterUrl: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val startPositionMs: Long = 0L,
    val isLive: Boolean = false,
    /** A content type learned from the server, used instead of guessing from the address. */
    val mimeOverride: String? = null,
    /** Already measured by the phone player before handoff. Absent on a replacement source. */
    val videoHint: CastVideoHint? = null,
    /** The phone's audio and subtitle choice, carried to the TV. */
    val tracks: CastTrackSelection = CastTrackSelection(),
    val startPaused: Boolean = false,
) {
    val mimeType: String get() = mimeOverride ?: CastMediaSupport.guessMimeType(url, isLive)
}

enum class CastFailure {
    /** The TV could not be reached or refused the connection. */
    Connection,
    /** The TV was reached but would not play the stream (a format or codec it can't decode). */
    Load,
    /** The TV took the stream but it never got going, or froze for good (too slow, or it can't decode it). */
    Stalled,
    /** The connection to the TV dropped. */
    Lost,
}

sealed interface CastState {
    data object Idle : CastState
    /** Starting on [device]; [attempt] counts the ways of sending the source tried so far, of [attempts]. */
    data class Connecting(val device: CastDevice, val attempt: Int = 1, val attempts: Int = 1, val conversion: CastConversion? = null) : CastState
    data class Active(
        val device: CastDevice,
        val media: CastMedia,
        val isPlaying: Boolean,
        val isBuffering: Boolean,
        val positionMs: Long,
        val durationMs: Long,
        val conversion: CastConversion? = null,
        /** The audio track can be switched (the phone repackages the video and reloads it). */
        val audioSelectable: Boolean = false,
        val captions: List<CastCaption> = emptyList(),
        val activeCaption: Long? = null,
    ) : CastState
    /** [detail] is for logs only (status codes, which attempt failed). */
    data class Failed(val device: CastDevice?, val failure: CastFailure, val detail: String? = null) : CastState
}

val CastState.device: CastDevice?
    get() = when (this) {
        CastState.Idle -> null
        is CastState.Connecting -> device
        is CastState.Active -> device
        is CastState.Failed -> device
    }

val CastState.isCasting: Boolean
    get() = this is CastState.Connecting || this is CastState.Active

/**
 * Sends playback to a TV. One engine per app; it keeps at most one cast session. All calls are made
 * from the main thread and return at once; results arrive through [state].
 */
interface CastEngine {
    /** Devices found on the local network since [startDiscovery]. */
    val devices: StateFlow<List<CastDevice>>
    val state: StateFlow<CastState>

    fun startDiscovery()
    fun stopDiscovery()

    /** Connects to [device] (ending any other cast) and plays [media] there. */
    fun cast(device: CastDevice, media: CastMedia)

    /** Plays [media] on the device already casting, e.g. after a channel change on the phone. */
    fun replaceMedia(media: CastMedia)

    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    /** Shows the caption track [id] from [CastState.Active.captions] on the TV; null turns captions off. */
    fun selectCaption(id: Long?) = Unit

    /** Stops playback on the TV and disconnects. */
    fun stop()

    /** Forgets a [CastState.Failed] result. */
    fun clearFailure()
}

/** The platform's cast engine, or null where casting isn't offered. */
expect fun platformCastEngine(): CastEngine?
