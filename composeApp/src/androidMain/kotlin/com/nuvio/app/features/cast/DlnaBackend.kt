package com.nuvio.app.features.cast

import android.net.wifi.WifiManager
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * DLNA / UPnP media renderers: most smart TVs (Samsung, LG, Sony, Philips…), Kodi, and receiver
 * apps on Fire TV such as AirScreen or BubbleUPnP. The TV is handed the stream address and plays it itself.
 */
internal class DlnaBackend(
    /** For the multicast lock that lets the search answers in; null where there's no Wi-Fi manager. */
    private val wifi: WifiManager?,
    private val planner: CastSourcePlanner,
) : CastBackend {
    private val log = Logger.withTag("DlnaCast")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // SOAP calls block until the renderer responds. Keep playback and status requests in
    // order, including a final Stop after a quick Pause, while discovery runs independently.
    private val transportDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .proxy(java.net.Proxy.NO_PROXY)
        .build()

    private class Renderer(val device: CastDevice, val location: String, val description: DlnaProtocol.RendererDescription)

    private val renderers = ConcurrentHashMap<String, Renderer>()
    /** Description addresses, and when each last answered a search. */
    private val lastSeen = ConcurrentHashMap<String, Long>()
    private val describing = ConcurrentHashMap.newKeySet<String>()
    /** Devices that answered but can't play video (routers, media servers): not asked again. */
    private val notRenderers = ConcurrentHashMap.newKeySet<String>()
    private val _devices = MutableStateFlow<List<CastDevice>>(emptyList())
    override val devices: StateFlow<List<CastDevice>> = _devices
    private val _state = MutableStateFlow<CastState>(CastState.Idle)
    override val state: StateFlow<CastState> = _state

    private var discoveryJob: Job? = null
    private var sessionJob: Job? = null

    /** The cast in progress; replaced (never changed) for every new cast, so stale work can tell. */
    private class Session(val renderer: Renderer, val requested: CastMedia)
    @Volatile private var session: Session? = null

    override fun startDiscovery() {
        if (discoveryJob?.isActive == true) return
        discoveryJob = scope.launch {
            val lock = runCatching {
                wifi?.createMulticastLock("nuvio-cast")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.getOrNull()
            val startedAt = System.currentTimeMillis()
            var round = 0
            try {
                while (isActive) {
                    search()
                    round += 1
                    prune(if (round == 1) startedAt else System.currentTimeMillis() - STALE_AFTER_MS)
                    // Searching right away finds most TVs; after that, now and then is enough.
                    delay(if (round < 3) 2_000L else 8_000L)
                }
            } finally {
                runCatching { lock?.release() }
            }
        }
    }

    override fun stopDiscovery() {
        discoveryJob?.cancel()
        discoveryJob = null
    }

    /** Drops TVs that stopped answering (switched off, left the Wi-Fi), except the one casting. */
    private fun prune(notSeenSince: Long) {
        val castingTo = session?.renderer?.device?.id
        var changed = false
        renderers.entries.removeIf { (id, renderer) ->
            val stale = id != castingTo && (lastSeen[renderer.location] ?: 0L) < notSeenSince
            if (stale) {
                lastSeen.remove(renderer.location)
                changed = true
            }
            stale
        }
        if (changed) publishDevices()
    }

    private fun publishDevices() {
        _devices.value = renderers.values.map { it.device }.sortedBy { it.name.lowercase() }
    }

    private fun search() {
        val socket = try {
            MulticastSocket(null as java.net.SocketAddress?).apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
                soTimeout = 500
                timeToLive = 4
                LanNetwork.lanInterface()?.let { networkInterface = it }
            }
        } catch (error: IOException) {
            log.w(error) { "SSDP socket failed" }
            return
        }
        try {
            val group = InetAddress.getByName(DlnaProtocol.SSDP_ADDRESS)
            val targets = listOf(DlnaProtocol.MEDIA_RENDERER, DlnaProtocol.AV_TRANSPORT)
            repeat(2) {
                targets.forEach { target ->
                    val bytes = DlnaProtocol.searchRequest(target).toByteArray()
                    runCatching { socket.send(DatagramPacket(bytes, bytes.size, group, DlnaProtocol.SSDP_PORT)) }
                }
            }
            val buffer = ByteArray(4096)
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline && scope.isActive) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val response = DlnaProtocol.parseSsdpResponse(String(packet.data, 0, packet.length)) ?: continue
                if (response.location in notRenderers) continue
                val known = lastSeen.put(response.location, System.currentTimeMillis()) != null &&
                    renderers.values.any { it.location == response.location }
                if (!known && describing.add(response.location)) {
                    scope.launch {
                        try {
                            describe(response.location)
                        } finally {
                            describing.remove(response.location)
                        }
                    }
                }
            }
        } catch (error: IOException) {
            log.w(error) { "SSDP search failed" }
        } finally {
            socket.close()
        }
    }

    /** Reads a TV's description and lists it; internal so tests can add a TV without multicast. */
    internal fun describe(location: String) {
        val xml = try {
            http.newCall(Request.Builder().url(location).build()).execute().use { response ->
                if (!response.isSuccessful) null else response.body?.string()
            }
        } catch (error: Exception) {
            null
        } ?: return
        val description = DlnaProtocol.parseDescription(xml, location)
        if (description == null) {
            notRenderers += location
            return
        }
        val id = "dlna:" + (description.udn ?: location)
        val detail = listOfNotNull(description.manufacturer, description.modelName)
            .filter { it.isNotBlank() }.distinct().joinToString(" ").ifBlank { null }
        // A TV that moved to a new address replaces its old entry (same id).
        renderers[id] = Renderer(CastDevice(id, description.friendlyName, CastProtocol.Dlna, detail), location, description)
        publishDevices()
        log.i { "Found ${description.friendlyName} (${detail ?: "DLNA"})" }
    }

    private class SoapFault(code: Int, val body: String) : IOException("HTTP $code")

    private fun call(renderer: Renderer, soap: DlnaProtocol.SoapCall): String {
        val request = Request.Builder()
            .url(renderer.description.avTransportControlUrl)
            .header("SOAPACTION", soap.soapAction)
            .header("Connection", "close")
            .post(soap.body.toRequestBody("text/xml; charset=\"utf-8\"".toMediaType()))
            .build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw SoapFault(response.code, body)
            return body
        }
    }

    private fun upnpError(fault: SoapFault): String =
        listOfNotNull(DlnaProtocol.tag(fault.body, "errorCode"), DlnaProtocol.tag(fault.body, "errorDescription"))
            .joinToString(" ").ifBlank { fault.message.orEmpty() }

    override fun cast(device: CastDevice, media: CastMedia) {
        val renderer = renderers[device.id]
        if (renderer == null) {
            _state.value = CastState.Failed(device, CastFailure.Connection, "device no longer on the network")
            return
        }
        sessionJob?.cancel()
        val next = Session(renderer, media)
        session = next
        _state.value = CastState.Connecting(device)
        log.i { "Casting to ${device.name}" }
        sessionJob = scope.launch(transportDispatcher) { runSession(next) }
    }

    private fun isCurrent(running: Session) = session === running

    private fun publish(running: Session, state: CastState) {
        if (isCurrent(running)) _state.value = state
    }

    private suspend fun runSession(running: Session) {
        val renderer = running.renderer
        val device = renderer.device
        val serviceType = renderer.description.avTransportType
        val plan = runCatching { planner.plan(running.requested, CastProtocol.Dlna) }.getOrElse { emptyList() }
        if (plan.isEmpty()) {
            publish(running, CastState.Failed(device, CastFailure.Load, "nothing to send (the phone has no Wi-Fi address for its relay?)"))
            return
        }
        // Some renderers refuse a new address while something is playing.
        runCatching { call(renderer, DlnaProtocol.stop(serviceType)) }
        val failures = mutableListOf<String>()
        var started: CastMedia? = null
        for ((index, media) in plan.withIndex()) {
            coroutineContext.ensureActive()
            if (!isCurrent(running)) return
            log.i { "Attempt ${index + 1}/${plan.size}: ${media.mimeType}" }
            try {
                call(renderer, DlnaProtocol.setAvTransportUri(serviceType, media))
            } catch (fault: SoapFault) {
                failures += "${media.mimeType}: refused (${upnpError(fault)})"
                continue
            } catch (error: IOException) {
                log.w { "Renderer unreachable (${error.javaClass.simpleName})" }
                publish(running, CastState.Failed(device, CastFailure.Connection, "renderer unreachable: ${error.javaClass.simpleName}"))
                return
            }
            coroutineContext.ensureActive()
            // Many renderers start by themselves; a refused Play is not an error then.
            runCatching { call(renderer, DlnaProtocol.play(serviceType)) }
            when (val result = awaitStart(running, serviceType)) {
                null -> {
                    started = media
                    break
                }
                else -> failures += "${media.mimeType}: $result"
            }
        }
        if (!isCurrent(running)) return
        if (started == null) {
            publish(running, CastState.Failed(device, CastFailure.Load, failures.joinToString("; ")))
            return
        }
        log.i { "Playing on ${device.name} (${started.mimeType})" }
        if (!started.isLive && started.startPositionMs > 5_000L) {
            runCatching { call(renderer, DlnaProtocol.seek(serviceType, started.startPositionMs)) }
                .onFailure { log.w { "Renderer could not seek to the resume point: ${it.javaClass.simpleName}" } }
        }
        poll(running, serviceType, started)
    }

    /** Waits for the renderer to start; null once it plays, else why it didn't. */
    private suspend fun awaitStart(running: Session, serviceType: String): String? {
        val startedAt = System.currentTimeMillis()
        var stoppedSince: Long? = null
        while (System.currentTimeMillis() - startedAt < START_TIMEOUT_MS) {
            delay(700L)
            if (!isCurrent(running)) return "replaced"
            val transport = try {
                DlnaProtocol.parseTransportState(call(running.renderer, DlnaProtocol.getTransportInfo(serviceType)))
            } catch (error: IOException) {
                null
            }
            when (transport) {
                "PLAYING", "PAUSED_PLAYBACK" -> return null
                // Stopped for a while after being given the address: the TV couldn't play it.
                "STOPPED", "NO_MEDIA_PRESENT" -> {
                    val since = stoppedSince ?: System.currentTimeMillis().also { stoppedSince = it }
                    if (System.currentTimeMillis() - since > STOPPED_GRACE_MS) return "the TV stopped without playing"
                }
                else -> stoppedSince = null
            }
        }
        return "did not start within ${START_TIMEOUT_MS / 1000} s"
    }

    private suspend fun poll(running: Session, serviceType: String, media: CastMedia) {
        val renderer = running.renderer
        var failures = 0
        var positionMs = if (media.isLive) 0L else media.startPositionMs
        var durationMs = 0L
        while (coroutineContext.isActive && isCurrent(running)) {
            try {
                val transport = DlnaProtocol.parseTransportState(call(renderer, DlnaProtocol.getTransportInfo(serviceType)))
                if (!media.isLive) {
                    runCatching { DlnaProtocol.parsePositionInfo(call(renderer, DlnaProtocol.getPositionInfo(serviceType))) }
                        .getOrNull()?.let { position ->
                            position.positionMs?.let { positionMs = it }
                            position.durationMs?.let { durationMs = it }
                        }
                }
                failures = 0
                publish(
                    running,
                    CastState.Active(
                        device = renderer.device,
                        media = running.requested,
                        isPlaying = transport == "PLAYING",
                        isBuffering = transport == "TRANSITIONING",
                        positionMs = positionMs,
                        durationMs = durationMs,
                    ),
                )
            } catch (error: IOException) {
                failures += 1
                log.d { "Renderer status failed ($failures): ${error.javaClass.simpleName}" }
                if (failures >= 5) {
                    if (isCurrent(running)) {
                        session = null
                        _state.value = CastState.Failed(renderer.device, CastFailure.Lost, "no answer from the renderer")
                    }
                    return
                }
            }
            delay(1_000L)
        }
    }

    private fun command(build: (String) -> DlnaProtocol.SoapCall, update: (CastState.Active) -> CastState.Active = { it }) {
        val running = session ?: return
        (_state.value as? CastState.Active)?.let { _state.value = update(it) }
        scope.launch(transportDispatcher) {
            if (!isCurrent(running)) return@launch
            runCatching { call(running.renderer, build(running.renderer.description.avTransportType)) }
                .onFailure { log.w { "Renderer command failed: ${it.javaClass.simpleName}" } }
        }
    }

    override fun replaceMedia(media: CastMedia) {
        val running = session ?: return
        cast(running.renderer.device, media)
    }

    override fun play() = command({ DlnaProtocol.play(it) }) { it.copy(isPlaying = true) }

    override fun pause() = command({ DlnaProtocol.pause(it) }) { it.copy(isPlaying = false) }

    override fun seekTo(positionMs: Long) =
        command({ DlnaProtocol.seek(it, positionMs) }) { it.copy(positionMs = positionMs.coerceAtLeast(0L)) }

    override fun stop() {
        val running = session
        session = null
        sessionJob?.cancel()
        sessionJob = null
        _state.value = CastState.Idle
        if (running != null) {
            scope.launch(transportDispatcher) { runCatching { call(running.renderer, DlnaProtocol.stop(running.renderer.description.avTransportType)) } }
        }
    }

    override fun clearFailure() {
        if (_state.value is CastState.Failed) _state.value = CastState.Idle
    }

    private companion object {
        const val STALE_AFTER_MS = 45_000L
        const val START_TIMEOUT_MS = 25_000L
        const val STOPPED_GRACE_MS = 6_000L
    }
}
