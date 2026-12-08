package com.nuvio.app.features.cast

import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Decides how a source goes to a TV: what content type it really is (asking the server when the
 * address doesn't say), which forms to try in what order, and whether the TV fetches it directly
 * or through the phone's [relay].
 */
internal class CastSourcePlanner(
    val relay: CastRelay,
    private val localTypeOf: (String) -> String? = { null },
    private val http: OkHttpClient = probeClient(),
) {
    private val log = Logger.withTag("CastPlan")

    suspend fun plan(media: CastMedia, protocol: CastProtocol): List<CastMedia> = withContext(Dispatchers.IO) {
        val typed = if (media.mimeOverride == null && !CastMediaSupport.hasKnownType(media.url)) {
            val probed = probeType(media)
            if (probed != null) media.copy(mimeOverride = probed) else media
        } else {
            media
        }
        val direct = CastMediaSupport.attempts(typed, protocol)
        val mustRelay = CastMediaSupport.isOnPhone(media.url) || CastMediaSupport.needsHeaders(media.headers)
        val relayedAttempts = when {
            mustRelay -> direct
            // Chromecast fetches HLS and DASH like a web page and needs CORS headers the
            // provider may not send; the relay adds them. Tried last, as it costs the phone's Wi-Fi.
            protocol == CastProtocol.GoogleCast -> direct.take(1)
            else -> emptyList()
        }.mapNotNull(::relayed)
        val plan = (if (mustRelay) emptyList() else direct) + relayedAttempts
        log.i {
            "Plan for ${protocol.name}, ${typed.mimeType}: " +
                plan.joinToString { attempt ->
                    attempt.mimeType + if (attempt in relayedAttempts) " via relay" else " direct " + redact(attempt.url)
                } + (if (mustRelay && relayedAttempts.isEmpty()) " (relay unavailable: no Wi-Fi address)" else "")
        }
        plan
    }

    private fun relayed(attempt: CastMedia): CastMedia? =
        relay.relayUrl(attempt.url, attempt.headers, attempt.mimeType)?.let { url ->
            attempt.copy(url = url, mimeOverride = attempt.mimeType)
        }

    /** The type the server reports; a HEAD request, then a one-byte GET for servers that refuse HEAD. */
    private fun probeType(media: CastMedia): String? {
        if (!media.url.startsWith("http", ignoreCase = true)) return localTypeOf(media.url)?.let(CastMediaSupport::mimeFromContentType)
        fun request(head: Boolean): String? = runCatching {
            val builder = Request.Builder().url(media.url)
            media.headers.forEach { (name, value) ->
                if (!name.equals("Accept-Encoding", ignoreCase = true)) runCatching { builder.header(name, value) }
            }
            if (head) builder.head() else builder.header("Range", "bytes=0-0")
            http.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) return@use null
                CastMediaSupport.mimeFromContentType(response.header("Content-Type"))
                    ?: CastMediaSupport.guessMimeType(response.request.url.toString(), media.isLive)
                        .takeIf { CastMediaSupport.hasKnownType(response.request.url.toString()) }
            }
        }.getOrNull()
        // A live stream never ends, so it only gets the HEAD request.
        return request(head = true) ?: if (media.isLive) null else request(head = false)
    }

    companion object {

        fun probeClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(2_500, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .build()

        /** Addresses carry logins and tokens: logs get the host only. */
        fun redact(url: String): String = url.substringBefore("://") + "://" + (CastMediaSupport.hostOf(url) ?: "?") + "/…"
    }
}
