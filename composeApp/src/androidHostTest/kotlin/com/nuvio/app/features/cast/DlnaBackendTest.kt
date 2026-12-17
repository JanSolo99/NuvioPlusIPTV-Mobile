package com.nuvio.app.features.cast

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/** A fake DLNA TV over real HTTP: the backend finds it, sends it the stream, and follows it. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class DlnaBackendTest {
    private lateinit var tv: HttpServer
    private val actions = CopyOnWriteArrayList<String>()
    private val bodies = CopyOnWriteArrayList<String>()
    @Volatile private var transport = "NO_MEDIA_PRESENT"
    /** Addresses the fake TV accepts; any other makes it stop without playing. */
    @Volatile private var plays: (String) -> Boolean = { true }
    @Volatile private var refuseSetUri = false

    @Before
    fun setUp() {
        tv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        tv.createContext("/desc.xml") { exchange ->
            val body = """<?xml version="1.0"?><root><device><friendlyName>Fake TV</friendlyName><manufacturer>Test</manufacturer>
                <UDN>uuid:fake</UDN><serviceList><service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <controlURL>/av</controlURL></service></serviceList></device></root>""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        tv.createContext("/av") { exchange ->
            val action = exchange.requestHeaders.getFirst("SOAPACTION").substringAfter('#').trim('"')
            val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            actions += action
            bodies += body
            var code = 200
            val reply = when (action) {
                "SetAVTransportURI" -> {
                    if (refuseSetUri) code = 500
                    val uri = DlnaProtocol.tag(body, "CurrentURI").orEmpty()
                    transport = if (plays(uri)) "PLAYING" else "STOPPED"
                    "<s:Envelope><s:Body><u:SetAVTransportURIResponse/></s:Body></s:Envelope>"
                }
                "GetTransportInfo" -> "<s:Envelope><s:Body><CurrentTransportState>$transport</CurrentTransportState></s:Body></s:Envelope>"
                "GetPositionInfo" -> "<s:Envelope><s:Body><TrackDuration>1:00:00</TrackDuration><RelTime>0:00:42</RelTime></s:Body></s:Envelope>"
                "Pause" -> { transport = "PAUSED_PLAYBACK"; "<ok/>" }
                "Play" -> { if (transport == "PAUSED_PLAYBACK") transport = "PLAYING"; "<ok/>" }
                "Stop" -> { transport = "STOPPED"; "<ok/>" }
                else -> "<ok/>"
            }.toByteArray()
            exchange.sendResponseHeaders(code, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
        }
        tv.start()
    }

    @After
    fun tearDown() {
        tv.stop(0)
    }

    private fun backend(): Pair<DlnaBackend, CastDevice> {
        val backend = DlnaBackend(wifi = null, planner = CastSourcePlanner(CastRelay(lanAddress = { "127.0.0.1" })))
        backend.describe("http://127.0.0.1:${tv.address.port}/desc.xml")
        val device = backend.devices.value.single()
        assertEquals("Fake TV", device.name)
        return backend to device
    }

    private fun waitFor(backend: DlnaBackend, predicate: (CastState) -> Boolean): CastState = runBlocking {
        withTimeout(20_000) { backend.state.first(predicate) }
    }

    @Test
    fun castsAndFollowsTheTv() {
        val (backend, device) = backend()
        backend.cast(device, CastMedia(url = "http://cdn.example/film.mp4?a=1&b=2", title = "Film", startPositionMs = 60_000))
        val active = waitFor(backend) { it is CastState.Active && it.positionMs == 42_000L } as CastState.Active
        assertTrue(active.isPlaying)
        assertEquals(3_600_000L, active.durationMs)
        assertTrue(bodies.any { "<CurrentURI>http://cdn.example/film.mp4?a=1&amp;b=2</CurrentURI>" in it })
        // Resumed where the phone was.
        assertTrue(bodies.any { "<Target>0:01:00</Target>" in it })

        backend.pause()
        waitFor(backend) { it is CastState.Active && !it.isPlaying }
        // The UI updates optimistically. Verify the real command reached the renderer too.
        runBlocking { withTimeout(5_000) { while (transport != "PAUSED_PLAYBACK") kotlinx.coroutines.delay(50) } }
        backend.play()
        backend.pause()
        backend.stop()
        assertEquals(CastState.Idle, backend.state.value)
        runBlocking { withTimeout(5_000) { while (actions.count { it == "Stop" } < 2 || transport != "STOPPED") kotlinx.coroutines.delay(50) } }
        assertEquals("Stop", actions.last())
    }

    @Test
    fun liveTsFallsBackToTheHlsFormWhenTheTvCantPlayIt() {
        plays = { it.endsWith(".m3u8") }
        val (backend, device) = backend()
        backend.cast(device, CastMedia(url = "http://iptv.example/live/u/p/5.ts", title = "Channel", isLive = true))
        waitFor(backend) { it is CastState.Active }
        val sent = bodies.filter { "SetAVTransportURI" in it }.map { DlnaProtocol.tag(it, "CurrentURI") }
        assertEquals(listOf("http://iptv.example/live/u/p/5.ts", "http://iptv.example/live/u/p/5.m3u8"), sent)
        backend.stop()
    }

    @Test
    fun reportsALoadFailureWhenNothingPlays() {
        refuseSetUri = true
        val (backend, device) = backend()
        backend.cast(device, CastMedia(url = "http://cdn.example/a.mp4", title = "A"))
        val failed = waitFor(backend) { it is CastState.Failed } as CastState.Failed
        assertEquals(CastFailure.Load, failed.failure)
        assertTrue(failed.detail!!.contains("refused"))
    }

    @Test
    fun unknownDeviceFailsAtOnce() {
        val (backend, _) = backend()
        backend.cast(CastDevice("dlna:gone", "Gone", CastProtocol.Dlna), CastMedia(url = "http://x/a.mp4", title = "A"))
        assertEquals(CastFailure.Connection, (backend.state.value as CastState.Failed).failure)
    }
}
