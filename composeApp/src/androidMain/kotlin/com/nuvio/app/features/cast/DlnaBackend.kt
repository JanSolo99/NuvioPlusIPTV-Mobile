package com.nuvio.app.features.cast

import android.content.Context
import android.net.wifi.WifiManager
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * DLNA / UPnP media renderers: most smart TVs (Samsung, LG, Sony, Philips…), Kodi, and receiver
 * apps on Fire TV such as AirScreen or BubbleUPnP. The TV is handed the stream address and plays it itself.
 */
internal class DlnaBackend(context: Context) : CastBackend {
    private val log = Logger.withTag("DlnaCast")
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .proxy(java.net.Proxy.NO_PROXY)
        .build()

    private class Renderer(val device: CastDevice, val description: DlnaProtocol.RendererDescription)

    private val renderers = ConcurrentHashMap<String, Renderer>()
    private val knownLocations = ConcurrentHashMap.newKeySet<String>()
    private val _devices = MutableStateFlow<List<CastDevice>>(emptyList())
    override val devices: StateFlow<List<CastDevice>> = _devices
    private val _state = MutableStateFlow<CastState>(CastState.Idle)
    override val state: StateFlow<CastState> = _state

    private var discoveryJob: Job? = null
    private var sessionJob: Job? = null
    @Volatile private var active: Renderer? = null
    @Volatile private var activeMedia: CastMedia? = null

