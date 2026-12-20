package com.juraijlabs.opencadviewer

// Plain Kotlin helpers so the drawing engine runs on Android and iPhone alike.

class DxfException(message: String) : Exception(message)

/** Windows-1252 (the usual codepage of older AutoCAD DXF files). */
object Cp1252 {
    private val hi = intArrayOf(
        0x20AC, 0x81, 0x201A, 0x0192, 0x201E, 0x2026, 0x2020, 0x2021, 0x02C6, 0x2030, 0x0160, 0x2039, 0x0152, 0x8D, 0x017D, 0x8F,
        0x90, 0x2018, 0x2019, 0x201C, 0x201D, 0x2022, 0x2013, 0x2014, 0x02DC, 0x2122, 0x0161, 0x203A, 0x0153, 0x9D, 0x017E, 0x0178
    )
    private val back = HashMap<Char, Int>().apply { for (i in hi.indices) put(hi[i].toChar(), 0x80 + i) }

    fun decode(b: ByteArray): String {
        val sb = StringBuilder(b.size)
        for (x in b) {
            val v = x.toInt() and 0xFF
            sb.append(if (v in 0x80..0x9F) hi[v - 0x80].toChar() else v.toChar())
        }
        return sb.toString()
    }

    /** Byte for a character, or -1 if Windows-1252 can't hold it. */
    fun byteOf(c: Char): Int {
        val v = c.code
        if (v < 0x80 || (v in 0xA0..0xFF)) return v
        return back[c] ?: -1
    }

    fun encode(s: String): ByteArray {
        val out = ByteArray(s.length)
        for (i in s.indices) out[i] = byteOf(s[i]).let { if (it < 0) '?'.code else it }.toByte()
        return out
    }
}

/** Decodes DXF bytes: UTF-8 if valid, otherwise Windows-1252. Returns (text, isUtf8). */
fun decodeDxf(bytes: ByteArray): Pair<String, Boolean> =
    try {
        Pair(bytes.decodeToString(throwOnInvalidSequence = true), true)
    } catch (e: CharacterCodingException) {
        Pair(Cp1252.decode(bytes), false)
    }

fun hex4(v: Int): String = v.toString(16).uppercase().padStart(4, '0')

/** Number with a fixed count of decimals, no exponent (e.g. 12.5 -> "12.500" for 3). */
fun fixed(v: Double, decimals: Int): String {
    if (!v.isFinite()) return "0"
    var mul = 1L
    repeat(decimals) { mul *= 10 }
    val neg = v < 0
    val a = kotlin.math.abs(v)
    if (a * mul > 9.0e18) return v.toLong().toString()
    val scaled = kotlin.math.floor(a * mul + 0.5).toLong()
    val ip = scaled / mul
    val fp = scaled % mul
    val sb = StringBuilder()
    if (neg && scaled != 0L) sb.append('-')
    sb.append(ip)
    if (decimals > 0) sb.append('.').append(fp.toString().padStart(decimals, '0'))
    return sb.toString()
}

/** Like [fixed] but without trailing zeros (12.500 -> 12.5, 3.000 -> 3). */
fun trimmed(v: Double, decimals: Int): String {
    val s = fixed(v, decimals)
    return if (s.contains('.')) s.trimEnd('0').trimEnd('.') else s
}
