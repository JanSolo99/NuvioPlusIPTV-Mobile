package com.nuvio.app.features.livetv.multiview

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import com.nuvio.app.core.vpn.awaitVpnForPlayback
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.player.LivePlayRequest
import com.nuvio.app.features.livetv.player.LiveTvPlayback
import com.nuvio.app.features.livetv.ui.LiveTvViewState
import com.nuvio.app.features.player.playbackAudioAttributes
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.vpn.android.VpnPlaybackProtection
import com.nuvio.vpn.android.VpnPlaybackDiagnostics
import com.nuvio.app.features.livetv.model.LiveTvLoadReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/** One independently owned player; no global single-channel launch, caption, or fallback state. */
@OptIn(UnstableApi::class)
internal class AndroidMultiviewPlayer(
    context: Context,
    private val mayPlayChannel: (LiveChannel) -> Boolean = multiviewChannelPermissionGuard(),
    private val beforePrepare: (suspend (LiveChannel) -> Boolean)? = null,
) : MultiviewPlayer {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(MultiviewTileState())
    override val state: StateFlow<MultiviewTileState> = mutableState.asStateFlow()
    private var channel: LiveChannel? = null
    private var requestOverride: LivePlayRequest? = null
    private var triedTs = false
    private var triedPlainTs = false
    /** How many of [FORMAT_GUESSES] a link that doesn't say what it is has been tried as. */
    private var formatGuess = 0
    private var muted = true
    private var paused = false
    private var lifecycleStarted = false
    private var focusSuspended = false
    private var released = false
    private var prepareJob: Job? = null
    private val prepareMutex = beforePrepare?.let { Mutex() }
    private var generation = 0L
    private var engine: ExoPlayer? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    /** When the stream last started playing; a stream that keeps going a while earns fresh tries. */
    private var playingSince = 0L
    private var diagnosticReader: MultiviewPlaybackDiagnostics.Reader? = null
    private var diagnosticJob: Job? = null
    private var reconnecting = false
    private var surface: MultiviewVideoView? = null
    /** HDR picture (see MultiviewHdrWindows): expanded, or given a grid window, it draws in a video window. */
    private var isHdr = false
    private var expanded = false
    private var gridWindow = false
    private var windowShown = false
    private val focus = MultiviewAudioFocus.session(this.context)
    private val vpnSubscription = VpnPlaybackProtection.observeSettings {
        main.post {
            if (!released) {
                stopEngine()
                startIfVisible()
            }
        }
    }
    private val vpnRecovery = VpnPlaybackProtection.observeConnectionRecovered {
        main.post { recoverAfterVpn() }
    }

    /** A recovered tunnel retries only this tile's current, permitted foreground channel. */
    private fun recoverAfterVpn() {
        val selected = channel ?: return
        if (!canPlay()) return
        val state = mutableState.value
        if (!state.failed && !state.isReconnecting && state.error == null &&
            (state.isPlaying || prepareJob?.isActive == true)
        ) return
        LiveTvLoadReport.add("Multiview: the VPN works again; restarting a stopped pane")
        // Start a fresh provider request rather than retaining an expired fallback/portal URL.
        play(selected)
    }

    init {
        focus.register(this)
        MultiviewHdrWindows.register(this, this.context)
    }

    private fun useWindow(): Boolean = channel?.drm == null && isHdr && (expanded || gridWindow)

    private fun bindSurface(view: MultiviewVideoView?, player: ExoPlayer?) {
        windowShown = player != null && useWindow()
        view?.bind(player, secure = channel?.drm != null, window = windowShown)
    }

    /** Moves the picture between the texture and a video window when that choice changed. */
    private fun rebindIfNeeded() {
        val view = surface ?: return
        val player = engine ?: return
        if (useWindow() == windowShown) return
        view.bind(null)
        bindSurface(view, player)
    }

    override fun setExpanded(expanded: Boolean) {
        if (released || this.expanded == expanded) return
        this.expanded = expanded
        MultiviewHdrWindows.update()
        rebindIfNeeded()
    }

    /** Set by MultiviewHdrWindows. */
    fun setGridWindow(value: Boolean) {
        if (released || gridWindow == value) return
        gridWindow = value
        rebindIfNeeded()
    }

    /** Could take a video window in the grid: HDR, playing without an error, not expanded, no DRM. */
    fun mayUseGridWindow(): Boolean =
        !released && isHdr && !expanded && channel?.drm == null && engine != null && mutableState.value.error == null

    fun channelName(): String = channel?.name ?: "the HDR channel"

    fun playingEngine(): ExoPlayer? = engine?.takeIf { it.isPlaying }

    private fun setHdr(value: Boolean) {
        if (isHdr == value) return
        isHdr = value
        MultiviewHdrWindows.update()
        rebindIfNeeded()
    }

    /** Channels whose decoder line is already in the report, so a reconnect doesn't repeat it. */
    private val decoderReported = mutableSetOf<String>()

    /**
     * Which video decoder the phone gave this pane and the picture's colour format, once per
     * channel, so a pane whose picture looks wrong (e.g. tinted) can be told apart from one that's fine.
     */
    private val decoderReport = object : androidx.media3.exoplayer.analytics.AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            if (released) return
            val ch = channel ?: return
            val f = engine?.videoFormat
            val key = "${ch.key}|$decoderName|${f?.sampleMimeType}|${f?.width}x${f?.height}|${f?.colorInfo}"
            if (!decoderReported.add(key)) return
            com.nuvio.app.features.livetv.model.LiveTvLoadReport.add(
                "Multiview: ${ch.name} video decoder $decoderName (${MultiviewDecoderReport.decodersOpen()} Multiview decoders open); " +
                    MultiviewDecoderReport.describe(f)
            )
        }
    }

    override fun play(channel: LiveChannel) {
        if (released) return
        stopEngine()
        this.channel = channel
        requestOverride = null
        triedTs = false
        triedPlainTs = false
        formatGuess = 0
        focusSuspended = false
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempt = 0
        playingSince = 0L
        reconnecting = false
        mutableState.value = MultiviewTileState()
        startIfVisible()
    }

    /**
     * A dropped stream (a network blip, the provider closing the connection) tries the channel
     * again after a short wait, like the full-screen player, while Auto-reconnect is on.
     * False when out of tries.
     */
    private fun scheduleReconnect(): Boolean {
        val selected = channel ?: return false
        if (!LiveTvPreferences.currentSettings().autoReconnect) return false
        // Playing for a while since the last drop counts as recovered: start the tries over.
        if (playingSince > 0L && SystemClock.elapsedRealtime() - playingSince >= RECOVERED_AFTER_MS) reconnectAttempt = 0
        playingSince = 0L
        if (reconnectAttempt >= MAX_RECONNECTS) {
            com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Multiview: ${selected.name} gave up after $MAX_RECONNECTS reconnects")
            return false
        }
        val attempt = ++reconnectAttempt
        com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Multiview: ${selected.name} dropped, reconnecting (try $attempt)")
        stopEngine()
        reconnecting = true
        mutableState.value = MultiviewTileState(isReconnecting = true)
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay((attempt * 2_000L).coerceAtMost(10_000L))
            if (released || channel != selected) return@launch
            startIfVisible()
        }
        return true
    }

    override fun setMuted(muted: Boolean) {
        if (released) return
        this.muted = muted
        if (muted) {
            if (!canPlay()) {
                stopEngine()
                return
            }
            // PCM volume is applied before the old audio track is disabled or focus is released.
            silence()
            focus.abandon(this)
        } else {
            // Explicit selection also resumes the session after a call or another focus loss.
            focus.resumeSession()
            if (engine != null) applyAudioState() else startIfVisible()
        }
    }

    override fun setPaused(paused: Boolean) {
        if (released) return
        this.paused = paused
        if (paused) stopEngine() else startIfVisible()
    }

    fun setLifecycleStarted(started: Boolean) {
        if (released) return
        lifecycleStarted = started
        if (!started) stopEngine() else {
            resumeAfterAudioFocusLoss()
            startIfVisible()
        }
    }

    fun attachSurface(view: MultiviewVideoView) {
        if (released || surface === view) return
        surface?.bind(null)
        surface = view
        bindSurface(view, engine)
        startIfVisible()
    }

    fun detachSurface(view: MultiviewVideoView) {
        view.bind(null)
        if (surface === view) {
            surface = null
            stopEngine()
        }
    }

    override fun release() {
        if (released) return
        released = true
        reconnectJob?.cancel()
        stopEngine()
        surface = null
        channel = null
        requestOverride = null
        vpnSubscription.close()
        vpnRecovery.close()
        focus.unregister(this)
        MultiviewHdrWindows.unregister(this)
        scope.cancel()
    }

    override suspend fun releaseAndJoin() {
        release()
        scope.coroutineContext[Job]?.join()
    }

    internal fun silence() {
        engine?.let { player ->
            player.volume = 0f
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        }
    }

    internal fun suspendForAudioFocusLoss() {
        if (released) return
        focusSuspended = true
        stopEngine()
        mutableState.value = MultiviewTileState(error = "Playback paused by another app. Select a tile to resume.")
    }

    internal fun resumeAfterAudioFocusLoss() {
        if (released || !focusSuspended) return
        focusSuspended = false
        mutableState.value = MultiviewTileState()
        startIfVisible()
    }

    private fun canPlay() = !released && !paused && lifecycleStarted && !focusSuspended && surface != null &&
        channel?.let(mayPlayChannel) == true

    private fun startIfVisible() {
        val selected = channel ?: return
        if (!canPlay()) {
            if (engine != null || prepareJob?.isActive == true) stopEngine()
            return
        }
        if (engine != null || prepareJob?.isActive == true) return
        val token = generation
        val override = requestOverride
        mutableState.value = MultiviewTileState(isLoading = !reconnecting, isReconnecting = reconnecting)
        prepareJob = scope.launch {
            // Preview replacements wait for any cancelled provider preparation to finish.
            prepareMutex?.lock()
            try {
                beforePrepare?.let {
                    ensureActive()
                    if (!it(selected) || token != generation || !canPlay()) return@launch
                }
                // Some providers (Stalker portals) look the link up first, so this waits for it here.
                val request = override ?: LiveTvPlayback.requestFor(selected)
                val source = multiviewMediaSource(context, selected, request)
                val protectionStarted = SystemClock.elapsedRealtime()
                // Re-check when profile/scope settings change while the connection is prepared.
                try {
                    do {
                        val revision = VpnPlaybackProtection.settingsRevision()
                        awaitVpnForPlayback(context, request.url)
                        selected.drm?.license?.trim()?.takeIf {
                            it.startsWith("http://", true) || it.startsWith("https://", true)
                        }?.let { awaitVpnForPlayback(context, it) }
                    } while (revision != VpnPlaybackProtection.settingsRevision())
                    val waited = SystemClock.elapsedRealtime() - protectionStarted
                    if (waited >= 1_000) LiveTvLoadReport.add("Multiview protection: preparation_wait_ms=$waited; outcome=ready")
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    LiveTvLoadReport.add("Multiview protection: preparation_wait_ms=${SystemClock.elapsedRealtime() - protectionStarted}; outcome=failed")
                    throw failure
                }
                if (token != generation || !canPlay()) return@launch
                val player = buildPlayer()
                engine = player
                diagnosticReader = playbackDiagnostics.register { diagnosticSnapshot(player, request.url) }
                player.addAnalyticsListener(decoderReport)
                MultiviewDecoderReport.openPlayers += player
                player.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() {
                        if (engine === player) {
                            mutableState.value = mutableState.value.copy(hasRenderedVideoFrame = true)
                        }
                    }

                    override fun onEvents(player: Player, events: Player.Events) {
                        if (engine !== player) return
                        val transfer = (player as? ExoPlayer)?.videoFormat?.colorInfo?.colorTransfer
                        setHdr(transfer == C.COLOR_TRANSFER_ST2084 || transfer == C.COLOR_TRANSFER_HLG)
                        diagnosticReader?.stateChanged(player.playbackState, player.playWhenReady, player.isPlaying)
                        if (player.isPlaying) {
                            if (playingSince == 0L) playingSince = SystemClock.elapsedRealtime()
                            reconnecting = false
                        }
                        if (player.playbackState == Player.STATE_ENDED) {
                            // A live stream never really ends: the provider closed the connection.
                            if (scheduleReconnect()) return
                            stopEngine()
                            mutableState.value = MultiviewTileState(error = "Lost the connection to this stream. Select Retry or choose another channel.", failed = true)
                            return
                        }
                        mutableState.value = MultiviewTileState(
                            isLoading = !reconnecting && !player.isPlaying && player.playbackState == Player.STATE_BUFFERING,
                            isPlaying = player.isPlaying,
                            isReconnecting = reconnecting,
                            hasRenderedVideoFrame = mutableState.value.hasRenderedVideoFrame,
                            videoWidth = player.videoSize.width,
                            videoHeight = player.videoSize.height,
                            videoFrameRate = engine?.videoFormat?.frameRate?.takeIf { it in 1f..240f } ?: 0f,
                        )
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (engine !== player) return
                        diagnosticReader?.failed(error.errorCode)
                        // The same stream fallbacks as the full-screen player: a link that doesn't say what
                        // it is tried as HLS then DASH, an unreadable HLS playlist as TS.
                        val other = if (selected.drm == null && selected.stalker == null) otherFormat(error, request) else null
                        if (other != null) {
                            com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Multiview: ${selected.name} failed (${error.errorCodeName}); trying it " +
                                if (other.url != request.url) "with the provider's TS link" else "as ${other.streamType ?: "TS"}")
                            requestOverride = other
                            stopEngine()
                            startIfVisible()
                            return
                        }
                        // Retry only this channel as TS; do not alter shared fallback bookkeeping.
                        val ts = if (!triedTs && selected.drm == null && error.errorCode in 2000..3999 &&
                            multiviewHttpStatus(error) !in listOf(401, 403, 429, 456, 458, 509)) {
                            LiveTvPlayback.tsLinkFor(request.url)
                        } else null
                        if (ts != null && ts != request.url) {
                            com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Multiview: ${selected.name} failed (${error.errorCodeName}); trying its TS link")
                            triedTs = true
                            requestOverride = request.copy(url = ts, streamType = null)
                            stopEngine()
                            startIfVisible()
                        } else if (!multiviewRetryable(error) || !scheduleReconnect()) {
                            com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Multiview: ${selected.name} won't play (${error.errorCodeName}${multiviewHttpStatus(error)?.let { ", HTTP $it" } ?: ""})")
                            stopEngine()
                            reconnecting = false
                            mutableState.value = MultiviewTileState(error = multiviewPlaybackError(error), failed = true)
                        }
                    }
                })
                bindSurface(surface, player)
                player.setMediaSource(source)
                applyAudioState()
                if (engine !== player) return@launch
                player.playWhenReady = true
                player.prepare()
                diagnosticJob = scope.launch {
                    while (engine === player && canPlay()) {
                        delay(MultiviewPlaybackDiagnostics.SAMPLE_MS)
                        if (engine === player && canPlay()) playbackDiagnostics.sample()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (token != generation || released) return@launch
                stopEngine()
                mutableState.value = MultiviewTileState(error =
                    (failure as? MultiviewSourceException)?.tileMessage
                        ?: "Playback could not start. Check the channel and VPN settings.",
                    failed = true,
                )
            } finally {
                prepareMutex?.unlock()
            }
        }
    }

    /** Another way to play a stream that failed to read, or null when everything has been tried. */
    private fun otherFormat(error: PlaybackException, request: LivePlayRequest): LivePlayRequest? {
        // A link that doesn't say what it is ("container unsupported"): HLS, then DASH.
        if (multiviewIsUnrecognizedFormat(error) && formatGuess < FORMAT_GUESSES.size) {
            return request.copy(streamType = FORMAT_GUESSES[formatGuess++])
        }
        // An HLS playlist that can't be read: the provider's TS link, then the link read as plain TS.
        if (multiviewIsMalformedManifest(error)) {
            if (!triedTs) {
                val ts = LiveTvPlayback.tsLinkFor(request.url)
                if (ts != null && ts != request.url) {
                    triedTs = true
                    return request.copy(url = ts, streamType = null)
                }
            }
            if (!triedPlainTs && request.streamType != "ts") {
                triedPlainTs = true
                return request.copy(streamType = "ts")
            }
        }
        return null
    }

    private fun applyAudioState() {
        val player = engine ?: return
        if (!canPlay()) {
            stopEngine()
            return
        }
        if (muted) {
            silence()
            focus.abandon(this)
        } else if (focus.acquire(this)) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false).build()
            player.volume = 1f
        } else {
            suspendForAudioFocusLoss()
        }
    }

    private fun stopEngine() {
        generation++
        diagnosticJob?.cancel()
        diagnosticJob = null
        diagnosticReader?.close()
        diagnosticReader = null
        prepareJob?.cancel()
        prepareJob = null
        val previous = engine
        engine = null // Stale listeners cannot overwrite this tile's next request.
        previous?.volume = 0f
        surface?.bind(null)
        windowShown = false
        if (isHdr) {
            // The next stream says again whether it is HDR.
            isHdr = false
            MultiviewHdrWindows.update()
        }
        focus.abandon(this)
        previous?.let {
            it.removeAnalyticsListener(decoderReport)
            MultiviewDecoderReport.openPlayers -= it
        }
        previous?.run {
            playWhenReady = false
            stop()
            clearMediaItems()
            clearVideoSurface()
            release()
        }
        mutableState.value = mutableState.value.copy(
            isLoading = false,
            isPlaying = false,
            hasRenderedVideoFrame = false,
            videoWidth = 0,
            videoHeight = 0,
            videoFrameRate = 0f,
        )
    }

    private fun diagnosticSnapshot(player: ExoPlayer, source: String): MultiviewPlaybackDiagnostics.Snapshot {
        val counters = player.videoDecoderCounters
        counters?.ensureUpdated()
        return MultiviewPlaybackDiagnostics.Snapshot(
            player.playbackState, player.playWhenReady, player.isPlaying, player.totalBufferedDuration,
            counters, counters?.renderedOutputBufferCount, counters?.droppedBufferCount,
            VpnPlaybackDiagnostics.playbackSample(source),
        )
    }

    private companion object {
        val playbackDiagnostics = MultiviewPlaybackDiagnostics(LiveTvLoadReport::add)
    }

    private fun buildPlayer(): ExoPlayer {
        val lowMemory = (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true
        val renderers = object : DefaultRenderersFactory(context) {
            @Suppress("DEPRECATION")
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                // A context lets Media3 replace the PCM capabilities with HDMI passthrough support.
                DefaultAudioSink.Builder()
                    // Passthrough can ignore volume. Decode to PCM so muting is reliable.
                    .setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    // Offload is already off unless asked for. Don't switch it off here: that call only
                    // exists on Android 10 and up, and on older phones it stopped every tile from starting.
                    .build()
        }.setEnableDecoderFallback(true)
        val loadControl = DefaultLoadControl.Builder()
            // Enough ahead to ride out a provider's small hiccups: with only 2 s kept, two or more
            // streams sharing the connection made the tiles take turns stuttering.
            .setBufferDurationsMs(12_000, 30_000, 1_500, 3_000)
            .setBackBuffer(0, false)
            .setTargetBufferBytes((if (lowMemory) 6 else 16) * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        return ExoPlayer.Builder(context, renderers)
            .setAudioAttributes(playbackAudioAttributes, false)
            .setHandleAudioBecomingNoisy(false)
            .setLoadControl(loadControl)
            .build().apply {
                volume = 0f
                trackSelectionParameters = trackSelectionParameters.buildUpon()
                    .setMaxVideoSize(1280, 720)
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .setAudioOffloadPreferences(TrackSelectionParameters.AudioOffloadPreferences.Builder()
                        .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED).build())
                    .build()
            }
    }
}

