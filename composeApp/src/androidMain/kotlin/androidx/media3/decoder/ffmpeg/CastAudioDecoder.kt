package androidx.media3.decoder.ffmpeg

import android.media.MediaCodec
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import androidx.media3.transformer.Codec
import java.nio.ByteBuffer

/** Bridge the app's package-private FFmpeg decoder into Transformer for DTS, TrueHD and AC-3.
 * The bundled decoder accepts an output layout and downmixes before Android's AAC encoder. */
internal class CastAudioDecoder(private val source: Format) : Codec {
    private val decoder = FfmpegAudioDecoder(
        source, 6, 6, maxOf(source.maxInputSize, 256 * 1024),
        if (source.channelCount > 2) 2 else 0, if (source.channelCount > 2) "stereo" else null,
        C.ENCODING_PCM_16BIT,
    )
    private var input: DecoderInputBuffer? = null
    private var output: SimpleDecoderOutputBuffer? = null
    private var ended = false

    override fun getName() = decoder.name
    override fun getConfigurationFormat() = source
    override fun getInputFormat() = source
    override fun getInputSurface(): Surface = error("Audio has no surface")
    override fun signalEndOfInputStream() = error("Audio uses a flagged input buffer")

    override fun maybeDequeueInputBuffer(inputBuffer: DecoderInputBuffer): Boolean {
        val next = input ?: decoder.dequeueInputBuffer() ?: return false
        input = next
        inputBuffer.data = next.data
        return true
    }

    override fun queueInputBuffer(inputBuffer: DecoderInputBuffer) {
        val next = checkNotNull(input)
        next.data = inputBuffer.data
        next.timeUs = inputBuffer.timeUs
        next.setFlags(if (inputBuffer.isEndOfStream) C.BUFFER_FLAG_END_OF_STREAM else 0)
        decoder.queueInputBuffer(next)
        inputBuffer.data = null
        input = null
    }

    private fun poll(): SimpleDecoderOutputBuffer? {
        if (ended) return null
        output?.let { return it }
        val next = decoder.dequeueOutputBuffer() ?: return null
        if (next.isEndOfStream) {
            next.release()
            ended = true
            return null
        }
        output = next
        return next
    }

    override fun getOutputFormat(): Format? = poll()?.let {
        Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(decoder.sampleRate)
            .setChannelCount(decoder.channelCount).setPcmEncoding(decoder.encoding).build()
    }

    override fun getOutputBuffer(): ByteBuffer? = poll()?.data
    override fun getOutputBufferInfo() = poll()?.let {
        MediaCodec.BufferInfo().apply { set(0, it.data?.limit() ?: 0, it.timeUs, 0) }
    }
    override fun releaseOutputBuffer(render: Boolean) {
        output?.release()
        output = null
    }
    override fun releaseOutputBuffer(renderPresentationTimeUs: Long) = releaseOutputBuffer(false)
    override fun isEnded() = ended
    override fun release() = decoder.release()
}
