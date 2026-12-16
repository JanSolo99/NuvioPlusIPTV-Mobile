package com.nuvio.app.features.cast

import co.touchlab.kermit.Logger
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A file on the phone the relay can hand out: its size, type, and a reader from any offset. */
internal class LocalSource(val length: Long, val mimeType: String?, val openAt: (Long) -> InputStream)

/** Opens file:// (and, on the phone, content://) sources for the relay. */
internal fun interface LocalSourceOpener {
    fun open(url: String): LocalSource?
}

internal val FileSourceOpener = LocalSourceOpener { url ->
    if (!url.startsWith("file:", ignoreCase = true)) return@LocalSourceOpener null
    val file = runCatching { File(URI(url)) }.getOrNull()?.takeIf { it.isFile && it.canRead() } ?: return@LocalSourceOpener null
    LocalSource(file.length(), null) { offset -> FileInputStream(file).also { it.channel.position(offset) } }
}

/**
 * A small web server on the phone's LAN address that the TV fetches from when it can't fetch the
 * source itself: the source needs request headers, the server sends no CORS headers (Chromecast
 * needs them for HLS and DASH), or the source lives on the phone (downloads, torrents).
 *
 * Every address carries a random secret, so nothing else on the network can use the phone as a
 * proxy. HLS playlists are rewritten so their segments come through the relay too. Seeking works
 * (Range requests are passed on). One cast at a time: [prepare] sets the headers for all requests.
 */
