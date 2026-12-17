package com.nuvio.app.features.cast

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.extractor.*
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.Mp4Extractor
import co.touchlab.kermit.Logger
import java.util.concurrent.TimeUnit

internal class CastVodProbe(
    val tracks: CastTracks,
    val durationUs: Long,
    val copyTimeline: CastTimeline?,
    val fps: Int,
    /** The TV would play a different audio track than the phone's (it takes the default-flagged one). */
    val audioMismatch: Boolean = false,
) {
    companion object {
        fun source(context: Context, media: CastMedia, probing: Boolean): DefaultDataSource.Factory {
            val client = if (probing) CastSourcePlanner.probeClient().newBuilder()
                .callTimeout(1800, TimeUnit.MILLISECONDS).build() else CastRelay.defaultClient()
            val http = OkHttpDataSource.Factory(client)
                .setDefaultRequestProperties(media.headers.filterKeys { it.lowercase() !in setOf("range", "accept-encoding") })
            return DefaultDataSource.Factory(context, http)
        }

        /** Slow cue tables must not silently reset a known multi-language movie to the TV default. */
        fun fromPlayer(media: CastMedia): CastVodProbe? {
            if (media.isLive || media.mimeType !in setOf(CastMediaSupport.MKV, CastMediaSupport.MP4)) return null
            val hint = media.videoHint ?: return null
            if (!media.tracks.forceAudio || hint.durationMs !in 1..86_400_000L || hint.fps !in 1f..120f) return null
            return CastVodProbe(
                CastTracks("unknown", null, 0, hint.height, hint.bitrate, hint.hdrOrTenBit),
                hint.durationMs * 1000, null, Math.round(hint.fps), audioMismatch = true,
            )
        }

        /** Read only the track headers and cue table. Follow extractor byte seeks, never scan a movie. */
        fun read(context: Context, media: CastMedia): CastVodProbe? {
            if (media.isLive || media.mimeType !in setOf(CastMediaSupport.MKV, CastMediaSupport.MP4)) return null
            media.videoHint?.takeIf { it.needsVideoConversion() }?.let { hint ->
                return CastVodProbe(
                    CastTracks("unknown", null, 0, hint.height, hint.bitrate, hint.hdrOrTenBit),
                    hint.durationMs * 1000, null, Math.round(hint.fps),
                )
            }
            val data = source(context, media, true).createDataSource()
            val uri = Uri.parse(media.url)
            var length = -1L
            var bytes = 0
            fun open(offset: Long): DefaultExtractorInput {
                data.close()
                val remaining = data.open(DataSpec.Builder().setUri(uri).setPosition(offset).build())
                if (offset == 0L) length = remaining
                return DefaultExtractorInput({ buffer, start, size ->
                    check(bytes < 4 * 1024 * 1024)
                    data.read(buffer, start, size).also { bytes += it }
                }, offset, length)
            }
            var extractor: Extractor? = null
            try {
                var input = open(0)
                val reader = listOf(MatroskaExtractor(), Mp4Extractor()).firstOrNull {
                    input.resetPeekPosition()
                    it.sniff(input)
                } ?: return null
                extractor = reader
                input.resetPeekPosition()
                val formats = mutableMapOf<Int, Format>()
                val audioFormats = linkedMapOf<Int, Format>()
                val frameTimes = sortedSetOf<Long>()
                var map: SeekMap? = null
                reader.init(object : ExtractorOutput {
                    override fun track(id: Int, type: Int) = object : TrackOutput by DiscardingTrackOutput() {
                        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                            if (type == C.TRACK_TYPE_VIDEO) frameTimes.add(timeUs)
                        }
                        override fun format(format: Format) {
                            formats.putIfAbsent(type, format)
                            if (type == C.TRACK_TYPE_AUDIO) audioFormats[id] = format
                        }
                    }
                    override fun endTracks() = Unit
                    override fun seekMap(seekMap: SeekMap) { map = seekMap }
                })
                val seek = PositionHolder()
                var seeks = 0
                while (map == null || C.TRACK_TYPE_VIDEO !in formats ||
                    (reader is MatroskaExtractor && frameTimes.size < 12 && bytes < 2_000_000)) {
                    when (reader.read(input, seek)) {
                        Extractor.RESULT_END_OF_INPUT -> break
                        Extractor.RESULT_SEEK -> {
                            if (++seeks > 3) return null
                            input = open(seek.position)
                        }
                    }
                }
                val index = checkNotNull(map)
                val duration = index.durationUs
                if (!index.isSeekable || duration !in 1..86_400_000_000L) return null
                val video = formats.getValue(C.TRACK_TYPE_VIDEO)
                val audioIndex = media.tracks.matchAudio(audioFormats.values.map { it.language })
                val audio = audioFormats.values.elementAtOrNull(audioIndex) ?: formats[C.TRACK_TYPE_AUDIO]
                val tvAudio = audioFormats.values.indexOfFirst { it.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0 }
                    .coerceAtLeast(0)
                val audioMismatch = audioFormats.size > 1 && audioIndex >= 0 && audioIndex != tvAudio
                if (video.drmInitData != null || audio?.drmInitData != null) return null
                val color = video.colorInfo
                val tracks = CastTracks(
                    video.sampleMimeType ?: return null, audio?.sampleMimeType, audio?.channelCount ?: 0,
                    video.height, maxOf(video.bitrate.toLong(), (length * 8.0e6 / duration).toLong()),
                    color?.colorTransfer in listOf(C.COLOR_TRANSFER_ST2084, C.COLOR_TRANSFER_HLG) ||
                        (color?.lumaBitdepth ?: 0) > 8 || video.codecs?.matches(Regex("(?i)(hev1|hvc1)\\.[ABC]?2\\..*")) == true,
                )
                val timeline = CastTimeline.build(duration) { target ->
                    val points = index.getSeekPoints(target)
                    if (points.first.timeUs >= target) points.first.timeUs else points.second.timeUs
                }.takeIf { line -> line.edges.zipWithNext().all { (a, b) -> b - a <= 12_000_000 } }
                // Matroska often omits frameRate. Android computes the GOP in frames, so the
                // default 30 fps would make two-second segments last 2.5 seconds at 24 fps.
                val intervals = frameTimes.zipWithNext { a, b -> b - a }.sorted()
                val period = intervals.getOrNull(intervals.size / 2)
                val fps = when {
                    video.frameRate > 0 -> Math.round(video.frameRate)
                    period != null -> Math.round(1_000_000.0 / period).toInt()
                    else -> 30
                }.coerceIn(1, 120)
                Logger.withTag("CastPlan").i {
                    "VOD $tracks, fps=$fps, cue segments=${timeline?.count}, audio ${audioIndex + 1}/${audioFormats.size}" +
                        if (audioMismatch) " (TV default is ${tvAudio + 1})" else ""
                }
                return CastVodProbe(tracks, duration, timeline, fps, audioMismatch)
            } finally {
                extractor?.release()
                data.close()
            }
        }
    }
}
