package com.nuvio.app.features.cast

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CastMediaSupportTest {
    @Test
    fun webAndPhoneSourcesCanBeCast() {
        assertTrue(CastMediaSupport.isCastableUrl("http://provider.example:8080/live/user/pass/123.ts"))
        assertTrue(CastMediaSupport.isCastableUrl("https://cdn.example.com/movie.mp4?token=abc"))
        assertTrue(CastMediaSupport.isCastableUrl("http://127.0.0.1:11470/abc/0"))
        assertTrue(CastMediaSupport.isCastableUrl("file:///storage/emulated/0/Movies/a.mp4"))
        assertTrue(CastMediaSupport.isCastableUrl("content://com.android.externalstorage.documents/document/1"))
    }

    @Test
    fun otherSchemesCannotBeCast() {
        assertFalse(CastMediaSupport.isCastableUrl(null))
        assertFalse(CastMediaSupport.isCastableUrl(""))
        assertFalse(CastMediaSupport.isCastableUrl("magnet:?xt=urn:btih:abc"))
        assertFalse(CastMediaSupport.isCastableUrl("rtsp://camera/stream"))
        assertFalse(CastMediaSupport.isCastableUrl("http:///nohost"))
    }

    @Test
    fun phoneSourcesAreRecognised() {
        assertTrue(CastMediaSupport.isOnPhone("http://127.0.0.1:11470/abc/0"))
        assertTrue(CastMediaSupport.isOnPhone("http://localhost:8090/stream.m3u8"))
        assertTrue(CastMediaSupport.isOnPhone("http://[::1]:8080/stream"))
        assertTrue(CastMediaSupport.isOnPhone("file:///sdcard/a.mkv"))
        assertTrue(CastMediaSupport.isOnPhone("content://x/y"))
        assertFalse(CastMediaSupport.isOnPhone("http://192.168.1.20:32400/video.mkv"))
        assertFalse(CastMediaSupport.isOnPhone("https://cdn.example.com/a.mp4"))
    }

    @Test
    fun hostIgnoresUserInfoPortAndPath() {
        assertEquals("example.com", CastMediaSupport.hostOf("http://u:p@Example.com:81/a?b=c"))
        assertEquals("::1", CastMediaSupport.hostOf("http://[::1]:8080/x"))
    }

    @Test
    fun onlyUnusualHeadersNeedTheRelay() {
        assertFalse(CastMediaSupport.needsHeaders(emptyMap()))
        assertFalse(CastMediaSupport.needsHeaders(mapOf("User-Agent" to "VLC/3.0", "Accept" to "*/*")))
        assertFalse(CastMediaSupport.needsHeaders(mapOf("Referer" to "")))
        assertTrue(CastMediaSupport.needsHeaders(mapOf("Referer" to "https://site.example/")))
        assertTrue(CastMediaSupport.needsHeaders(mapOf("Authorization" to "Bearer x")))
    }

    @Test
    fun mimeTypeFollowsTheAddress() {
        assertEquals(CastMediaSupport.HLS, CastMediaSupport.guessMimeType("http://a/b/index.m3u8?x=1", isLive = false))
        assertEquals(CastMediaSupport.HLS, CastMediaSupport.guessMimeType("http://a/get.php?username=u&output=hls", isLive = true))
        assertEquals(CastMediaSupport.DASH, CastMediaSupport.guessMimeType("https://a/manifest.mpd", isLive = false))
        assertEquals(CastMediaSupport.MP4, CastMediaSupport.guessMimeType("https://a/Movie.MP4", isLive = false))
        assertEquals(CastMediaSupport.MKV, CastMediaSupport.guessMimeType("https://a/movie.mkv#t", isLive = false))
        assertEquals(CastMediaSupport.MPEG_TS, CastMediaSupport.guessMimeType("http://a/live/u/p/1.ts", isLive = true))
        assertEquals(CastMediaSupport.MPEG_TS, CastMediaSupport.guessMimeType("http://a/live/u/p/1", isLive = true))
        assertEquals(CastMediaSupport.MP4, CastMediaSupport.guessMimeType("http://a/movie/u/p/1", isLive = false))
        // A dot in the host is not an extension.
        assertFalse(CastMediaSupport.hasKnownType("http://cdn.example.mkv"))
        assertTrue(CastMediaSupport.hasKnownType("http://a/x.m3u8"))
    }

    @Test
    fun serverContentTypesAreRead() {
        assertEquals(CastMediaSupport.HLS, CastMediaSupport.mimeFromContentType("application/vnd.apple.mpegurl; charset=utf-8"))
        assertEquals(CastMediaSupport.HLS, CastMediaSupport.mimeFromContentType("audio/x-mpegurl"))
        assertEquals(CastMediaSupport.DASH, CastMediaSupport.mimeFromContentType("application/dash+xml"))
        assertEquals(CastMediaSupport.MKV, CastMediaSupport.mimeFromContentType("video/x-matroska"))
        assertEquals(CastMediaSupport.MPEG_TS, CastMediaSupport.mimeFromContentType("video/MP2T"))
        assertEquals(CastMediaSupport.MP4, CastMediaSupport.mimeFromContentType("video/mp4"))
        assertNull(CastMediaSupport.mimeFromContentType("application/octet-stream"))
        assertNull(CastMediaSupport.mimeFromContentType(null))
    }

    @Test
    fun xtreamLiveChannelsHaveAnHlsForm() {
        assertEquals("http://h:8080/live/u/p/123.m3u8", CastMediaSupport.xtreamHlsVariant("http://h:8080/live/u/p/123.ts"))
        assertEquals("http://h:8080/live/u/p/123.m3u8", CastMediaSupport.xtreamHlsVariant("http://h:8080/u/p/123"))
        assertEquals("http://h/live/u/p/9.m3u8?t=1", CastMediaSupport.xtreamHlsVariant("http://h/live/u/p/9.ts?t=1"))
        assertNull(CastMediaSupport.xtreamHlsVariant("http://h/movie/u/p/9.mkv"))
        assertNull(CastMediaSupport.xtreamHlsVariant("http://h/live/u/p/abc.ts"))
        assertNull(CastMediaSupport.xtreamHlsVariant("http://h/live/u/p/9.m3u8"))
        assertNull(CastMediaSupport.xtreamHlsVariant("http://h/a/b/c/d/9.ts"))
    }

    @Test
    fun chromecastTriesHlsFirstForLiveTs() {
        val media = CastMedia(url = "http://h/live/u/p/7.ts", title = "Ch", isLive = true)
        val attempts = CastMediaSupport.attempts(media, CastProtocol.GoogleCast)
        assertEquals(listOf("http://h/live/u/p/7.m3u8", "http://h/live/u/p/7.ts"), attempts.map { it.url })
        assertEquals(CastMediaSupport.HLS, attempts.first().mimeType)
        // DLNA TVs play TS themselves, so it goes first there.
        assertEquals("http://h/live/u/p/7.ts", CastMediaSupport.attempts(media, CastProtocol.Dlna).first().url)
    }

    @Test
    fun chromecastRetriesMkvAsMp4AndUnknownAsHls() {
        val mkv = CastMediaSupport.attempts(CastMedia(url = "http://h/a.mkv", title = "A"), CastProtocol.GoogleCast)
        assertEquals(listOf(CastMediaSupport.MKV, CastMediaSupport.MP4), mkv.map { it.mimeType })
        val unknown = CastMediaSupport.attempts(CastMedia(url = "http://h/play/abc", title = "A"), CastProtocol.GoogleCast)
        assertEquals(listOf(CastMediaSupport.MP4, CastMediaSupport.HLS), unknown.map { it.mimeType })
        val known = CastMediaSupport.attempts(CastMedia(url = "http://h/a.mp4", title = "A"), CastProtocol.GoogleCast)
        assertEquals(1, known.size)
    }
}