    override fun startDiscovery() {
        if (discoveryJob?.isActive == true) return
        discoveryJob = scope.launch {
            val lock = runCatching {
                wifi?.createMulticastLock("nuvio-cast")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.getOrNull()
            try {
                while (isActive) {
                    search()
                    delay(8_000L)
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

    private fun search() {
        val socket = try {
            MulticastSocket(null as java.net.SocketAddress?).apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
                soTimeout = 500
                timeToLive = 4
                lanInterface()?.let { networkInterface = it }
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
            val deadline = System.currentTimeMillis() + 3_500L
            while (System.currentTimeMillis() < deadline && scope.isActive) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val response = DlnaProtocol.parseSsdpResponse(String(packet.data, 0, packet.length)) ?: continue
                if (knownLocations.add(response.location)) {
                    scope.launch { describe(response.location) }
                }
            }
        } catch (error: IOException) {
            log.w(error) { "SSDP search failed" }
        } finally {
            socket.close()
        }
    }

    /** The Wi-Fi / Ethernet interface, so the search isn't sent into a VPN tunnel. */
    private fun lanInterface(): NetworkInterface? = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().firstOrNull { nif ->
            nif.isUp && !nif.isLoopback && !nif.isVirtual && nif.supportsMulticast() &&
                !nif.name.startsWith("tun") && !nif.name.startsWith("ppp") &&
                nif.inetAddresses.toList().any { it is Inet4Address && it.isSiteLocalAddress }
        }
    }.getOrNull()

    private fun describe(location: String) {
        val xml = try {
            http.newCall(Request.Builder().url(location).build()).execute().use { response ->
                if (!response.isSuccessful) null else response.body?.string()
            }
        } catch (error: Exception) {
            null
        }
        if (xml == null) {
            knownLocations.remove(location)
            return
        }
        val description = DlnaProtocol.parseDescription(xml, location) ?: return
        val id = "dlna:" + (description.udn ?: location)
        val detail = listOfNotNull(description.manufacturer, description.modelName)
            .filter { it.isNotBlank() }.distinct().joinToString(" ").ifBlank { null }
        renderers[id] = Renderer(CastDevice(id, description.friendlyName, CastProtocol.Dlna, detail), description)
        _devices.value = renderers.values.map { it.device }.sortedBy { it.name.lowercase() }
    }

    private class SoapFault(code: Int) : IOException("SOAP call failed: HTTP $code")

    private fun call(renderer: Renderer, soap: DlnaProtocol.SoapCall): String {
        val request = Request.Builder()
            .url(renderer.description.avTransportControlUrl)
            .header("SOAPACTION", soap.soapAction)
            .header("Connection", "close")
            .post(soap.body.toRequestBody("text/xml; charset=\"utf-8\"".toMediaType()))
            .build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw SoapFault(response.code)
            return body
        }
    }

    override fun cast(device: CastDevice, media: CastMedia) {
        val renderer = renderers[device.id]
        if (renderer == null) {
            _state.value = CastState.Failed(device, CastFailure.Connection)
            return
        }
        sessionJob?.cancel()
        active = renderer
        activeMedia = media
        _state.value = CastState.Connecting(device)
        sessionJob = scope.launch { runSession(renderer, media) }
    }

    private suspend fun runSession(renderer: Renderer, media: CastMedia) {
        val device = renderer.device
        val serviceType = renderer.description.avTransportType
        // Some renderers refuse a new address while something is playing.
        runCatching { call(renderer, DlnaProtocol.stop(serviceType)) }
        try {
            call(renderer, DlnaProtocol.setAvTransportUri(serviceType, media))
        } catch (error: SoapFault) {
            log.w(error) { "Renderer refused the stream" }
            _state.value = CastState.Failed(device, CastFailure.Load)
            return
        } catch (error: IOException) {
            log.w(error) { "Renderer unreachable" }
            _state.value = CastState.Failed(device, CastFailure.Connection)
            return
        }
        // Many renderers start by themselves; a refused Play is not an error then.
        runCatching { call(renderer, DlnaProtocol.play(serviceType)) }

        if (!media.isLive && media.startPositionMs > 5_000L) {
            // Seeking only works once the renderer has opened the stream.
            val playing = withTimeoutOrNull(15_000L) {
                var transport: String? = null
                while (transport != "PLAYING" && transport != "PAUSED_PLAYBACK") {
                    delay(700L)
                    transport = runCatching {
                        DlnaProtocol.parseTransportState(call(renderer, DlnaProtocol.getTransportInfo(serviceType)))
                    }.getOrNull()
                }
                true
            }
            if (playing == true) runCatching { call(renderer, DlnaProtocol.seek(serviceType, media.startPositionMs)) }
        }

        var failures = 0
        var positionMs = if (media.isLive) 0L else media.startPositionMs
        var durationMs = 0L
        while (scope.isActive && active === renderer && activeMedia === media) {
            try {
                val transport = DlnaProtocol.parseTransportState(call(renderer, DlnaProtocol.getTransportInfo(serviceType)))
                val position = runCatching { DlnaProtocol.parsePositionInfo(call(renderer, DlnaProtocol.getPositionInfo(serviceType))) }.getOrNull()
                position?.positionMs?.let { positionMs = it }
                position?.durationMs?.let { durationMs = it }
                failures = 0
                if (active === renderer && activeMedia === media) {
                    _state.value = CastState.Active(
                        device = device,
                        media = media,
                        isPlaying = transport == "PLAYING",
                        isBuffering = transport == "TRANSITIONING",
                        positionMs = positionMs,
                        durationMs = durationMs,
                    )
                }
            } catch (error: IOException) {
                failures += 1
                if (failures >= 5) {
                    if (active === renderer && activeMedia === media) {
                        _state.value = CastState.Failed(device, CastFailure.Lost)
                        active = null
                        activeMedia = null
                    }
                    return
                }
            }
            delay(1_000L)
        }
    }

    private fun command(build: (String) -> DlnaProtocol.SoapCall, update: (CastState.Active) -> CastState.Active = { it }) {
        val renderer = active ?: return
        (_state.value as? CastState.Active)?.let { _state.value = update(it) }
        scope.launch {
            runCatching { call(renderer, build(renderer.description.avTransportType)) }
                .onFailure { log.w(it) { "Renderer command failed" } }
        }
    }

    override fun replaceMedia(media: CastMedia) {
        val renderer = active ?: return
        cast(renderer.device, media)
    }

    override fun play() = command({ DlnaProtocol.play(it) }) { it.copy(isPlaying = true) }

    override fun pause() = command({ DlnaProtocol.pause(it) }) { it.copy(isPlaying = false) }

    override fun seekTo(positionMs: Long) = command({ DlnaProtocol.seek(it, positionMs) }) { it.copy(positionMs = positionMs) }

    override fun stop() {
        val renderer = active
        active = null
        activeMedia = null
        sessionJob?.cancel()
        sessionJob = null
        _state.value = CastState.Idle
        if (renderer != null) {
            scope.launch { runCatching { call(renderer, DlnaProtocol.stop(renderer.description.avTransportType)) } }
        }
    }

    override fun clearFailure() {
        if (_state.value is CastState.Failed) _state.value = CastState.Idle
    }
}
