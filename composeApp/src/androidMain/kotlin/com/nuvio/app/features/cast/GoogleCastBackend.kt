package com.nuvio.app.features.cast

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import co.touchlab.kermit.Logger
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.HlsSegmentFormat
import com.google.android.gms.cast.HlsVideoSegmentFormat
import com.google.android.gms.cast.MediaError
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.images.WebImage
import com.nuvio.app.features.player.SubtitleLanguageMatching
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Chromecast and Google TV through the Cast SDK and Google's Default Media Receiver. Main thread only.
 *
 * A cast connects to the device and works out the ways to send the source ([CastSourcePlanner]) at
 * the same time, then tries them in turn: one the TV refuses or errors on moves on to the next.
 *
 * Playing means the TV's position actually moves, not just that it says it is playing: a TV that
 * took the stream but never gets going within [START_TIMEOUT_MS], or freezes for [STALL_TIMEOUT_MS]
 * later on, can retry with a different encoding. An exhausted plan stops the receiver.
 */
internal class GoogleCastBackend private constructor(
    private val context: Context,
    private val planner: CastSourcePlanner,
) : CastBackend {
    private val log = Logger.withTag("GoogleCast")
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val router = MediaRouter.getInstance(context)
    private val selector = MediaRouteSelector.Builder()
        .addControlCategory(
            CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID),
        )
        .build()

    private val _devices = MutableStateFlow<List<CastDevice>>(emptyList())
    override val devices: StateFlow<List<CastDevice>> = _devices
    private val _state = MutableStateFlow<CastState>(CastState.Idle)
    override val state: StateFlow<CastState> = _state

    private var castContext: CastContext? = null
    private var contextRequested = false
    private val whenContextReady = mutableListOf<(CastContext) -> Unit>()
    private var discovering = false

    private class Route(val media: CastMedia, val mode: CastConversion? = null)

    /** One cast request: what was asked for, and how far it got. */
    private inner class Attempt(val device: CastDevice, val requested: CastMedia) {
        var plan: List<Route>? = null
        var probe: CastVodProbe? = null
        var resumeMs = requested.startPositionMs
        val timeoutMs get() = if (probe == null) START_TIMEOUT_MS else 18_000L
        var session: CastSession? = null
        var index = -1
        var loaded = false
        var started = false
        var startPaused = requested.startPaused
        /** The TV's position when it first said it was playing, and when that was; -1 before. */
        var playingFromMs = -1L
        var playingSince = 0L
        /** The last time the TV's position moved (or it was paused on purpose). */
        var lastPositionMs = -1L
        var lastProgressAt = 0L
        var mediaError: String? = null
        /** The connection to the TV dropped and hasn't come back yet. */
        var suspended = false
        /** The caption track to show, kept across retries; one of [SIDELOADED_CAPTION_BASE]'s IDs or the TV's. */
        var caption: Long? = requested.tracks.subtitleIndex
            .takeIf { it in requested.tracks.subtitles.indices }?.let { SIDELOADED_CAPTION_BASE + it }
        /** An embedded subtitle language was looked for among the TV's text tracks. */
        var captionMatched = false
        val failures = mutableListOf<String>()
        val route get() = plan?.getOrNull(index)
        val current get() = route?.media
        val sentType get() = if (route?.mode != null) CastMediaSupport.HLS else current?.mimeType
    }

    private var attempt: Attempt? = null
    private var planJob: Job? = null
    private var attachedClient: RemoteMediaClient? = null
    private val startWatchdog = Runnable {
        val running = attempt ?: return@Runnable
        if (running.started) return@Runnable
        val why = "did not start within ${running.timeoutMs / 1000} s"
        if (running.index < 0) {
            fail(running, CastFailure.Connection, "TV connection timed out")
        } else if (running.probe != null) {
            nextAttempt(running, why)
        } else if (running.loaded) {
            // The TV has the stream but can't get it going: too slow, not seekable to the resume
            // point, or a codec it can't decode. The same file under another content type won't help.
            running.failures += "${running.sentType}: $why"
            fail(running, CastFailure.Stalled, running.failures.joinToString("; "))
        } else {
            nextAttempt(running, why)
        }
    }

    /** Every two seconds while casting: a TV that took the stream and then froze ends the cast. */
    private val stallCheck = object : Runnable {
        override fun run() {
            val running = attempt ?: return
            val index = running.index
            publishStatus()
            // A failure or the next attempt took over (and rescheduled this check itself).
            if (attempt !== running || running.index != index) return
            if (running.started && SystemClock.elapsedRealtime() - running.lastProgressAt > STALL_TIMEOUT_MS) {
                running.failures += "${running.sentType}: froze for ${STALL_TIMEOUT_MS / 1000} s" +
                    (running.mediaError?.let { " ($it)" } ?: "")
                if (!retryConverted(running)) fail(running, CastFailure.Stalled, running.failures.joinToString("; "))
                return
            }
            main.postDelayed(this, STALL_CHECK_MS)
        }
    }

    private val routerCallback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
    }

    private val clientCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() = publishStatus()

        // The receiver's own reason (e.g. 104: format not supported), for the log and the failure.
        override fun onMediaError(error: MediaError) {
            val running = attempt ?: return
            running.mediaError = "receiver error ${error.detailedErrorCode ?: "?"}" +
                (error.reason?.takeIf { it.matches(Regex("[A-Z_]{1,64}")) }?.let { " $it" } ?: "")
            log.w { "Attempt ${running.index + 1}: ${running.mediaError} (${error.type})" }
        }
    }

    private val progressListener = RemoteMediaClient.ProgressListener { _, _ -> publishStatus() }

    private val sessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) = Unit
        override fun onSessionStarted(session: CastSession, sessionId: String) = onSessionReady(session)
        override fun onSessionStartFailed(session: CastSession, error: Int) = onSessionFailed("session start failed: $error")
        override fun onSessionEnding(session: CastSession) = Unit
        override fun onSessionEnded(session: CastSession, error: Int) {
            val running = attempt
            // Moving to another Cast device ends the old session first; the new one is still on its way.
            if (running != null && running.session == null) return
            log.i { "Session ended (error $error)" }
            detachClient()
            main.removeCallbacks(startWatchdog)
            main.removeCallbacks(stallCheck)
            attempt = null
            planner.relay.stopVod()
            // Stopped with the TV's remote (or another phone) after it was playing: an ordinary end,
            // not a lost connection. Lost is a session that dropped, or ended before it ever played.
            val lost = running != null && error != 0 && (running.suspended || !running.started)
            _state.value = if (lost) {
                CastState.Failed(running!!.device, CastFailure.Lost, "session ended: $error")
            } else {
                CastState.Idle
            }
        }
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            val running = attempt
            if (running?.session != null) {
                // Back after a network blip: carry on with the same media.
                running.suspended = false
                running.session = session
                session.remoteMediaClient?.let(::attachClient)
                publishStatus()
            } else {
                onSessionReady(session)
            }
        }
        override fun onSessionResumeFailed(session: CastSession, error: Int) = onSessionFailed("session resume failed: $error")
        override fun onSessionSuspended(session: CastSession, reason: Int) {
            log.i { "Session suspended ($reason)" }
            attempt?.suspended = true
            (_state.value as? CastState.Active)?.let { _state.value = it.copy(isBuffering = true) }
        }
    }

    private fun onSessionFailed(detail: String) {
        val running = attempt ?: return
        if (running.session != null) return
        log.w { detail }
        fail(running, CastFailure.Connection, detail)
    }

    private fun fail(running: Attempt, failure: CastFailure, detail: String) {
        if (attempt !== running) return
        attempt = null
        planner.relay.stopVod()
        planJob?.cancel()
        main.removeCallbacks(startWatchdog)
        main.removeCallbacks(stallCheck)
        // Stop the TV's player, or it keeps spinning on a stream that will never play.
        attachedClient?.let { client -> runCatching { client.stop() } }
        detachClient()
        log.w { "Cast to ${running.device.name} failed: $detail" }
        _state.value = CastState.Failed(running.device, failure, detail)
    }

    private fun withContext(onError: () -> Unit = {}, action: (CastContext) -> Unit) {
        castContext?.let { action(it); return }
        whenContextReady += action
        if (contextRequested) return
        contextRequested = true
        try {
            CastContext.getSharedInstance(context, ContextCompat.getMainExecutor(context))
                .addOnSuccessListener { ready ->
                    castContext = ready
                    ready.sessionManager.addSessionManagerListener(sessionListener, CastSession::class.java)
                    val waiting = whenContextReady.toList()
                    whenContextReady.clear()
                    waiting.forEach { it(ready) }
                }
                .addOnFailureListener { error ->
                    log.w(error) { "Cast framework failed to start" }
                    contextRequested = false
                    whenContextReady.clear()
                    onError()
                }
        } catch (error: Throwable) {
            log.w(error) { "Cast framework failed to start" }
            contextRequested = false
            whenContextReady.clear()
            onError()
        }
    }

    override fun startDiscovery() {
        if (discovering) return
        discovering = true
        // The Cast framework has to be running before a route is picked, so it starts the session.
        withContext { }
        router.addCallback(selector, routerCallback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        refreshRoutes()
    }

    override fun stopDiscovery() {
        if (!discovering) return
        discovering = false
        router.removeCallback(routerCallback)
    }

    private fun refreshRoutes() {
        _devices.value = router.routes
            .filter { route -> !route.isDefaultOrBluetooth && route.isEnabled && route.matchesSelector(selector) }
            .map { route ->
                CastDevice(
                    id = route.id,
                    name = route.name,
                    protocol = CastProtocol.GoogleCast,
                    detail = com.google.android.gms.cast.CastDevice.getFromBundle(route.extras)?.modelName
                        ?: route.description?.takeIf { it.isNotBlank() },
                )
            }
    }

    override fun cast(device: CastDevice, media: CastMedia) {
        // A second cue fetch can time out. Only reuse timing from the very same movie.
        val previous = attempt?.takeIf { media.tracks.explicitAudio && it.requested.url == media.url }?.probe
        val running = Attempt(device, media)
        planner.relay.stopVod()
        attempt = running
        main.removeCallbacks(startWatchdog)
        main.removeCallbacks(stallCheck)
        // The last media's status updates must not be read as this one's.
        detachClient()
        main.postDelayed(startWatchdog, 15_000)
        _state.value = CastState.Connecting(device)
        log.i { "Casting to ${device.name}" }

        // Work out what to send while the TV connects.
        planJob?.cancel()
        planJob = scope.launch {
            val probe = async(Dispatchers.IO) {
                runCatching { CastVodProbe.read(context, media) }.getOrNull()
            }
            val plan = runCatching { planner.plan(media, CastProtocol.GoogleCast) }.getOrElse { emptyList() }
            if (attempt !== running) return@launch
            if (plan.isEmpty()) {
                fail(running, CastFailure.Load, "nothing to send (the phone has no Wi-Fi address for its relay?)")
                return@launch
            }
            val vod = withTimeoutOrNull(if (media.tracks.forceAudio) 5_000L else 2_400L) { probe.await() }
                ?: previous?.let { CastVodProbe(it.tracks.copy(audio = null, channels = -1), it.durationUs, it.copyTimeline, it.fps, audioMismatch = true) }
                ?: CastVodProbe.fromPlayer(media)
            if (attempt !== running) return@launch
            if (vod == null && media.tracks.explicitAudio) {
                fail(running, CastFailure.Load, "could not select the requested audio track")
                return@launch
            }
            running.probe = vod
            running.plan = if (vod == null) plan.map { Route(it) } else buildList {
                // The TV plays the file's default audio track. Repackaging on the phone sends only the chosen one.
                val preferred = vod.tracks.conversionForAudio(
                    vod.audioMismatch || media.tracks.explicitAudio, vod.copyTimeline != null,
                )
                if (preferred == null) add(Route(plan.first()))
                if (vod.copyTimeline != null && preferred != CastConversion.Video) {
                    add(Route(media, preferred ?: CastConversion.Remux))
                }
                add(Route(media, CastConversion.Video))
                // Preserve the ordinary routes if the phone cannot run the converter.
                if (preferred != null && !vod.audioMismatch && !media.tracks.explicitAudio) add(Route(plan.first()))
            }
            running.session?.let { nextAttempt(running, null) }
        }

        withContext(onError = { fail(running, CastFailure.Connection, "Cast framework unavailable") }) { ctx ->
            if (attempt !== running) return@withContext
            val session = ctx.sessionManager.currentCastSession
            val sameDevice = session != null && session.isConnected && router.selectedRoute.id == device.id
            if (sameDevice) {
                onSessionReady(session!!)
                return@withContext
            }
            val route = router.routes.firstOrNull { it.id == device.id }
            if (route == null) {
                fail(running, CastFailure.Connection, "device no longer on the network")
                return@withContext
            }
            router.selectRoute(route)
        }
    }

    private fun onSessionReady(session: CastSession) {
        val running = attempt ?: return
        if (running.session != null) return
        running.session = session
        log.i { "Session to ${running.device.name} ready" }
        if (running.plan != null) nextAttempt(running, null)
    }

    private fun retryConverted(running: Attempt): Boolean {
        val next = running.plan?.indexOfFirst { it.mode == CastConversion.Video } ?: return false
        if (next <= running.index) return false
        running.resumeMs = running.lastPositionMs.coerceAtLeast(0)
        running.index = next - 1
        nextAttempt(running, "retrying at last playback position")
        return true
    }

    /** Loads the next way of sending the source, after [failure] of the one before (null to start). */
    private fun nextAttempt(running: Attempt, failure: String?) {
        if (attempt !== running) return
        failure?.let {
            val why = it + (running.mediaError?.let { error -> " ($error)" } ?: "")
            running.failures += "${running.sentType}: $why"
            log.w { "Attempt ${running.index + 1} failed: $why" }
        }
        val plan = running.plan ?: return
        val session = running.session ?: return
        running.index += 1
        planner.relay.stopVod()
        val route = running.route
        if (route == null) {
            fail(running, CastFailure.Load, running.failures.joinToString("; "))
            return
        }
        val client = session.remoteMediaClient
        if (client == null) {
            fail(running, CastFailure.Connection, "no media channel")
            return
        }
        val index = running.index
        val source = route.media.copy(startPositionMs = running.resumeMs)
        val media = if (route.mode == null) source else {
            val sessionVod = CastVodSession(context, source, checkNotNull(running.probe), route.mode) {
                main.post {
                    if (attempt === running && running.index == index) {
                        if (running.started) running.resumeMs = running.lastPositionMs.coerceAtLeast(0L)
                        nextAttempt(running, "phone conversion failed")
                    }
                }
            }
            val url = planner.relay.serveVod(sessionVod)
            if (url == null) {
                sessionVod.close()
                nextAttempt(running, "relay unavailable")
                return
            }
            sessionVod.start()
            source.copy(url = url, mimeOverride = CastMediaSupport.HLS)
        }
        attachClient(client)
        running.loaded = false
        running.started = false
        running.playingFromMs = -1L
        running.lastPositionMs = -1L
        running.mediaError = null
        _state.value = CastState.Connecting(running.device, running.index + 1, plan.size, route.mode)
        log.i { "Attempt ${running.index + 1}/${plan.size}: ${media.mimeType}" }

        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, media.title)
            media.subtitle?.takeIf { it.isNotBlank() }?.let { putString(MediaMetadata.KEY_SUBTITLE, it) }
            media.posterUrl?.takeIf { it.startsWith("http") }?.let { addImage(WebImage(Uri.parse(it))) }
        }
        // Add-on subtitles go through the relay, converted to WebVTT, so the TV can switch them.
        val captions = if (media.isLive) emptyList() else media.tracks.subtitles.mapIndexedNotNull { i, sub ->
            val url = planner.relay.captionUrl(sub.url) ?: return@mapIndexedNotNull null
            MediaTrack.Builder(SIDELOADED_CAPTION_BASE + i, MediaTrack.TYPE_TEXT)
                .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                .setContentId(url)
                .setContentType("text/vtt")
                .setName(sub.label)
                .apply { sub.language.takeIf { it.isNotBlank() && it != "und" }?.let(::setLanguage) }
                .build()
        }
        val info = MediaInfo.Builder(media.url)
            .setStreamType(if (media.isLive) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(media.mimeType)
            .setMetadata(metadata)
            .apply {
                if (route.mode != null) {
                    setHlsSegmentFormat(HlsSegmentFormat.FMP4)
                    setHlsVideoSegmentFormat(HlsVideoSegmentFormat.FMP4)
                }
                if (captions.isNotEmpty()) setMediaTracks(captions)
            }
            .build()
        val request = MediaLoadRequestData.Builder()
            .setMediaInfo(info)
            .setAutoplay(!running.startPaused)
            .setCurrentTime(if (media.isLive) 0L else media.startPositionMs.coerceAtLeast(0L))
            .apply {
                running.caption?.takeIf { id -> captions.any { it.id == id } }?.let { setActiveTrackIds(longArrayOf(it)) }
            }
            .build()
        main.removeCallbacks(startWatchdog)
        main.postDelayed(startWatchdog, running.timeoutMs)
        main.removeCallbacks(stallCheck)
        main.postDelayed(stallCheck, STALL_CHECK_MS)
        try {
            client.load(request).setResultCallback { result ->
                if (attempt !== running || running.index != index) return@setResultCallback
                if (result.status.isSuccess) {
                    running.loaded = true
                    publishStatus()
                } else {
                    nextAttempt(running, "load refused (${result.status.statusCode})")
                }
            }
        } catch (error: Exception) {
            nextAttempt(running, "load threw ${error.javaClass.simpleName}")
        }
    }

    private fun attachClient(client: RemoteMediaClient) {
        if (attachedClient === client) return
        detachClient()
        client.registerCallback(clientCallback)
        client.addProgressListener(progressListener, 1_000L)
        attachedClient = client
    }

    private fun detachClient() {
        attachedClient?.let {
            it.unregisterCallback(clientCallback)
            it.removeProgressListener(progressListener)
        }
        attachedClient = null
    }

    private fun publishStatus() {
        val running = attempt ?: return
        val client = attachedClient ?: return
        // An old receiver error can arrive during the next load.
        if (!running.loaded) return
        val playerState = client.playerState
        if (playerState == MediaStatus.PLAYER_STATE_IDLE && client.idleReason == MediaStatus.IDLE_REASON_ERROR) {
            if (!running.started) {
                nextAttempt(running, "receiver error (codec or address not supported)")
            } else {
                if (!retryConverted(running)) fail(running, CastFailure.Load, "receiver error during playback")
            }
            return
        }
        val now = SystemClock.elapsedRealtime()
        val positionMs = client.approximateStreamPosition.coerceAtLeast(0L)
        // A paused track reload is ready without advancing. Keep the stall check for resume.
        if (!running.started && running.startPaused && playerState == MediaStatus.PLAYER_STATE_PAUSED) {
            running.started = true
            running.lastProgressAt = now
            running.lastPositionMs = positionMs
            main.removeCallbacks(startWatchdog)
        }
        if (playerState == MediaStatus.PLAYER_STATE_PLAYING) running.startPaused = false
        if (!running.started) {
            if (playerState == MediaStatus.PLAYER_STATE_PLAYING) {
                if (running.playingFromMs < 0L) {
                    running.playingFromMs = positionMs
                    running.playingSince = now
                }
                // Really playing: the picture moves. A live stream whose position the TV doesn't
                // report counts once it has said "playing" for a few seconds without buffering.
                val moved = positionMs - running.playingFromMs >= START_PROGRESS_MS
                val liveSteady = running.current?.isLive == true && now - running.playingSince >= LIVE_STEADY_MS
                if (moved || liveSteady) {
                    running.started = true
                    running.lastPositionMs = positionMs
                    running.lastProgressAt = now
                    main.removeCallbacks(startWatchdog)
                    log.i { "Playing on ${running.device.name} (attempt ${running.index + 1}, ${running.sentType})" }
                }
            } else {
                running.playingFromMs = -1L
            }
        } else {
            val paused = playerState == MediaStatus.PLAYER_STATE_PAUSED || playerState == MediaStatus.PLAYER_STATE_IDLE
            val moved = kotlin.math.abs(positionMs - running.lastPositionMs) >= 500L
            if (paused || moved || (running.current?.isLive == true && playerState == MediaStatus.PLAYER_STATE_PLAYING)) {
                running.lastProgressAt = now
            }
            running.lastPositionMs = positionMs
        }
        // Text tracks as the TV knows them: the phone's add-on subtitles and any the stream carries.
        val captions = client.mediaInfo?.mediaTracks.orEmpty()
            .filter { it.type == MediaTrack.TYPE_TEXT }
            .map { CastCaption(it.id, it.name?.takeIf(String::isNotBlank) ?: it.language ?: "#${it.id}", it.language) }
        val activeIds = client.mediaStatus?.activeTrackIds ?: LongArray(0)
        val language = running.requested.tracks.captionLanguage
        if (running.started && !running.captionMatched && captions.isNotEmpty()) {
            running.captionMatched = true
            if (running.caption == null && language != null) {
                captions.firstOrNull { it.id < SIDELOADED_CAPTION_BASE && SubtitleLanguageMatching.matchesLanguageCode(it.language, language) }
                    ?.let { match ->
                        runCatching { client.setActiveMediaTracks(captionTrackIds(activeIds, captions, match.id)) }
                            .onSuccess { running.caption = match.id }
                    }
            }
        }
        _state.value = CastState.Active(
            device = running.device,
            media = running.requested,
            conversion = running.route?.mode,
            isPlaying = client.isPlaying,
            isBuffering = client.isBuffering || playerState == MediaStatus.PLAYER_STATE_LOADING || !running.started,
            positionMs = if (!running.started && positionMs == 0L) running.resumeMs else positionMs,
            durationMs = client.streamDuration.coerceAtLeast(0L),
            audioSelectable = running.probe != null && !running.requested.isLive && running.requested.tracks.audio.size > 1,
            captions = captions,
            activeCaption = activeIds.firstOrNull { id -> captions.any { it.id == id } },
        )
    }

    override fun replaceMedia(media: CastMedia) {
        val running = attempt ?: return
        cast(running.device, media)
    }

    override fun play() {
        attachedClient?.play()
    }

    override fun pause() {
        attachedClient?.pause()
    }

    override fun seekTo(positionMs: Long) {
        attachedClient?.seek(MediaSeekOptions.Builder().setPosition(positionMs.coerceAtLeast(0L)).build())
        (_state.value as? CastState.Active)?.let { _state.value = it.copy(positionMs = positionMs.coerceAtLeast(0L)) }
    }

    override fun selectCaption(id: Long?) {
        val running = attempt ?: return
        val client = attachedClient ?: return
        val active = _state.value as? CastState.Active ?: return
        if (id != null && active.captions.none { it.id == id }) return
        val ids = captionTrackIds(client.mediaStatus?.activeTrackIds ?: LongArray(0), active.captions, id)
        val index = running.index
        running.captionMatched = true
        // The receiver is authoritative. An unsupported track must not appear selected.
        runCatching {
            client.setActiveMediaTracks(ids).setResultCallback { result ->
                if (attempt !== running || running.index != index) return@setResultCallback
                if (result.status.isSuccess) running.caption = id
                else log.w { "Caption change refused (${result.status.statusCode})" }
                publishStatus()
            }
        }.onFailure { log.w { "Caption change failed: ${it.javaClass.simpleName}" } }
    }

    override fun stop() {
        attempt = null
        planner.relay.stopVod()
        planJob?.cancel()
        main.removeCallbacks(startWatchdog)
        main.removeCallbacks(stallCheck)
        detachClient()
        _state.value = CastState.Idle
        castContext?.sessionManager?.endCurrentSession(true)
    }

    override fun clearFailure() {
        if (_state.value is CastState.Failed) _state.value = CastState.Idle
    }

    companion object {
        /** From sending the stream until it must be playing. */
        private const val START_TIMEOUT_MS = 25_000L
        /** How long a stream that was playing may stay frozen. */
        private const val STALL_TIMEOUT_MS = 35_000L
        private const val STALL_CHECK_MS = 2_000L
        /** How far the TV's position must move to count as playing. */
        private const val START_PROGRESS_MS = 1_500L
        private const val LIVE_STEADY_MS = 4_000L

        /** Null when Google Play services can't run Cast on this phone. */
        fun createOrNull(context: Context, planner: CastSourcePlanner): GoogleCastBackend? {
            val available = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
            if (available != ConnectionResult.SUCCESS) return null
            return GoogleCastBackend(context, planner)
        }
    }
}
