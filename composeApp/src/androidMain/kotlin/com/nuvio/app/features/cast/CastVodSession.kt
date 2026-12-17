package com.nuvio.app.features.cast

import android.content.Context
import android.media.MediaCodecInfo
import android.media.metrics.LogSessionId
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.media3.common.*
import androidx.media3.common.util.Clock
import androidx.media3.decoder.ffmpeg.CastAudioDecoder
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.muxer.Muxer
import androidx.media3.transformer.*
import co.touchlab.kermit.Logger
import com.google.common.collect.ImmutableList

/** One active export, short lookahead and bounded memory. A distant seek starts a new
 * clipped export. No encoding is done while the receiver is idle beyond this batch. */
internal class CastVodSession(
    private val context: Context,
    private val media: CastMedia,
    private val probe: CastVodProbe,
    val mode: CastConversion,
    private val onFailure: () -> Unit,
) {
    private val log = Logger.withTag("CastRelay")
    private val video = mode == CastConversion.Video
    private val line = if (video) CastTimeline.build(probe.durationUs) else checkNotNull(probe.copyTimeline)
    private val playlist by lazy { line.playlist().toByteArray() }
    private val audioPlaylist by lazy { line.playlist("a").toByteArray() }
    private val worker = HandlerThread("CastVod").apply { start() }
    private val handler = Handler(worker.looper)
    private val lock = Object()
    private var stopped = false
    private var init: ByteArray? = null
    private var audioInit: ByteArray? = null
    private class Parts(val video: ByteArray, val audio: ByteArray?) {
        val size = video.size + (audio?.size ?: 0)
    }
    private val cache = linkedMapOf<Int, Parts>()
    private var batch = IntRange.EMPTY
    private var transformer: Transformer? = null
    private val initial = line.edges.indexOfLast { it <= media.startPositionMs * 1000 }.coerceIn(0, line.count - 1)

    fun start() = synchronized(lock) { request((initial - 1).coerceAtLeast(0)) }

    fun close() {
        synchronized(lock) {
            stopped = true
            cache.clear()
            lock.notifyAll()
        }
        handler.post {
            runCatching { transformer?.cancel() }
            worker.quitSafely()
        }
    }

    // Separate renditions let the receiver append each track to its own source buffer.
    private fun master(): ByteArray? {
        val header = await(null) ?: return null
        val avc = header.toString(Charsets.ISO_8859_1).indexOf("avcC")
        val codecs = if (avc >= 0 && avc + 8 <= header.size) {
            val profile = header.copyOfRange(avc + 5, avc + 8).joinToString("") { "%02x".format(it) }
            val audio = if (audioInit != null) ",mp4a.40.2" else ""
            ",CODECS=\"avc1.$profile$audio\""
        } else ""
        val bandwidth = if (video) 2_500_000L else probe.tracks.bitrate.coerceAtLeast(1_000_000)
        return buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:7")
            val group = if (audioInit != null) {
                appendLine("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"Stereo\",DEFAULT=YES,AUTOSELECT=YES,URI=\"audio.m3u8\"")
                ",AUDIO=\"audio\""
            } else ""
            appendLine("#EXT-X-STREAM-INF:BANDWIDTH=$bandwidth$codecs$group")
            appendLine("index.m3u8")
        }.toByteArray()
    }

    fun open(name: String): LocalSource? {
        val bytes = when (name) {
            "master.m3u8" -> master()
            "index.m3u8" -> playlist
            "audio.m3u8" -> audioPlaylist
            "ainit.mp4" -> await(null, true)
            "init.mp4" -> await(null)
            else -> {
                if (!name.endsWith(".m4s")) return null
                val i = name.removePrefix("a").removeSuffix(".m4s").toIntOrNull() ?: return null
                if (i !in 0 until line.count) return null
                await(i, name.startsWith("a"))
            }
        } ?: return null
        val mime = when {
            name.endsWith(".m3u8") -> CastMediaSupport.HLS
            name.startsWith("a") -> "audio/mp4"
            else -> "video/mp4"
        }
        return LocalSource(bytes.size.toLong(), mime) {
            bytes.inputStream(it.toInt(), bytes.size - it.toInt())
        }
    }

    private fun await(i: Int?, audio: Boolean = false): ByteArray? = synchronized(lock) {
        val deadline = SystemClock.elapsedRealtime() + 12_000
        if (!stopped && i != null && i !in cache && i !in batch) request(i)
        fun part(): ByteArray? = when {
            i == null -> if (audio) audioInit else init
            audio -> cache[i]?.audio
            else -> cache[i]?.video
        }
        var result = part()
        while (result == null && !stopped && (i == null || i in batch)) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            lock.wait(remaining)
            result = part()
        }
        result
    }

    private fun request(first: Int) {
        val range = first until minOf(first + 6, line.count)
        batch = range
        handler.post {
            if (!current(range)) return@post
            try {
                transformer?.cancel()
                export(range)
            } catch (e: Exception) {
                failed(range, e)
            }
        }
    }

    private fun current(range: IntRange) = synchronized(lock) { !stopped && batch === range }

    private fun failed(range: IntRange, e: Exception) {
        if (!current(range)) return
        log.w { "VOD $mode failed: ${e.javaClass.simpleName} / ${e.cause?.javaClass?.simpleName}" }
        onFailure()
    }

    private fun export(range: IntRange) {
        val start = SystemClock.elapsedRealtime()
        val end = range.last + 1
        val clip = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionUs(line.edges[range.first]).setEndPositionUs(line.edges[end])
            .setStartsAtKeyFrame(!video).build()
        val item = MediaItem.Builder().setUri(media.url).setClippingConfiguration(clip).build()
        val edit = EditedMediaItem.Builder(item)
        // On the E16V the 1080p VBR encoder overshot its target and the TV kept buffering.
        // Cap only the video re-encode path. A remux preserves the source resolution.
        if (video && probe.tracks.height > 720) {
            edit.setEffects(Effects(emptyList(), listOf(Presentation.createForHeight(720))))
        }
        val composition = Composition.Builder(EditedMediaItemSequence.Builder(edit.build()).build())
            .apply {
                if (video && probe.tracks.hdrOrTenBit) setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            }.build()
        val platform = DefaultDecoderFactory.Builder(context).setEnableDecoderFallback(true).build()
        val decoder = object : Codec.DecoderFactory by platform {
            override fun createForAudioDecoding(format: Format, logSessionId: LogSessionId?): Codec {
                if (FfmpegLibrary.isAvailable() && format.sampleMimeType?.let(FfmpegLibrary::supportsFormat) == true) {
                    return CastAudioDecoder(format)
                }
                return platform.createForAudioDecoding(format, logSessionId)
            }
        }
        val loaders = ExoPlayerAssetLoader.Factory(
            context, decoder, Clock.DEFAULT, DefaultMediaSourceFactory(CastVodProbe.source(context, media, false)),
            { CastAudioSelector(it, media.tracks) }, null,
        )
        val encoder = DefaultEncoderFactory.Builder(context)
            .setVideoEncoderSelector { mime ->
                ImmutableList.copyOf(EncoderSelector.DEFAULT.selectEncoderInfos(mime).filter {
                    EncoderUtil.isHardwareAccelerated(it, mime)
                })
            }
            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder()
                .setEncodingProfileLevel(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
                .setBitrate(1_600_000).setiFrameIntervalSeconds(2f).setMaxBFrames(0).build()).build()
        val codecs = object : Codec.EncoderFactory by encoder {
            override fun createForVideoEncoding(format: Format, logSessionId: LogSessionId?): Codec =
                encoder.createForVideoEncoding(format.buildUpon().setFrameRate(probe.fps.toFloat()).build(), logSessionId)

            override fun videoNeedsEncoding() = video
            override fun audioNeedsEncoding() = probe.tracks.channels !in 1..2 || probe.tracks.video == "unknown"
        }
        val muxers = object : Muxer.Factory by InAppFragmentedMp4Muxer.Factory() {
            override fun create(path: String): Muxer = CastFragmentMuxer(line, range.first, end) { i, picture, sound ->
                synchronized(lock) {
                    if (current(range)) {
                        if (init == null) {
                            init = picture.init
                            audioInit = sound?.init
                        }
                        cache[i] = Parts(picture.bytes, sound?.bytes)
                        while (cache.size > 10 || cache.values.sumOf { it.size } > 40 * 1024 * 1024) {
                            cache.remove(cache.keys.first())
                        }
                        lock.notifyAll()
                        if (i == range.first || i == range.last) {
                            log.i { "VOD $mode segment=$i bytes=${picture.bytes.size} batchMs=${SystemClock.elapsedRealtime() - start}" }
                        }
                    }
                }
            }
        }
        val export = Transformer.Builder(context).setLooper(worker.looper)
            .setAssetLoaderFactory(loaders).setEncoderFactory(codecs).setMuxerFactory(muxers)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .apply { if (video) setVideoMimeType(MimeTypes.VIDEO_H264) }
            .addListener(object : Transformer.Listener {
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    failed(range, exportException)
                }
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    synchronized(lock) {
                        if (current(range)) {
                            batch = IntRange.EMPTY
                            lock.notifyAll()
                        }
                    }
                }
            }).build()
        transformer = export
        export.start(composition, "cast-memory")
    }
}
