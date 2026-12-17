package com.nuvio.app.features.livetv.sports.probe

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.nuvio.app.core.network.IPv4FirstDns
import com.nuvio.app.core.vpn.awaitVpnForPlayback
import com.nuvio.app.features.livetv.data.ForkDns
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.stalker.StalkerMediaHttp
import com.nuvio.app.features.player.PlayerPlaybackNetworking
import com.nuvio.app.features.player.PlayerSettingsStorage
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.vpn.android.VpnHttpClient
import com.nuvio.vpn.android.VpnPlaybackProtection
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal actual val sportsProbeSupported: Boolean = true

private val serialProbes = Mutex()

@OptIn(UnstableApi::class)
internal actual suspend fun probeSportsSource(source: SportsProbeSource): SportsProbeResult {
    val context = PlayerSettingsStorage.applicationContext()
        ?: return sportsProbeResult(SportsProbeStatus.DEFERRED, "Playback not ready")
    val origin = source.url.toHttpUrlOrNull()
        ?: return sportsProbeResult(SportsProbeStatus.UNVERIFIED, "Unsupported format")
    val profile = LiveTvPreferences.activeProfile.value
    val revision = VpnPlaybackProtection.settingsRevision()
    fun current() = VpnPlaybackProtection.settingsRevision() == revision &&
        LiveTvPreferences.activeProfile.value == profile && ProfileRepository.activeProfileId == profile
    val timeoutMs = source.checkTimeoutMs.coerceIn(1L, maxOf(SPORTS_ADDON_PROBE_TIMEOUT_MS, SPORTS_PROBE_TIMEOUT_RECHECK_MS))
    var verified: SportsProbeResult? = null
    return boundedSportsProbeCheck(timeoutMs = timeoutMs, verified = { verified.takeIf { current() } }) { prepared ->
        serialProbes.withLock {
            if (!current()) return@withLock sportsProbeResult(SportsProbeStatus.DEFERRED, "VPN or profile changed")
            try {
                awaitVpnForPlayback(context, source.url)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withLock sportsProbeResult(SportsProbeStatus.DEFERRED, "VPN not ready")
            }
            if (!current()) return@withLock sportsProbeResult(SportsProbeStatus.DEFERRED, "VPN or profile changed")
            prepared()
            val policy = source.stalkerMediaPolicy
            val headers = if (policy != null) emptyMap() else probeHeaders(source.headers)
            val calls = policy?.let(StalkerMediaHttp::calls) ?: directProbeCalls
            val scope = if (policy != null) null else ProbeHeaderScope(origin, headers.keys, ::current)
            val session = SportsProbeHttpSession(calls, ::current, scope)
            val settings = VpnPlaybackProtection.observeSettings { if (!current()) session.close() }
            try {
                val result = probeSportsMediaSource(
                    timeoutMs = timeoutMs,
                    onVerified = { if (current()) verified = it },
                    beforeClose = session::close,
                ) { limit ->
                    sportsProbeMediaSource(source.url, source.streamType, limit(session.factory(headers)))
                }
                if (current()) result else sportsProbeResult(SportsProbeStatus.DEFERRED, "VPN or profile changed")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sportsProbeFailure(e)
            } finally {
                settings.close()
                session.close()
            }
        }
    }
}

internal actual suspend fun sportsProbeTransportChanges(onChange: () -> Unit) {
    val settings = VpnPlaybackProtection.observeSettings(onChange)
    val recovery = VpnPlaybackProtection.observeNetworkRecovery(onChange)
    try {
        awaitCancellation()
    } finally {
        settings.close()
        recovery.close()
    }
}

internal class SportsProbeTransportChanged : IOException("Channel check transport changed")

internal class ProbeHeaderScope(
    private val origin: HttpUrl,
    private val names: Set<String>,
    private val routeCurrent: () -> Boolean = { true },
) {
    fun apply(request: Request): Request {
        if (!routeCurrent()) throw SportsProbeTransportChanged()
        val target = request.url
        if (target.scheme == origin.scheme && target.host == origin.host && target.port == origin.port) return request
        return request.newBuilder().apply {
            names.forEach(::removeHeader)
            header("User-Agent", PlayerPlaybackNetworking.DEFAULT_USER_AGENT)
        }.build()
    }
}