/** Native lifecycle callbacks may run before Compose refreshes a backgrounded selection. */
internal fun multiviewChannelPermissionGuard(): (LiveChannel) -> Boolean {
    fun profileId() = ProfileRepository.state.value.activeProfile?.profileIndex ?: ProfileRepository.activeProfileId
    val creatingProfile = profileId()
    return { selected ->
        creatingProfile == profileId() && LiveTvViewState.list.value.visible.any { it == selected }
    }
}

internal fun multiviewHttpStatus(failure: Throwable): Int? {
    var current: Throwable? = failure
    repeat(8) {
        val cause = current ?: return null
        if (cause is HttpDataSource.InvalidResponseCodeException) return cause.responseCode
        current = cause.cause?.takeUnless { it === cause }
    }
    return null
}

/** Formats tried, in order, for a link that doesn't say what it is. */
private val FORMAT_GUESSES = listOf("hls", "dash")

/** The player couldn't tell what kind of stream the link is. */
internal fun multiviewIsUnrecognizedFormat(error: PlaybackException): Boolean {
    var cause: Throwable? = error
    repeat(8) {
        val c = cause ?: return@repeat
        if (c is UnrecognizedInputFormatException) return true
        if (c is ParserException && c.message?.contains("ontainer", true) == true) return true
        cause = c.cause?.takeUnless { it === c }
    }
    return error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
}

