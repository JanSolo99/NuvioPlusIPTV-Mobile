package com.nuvio.app.features.cast

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CastTracksTest {
    private fun selection(index: Int, vararg languages: String?) = CastTrackSelection(
        audio = languages.mapIndexed { i, lang -> CastAudio("Track $i", lang) },
        audioIndex = index,
    )

    @Test
    fun matchesTheChosenLanguageWhenTheSourceOrdersTracksDifferently() {
        // The phone saw English second; the file the converter reads lists it first.
        assertEquals(0, selection(1, "ita", "eng").matchAudio(listOf("en", "it")))
    }

    @Test
    fun keepsTheSameOrdinalAmongSeveralTracksOfOneLanguage() {
        // Main mix and commentary, both English: language alone can't tell them apart.
        assertEquals(1, selection(1, "eng", "eng").matchAudio(listOf("eng", "eng")))
    }

    @Test
    fun fallsBackToTheOrdinalWithoutLanguages() {
        assertEquals(1, selection(1, null, "und").matchAudio(listOf(null, null)))
        assertEquals(-1, selection(3, null, null, null, null).matchAudio(listOf(null, null)))
    }

    @Test
    fun noChoiceMeansNoMatch() {
        assertEquals(-1, CastTrackSelection().matchAudio(listOf("eng")))
        assertEquals(false, CastTrackSelection().forceAudio)
        assertTrue(selection(0, "eng", "jpn").forceAudio)
    }

    @Test
    fun captionSwitchKeepsAudioAndVideoTracks() {
        val captions = listOf(CastCaption(1000, "English", "en"), CastCaption(1001, "Español", "es"))
        // Receiver tracks 1 and 2 are video and audio; 1000 is the caption shown now.
        assertContentEquals(longArrayOf(1, 2, 1001), captionTrackIds(longArrayOf(1, 2, 1000), captions, 1001))
        assertContentEquals(longArrayOf(1, 2), captionTrackIds(longArrayOf(1, 2, 1000), captions, null))
        // An ID that isn't a caption is never turned on.
        assertContentEquals(longArrayOf(1, 2), captionTrackIds(longArrayOf(1, 2), captions, 7))
    }

    @Test
    fun convertsSrtToEscapedWebVtt() {
        val srt = "1\n00:00:01,500 --> 00:00:03,000\nFish & <chips>\n\n2\n00:01:02,000 --> 00:01:04,250\nSecond\n"
        val vtt = castWebVtt(srt, "https://example.com/subs.srt")?.decodeToString()
        checkNotNull(vtt)
        assertTrue(vtt.startsWith("WEBVTT\n\n"))
        assertTrue("00:00:01.500 --> 00:00:03.000" in vtt)
        assertTrue("00:01:02.000 --> 00:01:04.250" in vtt)
        assertTrue("Fish &amp;" in vtt)
    }

    @Test
    fun rejectsSubtitlesWithoutCues() {
        assertNull(castWebVtt("not a subtitle file", "https://example.com/x.srt"))
    }

    @Test fun switchAudioRestoresTheRightKindOfCaption() {
        val tracks = selection(0, "spa", "eng").copy(
            subtitles = listOf(CastSubtitle("English", "en", "unused")),
        )
        val available = listOf(CastCaption(4, "French", "fr"))
        val embedded = tracks.switchAudio(1, 4, available)
        assertEquals("fr", embedded.captionLanguage)
        assertEquals(-1, embedded.subtitleIndex)
        assertTrue(embedded.explicitAudio)
        val added = embedded.switchAudio(0, SIDELOADED_CAPTION_BASE, available)
        assertEquals(0, added.subtitleIndex)
        assertNull(added.captionLanguage)
        assertEquals(-1, added.switchAudio(1, null, available).subtitleIndex)
    }

    @Test fun pinningAnotherDubRequiresASeekableOutput() {
        val source = CastTracks("video/avc", "audio/mp4a-latm", 2, 1080, 0, false)
        assertNull(source.conversionForAudio(pinTrack = false, canCopy = true))
        assertEquals(CastConversion.Remux, source.conversionForAudio(pinTrack = true, canCopy = true))
        assertEquals(CastConversion.Video, source.conversionForAudio(pinTrack = true, canCopy = false))
        assertEquals(CastConversion.Audio, source.copy(channels = 6).conversionForAudio(true, true))
    }
}
