package com.nuvio.app.features.cast

import kotlin.test.*

class CastVodTest {
    private val avc = CastTracks("video/avc", "audio/mp4a-latm", 2, 1080, 5_000_000, false)

    @Test fun playerHintsNeedKnownDurationAndFrameRate() {
        val hint = CastVideoHint(90000, 1080, 23.976f, 0, true)
        assertTrue(hint.needsVideoConversion())
        assertFalse(hint.copy(fps = 0f).needsVideoConversion())
        assertFalse(hint.copy(durationMs = -1L).needsVideoConversion())
        assertFalse(hint.copy(hdrOrTenBit = false).needsVideoConversion())
    }

    @Test fun conversionCostFollowsTracks() {
        assertNull(avc.preferred())
        assertNull(avc.copy(audio = null, channels = 0).preferred())
        assertEquals(CastConversion.Audio, avc.copy(channels = 6).preferred())
        assertEquals(CastConversion.Audio, avc.copy(audio = "audio/vnd.dts").preferred())
        val hevc = avc.copy(video = "video/hevc")
        assertEquals(CastConversion.Remux, hevc.preferred())
        assertEquals(CastConversion.Video, hevc.copy(hdrOrTenBit = true, channels = 6).preferred())
        assertEquals(CastConversion.Video, avc.copy(bitrate = 30_000_000).preferred())
        assertEquals(CastConversion.Video, avc.copy(video = "video/dolby-vision", height = 2160).preferred())
    }

    @Test fun copyUsesCuesAndPreservesFractionalTail() {
        val cues = listOf(0L, 1_000_000, 3_100_000, 6_200_000)
        val line = CastTimeline.build(7_501_234) { t -> cues.firstOrNull { it >= t } ?: cues.last() }
        assertEquals(listOf(0L, 3_100_000, 6_200_000, 7_501_234), line.edges)
        val playlist = line.playlist()
        assertContains(line.playlist("a"), "ainit.mp4")
        assertContains(line.playlist("a"), "a2.m4s")
        assertContains(playlist, "#EXT-X-TARGETDURATION:4")
        assertContains(playlist, "#EXT-X-MAP:URI=\"init.mp4\"")
        assertContains(playlist, "#EXTINF:1.301234,\n2.m4s\n#EXT-X-ENDLIST")
        assertEquals(3, playlist.lines().count { it.endsWith(".m4s") })
    }

    @Test fun transcodeGridAndNonAdvancingCuesAreBounded() {
        assertEquals(listOf(0L, 2_000_000, 4_000_000, 6_001_000), CastTimeline.build(6_001_000).edges)
        assertEquals(1, CastTimeline.build(99_000_000) { 0L }.count)
        assertFailsWith<IllegalArgumentException> { CastTimeline.build(-1L) }
    }
}
