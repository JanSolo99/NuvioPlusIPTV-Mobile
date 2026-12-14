package com.nuvio.app.features.cast

/**
 * How likely a version of a film or episode is to play on a Chromecast, judged from what its
 * name says (`2160p HDR DV x265 DDP5.1 Atmos MKV`) and, when known, the codecs the phone's player
 * found. Higher is better; 0 says nothing either way.
 *
 * Chromecast and Google TV play H.264 with AAC or Dolby Digital in MP4 or WebM everywhere; HEVC,
 * HDR, Dolby Digital Plus and Matroska depend on the device and TV; Dolby Vision, AV1, DTS and
 * TrueHD mostly don't play at all. Very large files (4K, remuxes) also stall on a TV's Wi-Fi.
 */
object CastFriendliness {
    private class Feature(val pattern: Regex, val score: Int)

    private fun feature(pattern: String, score: Int) = Feature(Regex(pattern, RegexOption.IGNORE_CASE), score)

    // Each counts once, however often it's named. Word edges are "not a letter or digit", so
    // `x264` matches in `Show.S01E02.1080p.WEB.x264-GROUP` but `dd` does not in `ddp`.
    private const val START = "(?<![a-z0-9])"
    private const val END = "(?![a-z0-9])"

    private val features = listOf(
        // Video
        feature("$START(x264|h\\.?264|avc)$END", 3),
        feature("$START(x265|h\\.?265|hevc)$END", -2),
        feature("${START}av1$END", -4),
        feature("$START(dv|dovi|dolby[ .]?vision)$END", -4),
        feature("${START}hdr(10)?\\+?$END", -1),
        feature("${START}10[ .-]?bit$END", -1),
        // Audio
        feature("${START}aac", 2),
        feature("$START(?<!e-)(ac-?3|dd(?=[0-9 .]|$)|dolby[ .]digital(?![ .]?plus))", 1),
        feature("$START(ddp|dd\\+|e-?ac-?3|dolby[ .]digital[ .]?plus)", -1),
        feature("${START}atmos$END", -1),
        feature("${START}dts", -4),
        feature("${START}true-?hd", -5),
        feature("${START}flac", -1),
        // Container and size
        feature("${START}mp4$END", 2),
        feature("$START(mkv|matroska)$END", -1),
        feature("${START}avi$END", -3),
        feature("${START}remux$END", -3),
        feature("$START(2160p|4k|uhd)$END", -2),
        feature("$START(1080p|720p)$END", 1),
        feature("${START}web[ .-]?(dl|rip)$END", 1),
    )

    /** The score of a version named by [texts] (its name, description, file name…). */
    fun score(vararg texts: String?): Int {
        val text = texts.filterNotNull().joinToString(" ")
        if (text.isBlank()) return 0
        return features.sumOf { if (it.pattern.containsMatchIn(text)) it.score else 0 }
    }

    /**
     * How heavy a file is for a TV's Wi-Fi, from its size over the running time: a stream above
     * about 18 Mbit/s (remux territory) often can't keep up; one under 6 Mbit/s nearly always can.
     * 0 when either is unknown.
     */
    fun bitrateScore(sizeBytes: Long?, durationMs: Long?): Int {
        if (sizeBytes == null || sizeBytes <= 0L || durationMs == null || durationMs < 60_000L) return 0
        val mbps = sizeBytes * 8.0 / (durationMs / 1000.0) / 1_000_000.0
        return when {
            mbps > 30 -> -4
            mbps > 18 -> -2
            mbps > 10 -> -1
            mbps <= 6 -> 1
            else -> 0
        }
    }

    /**
     * The words the phone's player gives for what it is playing, to [score] along with the name:
     * video and audio codec, Dolby Vision and the picture height.
     */
    fun mediaInfoText(videoCodec: String?, audioCodec: String?, hdr: List<String>, height: Int?): String = buildList {
        videoCodec?.let { add(it) }
        audioCodec?.let { add(it.replace("E-AC-3", "EAC3").replace("AC-3", "AC3")) }
        if (hdr.any { it.equals("DV", ignoreCase = true) }) add("DoVi")
        when {
            height == null -> Unit
            height > 1200 -> add("2160p")
            height >= 700 -> add("1080p")
        }
    }.joinToString(" ")
}