// Media3 uses only this VPN-wrapped client or the Stalker policy. Probe traffic has no URL breadcrumbs.
private val directProbeCalls by lazy {
    VpnHttpClient.wrap(
        OkHttpClient.Builder().dns(IPv4FirstDns(ForkDns.playback))
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
            .followSslRedirects(false).retryOnConnectionFailure(false)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val scope = request.tag(ProbeHeaderScope::class.java)
                chain.proceed(scope?.apply(request) ?: request)
            }.build(),
    )
}

private fun probeHeaders(headers: Map<String, String>): Map<String, String> = headers.mapNotNull { (name, value) ->
    val key = name.trim()
    val text = value.trim()
    if (key.isEmpty() || text.isEmpty() || key.lowercase() in PROBE_TRANSPORT_HEADERS ||
        key.any { it !in '!'..'~' || it == ':' } || text.any { it != '\t' && it !in ' '..'~' }) null
    else key to text
}.toMap()

private val PROBE_TRANSPORT_HEADERS = setOf("range", "host", "content-length", "transfer-encoding", "accept-encoding", "connection", "proxy-authorization")

/** Owns only this probe's calls, including HLS playlists, media objects and encryption keys. */
@OptIn(UnstableApi::class)
internal class SportsProbeHttpSession(
    private val upstream: Call.Factory,
    private val routeCurrent: () -> Boolean = { true },
    private val headerScope: ProbeHeaderScope? = null,
) : Call.Factory, AutoCloseable {
    private val calls = HashSet<Call>()
    @Volatile private var closed = false

    override fun newCall(request: Request): Call {
        val tagged = if (headerScope == null) request else request.newBuilder()
            .tag(ProbeHeaderScope::class.java, headerScope).build()
        return track(upstream.newCall(tagged))
    }

    private fun track(call: Call): Call {
        synchronized(calls) {
            if (closed || !routeCurrent()) call.cancel() else calls += call
        }
        val rangeStart = call.request().header("Range")?.substringAfter("bytes=", "")
            ?.substringBefore('-')?.toLongOrNull() ?: 0L
        return object : Call by call {
            private fun checkResponse(response: Response): Response {
                val failure = when {
                    !routeCurrent() -> SportsProbeTransportChanged()
                    // Media3 otherwise skips the entire prefix inside open(), outside the byte budget.
                    rangeStart > 0 && response.code == 200 -> ProbeBudgetExceeded()
                    else -> return response
                }
                call.cancel()
                response.close()
                throw failure
            }

            override fun execute(): Response {
                if (!routeCurrent()) throw SportsProbeTransportChanged()
                return checkResponse(call.execute())
            }

            override fun enqueue(responseCallback: Callback) {
                val guarded = this
                if (!routeCurrent()) {
                    responseCallback.onFailure(guarded, SportsProbeTransportChanged())
                    return
                }
                call.enqueue(object : Callback {
                    override fun onResponse(call: Call, response: Response) {
                        val accepted = try { checkResponse(response) }
                        catch (failure: IOException) {
                            responseCallback.onFailure(guarded, failure)
                            return
                        }
                        responseCallback.onResponse(guarded, accepted)
                    }

                    override fun onFailure(call: Call, e: IOException) {
                        responseCallback.onFailure(guarded, if (routeCurrent()) e else SportsProbeTransportChanged())
                    }
                })
            }

            override fun clone(): Call = track(call.clone())
        }
    }

    fun factory(headers: Map<String, String>): HttpDataSource.Factory = OkHttpDataSource.Factory(this).apply {
        setDefaultRequestProperties(headers)
        if (headers.keys.none { it.equals("User-Agent", true) }) setUserAgent(PlayerPlaybackNetworking.DEFAULT_USER_AGENT)
    }

    override fun close() {
        val owned = synchronized(calls) { closed = true; calls.toList().also { calls.clear() } }
        owned.forEach(Call::cancel)
    }
}
