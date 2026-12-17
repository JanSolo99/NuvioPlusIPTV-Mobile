package com.nuvio.app.features.cast

import android.content.Context
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// Keep the main dispatcher and Cast SDK untouched until an Android host has registered.
private var castContext: Context? = null

internal fun initializeCast(context: Context) {
    castContext = context.applicationContext
}

actual fun platformCastEngine(): CastEngine? {
    val context = castContext ?: return null
    return AndroidCastEngine.also { it.ensureStarted(context) }
}

/** One side of casting: Google Cast or DLNA. */
internal interface CastBackend {
    val devices: StateFlow<List<CastDevice>>
    val state: StateFlow<CastState>
    fun startDiscovery()
    fun stopDiscovery()
    fun cast(device: CastDevice, media: CastMedia)
    fun replaceMedia(media: CastMedia)
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun selectCaption(id: Long?) = Unit
    fun stop()
    fun clearFailure()
}

/**
 * Google Cast (Chromecast, Google TV, Android TVs with Chromecast built-in) and DLNA renderers
 * (most smart TVs, and Fire TV with a receiver app) in one list.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private object AndroidCastEngine : CastEngine {
    private val log = Logger.withTag("Cast")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var backends: List<CastBackend> = emptyList()
    private var googleCast: CastBackend? = null
    private var dlna: CastBackend? = null
    private var relay: CastRelay? = null
    private val current = MutableStateFlow<CastBackend?>(null)
    private val backendsFlow = MutableStateFlow<List<CastBackend>>(emptyList())

    /** Called from the player on the main thread. */
    fun ensureStarted(context: Context) {
        if (backends.isNotEmpty()) return
        val planner = CastSourcePlanner(
            relay = CastRelay(localOpener = AndroidLocalSourceOpener(context)),
            localTypeOf = { url -> runCatching { context.contentResolver.getType(android.net.Uri.parse(url)) }.getOrNull() },
        )
        relay = planner.relay
        googleCast = runCatching { GoogleCastBackend.createOrNull(context, planner) }
            .onFailure { log.w(it) { "Google Cast is not available" } }
            .getOrNull()
        dlna = DlnaBackend(context.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager, planner)
        backends = listOfNotNull(googleCast, dlna)
        backendsFlow.value = backends
        // The relay only runs while something is cast; it closes a few seconds after the cast ends
        // (not at once, so moving to another TV doesn't drop it mid-start).
        scope.launch {
            state.map { it is CastState.Idle || it is CastState.Failed }
                .distinctUntilChanged()
                .collectLatest { idle ->
                    if (idle) {
                        delay(5_000L)
                        relay?.shutdown()
                    }
                }
        }
    }

    override val devices: StateFlow<List<CastDevice>> = backendsFlow
        .flatMapLatest { list ->
            if (list.isEmpty()) flowOf(emptyList())
            else combine(list.map { it.devices }) { lists ->
                lists.flatMap { it }.sortedWith(compareBy({ it.protocol.ordinal }, { it.name.lowercase() }))
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val state: StateFlow<CastState> = current
        .flatMapLatest { backend -> backend?.state ?: flowOf(CastState.Idle) }
        .stateIn(scope, SharingStarted.Eagerly, CastState.Idle)

    private fun backendFor(device: CastDevice): CastBackend? = when (device.protocol) {
        CastProtocol.GoogleCast -> googleCast
        CastProtocol.Dlna -> dlna
    }

    override fun startDiscovery() = backends.forEach { it.startDiscovery() }

    override fun stopDiscovery() = backends.forEach { it.stopDiscovery() }

    override fun cast(device: CastDevice, media: CastMedia) {
        val backend = backendFor(device) ?: return
        val previous = current.value
        if (previous != null && previous !== backend) previous.stop()
        current.value = backend
        backend.cast(device, media)
    }

    override fun replaceMedia(media: CastMedia) {
        current.value?.replaceMedia(media)
    }

    override fun play() {
        current.value?.play()
    }

    override fun pause() {
        current.value?.pause()
    }

    override fun selectCaption(id: Long?) { current.value?.selectCaption(id) }

    override fun seekTo(positionMs: Long) {
        current.value?.seekTo(positionMs)
    }

    override fun stop() {
        current.value?.stop()
    }

    override fun clearFailure() {
        current.value?.clearFailure()
    }
}
