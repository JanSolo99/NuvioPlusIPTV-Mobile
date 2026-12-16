package com.nuvio.app.features.cast

import java.nio.ByteBuffer
import kotlin.test.*

class CastFragmentTest {
    @Test fun fragmentUsesRelativeOffsetsAndIndependentTrackClocks() {
        val file = ByteBuffer.allocate(256)
        fun box(size: Int, type: String) { file.putInt(size).put(type.toByteArray()) }
        box(20, "ftyp")
        file.put(ByteArray(12))
        box(8, "moov")
        box(128, "moof")
        box(16, "mfhd")
        file.putInt(0).putInt(1)
        for (id in 1..2) {
            box(52, "traf")
            box(24, "tfhd")
            file.putInt(1).putInt(id).putLong(28L)
            box(20, "trun")
            file.putInt(1).putInt(1).putInt(135 + id)
        }
        box(10, "mdat")
        file.put(11).put(12)
        val (init, data) = CastFragment.split(file.array().copyOf(file.position()), 4, longArrayOf(720000, 384000))
        assertEquals("iso6", String(init, 16, 4))
        val out = ByteBuffer.wrap(data)
        assertEquals(152, out.getInt(0))
        assertEquals(5, out.getInt(20))
        assertEquals(0x020000, out.getInt(40))
        assertEquals(720000L, out.getLong(60))
        assertEquals(384000L, out.getLong(124))
        assertEquals(11, data[out.getInt(84)].toInt())
        assertEquals(12, data[out.getInt(148)].toInt())
    }
}
