package com.nuvio.app.features.cast

enum class CastConversion { Remux, Audio, Video }

/** A long, high-bitrate movie can have a large remote cue table. For a required re-encode
 * the encoder creates fresh keyframes, so we can skip that extra network round trip. */
data class CastVideoHint(
    val durationMs: Long,
    val height: Int,
    val fps: Float,
    val bitrate: Long,
    val hdrOrTenBit: Boolean,
) {
    internal fun needsVideoConversion() = durationMs in 1..86_400_000L && fps in 1f..120f &&
        needsAvc(height, bitrate, hdrOrTenBit)
}

private fun needsAvc(height: Int, bitrate: Long, hdrOrTenBit: Boolean) =
    hdrOrTenBit || height > 1080 || bitrate >= 25_000_000

internal data class CastTracks(
    val video: String,
    val audio: String?,
    val channels: Int,
    val height: Int,
    val bitrate: Long,
    val hdrOrTenBit: Boolean,
) {
    /** An unindexed file cannot safely copy arbitrary frames into independent segments. */
    fun conversionForAudio(pinTrack: Boolean, canCopy: Boolean): CastConversion? =
        preferred() ?: when {
            !pinTrack -> null
            canCopy -> CastConversion.Remux
            else -> CastConversion.Video
        }

    // Unknown HEVC receivers get one chance with 8-bit HEVC in MP4 before AVC.
    fun preferred(): CastConversion? = when {
        needsAvc(height, bitrate, hdrOrTenBit) ||
            video !in setOf("video/avc", "video/hevc") -> CastConversion.Video
        audio != null && (audio != "audio/mp4a-latm" || channels > 2) -> CastConversion.Audio
        video == "video/hevc" -> CastConversion.Remux
        else -> null
    }
}

/** Absolute times, including the exclusive end, so seeking never depends on previously served data. */
internal class CastTimeline private constructor(val edges: List<Long>) {
    val count = edges.lastIndex
    fun playlist(prefix: String = ""): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:7")
        appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
        appendLine("#EXT-X-INDEPENDENT-SEGMENTS")
        val longest = (0 until count).maxOf { edges[it + 1] - edges[it] }
        appendLine("#EXT-X-TARGETDURATION:${(longest + 999_999) / 1_000_000}")
        appendLine("#EXT-X-MEDIA-SEQUENCE:0")
        appendLine("#EXT-X-MAP:URI=\"${prefix}init.mp4\"")
        repeat(count) { i ->
            val us = edges[i + 1] - edges[i]
            appendLine("#EXTINF:${us / 1_000_000}.${(us % 1_000_000).toString().padStart(6, '0')},")
            appendLine("$prefix$i.m4s")
        }
        appendLine("#EXT-X-ENDLIST")
    }

    companion object {
        fun build(durationUs: Long, nextSync: (Long) -> Long = { it }): CastTimeline {
            require(durationUs in 1..86_400_000_000L)
            val times = mutableListOf(0L)
            while (times.last() + 2_500_000 < durationUs) {
                val next = nextSync(times.last() + 2_000_000)
                if (next <= times.last() || next >= durationUs) break
                times.add(next)
            }
            times.add(durationUs)
            return CastTimeline(times)
        }
    }
}
