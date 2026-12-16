package com.nuvio.app.features.cast

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.FragmentedMp4Muxer
import androidx.media3.muxer.Muxer
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** Media3 1.8 writes file-relative tfhd offsets and no tfdt. HLS needs moof-relative
 * offsets and an explicit decode time for each track, including after a random seek. */
internal object CastFragment {
    fun split(file: ByteArray, sequence: Int, decodeTimes: LongArray): Pair<ByteArray, ByteArray> {
        val src = ByteBuffer.wrap(file)
        fun type(at: Int) = String(file, at + 4, 4, Charsets.US_ASCII)
        fun next(at: Int): Int {
            val size = src.getInt(at)
            require(size in 8..(file.size - at))
            return at + size
        }
        require(type(0) == "ftyp" && type(next(0)) == "moov")
        val moof = next(next(0))
        val mdat = next(moof)
        require(type(moof) == "moof" && type(mdat) == "mdat" && next(mdat) == file.size)
        val init = file.copyOf(moof)
        "iso6".toByteArray().copyInto(init, 16)
        val mfhd = moof + 8
        require(type(mfhd) == "mfhd")
        val tracks = generateSequence(next(mfhd), ::next).takeWhile { it < mdat }.toList()
        // Replace the 8-byte base offset with a 20-byte version 1 tfdt.
        val growth = 12 * tracks.size
        val out = ByteBuffer.allocate(file.size - moof + growth)
        out.putInt(mdat - moof + growth).put("moof".toByteArray())
        out.putInt(16).put("mfhd".toByteArray()).putInt(0).putInt(sequence + 1)
        for (traf in tracks) {
            val tfhd = traf + 8
            val trun = next(tfhd)
            require(type(traf) == "traf" && type(tfhd) == "tfhd" && src.getInt(tfhd) == 24)
            require(type(trun) == "trun" && next(trun) == next(traf))
            val id = src.getInt(tfhd + 12)
            out.putInt(src.getInt(traf) + 12).put("traf".toByteArray())
            out.putInt(16).put("tfhd".toByteArray()).putInt(0x020000).putInt(id)
            out.putInt(20).put("tfdt".toByteArray()).putInt(0x01000000).putLong(decodeTimes[id - 1])
            out.put(file, trun, 16).putInt(src.getInt(trun + 16) + growth)
            out.put(file, trun + 20, src.getInt(trun) - 20)
        }
        out.put(file, mdat, file.size - mdat)
        check(!out.hasRemaining())
        return init to out.array()
    }
}

internal class CastSegment(val init: ByteArray, val bytes: ByteArray)

/** Rotate only at video sync frames. A single Transformer run supplies several segments. */
internal class CastFragmentMuxer(
    private val timeline: CastTimeline,
    private val first: Int,
    private val end: Int,
    private val publish: (Int, CastSegment, CastSegment?) -> Unit,
) : Muxer {
    private val formats = mutableListOf<Format>()
    private class Track(format: Format, val time: Long) {
        val samples = ByteArrayOutputStream()
        val writer = FragmentedMp4Muxer.Builder(samples).setFragmentDurationMs(60_000).build()
        val id = writer.addTrack(format)
        fun finish(index: Int): CastSegment {
            writer.close()
            val (init, data) = CastFragment.split(samples.toByteArray(), index, longArrayOf(time))
            return CastSegment(init, data)
        }
    }

    private var picture: Track? = null
    private var sound: Track? = null
    private var index = first
    private var bytes = 0

    override fun addTrack(format: Format): Int {
        formats.add(format)
        return formats.lastIndex
    }

    override fun addMetadataEntry(metadataEntry: Metadata.Entry) = Unit

    override fun writeSampleData(trackId: Int, byteBuffer: ByteBuffer, bufferInfo: BufferInfo) {
        if (bufferInfo.size == 0) return
        val video = MimeTypes.isVideo(formats[trackId].sampleMimeType)
        val time = timeline.edges[first] + bufferInfo.presentationTimeUs
        val sync = video && bufferInfo.flags and C.BUFFER_FLAG_KEY_FRAME != 0
        if (sync && index + 1 < end && time >= timeline.edges[index + 1] - 100_000 && picture != null) {
            finish()
        }
        // Track.videoUnitTimebase in Media3 1.8.
        val clock = time.coerceAtLeast(0L) * (if (video) 90_000 else 48_000) / 1_000_000
        val track = if (video) {
            picture ?: run {
                require(sync)
                Track(formats[trackId], clock).also { picture = it }
            }
        } else {
            sound ?: Track(formats[trackId], clock).also { sound = it }
        }
        bytes += bufferInfo.size
        require(bytes <= 32 * 1024 * 1024)
        track.writer.writeSampleData(track.id, byteBuffer, bufferInfo)
    }

    private fun finish() {
        val video = picture ?: return
        publish(index, video.finish(index), sound?.finish(index))
        index++
        picture = null
        sound = null
        bytes = 0
    }

    override fun close() = finish()
}
