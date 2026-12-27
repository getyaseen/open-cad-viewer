package com.juraijlabs.opencadviewer

/**
 * Small zlib / deflate decoder (RFC 1950/1951) in plain Kotlin, so PDF streams can be read the same way on
 * Android and iPhone. Damaged data gives back what could be read.
 */
object Inflate {
    private class Huff(val counts: IntArray, val symbols: IntArray)

    private class St(val src: ByteArray, var pos: Int, val end: Int) {
        var bitBuf = 0
        var bitCnt = 0
        var out = ByteArray(maxOf(1024, (end - pos) * 4))
        var n = 0
        fun bits(need: Int): Int {
            var v = bitBuf
            while (bitCnt < need) {
                if (pos >= end) throw IllegalStateException("eof")
                v = v or ((src[pos++].toInt() and 0xFF) shl bitCnt)
                bitCnt += 8
            }
            bitBuf = v ushr need
            bitCnt -= need
            return v and ((1 shl need) - 1)
        }
        fun put(b: Int) {
            if (n == out.size) out = out.copyOf(out.size * 2)
            out[n++] = b.toByte()
        }
    }

    private fun build(lengths: IntArray, off: Int, n: Int): Huff {
        val counts = IntArray(16)
        for (i in 0 until n) counts[lengths[off + i]]++
        counts[0] = 0
        val offs = IntArray(16)
        for (i in 1 until 16) offs[i] = offs[i - 1] + counts[i - 1]
        val symbols = IntArray(n)
        for (i in 0 until n) if (lengths[off + i] != 0) symbols[offs[lengths[off + i]]++] = i
        return Huff(counts, symbols)
    }

    private fun decode(s: St, h: Huff): Int {
        var code = 0; var first = 0; var index = 0
        for (len in 1 until 16) {
            code = code or s.bits(1)
            val count = h.counts[len]
            if (code - count < first) return h.symbols[index + (code - first)]
            index += count; first += count
            first = first shl 1; code = code shl 1
        }
        throw IllegalStateException("bad code")
    }

    private val LBASE = intArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258)
    private val LEXT = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0)
    private val DBASE = intArrayOf(1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577)
    private val DEXT = intArrayOf(0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13)
    private val ORDER = intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15)

    private val fixedL: Huff by lazy {
        val l = IntArray(288)
        for (i in 0 until 144) l[i] = 8
        for (i in 144 until 256) l[i] = 9
        for (i in 256 until 280) l[i] = 7
        for (i in 280 until 288) l[i] = 8
        build(l, 0, 288)
    }
    private val fixedD: Huff by lazy { build(IntArray(30) { 5 }, 0, 30) }

    private fun codes(s: St, lc: Huff, dc: Huff) {
        while (true) {
            var sym = decode(s, lc)
            if (sym < 256) { s.put(sym); continue }
            if (sym == 256) return
            sym -= 257
            if (sym >= 29) throw IllegalStateException("bad length")
            val len = LBASE[sym] + s.bits(LEXT[sym])
            val ds = decode(s, dc)
            if (ds >= 30) throw IllegalStateException("bad distance")
            val dist = DBASE[ds] + s.bits(DEXT[ds])
            if (dist > s.n) throw IllegalStateException("distance too far")
            for (k in 0 until len) s.put(s.out[s.n - dist].toInt())
        }
    }

    private fun dynamic(s: St) {
        val nlen = s.bits(5) + 257
        val ndist = s.bits(5) + 1
        val ncode = s.bits(4) + 4
        val lengths = IntArray(320)
        for (i in 0 until ncode) lengths[ORDER[i]] = s.bits(3)
        val lencode = build(lengths, 0, 19)
        var idx = 0
        val all = IntArray(320)
        while (idx < nlen + ndist) {
            var sym = decode(s, lencode)
            if (sym < 16) { all[idx++] = sym; continue }
            var len = 0
            when (sym) {
                16 -> { if (idx == 0) throw IllegalStateException("repeat"); len = all[idx - 1]; sym = 3 + s.bits(2) }
                17 -> sym = 3 + s.bits(3)
                else -> sym = 11 + s.bits(7)
            }
            repeat(sym) { if (idx < all.size) all[idx++] = len }
        }
        codes(s, build(all, 0, nlen), build(all, nlen, ndist))
    }

    /** Raw deflate data from [off] to [end]. */
    fun raw(src: ByteArray, off: Int = 0, end: Int = src.size): ByteArray {
        val s = St(src, off, end)
        try {
            while (true) {
                val last = s.bits(1)
                when (s.bits(2)) {
                    0 -> {
                        s.bitBuf = 0; s.bitCnt = 0
                        if (s.pos + 4 > end) break
                        val len = (src[s.pos].toInt() and 0xFF) or ((src[s.pos + 1].toInt() and 0xFF) shl 8)
                        s.pos += 4
                        for (k in 0 until len) { if (s.pos >= end) break; s.put(src[s.pos++].toInt()) }
                    }
                    1 -> codes(s, fixedL, fixedD)
                    2 -> dynamic(s)
                    else -> throw IllegalStateException("bad block")
                }
                if (last == 1) break
            }
        } catch (e: IllegalStateException) {
            // damaged or cut short: keep what was decoded
        }
        return s.out.copyOf(s.n)
    }

    /** zlib data (2-byte header), as in PDF FlateDecode; falls back to raw deflate when there is no header. */
    fun zlib(src: ByteArray): ByteArray {
        if (src.size >= 2) {
            val cmf = src[0].toInt() and 0xFF; val flg = src[1].toInt() and 0xFF
            if ((cmf and 0x0F) == 8 && ((cmf shl 8) + flg) % 31 == 0) return raw(src, 2, src.size)
        }
        return raw(src, 0, src.size)
    }
}
