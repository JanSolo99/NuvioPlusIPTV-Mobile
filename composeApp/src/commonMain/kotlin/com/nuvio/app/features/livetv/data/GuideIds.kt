package com.nuvio.app.features.livetv.data

/**
 * Names for a playlist's built-in guide that are the same on the TV app and the phone app, so a
 * channel matched by hand to that guide (Assign EPG) keeps its guide after syncing between them.
 * The TV names it "auto_" + the first 16 hex digits of the link's SHA-1.
 */
internal object GuideIds {
    fun builtIn(url: String): String = "auto_" + sha1Hex(url).take(16)

    /** What older phone versions called the same guide (before it matched the TV). */
    fun oldBuiltIn(url: String): String {
        var h = -3750763034362895579L
        for (ch in url) {
            h = h xor ch.code.toLong()
            h *= 1099511628211L
        }
        return "auto_" + h.toULong().toString(16).padStart(16, '0')
    }

    fun sha1Hex(s: String): String {
        val msg = s.encodeToByteArray()
        val bitLen = msg.size.toLong() * 8
        val padded = ByteArray(((msg.size + 8) / 64 + 1) * 64)
        msg.copyInto(padded)
        padded[msg.size] = 0x80.toByte()
        for (i in 0 until 8) padded[padded.size - 1 - i] = (bitLen ushr (8 * i)).toByte()
        var h0 = 0x67452301
        var h1 = 0xEFCDAB89.toInt()
        var h2 = 0x98BADCFE.toInt()
        var h3 = 0x10325476
        var h4 = 0xC3D2E1F0.toInt()
        val w = IntArray(80)
        for (block in 0 until padded.size / 64) {
            val o = block * 64
            for (i in 0 until 16) {
                w[i] = ((padded[o + 4 * i].toInt() and 0xff) shl 24) or
                    ((padded[o + 4 * i + 1].toInt() and 0xff) shl 16) or
                    ((padded[o + 4 * i + 2].toInt() and 0xff) shl 8) or
                    (padded[o + 4 * i + 3].toInt() and 0xff)
            }
            for (i in 16 until 80) w[i] = (w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16]).rotateLeft(1)
            var a = h0; var b = h1; var c = h2; var d = h3; var e = h4
            for (i in 0 until 80) {
                val (f, k) = when {
                    i < 20 -> ((b and c) or (b.inv() and d)) to 0x5A827999
                    i < 40 -> (b xor c xor d) to 0x6ED9EBA1
                    i < 60 -> ((b and c) or (b and d) or (c and d)) to 0x8F1BBCDC.toInt()
                    else -> (b xor c xor d) to 0xCA62C1D6.toInt()
                }
                val t = a.rotateLeft(5) + f + e + k + w[i]
                e = d; d = c; c = b.rotateLeft(30); b = a; a = t
            }
            h0 += a; h1 += b; h2 += c; h3 += d; h4 += e
        }
        val sb = StringBuilder(40)
        for (h in intArrayOf(h0, h1, h2, h3, h4)) sb.append(h.toUInt().toString(16).padStart(8, '0'))
        return sb.toString()
    }
}
