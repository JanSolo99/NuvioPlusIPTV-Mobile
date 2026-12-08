package com.nuvio.app.features.cast

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import co.touchlab.kermit.Logger
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.images.WebImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Chromecast and Google TV through the Cast SDK and Google's Default Media Receiver. Main thread only.
 *
 * A cast connects to the device and works out the ways to send the source ([CastSourcePlanner]) at
 * the same time, then tries them in turn: one that fails to load, errors before it plays, or
 * doesn't start within [START_TIMEOUT_MS] moves on to the next.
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

    /** One cast request: what was asked for, and how far it got. */
    private inner class Attempt(val device: CastDevice, val requested: CastMedia) {
        var plan: List<CastMedia>? = null
        var session: CastSession? = null
        var index = -1
        var loaded = false
        var started = false
        val failures = mutableListOf<String>()
        val current: CastMedia? get() = plan?.getOrNull(index)
    }

    private var attempt: Attempt? = null
    private var planJob: Job? = null
    private var attachedClient: RemoteMediaClient? = null
    private val startWatchdog = Runnable {
        val running = attempt ?: return@Runnable
        if (!running.started) nextAttempt(running, "did not start within ${START_TIMEOUT_MS / 1000} s")
    }

    private val routerCallback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
    }

    private val clientCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() = publishStatus()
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
            attempt = null
            _state.value = if (running != null && error != 0) {
                CastState.Failed(running.device, CastFailure.Lost, "session ended: $error")
            } else {
                CastState.Idle
            }
        }
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            val running = attempt
            if (running?.session != null) {
                // Back after a network blip: carry on with the same media.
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
        planJob?.cancel()
        main.removeCallbacks(startWatchdog)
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
                    detail = route.description?.takeIf { it.isNotBlank() },
                )
            }
    }

    override fun cast(device: CastDevice, media: CastMedia) {
        val running = Attempt(device, media)
        attempt = running
        main.removeCallbacks(startWatchdog)
        // The last media's status updates must not be read as this one's.
        detachClient()
        _state.value = CastState.Connecting(device)
        log.i { "Casting to ${device.name}" }

        // Work out what to send while the TV connects.
        planJob?.cancel()
        planJob = scope.launch {
            val plan = runCatching { planner.plan(media, CastProtocol.GoogleCast) }.getOrElse { emptyList() }
            if (attempt !== running) return@launch
            if (plan.isEmpty()) {
                fail(running, CastFailure.Load, "nothing to send (the phone has no Wi-Fi address for its relay?)")
                return@launch
            }
            running.plan = plan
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

    /** Loads the next way of sending the source, after [failure] of the one before (null to start). */
    private fun nextAttempt(running: Attempt, failure: String?) {
        if (attempt !== running) return
        failure?.let {
            running.failures += "${running.current?.mimeType}: $it"
            log.w { "Attempt ${running.index + 1} failed: $it" }
        }
        val plan = running.plan ?: return
        val session = running.session ?: return
        running.index += 1
        val media = plan.getOrNull(running.index)
        if (media == null) {
            fail(running, CastFailure.Load, running.failures.joinToString("; "))
            return
        }
        val client = session.remoteMediaClient
        if (client == null) {
            fail(running, CastFailure.Connection, "no media channel")
            return
        }
        attachClient(client)
        running.loaded = false
        running.started = false
        if (running.index > 0) _state.value = CastState.Connecting(running.device)
        log.i { "Attempt ${running.index + 1}/${plan.size}: ${media.mimeType}" }

        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, media.title)
            media.subtitle?.takeIf { it.isNotBlank() }?.let { putString(MediaMetadata.KEY_SUBTITLE, it) }
            media.posterUrl?.takeIf { it.startsWith("http") }?.let { addImage(WebImage(Uri.parse(it))) }
        }
        val info = MediaInfo.Builder(media.url)
            .setStreamType(if (media.isLive) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(media.mimeType)
            .setMetadata(metadata)
            .build()
        val request = MediaLoadRequestData.Builder()
            .setMediaInfo(info)
            .setAutoplay(true)
            .setCurrentTime(if (media.isLive) 0L else media.startPositionMs.coerceAtLeast(0L))
            .build()
        val index = running.index
        main.removeCallbacks(startWatchdog)
        main.postDelayed(startWatchdog, START_TIMEOUT_MS)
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
        val playerState = client.playerState
        if (playerState == MediaStatus.PLAYER_STATE_IDLE && client.idleReason == MediaStatus.IDLE_REASON_ERROR) {
            if (!running.started) {
                nextAttempt(running, "receiver error (codec or address not supported)")
            } else {
                fail(running, CastFailure.Load, "receiver error during playback")
            }
            return
        }
        if (!running.loaded) return
        if (playerState == MediaStatus.PLAYER_STATE_PLAYING || playerState == MediaStatus.PLAYER_STATE_PAUSED) {
            if (!running.started) {
                running.started = true
                main.removeCallbacks(startWatchdog)
                log.i { "Playing on ${running.device.name} (attempt ${running.index + 1}, ${running.current?.mimeType})" }
            }
        }
        _state.value = CastState.Active(
            device = running.device,
            media = running.requested,
            isPlaying = client.isPlaying,
            isBuffering = client.isBuffering || playerState == MediaStatus.PLAYER_STATE_LOADING || !running.started,
            positionMs = client.approximateStreamPosition.coerceAtLeast(0L),
            durationMs = client.streamDuration.coerceAtLeast(0L),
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

    override fun stop() {
        attempt = null
        planJob?.cancel()
        main.removeCallbacks(startWatchdog)
        detachClient()
        _state.value = CastState.Idle
        castContext?.sessionManager?.endCurrentSession(true)
    }

    override fun clearFailure() {
        if (_state.value is CastState.Failed) _state.value = CastState.Idle
    }

    companion object {
        private const val START_TIMEOUT_MS = 30_000L

        /** Null when Google Play services can't run Cast on this phone. */
        fun createOrNull(context: Context, planner: CastSourcePlanner): GoogleCastBackend? {
            val available = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
            if (available != ConnectionResult.SUCCESS) return null
            return GoogleCastBackend(context, planner)
        }
    }
}
