package com.nuvio.app.features.cast

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CastFriendlinessTest {
    @Test
    fun plainHdVersionBeatsA4kDolbyVisionRemux() {
        val hd = CastFriendliness.score("VisionQuest.S01E02.1080p.WEB-DL.DD5.1.H.264-GRP.mp4")
        val uhd = CastFriendliness.score("VisionQuest.S01E02.2160p.REMUX.DV.HDR.HEVC.TrueHD.Atmos.7.1.mkv")
        assertTrue(hd > 0, "hd scored $hd")
        assertTrue(uhd < hd, "uhd $uhd should be below hd $hd")
        assertTrue(uhd < -10)
    }

    @Test
    fun audioCodecsAreToldApart() {
        assertEquals(1, CastFriendliness.score("DD5.1"))
        assertEquals(1, CastFriendliness.score("AC-3"))
        assertEquals(-1, CastFriendliness.score("DDP5.1"))
        assertEquals(-1, CastFriendliness.score("DD+ 5.1"))
        assertEquals(-1, CastFriendliness.score("E-AC-3"))
        assertEquals(-1, CastFriendliness.score("EAC3"))
        assertEquals(-1, CastFriendliness.score("Dolby Digital Plus"))
        assertEquals(1, CastFriendliness.score("Dolby Digital"))
        assertEquals(-4, CastFriendliness.score("DTS-HD MA"))
        assertEquals(2, CastFriendliness.score("AAC2.0"))
    }

    @Test
    fun wordsInsideOtherWordsDontCount() {
        assertEquals(0, CastFriendliness.score("Addicted"))
        assertEquals(0, CastFriendliness.score("Odd Squad"))
        assertEquals(0, CastFriendliness.score(null, "", " "))
    }

    @Test
    fun heavyFilesScoreLower() {
        val hour = 3_600_000L
        val gb = 1_000_000_000L
        assertEquals(-4, CastFriendliness.bitrateScore(60 * gb, 2 * hour)) // ~67 Mbit/s remux
        assertEquals(-2, CastFriendliness.bitrateScore(20 * gb, 2 * hour)) // ~22 Mbit/s
        assertEquals(0, CastFriendliness.bitrateScore(4 * gb, hour)) // ~9 Mbit/s
        assertEquals(1, CastFriendliness.bitrateScore(2 * gb, hour)) // ~4 Mbit/s
        assertEquals(0, CastFriendliness.bitrateScore(null, hour))
        assertEquals(0, CastFriendliness.bitrateScore(2 * gb, 0L))
    }

    @Test
    fun playerCodecsScoreLikeNames() {
        val text = CastFriendliness.mediaInfoText("HEVC", "E-AC-3", listOf("DV", "HDR10"), 2160)
        assertEquals(CastFriendliness.score("HEVC EAC3 DoVi 2160p"), CastFriendliness.score(text))
        assertEquals(3 + 2 + 1, CastFriendliness.score(CastFriendliness.mediaInfoText("AVC", "AAC", emptyList(), 1080)))
    }
}