internal class CastRelay(
    private val localOpener: LocalSourceOpener = FileSourceOpener,
    private val lanAddress: () -> String? = LanNetwork::lanIpv4,
    private val http: OkHttpClient = defaultClient(),
) {
    private val log = Logger.withTag("CastRelay")
    private val secret: String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private val lock = Any()
    private var server: ServerSocket? = null
    private var executor: ExecutorService? = null
    private val clients = Collections.synchronizedSet(mutableSetOf<Socket>())
    private val requestCount = AtomicInteger()
    @Volatile private var headers: Map<String, String> = emptyMap()

    @Volatile private var vod: Pair<String, CastVodSession>? = null

    private val captions = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Keep add-on tokens on the phone. Fetch only the selected track and never send video headers. */
    fun captionUrl(url: String): String? {
        if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) return null
        val host = lanAddress() ?: return null
        val port = ensureStarted() ?: return null
        val id = "cc-" + java.util.UUID.randomUUID()
        captions[id] = url
        return "http://$host:$port/$secret/$id/captions.vtt"
    }

    private fun openCaption(url: String): LocalSource? {
        val call = http.newCall(Request.Builder().url(url).build())
        call.timeout().timeout(10, TimeUnit.SECONDS)
        val bytes = call.execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body ?: return null
            val limit = 4L * 1024 * 1024
            if (body.contentLength() > limit || body.source().request(limit + 1)) return null
            castWebVtt(body.string(), url) ?: return null
        }
        return LocalSource(bytes.size.toLong(), "text/vtt; charset=utf-8") {
            bytes.inputStream(it.toInt(), bytes.size - it.toInt())
        }
    }

    fun serveVod(session: CastVodSession): String? {
        val host = lanAddress() ?: return null
        val port = ensureStarted() ?: return null
        val id = "vod-" + java.util.UUID.randomUUID()
        vod = id to session
        return "http://$host:$port/$secret/$id/master.m3u8"
    }

    fun stopVod() {
        captions.clear()
        val previous = vod
        vod = null
        previous?.second?.close()
    }

    /** The relay's address for [url], or null when the phone has no LAN address or the relay can't start. */
    fun relayUrl(url: String, sourceHeaders: Map<String, String>, mimeType: String): String? {
        val host = lanAddress() ?: return null
        val port = ensureStarted() ?: return null
        headers = sourceHeaders
        return buildUrl(host, port, url, fileNameFor(url, mimeType))
    }

    private fun buildUrl(host: String, port: Int, url: String, fileName: String): String =
        "http://$host:$port/$secret/${url.encodeUtf8().base64Url().trimEnd('=')}/$fileName"

    private fun ensureStarted(): Int? = synchronized(lock) {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        return try {
            val socket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(0), 32)
            }
            val pool = Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "cast-relay").apply { isDaemon = true }
            }
            server = socket
            executor = pool
            pool.execute { acceptLoop(socket, pool) }
            log.i { "Relay listening on port ${socket.localPort}" }
            socket.localPort
        } catch (error: IOException) {
            log.w(error) { "Relay failed to start" }
            null
        }
    }

    /** Stops serving and drops every open connection. */
    fun shutdown() {
        stopVod()
        synchronized(lock) {
            val socket = server ?: return
            server = null
            runCatching { socket.close() }
            synchronized(clients) {
                clients.forEach { runCatching { it.close() } }
                clients.clear()
            }
            executor?.shutdownNow()
            executor = null
            headers = emptyMap()
            log.i { "Relay stopped after ${requestCount.getAndSet(0)} requests" }
        }
    }

    private fun acceptLoop(socket: ServerSocket, pool: ExecutorService) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: IOException) {
                break
            }
            clients += client
            try {
                pool.execute {
                    try {
                        handle(client)
                    } catch (_: SocketException) {
                        // The TV hung up (a seek or a stop): nothing to report.
                    } catch (error: IOException) {
                        log.d { "Relay connection ended: ${error.javaClass.simpleName}" }
                    } catch (error: Exception) {
                        log.w { "Relay request failed: ${error.javaClass.simpleName}" }
                    } finally {
                        clients -= client
                        runCatching { client.close() }
                    }
                }
            } catch (_: Exception) {
                clients -= client
                runCatching { client.close() }
            }
        }
    }

    private class RelayRequest(val method: String, val path: String, val headers: Map<String, String>)

    private fun readRequest(input: InputStream): RelayRequest? {
        val head = StringBuilder()
        var matched = 0
        while (head.length < 16_384) {
            val byte = input.read()
            if (byte < 0) return null
            head.append(byte.toChar())
            matched = when {
                byte == '\r'.code && (matched == 0 || matched == 2) -> matched + 1
                byte == '\n'.code && (matched == 1 || matched == 3) -> matched + 1
                else -> 0
            }
            if (matched == 4) break
        }
        if (matched != 4) return null
        val lines = head.split("\r\n")
        val parts = lines.first().split(' ')
        if (parts.size < 2) return null
        val headers = lines.drop(1).mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) null else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
        }.toMap()
        return RelayRequest(parts[0].uppercase(), parts[1], headers)
    }

    private fun handle(client: Socket) {
        client.soTimeout = 30_000
        client.tcpNoDelay = true
        val input = BufferedInputStream(client.getInputStream())
        val output = client.getOutputStream()
        val request = readRequest(input) ?: return
        requestCount.incrementAndGet()
        val segments = request.path.substringBefore('?').trimStart('/').split('/')
        val given = segments.getOrNull(0).orEmpty()
        if (!MessageDigest.isEqual(given.toByteArray(), secret.toByteArray())) {
            writeHead(output, 403, "Forbidden", mapOf("Content-Length" to "0"))
            return
        }
        val key = segments.getOrNull(1).orEmpty()
        if (key.startsWith("vod-") || key.startsWith("cc-")) {
            val session = vod?.takeIf { it.first == segments[1] && segments.size == 3 }?.second
            val empty = corsHeaders + ("Content-Length" to "0")
            when (request.method) {
                "OPTIONS" -> writeHead(output, 204, "No Content", empty)
                "GET", "HEAD" -> {
                    val source = if (key.startsWith("cc-")) {
                        runCatching { captions[key]?.let(::openCaption) }.getOrNull()
                    } else session?.open(segments.last())
                    if (source == null) writeHead(output, 404, "Not Found", empty)
                    else serveLocal(source, segments.last(), request, output)
                }
                else -> writeHead(output, 405, "Method Not Allowed", empty)
            }
            return
        }
        val target = segments.getOrNull(1)?.decodeBase64()?.utf8()
        if (target.isNullOrBlank()) {
            writeHead(output, 404, "Not Found", mapOf("Content-Length" to "0"))
            return
        }
        when (request.method) {
            "OPTIONS" -> writeHead(output, 204, "No Content", corsHeaders + ("Content-Length" to "0"))
            "GET", "HEAD" -> {
                val local = if (!target.startsWith("http", ignoreCase = true)) localOpener.open(target) else null
                when {
                    local != null -> serveLocal(local, target, request, output)
                    target.startsWith("http", ignoreCase = true) -> serveRemote(target, request, output)
                    else -> writeHead(output, 404, "Not Found", corsHeaders + ("Content-Length" to "0"))
                }
            }
            else -> writeHead(output, 405, "Method Not Allowed", corsHeaders + ("Content-Length" to "0"))
        }
    }

    private fun serveRemote(target: String, request: RelayRequest, output: OutputStream) {
        val builder = Request.Builder().url(target)
        // OkHttp only unpacks gzip it asked for itself, so the source's own Accept-Encoding is left out.
        headers.forEach { (name, value) ->
            if (!name.equals("Accept-Encoding", ignoreCase = true) && !name.equals("Range", ignoreCase = true)) {
                runCatching { builder.header(name, value) }
            }
        }
        request.headers["range"]?.let { builder.header("Range", it) }
        if (request.method == "HEAD") builder.head()
        val response = try {
            http.newCall(builder.build()).execute()
        } catch (error: IOException) {
            log.w { "Relay upstream failed: ${error.javaClass.simpleName}" }
            writeHead(output, 502, "Bad Gateway", corsHeaders + ("Content-Length" to "0"))
            return
        }
        response.use { upstream ->
            val body = upstream.body
            val contentType = upstream.header("Content-Type")
            val finalUrl = upstream.request.url.toString()
            val isPlaylist = request.method == "GET" && upstream.code == 200 &&
                (CastMediaSupport.mimeFromContentType(contentType) == CastMediaSupport.HLS ||
                    finalUrl.substringBefore('?').lowercase().let { it.endsWith(".m3u8") || it.endsWith(".m3u") }) &&
                (body?.contentLength() ?: -1L) in -1L..MAX_PLAYLIST_BYTES
            if (isPlaylist && body != null) {
                val raw = body.bytes()
                val text = raw.toString(Charsets.UTF_8)
                val host = lanAddress()
                val port = server?.localPort
                val bytes = if (HlsPlaylistRewriter.looksLikePlaylist(text) && host != null && port != null) {
                    HlsPlaylistRewriter.rewrite(text, finalUrl) { child -> buildUrl(host, port, child, childFileName(child)) }
                        .toByteArray(Charsets.UTF_8)
                } else {
                    raw
                }
                writeHead(
                    output, 200, "OK",
                    corsHeaders + mapOf(
                        "Content-Type" to if (bytes !== raw) "application/vnd.apple.mpegurl" else (contentType ?: "application/octet-stream"),
                        "Content-Length" to bytes.size.toString(),
                        "Cache-Control" to "no-cache",
                    ),
                )
                output.write(bytes)
                output.flush()
                return
            }
            val outHeaders = LinkedHashMap(corsHeaders)
            listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "Last-Modified", "ETag").forEach { name ->
                upstream.header(name)?.let { outHeaders[name] = it }
            }
            writeHead(output, upstream.code, upstream.message.ifBlank { "OK" }, outHeaders)
            if (request.method == "GET" && body != null) {
                body.byteStream().use { stream -> copy(stream, output, Long.MAX_VALUE) }
            }
            output.flush()
        }
    }

    private fun serveLocal(source: LocalSource, target: String, request: RelayRequest, output: OutputStream) {
        val length = source.length
        val mime = source.mimeType ?: CastMediaSupport.guessMimeType(target, isLive = false)
        val range = request.headers["range"]?.let { parseRange(it, length) }
        if (request.headers.containsKey("range") && range == null) {
            writeHead(output, 416, "Range Not Satisfiable", corsHeaders + mapOf("Content-Range" to "bytes */$length", "Content-Length" to "0"))
            return
        }
        val start = range?.first ?: 0L
        val end = range?.last ?: (length - 1)
        val count = (end - start + 1).coerceAtLeast(0L)
        val head = LinkedHashMap(corsHeaders).apply {
            put("Content-Type", mime)
            put("Content-Length", count.toString())
            put("Accept-Ranges", "bytes")
            if (range != null) put("Content-Range", "bytes $start-$end/$length")
        }
        if (range != null) writeHead(output, 206, "Partial Content", head) else writeHead(output, 200, "OK", head)
        if (request.method == "GET" && count > 0) {
            source.openAt(start).use { stream -> copy(stream, output, count) }
        }
        output.flush()
    }

    private fun copy(input: InputStream, output: OutputStream, limit: Long) {
        val buffer = ByteArray(64 * 1024)
        var remaining = limit
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) break
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun writeHead(output: OutputStream, code: Int, reason: String, headers: Map<String, String>) {
        val head = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            headers.forEach { (name, value) -> append(name).append(": ").append(value).append("\r\n") }
            append("Connection: close\r\n\r\n")
        }
        output.write(head.toByteArray(Charsets.ISO_8859_1))
    }

    companion object {
        private const val MAX_PLAYLIST_BYTES = 4L * 1024 * 1024

        private val corsHeaders = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
            "Access-Control-Allow-Headers" to "*",
            "Access-Control-Expose-Headers" to "Content-Length, Content-Range, Accept-Ranges",
        )

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            // Torrents and slow providers can pause a while between pieces.
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()

        /** A single "bytes=a-b" range within [length]; null when it can't be served. */
        fun parseRange(header: String, length: Long): LongRange? {
            if (length <= 0) return null
            val spec = header.trim().removePrefix("bytes=").substringBefore(',').trim()
            val startText = spec.substringBefore('-').trim()
            val endText = spec.substringAfter('-', "").trim()
            return if (startText.isEmpty()) {
                val suffix = endText.toLongOrNull()?.takeIf { it > 0 } ?: return null
                (length - suffix).coerceAtLeast(0L)..(length - 1)
            } else {
                val start = startText.toLongOrNull() ?: return null
                if (start >= length) return null
                val end = endText.toLongOrNull()?.coerceAtMost(length - 1) ?: (length - 1)
                if (end < start) return null
                start..end
            }
        }

        /** A file name for the TV, whose players sometimes go by the extension. */
        fun fileNameFor(url: String, mimeType: String): String = when (mimeType) {
            CastMediaSupport.HLS -> "stream.m3u8"
            CastMediaSupport.DASH -> "manifest.mpd"
            CastMediaSupport.MP4 -> "video.mp4"
            CastMediaSupport.MKV -> "video.mkv"
            CastMediaSupport.WEBM -> "video.webm"
            CastMediaSupport.MPEG_TS -> "stream.ts"
            else -> childFileName(url)
        }

        fun childFileName(url: String): String {
            val name = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
            val clean = name.filter { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }.take(80)
            return clean.ifBlank { "media" }
        }
    }
}
