@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.vpn.android

import android.app.Application
import android.net.Uri
import androidx.media3.common.ByteBufferDataReader
import androidx.media3.common.NuvioEngineConfig
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.nuvio.app.features.livetv.data.ForkDns
import com.nuvio.app.features.livetv.stalker.StalkerMediaPolicy
import com.nuvio.app.features.livetv.stalker.stalkerRouteIdentity
import com.nuvio.app.features.player.PlayerPlaybackNetworking
import com.nuvio.stalker.StalkerMediaAuthorization
import com.nuvio.vpn.core.ProtectionMode
import com.nuvio.vpn.core.VpnPreferences
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.net.InetAddress
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Real packaged player factory + Media3 OkHttp data source + local HTTP/TLS servers.
 * Only DNS and verified Full-app service state are synthetic; this is not a native VPN test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlayerPlaybackDiagnosticsIntegrationTest {
    private val profile = "bb6c6284-1068-444a-a239-70090a64771b"
    private val originalEngineConfig = NuvioEngineConfig.get()
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var playbackDns: Dns
    private lateinit var providerDns: Dns
    private val fixtureDns = Dns { host ->
        check(host == "media.fixture.invalid" || host == "portal.fixture.invalid" || host == "cdn.fixture.invalid")
        listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    }

    @Before fun setup() {
        // Stub the existing resolver instances, including clients initialized by earlier tests.
        playbackDns = ForkDns.playback
        providerDns = ForkDns.provider
        mockkObject(playbackDns, providerDns)
        every { playbackDns.lookup(any()) } answers { fixtureDns.lookup(firstArg()) }
        every { providerDns.lookup(any()) } answers { fixtureDns.lookup(firstArg()) }
        VpnPlaybackProtection.initialize(context)
        val worker = field(VpnPlaybackProtection::class.java, "worker").get(null) as ExecutorService
        worker.submit {}.get(2, TimeUnit.SECONDS)
        VpnPlaybackProtection.setActiveUserProfile(1)
        set(VpnConnectionService::class.java, "running", true)
        set(VpnConnectionService::class.java, "requestedProfile", profile)
        resetWindow()
    }

    @After fun cleanup() {
        try {
            set(VpnConnectionService::class.java, "running", false)
            VpnPlaybackProtection.settings()
        } finally {
            NuvioEngineConfig.set(originalEngineConfig)
            unmockkObject(playbackDns, providerDns)
        }
    }

    @Test fun ordinaryAndMultiviewScopedFactoriesCountExactlyOneActualBodyAndPreserveHeaders() = runBlocking(Dispatchers.IO) {
        mode(ProtectionMode.APP_WIDE)
        val savedEngineConfig = NuvioEngineConfig.get()
        try {
            for (pipeline in listOf(NuvioEngineConfig.DataPipelineMode.STOCK, NuvioEngineConfig.DataPipelineMode.ZERO_COPY)) {
                // The actual player selects this pure-Java configuration. Preserve its other settings.
                NuvioEngineConfig.set(NuvioEngineConfig.Builder()
                    .setAllocationMode(savedEngineConfig.allocationMode)
                    .setDataPipelineMode(pipeline)
                    .setExtractorScratchSize(savedEngineConfig.extractorScratchSize)
                    .build())
                val direct = pipeline == NuvioEngineConfig.DataPipelineMode.ZERO_COPY
                assertEquals(direct, NuvioEngineConfig.get().isZeroCopyEnabled)
                for (breadcrumbs in listOf(true, false)) MockWebServer().use { server ->
                    resetWindow()
                    val bytes = byteArrayOf(0, 1, 2, 3, 127, -1)
                    server.enqueue(MockResponse().setHeader("X-Response", "one").setBody(Buffer().write(bytes)))
                    val url = server.url("/live/synthetic-user/synthetic-password/7.ts?token=private").newBuilder()
                        .host("media.fixture.invalid").build()
                    val source = PlayerPlaybackNetworking.createHttpDataSourceFactory(
                        defaultHeaders = mapOf("User-Agent" to "synthetic-player", "X-Stream" to "one", "Authorization" to "Bearer synthetic"),
                        recordDiagnostics = breadcrumbs,
                    ).createDataSource()
                    val opened = {
                        assertEquals("one", source.responseHeaders.entries.first { it.key.equals("X-Response", true) }.value.single())
                    }
                    assertContentEquals(bytes, if (direct) readDirect(source, url.toString(), opened)
                        else read(source, url.toString(), opened))
                    val request = assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
                    assertEquals("synthetic-player", request.getHeader("User-Agent"))
                    assertEquals("one", request.getHeader("X-Stream"))
                    assertEquals("Bearer synthetic", request.getHeader("Authorization"))
                    assertEquals(1, server.requestCount)
                    val line = assertNotNull(nextSample())
                    assertTrue(line.contains("media_opens=1"), line)
                    assertTrue(line.contains("media_bytes=${bytes.size}"), line)
                    assertTrue(line.contains("media_sources=0"), line)
                    assertTrue(line.contains("media_opening=0"), line)
                    assertTrue(line.contains("media_eof=1"), line)
                    assertFalse(line.contains("synthetic-password") || line.contains("Bearer") || line.contains("fixture.invalid"), line)
                }
            }
        } finally { NuvioEngineConfig.set(savedEngineConfig) }
    }

    @Test fun httpOnlyHttpsUsesTheSameHostTlsPolicyWithoutCountingDirectTraffic() = runBlocking(Dispatchers.IO) {
        mode(ProtectionMode.HTTP_ONLY)
        resetWindow()
        MockWebServer().use { server ->
            server.useHttps(tls().socketFactory, false)
            server.enqueue(MockResponse().setBody("direct HTTPS"))
            val url = server.url("/movie").newBuilder().host("media.fixture.invalid").build()
            assertContentEquals("direct HTTPS".toByteArray(), read(PlayerPlaybackNetworking.createHttpDataSourceFactory().createDataSource(), url.toString()))
            assertEquals(1, server.requestCount)
            assertNull(nextSample())
        }
    }

    @Test fun explicitMetadataOptOutPreservesRealHttpTransportWithoutMediaCounters() = runBlocking(Dispatchers.IO) {
        mode(ProtectionMode.APP_WIDE)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("synthetic licence"))
            val url = server.url("/licence").newBuilder().host("media.fixture.invalid").build()
            val source = PlayerPlaybackNetworking.createHttpDataSourceFactory(recordDiagnostics = false, recordVpnMedia = false).createDataSource()
            assertContentEquals("synthetic licence".toByteArray(), read(source, url.toString()))
            assertEquals(1, server.requestCount)
            assertNull(nextSample())
        }
    }

    @Test fun stalkerFactoryStillScopesCredentialsPerHopAndCountsTheFinalMediaBodyOnce() = runBlocking(Dispatchers.IO) {
        mode(ProtectionMode.APP_WIDE)
        MockWebServer().use { portal -> MockWebServer().use { cdn ->
            val portalUrl = portal.url("/portal.php").newBuilder().host("portal.fixture.invalid").build().toString()
            val bodyUrl = cdn.url("/piece.ts").newBuilder().host("cdn.fixture.invalid").build()
            portal.enqueue(MockResponse().setResponseCode(302).setHeader("Location", bodyUrl))
            cdn.enqueue(MockResponse().setBody("segment"))
            val policy = StalkerMediaPolicy(
                StalkerMediaAuthorization(portalUrl, mapOf("Authorization" to "Bearer portal-only", "Cookie" to "mac=synthetic")),
                stalkerRouteIdentity(),
            ) { true }
            val source = PlayerPlaybackNetworking.createHttpDataSourceFactory(
                defaultHeaders = mapOf("Authorization" to "must-not-escape", "Cookie" to "must-not-escape", "X-Stream" to "one"),
                stalkerMediaPolicy = policy,
            ).createDataSource()
            val initial = portal.url("/master").newBuilder().host("portal.fixture.invalid").build()
            assertContentEquals("segment".toByteArray(), read(source, initial.toString()))
            val first = assertNotNull(portal.takeRequest(3, TimeUnit.SECONDS))
            assertEquals("Bearer portal-only", first.getHeader("Authorization"))
            assertEquals("mac=synthetic", first.getHeader("Cookie"))
            val redirected = assertNotNull(cdn.takeRequest(3, TimeUnit.SECONDS))
            assertNull(redirected.getHeader("Authorization")); assertNull(redirected.getHeader("Cookie"))
            assertEquals("one", redirected.getHeader("X-Stream"))
            assertEquals(1, portal.requestCount); assertEquals(1, cdn.requestCount)
            val line = assertNotNull(nextSample())
            assertTrue(line.contains("media_opens=1"), line)
            assertTrue(line.contains("media_bytes=7"), line)
            assertTrue(line.contains("media_sources=0"), line)
            assertFalse(line.contains("portal-only") || line.contains("fixture.invalid"), line)
        } }
    }

    private fun read(source: DataSource, url: String, opened: () -> Unit = {}): ByteArray {
        try {
            source.open(DataSpec(Uri.parse(url)))
            assertTrue(source is ByteBufferDataReader)
            assertEquals(NuvioEngineConfig.get().isZeroCopyEnabled, source.supportsByteBufferRead())
            opened()
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(32)
            while (true) {
                val count = source.read(buffer, 0, buffer.size)
                if (count < 0) break
                if (count > 0) out.write(buffer, 0, count)
            }
            assertEquals(-1, source.read(buffer, 0, buffer.size))
            return out.toByteArray()
        } finally { source.close() }
    }

    private fun readDirect(source: DataSource, url: String, opened: () -> Unit = {}): ByteArray {
        try {
            source.open(DataSpec(Uri.parse(url)))
            assertTrue(source is ByteBufferDataReader)
            assertTrue(source.supportsByteBufferRead())
            opened()
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteBuffer.allocateDirect(32)
            while (true) {
                buffer.clear()
                val count = source.read(buffer, buffer.remaining())
                if (count < 0) break
                if (count > 0) {
                    assertEquals(count, buffer.position())
                    buffer.flip()
                    out.write(ByteArray(count).also { buffer.get(it) })
                }
            }
            buffer.clear()
            assertEquals(-1, source.read(buffer, buffer.remaining()))
            return out.toByteArray()
        } finally { source.close() }
    }

    private fun mode(mode: ProtectionMode) {
        // As in VpnConnectionReadinessTest, seed each Robolectric fixture once:
        // modern AtomicFile replacement follows Linux semantics that Windows lacks.
        AndroidVpnSettings(context).save(VpnPreferences(mode, profile))
        VpnPlaybackProtection.settings()
        set(VpnConnectionService::class.java, "requestedMode", mode)
        set(VpnConnectionService::class.java, "current", VpnConnectionService.Snapshot(VpnConnectionService.Phase.CONNECTED, 1, 1))
    }
    private fun resetWindow() {
        VpnPlaybackDiagnostics.INSTANCE.resetConnection()
        assertNull(sample())
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
    }
    private fun nextSample(): String? { ShadowSystemClock.advanceBy(Duration.ofSeconds(10)); return sample() }
    private fun sample(): String? = VpnPlaybackDiagnostics.INSTANCE.sample(100, 10, 1, "APP_WIDE", "wireguard", "CONNECTED", 10_000)
    private fun field(owner: Class<*>, name: String) = owner.getDeclaredField(name).apply { isAccessible = true }
    private fun set(owner: Class<*>, name: String, value: Any?) { field(owner, name).set(null, value) }

    /** Reuse the existing synthetic self-signed fixture; production's host TLS policy stays intact. */
    private fun tls(): javax.net.ssl.SSLContext {
        val password = "changeit".toCharArray()
        val store = java.security.KeyStore.getInstance("PKCS12").apply {
            assertNotNull(PlayerPlaybackDiagnosticsIntegrationTest::class.java.getResourceAsStream("/stalker-redirect-test.p12")).use { load(it, password) }
        }
        val keys = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
        return javax.net.ssl.SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
    }
}
