package com.nuvio.app.features.cast

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class CastRelayTest {
    private lateinit var upstream: HttpServer
    private lateinit var relay: CastRelay
    private val seenHeaders = mutableListOf<Map<String, String>>()
    private val client = OkHttpClient()
    private val video = ByteArray(1000) { (it % 251).toByte() }

    @Before
    fun setUp() {
        upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { exchange ->
            seenHeaders += exchange.requestHeaders.mapKeys { it.key.lowercase() }.mapValues { it.value.first() }
            when (exchange.requestURI.path) {
                "/live/index.m3u8" -> {
                    val body = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXTINF:6,\nseg1.ts\n#EXTINF:6,\nhttp://other.example/seg2.ts\n".toByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                "/captions.srt" -> {
                    val bytes = "1\n00:00:01,000 --> 00:00:03,000\nHello\n".toByteArray()
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                "/video.mp4" -> {
                    val range = exchange.requestHeaders.getFirst("Range")
                    exchange.responseHeaders.add("Content-Type", "video/mp4")
                    if (range == "bytes=100-199") {
                        exchange.responseHeaders.add("Content-Range", "bytes 100-199/1000")
                        exchange.sendResponseHeaders(206, 100)
                        exchange.responseBody.use { it.write(video, 100, 100) }
                    } else {
                        exchange.sendResponseHeaders(200, video.size.toLong())
                        exchange.responseBody.use { it.write(video) }
                    }
                }
                else -> {
                    exchange.sendResponseHeaders(404, -1)
                    exchange.close()
                }
            }
        }
        upstream.start()
        relay = CastRelay(lanAddress = { "127.0.0.1" })
    }

    @After
    fun tearDown() {
        relay.shutdown()
        upstream.stop(0)
    }

    private val base get() = "http://127.0.0.1:${upstream.address.port}"

    private fun get(url: String, range: String? = null) = client.newCall(
        Request.Builder().url(url).apply { range?.let { header("Range", it) } }.build(),
    ).execute()

    @Test
    fun relaysWithTheSourceHeadersAndCors() {
        val url = relay.relayUrl("$base/video.mp4", mapOf("Referer" to "https://site.example/", "Accept-Encoding" to "br"), CastMediaSupport.MP4)
        assertNotNull(url)
        url!!
        assertTrue(url.endsWith("/video.mp4"))
        get(url).use { response ->
            assertEquals(200, response.code)
            assertEquals("*", response.header("Access-Control-Allow-Origin"))
            assertEquals(video.toList(), response.body!!.bytes().toList())
        }
        assertEquals("https://site.example/", seenHeaders.last()["referer"])
        assertFalse(seenHeaders.last()["accept-encoding"] == "br")
    }

    @Test
    fun passesRangesOnForSeeking() {
        val url = relay.relayUrl("$base/video.mp4", emptyMap(), CastMediaSupport.MP4)!!
        get(url, "bytes=100-199").use { response ->
            assertEquals(206, response.code)
            assertEquals("bytes 100-199/1000", response.header("Content-Range"))
            assertEquals(video.copyOfRange(100, 200).toList(), response.body!!.bytes().toList())
        }
    }

    @Test
    fun rewritesPlaylistsSoSegmentsComeThroughTheRelay() {
        val url = relay.relayUrl("$base/live/index.m3u8", mapOf("Cookie" to "a=b"), CastMediaSupport.HLS)!!
        val prefix = url.substringBeforeLast('/').substringBeforeLast('/')
        val playlist = get(url).use { it.body!!.string() }.lines()
        assertTrue(playlist.first() == "#EXTM3U")
        val key = playlist[1].substringAfter("URI=\"").substringBefore('"')
        assertTrue(key.startsWith(prefix))
        val segments = playlist.filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(2, segments.size)
        assertTrue(segments.all { it.startsWith(prefix) })
        assertTrue(segments[0].endsWith("/seg1.ts"))
        // The segment is fetched through the relay, with the source's headers.
        val before = seenHeaders.size
        get(segments[0]).use { assertEquals(404, it.code) }
        assertEquals("a=b", seenHeaders[before]["cookie"])
    }

    @Test
    fun refusesRequestsWithoutTheSecret() {
        val url = relay.relayUrl("$base/video.mp4", emptyMap(), CastMediaSupport.MP4)!!
        val port = url.substringAfter("127.0.0.1:").substringBefore('/')
        val encoded = url.substringAfter("$port/").substringAfter('/')
        get("http://127.0.0.1:$port/wrongsecret/$encoded").use { assertEquals(403, it.code) }
    }

    @Test
    fun servesPhoneFilesWithRanges() {
        val file = File.createTempFile("cast", ".mp4").apply { writeBytes(video); deleteOnExit() }
        val url = relay.relayUrl(file.toURI().toString(), emptyMap(), CastMediaSupport.MP4)!!
        get(url).use { response ->
            assertEquals(200, response.code)
            assertEquals("1000", response.header("Content-Length"))
            assertEquals("bytes", response.header("Accept-Ranges"))
        }
        get(url, "bytes=990-").use { response ->
            assertEquals(206, response.code)
            assertEquals("bytes 990-999/1000", response.header("Content-Range"))
            assertEquals(video.copyOfRange(990, 1000).toList(), response.body!!.bytes().toList())
        }
        get(url, "bytes=5000-").use { assertEquals(416, it.code) }
    }

    @Test
    fun stopsServingAfterShutdown() {
        val url = relay.relayUrl("$base/video.mp4", emptyMap(), CastMediaSupport.MP4)!!
        relay.shutdown()
        assertTrue(runCatching { get(url).close() }.isFailure)
    }

    @Test
    fun rangesAreParsed() {
        assertEquals(0L..999L, CastRelay.parseRange("bytes=0-", 1000))
        assertEquals(100L..199L, CastRelay.parseRange("bytes=100-199", 1000))
        assertEquals(900L..999L, CastRelay.parseRange("bytes=-100", 1000))
        assertEquals(500L..999L, CastRelay.parseRange("bytes=500-5000", 1000))
        assertEquals(null, CastRelay.parseRange("bytes=1000-", 1000))
        assertEquals(null, CastRelay.parseRange("bytes=20-10", 1000))
    }

    @Test
    fun playlistRewriteLeavesNonWebKeysAlone() {
        val text = "#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://key\"\n#EXT-X-MAP:URI=\"init.mp4\"\na/b.ts\n"
        val out = HlsPlaylistRewriter.rewrite(text, "http://h/x/index.m3u8") { "R[$it]" }
        assertTrue("URI=\"skd://key\"" in out)
        assertTrue("URI=\"R[http://h/x/init.mp4]\"" in out)
        assertTrue("R[http://h/x/a/b.ts]" in out)
    }

    @Test fun captionsDoNotExposeTheSourceOrInheritVideoCredentials() {
        relay.relayUrl("$base/video.mp4", mapOf("Authorization" to "test-only"), CastMediaSupport.MP4)
        val url = checkNotNull(relay.captionUrl("$base/captions.srt?private=test-only"))
        assertFalse(url.contains("private"))
        get(url).use {
            assertEquals(200, it.code)
            assertEquals("*", it.header("Access-Control-Allow-Origin"))
            assertTrue(it.header("Content-Type").orEmpty().startsWith("text/vtt"))
            assertTrue(it.body!!.string().contains("Hello"))
        }
        assertFalse("authorization" in seenHeaders.single())
        relay.stopVod()
        get(url).use { assertEquals(404, it.code) }
    }

    @Test fun slowProbesCanUsePlayerMetadataOnlyForMultiTrackMovies() {
        val media = CastMedia(
            "$base/video.mp4", "Title", videoHint = CastVideoHint(120000, 1080, 24f, 0, false),
            tracks = CastTrackSelection(listOf(CastAudio("French", "fr"), CastAudio("English", "en")), 1),
        )
        assertTrue(CastVodProbe.fromPlayer(media)?.audioMismatch == true)
        assertTrue(CastVodProbe.fromPlayer(media.copy(isLive = true)) == null)
        assertTrue(CastVodProbe.fromPlayer(media.copy(tracks = CastTrackSelection())) == null)
        assertTrue(CastVodProbe.fromPlayer(media.copy(mimeOverride = CastMediaSupport.HLS)) == null)
    }
}