/** An HLS playlist the player couldn't read (often a link that sends plain TS under a .m3u8 name). */
internal fun multiviewIsMalformedManifest(error: PlaybackException): Boolean {
    if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED) return true
    var cause: Throwable? = error
    repeat(8) {
        val c = cause ?: return@repeat
        if (c is ParserException && c.message?.contains("malformed", true) == true) return true
        cause = c.cause?.takeUnless { it === c }
    }
    return false
}

private const val MAX_RECONNECTS = 6
private const val RECOVERED_AFTER_MS = 60_000L

/**
 * Worth reconnecting: dropped connections, timeouts, provider hiccups and connection limits
 * (another stream may free up). Not refused/missing streams, protected channels or decoders.
 */
internal fun multiviewRetryable(error: PlaybackException): Boolean {
    multiviewHttpStatus(error)?.let { return it !in listOf(401, 403, 404, 410) }
    return when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
        PlaybackException.ERROR_CODE_TIMEOUT,
        PlaybackException.ERROR_CODE_UNSPECIFIED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        // The phone took this pane's decoder away for a moment (another pane or app needed it).
        PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> true
        else -> false
    }
}

internal fun multiviewPlaybackError(failure: Throwable): String = when (multiviewHttpStatus(failure)) {
    429, 456, 458, 509 -> "The provider's connection limit was reached. Try fewer panes."
    401, 403 -> "The provider refused this channel. Check your subscription or choose another channel."
    else -> when ((failure as? PlaybackException)?.errorCode ?: 0) {
        in 4000..4999 -> "This stream cannot be decoded. Try fewer panes or another channel."
        in 6000..6999 -> "This protected stream could not be opened on this device."
        else -> "This channel could not be played. Select it again to retry."
    }
}
