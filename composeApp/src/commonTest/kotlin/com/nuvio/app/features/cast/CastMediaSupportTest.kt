package com.nuvio.app.features.cast

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CastMediaSupportTest {
    @Test
    fun webAddressesCanBeCast() {
        assertTrue(CastMediaSupport.isCastableUrl("http://provider.example:8080/live/user/pass/123.ts"))
        assertTrue(CastMediaSupport.isCastableUrl("https://cdn.example.com/movie.mp4?token=abc"))
        assertTrue(CastMediaSupport.isCastableUrl("http://192.168.1.20:32400/video.mkv"))
    }

    @Test
    fun sourcesOnThePhoneCannotBeCast() {
        assertFalse(CastMediaSupport.isCastableUrl(null))
        assertFalse(CastMediaSupport.isCastableUrl(""))
        assertFalse(CastMediaSupport.isCastableUrl("file:///storage/emulated/0/Movies/a.mp4"))
        assertFalse(CastMediaSupport.isCastableUrl("content://com.nuvio.app.provider/download/1"))
        assertFalse(CastMediaSupport.isCastableUrl("http://127.0.0.1:11470/abc/0"))
        assertFalse(CastMediaSupport.isCastableUrl("http://localhost:8090/stream.m3u8"))
        assertFalse(CastMediaSupport.isCastableUrl("http://[::1]:8080/stream"))
        assertFalse(CastMediaSupport.isCastableUrl("http://user:pw@127.0.0.1/stream"))
    }

    @Test
    fun hostIgnoresUserInfoPortAndPath() {
        assertEquals("example.com", CastMediaSupport.hostOf("http://u:p@Example.com:81/a?b=c"))
        assertEquals("::1", CastMediaSupport.hostOf("http://[::1]:8080/x"))
    }

    @Test
    fun mimeTypeFollowsTheAddress() {
        assertEquals("application/x-mpegURL", CastMediaSupport.guessMimeType("http://a/b/index.m3u8?x=1", isLive = false))
        assertEquals("application/x-mpegURL", CastMediaSupport.guessMimeType("http://a/get.php?username=u&output=hls", isLive = true))
        assertEquals("application/dash+xml", CastMediaSupport.guessMimeType("https://a/manifest.mpd", isLive = false))
        assertEquals("video/mp4", CastMediaSupport.guessMimeType("https://a/Movie.MP4", isLive = false))
        assertEquals("video/x-matroska", CastMediaSupport.guessMimeType("https://a/movie.mkv#t", isLive = false))
        assertEquals("video/mp2t", CastMediaSupport.guessMimeType("http://a/live/u/p/1.ts", isLive = true))
        assertEquals("video/mp2t", CastMediaSupport.guessMimeType("http://a/live/u/p/1", isLive = true))
        assertEquals("video/mp4", CastMediaSupport.guessMimeType("http://a/movie/u/p/1", isLive = false))
    }
}
