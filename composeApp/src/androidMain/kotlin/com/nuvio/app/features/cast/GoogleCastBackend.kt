package com.nuvio.app.features.cast

import android.content.Context
import android.net.Uri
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Chromecast and Google TV through the Cast SDK and Google's Default Media Receiver. Main thread only. */
internal class GoogleCastBackend private constructor(private val context: Context) : CastBackend {
    private val log = Logger.withTag("GoogleCast")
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

    private var targetDevice: CastDevice? = null
    /** Media to load once the session to [targetDevice] is up. */
    private var pendingMedia: CastMedia? = null
    private var currentMedia: CastMedia? = null
    private var mediaLoaded = false
    private var attachedClient: RemoteMediaClient? = null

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
        override fun onSessionStartFailed(session: CastSession, error: Int) {
            log.w { "Cast session failed to start: $error" }
            if (pendingMedia != null) _state.value = CastState.Failed(targetDevice, CastFailure.Connection)
            pendingMedia = null
        }
        override fun onSessionEnding(session: CastSession) = Unit
        override fun onSessionEnded(session: CastSession, error: Int) {
            detachClient()
            // Moving to another Cast device ends the old session first; the new one is still on its way.
            if (pendingMedia != null) return
            val wasCasting = _state.value.isCasting
            currentMedia = null
            mediaLoaded = false
            _state.value = if (wasCasting && error != 0) {
                CastState.Failed(targetDevice, CastFailure.Lost)
            } else if (_state.value is CastState.Failed) {
                _state.value
            } else {
                CastState.Idle
            }
        }
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = onSessionReady(session)
        override fun onSessionResumeFailed(session: CastSession, error: Int) {
            if (pendingMedia != null) _state.value = CastState.Failed(targetDevice, CastFailure.Connection)
            pendingMedia = null
        }
        override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
    }

    private fun withContext(action: (CastContext) -> Unit) {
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
                    if (pendingMedia != null) {
                        pendingMedia = null
                        _state.value = CastState.Failed(targetDevice, CastFailure.Connection)
                    }
                }
        } catch (error: Throwable) {
            log.w(error) { "Cast framework failed to start" }
            contextRequested = false
            whenContextReady.clear()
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
        targetDevice = device
        pendingMedia = media
        mediaLoaded = false
        _state.value = CastState.Connecting(device)
        withContext { ctx ->
            val session = ctx.sessionManager.currentCastSession
            if (session != null && session.isConnected && router.selectedRoute.id == device.id) {
                onSessionReady(session)
                return@withContext
            }
            val route = router.routes.firstOrNull { it.id == device.id }
            if (route == null) {
                pendingMedia = null
                _state.value = CastState.Failed(device, CastFailure.Connection)
                return@withContext
            }
            router.selectRoute(route)
        }
    }

    private fun onSessionReady(session: CastSession) {
        val media = pendingMedia ?: return
        pendingMedia = null
        load(session, media)
    }

    private fun load(session: CastSession, media: CastMedia) {
        val device = targetDevice
        val client = session.remoteMediaClient
        if (client == null || device == null) {
            _state.value = CastState.Failed(device, CastFailure.Connection)
            return
        }
        attachClient(client)
        currentMedia = media
        mediaLoaded = false
        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, media.title)
            media.subtitle?.takeIf { it.isNotBlank() }?.let { putString(MediaMetadata.KEY_SUBTITLE, it) }
            media.posterUrl?.takeIf { it.isNotBlank() }?.let { addImage(WebImage(Uri.parse(it))) }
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
        client.load(request).setResultCallback { result ->
            if (currentMedia !== media) return@setResultCallback
            if (result.status.isSuccess) {
                mediaLoaded = true
                publishStatus()
            } else {
                log.w { "Cast load failed: ${result.status.statusCode}" }
                _state.value = CastState.Failed(device, CastFailure.Load)
            }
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
        val client = attachedClient ?: return
        val device = targetDevice ?: return
        val media = currentMedia ?: return
        if (client.playerState == MediaStatus.PLAYER_STATE_IDLE && client.idleReason == MediaStatus.IDLE_REASON_ERROR) {
            _state.value = CastState.Failed(device, CastFailure.Load)
            return
        }
        if (!mediaLoaded) return
        _state.value = CastState.Active(
            device = device,
            media = media,
            isPlaying = client.isPlaying,
            isBuffering = client.isBuffering || client.playerState == MediaStatus.PLAYER_STATE_LOADING,
            positionMs = client.approximateStreamPosition.coerceAtLeast(0L),
            durationMs = client.streamDuration.coerceAtLeast(0L),
        )
    }

    override fun replaceMedia(media: CastMedia) {
        val session = castContext?.sessionManager?.currentCastSession
        if (session == null || !session.isConnected) {
            targetDevice?.let { cast(it, media) }
            return
        }
        load(session, media)
    }

    override fun play() {
        attachedClient?.play()
    }

    override fun pause() {
        attachedClient?.pause()
    }

    override fun seekTo(positionMs: Long) {
        attachedClient?.seek(MediaSeekOptions.Builder().setPosition(positionMs.coerceAtLeast(0L)).build())
    }

    override fun stop() {
        pendingMedia = null
        currentMedia = null
        mediaLoaded = false
        detachClient()
        _state.value = CastState.Idle
        castContext?.sessionManager?.endCurrentSession(true)
    }

    override fun clearFailure() {
        if (_state.value is CastState.Failed) _state.value = CastState.Idle
    }

    companion object {
        /** Null when Google Play services can't run Cast on this phone. */
        fun createOrNull(context: Context): GoogleCastBackend? {
            val available = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
            if (available != ConnectionResult.SUCCESS) return null
            return GoogleCastBackend(context)
        }
    }
}
