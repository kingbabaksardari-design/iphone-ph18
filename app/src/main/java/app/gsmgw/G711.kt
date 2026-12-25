package app.gsmgw

/** G.711 µ-law (PCMU) codec — 16-bit PCM <-> 8-bit µ-law. */
object G711 {
    private val EXP = intArrayOf(0, 132, 396, 924, 1980, 4092, 8316, 16764)

    fun encode(sample: Int): Byte {
        val BIAS = 0x84; val CLIP = 32635
        var pcm = sample
        val sign = (pcm shr 8) and 0x80
        if (sign != 0) pcm = -pcm
        if (pcm > CLIP) pcm = CLIP
        pcm += BIAS
        var exponent = 7
        var mask = 0x4000
        while ((pcm and mask) == 0 && exponent > 0) { exponent--; mask = mask shr 1 }
        val mantissa = (pcm shr (exponent + 3)) and 0x0F
        return (((sign or (exponent shl 4) or mantissa).inv()) and 0xFF).toByte()
    }

    fun decode(u: Int): Short {
        val ulaw = u.inv() and 0xFF
        val sign = ulaw and 0x80
        val exponent = (ulaw shr 4) and 0x07
        val mantissa = ulaw and 0x0F
        var s = EXP[exponent] + (mantissa shl (exponent + 3))
        if (sign != 0) s = -s
        return s.toShort()
    }

    fun encodeFrame(pcm: ShortArray, n: Int, out: ByteArray) {
        for (i in 0 until n) out[i] = encode(pcm[i].toInt())
    }

    fun decodeFrame(ulaw: ByteArray, off: Int, n: Int, out: ShortArray) {
        for (i in 0 until n) out[i] = decode(ulaw[off + i].toInt() and 0xFF)
    }
}
