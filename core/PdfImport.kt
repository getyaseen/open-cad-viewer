package com.juraijlabs.opencadviewer

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Turns a vector PDF (for example a drawing printed to PDF from AutoCAD) into a DXF drawing: lines and curves
 * become polylines, filled shapes become solids, and text becomes TEXT. Sizes are in millimetres at 1:1 of the
 * paper. Scanned pages (pictures) have no lines to take, so they come in empty apart from the page frame.
 */
object PdfImport {
    class Result(val dxf: String, val pages: Int, val lines: Int, val fills: Int, val texts: Int, val images: Int)

    // ---------------------------------------------------------------- objects
    private class Name(val n: String) { override fun toString() = "/$n" }
    private class Str(val b: ByteArray)
    private class Ref(val num: Int)
    private class Kw(val k: String)
    private class Stream(val dict: Map<String, Any?>, val data: ByteArray)

    private class Lex(val b: ByteArray, var p: Int, val end: Int = b.size) {
        fun ws(c: Int) = c == 0 || c == 9 || c == 10 || c == 12 || c == 13 || c == 32
        fun delim(c: Int) = c == '('.code || c == ')'.code || c == '<'.code || c == '>'.code || c == '['.code ||
            c == ']'.code || c == '{'.code || c == '}'.code || c == '/'.code || c == '%'.code
        fun at(i: Int) = if (i < end) b[i].toInt() and 0xFF else -1

        fun skip() {
            while (p < end) {
                val c = at(p)
                if (ws(c)) { p++; continue }
                if (c == '%'.code) { while (p < end && at(p) != 10 && at(p) != 13) p++; continue }
                break
            }
        }

        /** Next object or keyword; null at the end. Numbers followed by "gen R" become references. */
        fun obj(): Any? {
            skip()
            if (p >= end) return EOF
            val c = at(p)
            when {
                c == '/'.code -> {
                    p++
                    val sb = StringBuilder()
                    while (p < end) {
                        val d = at(p)
                        if (ws(d) || delim(d)) break
                        if (d == '#'.code && p + 2 < end) {
                            val h = hex(at(p + 1)) * 16 + hex(at(p + 2))
                            if (h >= 0) { sb.append(h.toChar()); p += 3; continue }
                        }
                        sb.append(d.toChar()); p++
                    }
                    return Name(sb.toString())
                }
                c == '('.code -> return Str(literal())
                c == '<'.code && at(p + 1) == '<'.code -> {
                    p += 2
                    val m = LinkedHashMap<String, Any?>()
                    while (true) {
                        skip()
                        if (p >= end) break
                        if (at(p) == '>'.code && at(p + 1) == '>'.code) { p += 2; break }
                        val k = obj()
                        if (k === EOF) break
                        if (k !is Name) continue
                        val v = obj()
                        if (v === EOF) break
                        m[k.n] = v
                    }
                    return m
                }
                c == '<'.code -> {
                    p++
                    val out = ArrayList<Byte>()
                    var hi = -1
                    while (p < end && at(p) != '>'.code) {
                        val h = hex(at(p)); p++
                        if (h < 0) continue
                        if (hi < 0) hi = h else { out.add((hi * 16 + h).toByte()); hi = -1 }
                    }
                    if (hi >= 0) out.add((hi * 16).toByte())
                    p++
                    return Str(out.toByteArray())
                }
                c == '['.code -> {
                    p++
                    val l = ArrayList<Any?>()
                    while (true) {
                        skip()
                        if (p >= end) break
                        if (at(p) == ']'.code) { p++; break }
                        val v = obj()
                        if (v === EOF) break
                        l.add(v)
                    }
                    return l
                }
                c == ']'.code || c == '>'.code || c == ')'.code || c == '{'.code || c == '}'.code -> { p++; return Kw(c.toChar().toString()) }
                c == '+'.code || c == '-'.code || c == '.'.code || (c >= '0'.code && c <= '9'.code) -> {
                    val st = p
                    p++
                    while (p < end) { val d = at(p); if ((d >= '0'.code && d <= '9'.code) || d == '.'.code || d == '-'.code) p++ else break }
                    val v = FastNum.parse(b.decodeToString(st, p)) ?: 0.0
                    // "num gen R"
                    if (v >= 0 && v == kotlin.math.floor(v)) {
                        val save = p
                        skip()
                        val g0 = p
                        while (p < end && at(p) >= '0'.code && at(p) <= '9'.code) p++
                        if (p > g0) {
                            skip()
                            if (at(p) == 'R'.code && (p + 1 >= end || ws(at(p + 1)) || delim(at(p + 1)))) { p++; return Ref(v.toInt()) }
                        }
                        p = save
                    }
                    return v
                }
                else -> {
                    val st = p
                    while (p < end) { val d = at(p); if (ws(d) || delim(d)) break; p++ }
                    if (p == st) { p++; return Kw(c.toChar().toString()) }
                    return when (val k = b.decodeToString(st, p)) {
                        "true" -> true
                        "false" -> false
                        "null" -> null
                        else -> Kw(k)
                    }
                }
            }
        }

        private fun hex(c: Int): Int = when (c) {
            in '0'.code..'9'.code -> c - '0'.code
            in 'a'.code..'f'.code -> c - 'a'.code + 10
            in 'A'.code..'F'.code -> c - 'A'.code + 10
            else -> -1
        }

        private fun literal(): ByteArray {
            p++
            val out = ArrayList<Byte>()
            var depth = 1
            while (p < end) {
                val c = at(p); p++
                when (c) {
                    '('.code -> { depth++; out.add(c.toByte()) }
                    ')'.code -> { depth--; if (depth == 0) break; out.add(c.toByte()) }
                    '\\'.code -> {
                        val d = at(p); p++
                        when (d) {
                            'n'.code -> out.add(10); 'r'.code -> out.add(13); 't'.code -> out.add(9)
                            'b'.code -> out.add(8); 'f'.code -> out.add(12)
                            13 -> { if (at(p) == 10) p++ }
                            10 -> {}
                            in '0'.code..'7'.code -> {
                                var v = d - '0'.code
                                for (k in 0 until 2) { val e = at(p); if (e in '0'.code..'7'.code) { v = v * 8 + (e - '0'.code); p++ } else break }
                                out.add(v.toByte())
                            }
                            else -> if (d >= 0) out.add(d.toByte())
                        }
                    }
                    else -> out.add(c.toByte())
                }
            }
            return out.toByteArray()
        }
    }

    private val EOF = Any()

    // ---------------------------------------------------------------- file
    private class Doc(val b: ByteArray) {
        val objs = HashMap<Int, Any?>()
        var encrypted = false

        fun res(o: Any?): Any? {
            var v = o; var k = 0
            while (v is Ref && k++ < 16) v = objs[v.num]
            return v
        }
        fun dict(o: Any?): Map<String, Any?>? = when (val v = res(o)) {
            is Map<*, *> -> @Suppress("UNCHECKED_CAST") (v as Map<String, Any?>)
            is Stream -> v.dict
            else -> null
        }
        fun num(o: Any?, def: Double = 0.0): Double = (res(o) as? Double) ?: def
        fun name(o: Any?): String? = (res(o) as? Name)?.n
        fun arr(o: Any?): List<Any?>? = res(o) as? List<Any?>

        fun load() {
            var pos = 0
            val n = b.size
            while (pos < n - 3) {
                val i = find(b, "obj", pos)
                if (i < 0) break
                // "<num> <gen> obj"
                var k = i - 1
                while (k >= 0 && isWs(b[k].toInt())) k--
                val ge = k + 1
                while (k >= 0 && isDigit(b[k].toInt())) k--
                val gs = k + 1
                if (gs == ge || k < 0 || !isWs(b[k].toInt())) { pos = i + 3; continue }
                while (k >= 0 && isWs(b[k].toInt())) k--
                val ne = k + 1
                while (k >= 0 && isDigit(b[k].toInt())) k--
                val ns = k + 1
                if (ns == ne) { pos = i + 3; continue }
                val num = b.decodeToString(ns, ne).toIntOrNull()
                if (num == null) { pos = i + 3; continue }
                val lx = Lex(b, i + 3)
                val o = try { lx.obj() } catch (e: Exception) { null }
                if (o === EOF) break
                lx.skip()
                var after = lx.p
                var value: Any? = o
                if (o is Map<*, *> && b.startsWith("stream", lx.p)) {
                    var ds = lx.p + 6
                    if (ds < n && b[ds].toInt() == 13) ds++
                    if (ds < n && b[ds].toInt() == 10) ds++
                    @Suppress("UNCHECKED_CAST") val d = o as Map<String, Any?>
                    val len = (d["Length"] as? Double)?.toInt() ?: -1
                    var de = -1
                    if (len >= 0 && ds + len <= n) {
                        val e = find(b, "endstream", ds + len)
                        if (e >= 0 && e - (ds + len) < 24) de = ds + len
                    }
                    if (de < 0) {
                        val e = find(b, "endstream", ds)
                        de = if (e < 0) n else e
                        while (de > ds && (b[de - 1].toInt() == 10 || b[de - 1].toInt() == 13)) de--
                    }
                    value = Stream(d, b.copyOfRange(ds, de))
                    after = de + 9
                }
                objs[num] = value
                val dd = value as? Map<*, *> ?: (value as? Stream)?.dict
                if (dd != null && dd.containsKey("Encrypt") && (dd["Type"] as? Name)?.n == "XRef") encrypted = true
                pos = maxOf(after, i + 3)
            }
            // trailers of classic files
            var t = find(b, "trailer", 0)
            while (t >= 0) {
                val d = try { Lex(b, t + 7).obj() } catch (e: Exception) { null }
                if (d is Map<*, *> && d.containsKey("Encrypt")) encrypted = true
                t = find(b, "trailer", t + 7)
            }
            // objects packed in object streams
            for (o in objs.values.toList()) {
                val s = o as? Stream ?: continue
                if ((s.dict["Type"] as? Name)?.n != "ObjStm") continue
                val data = decode(s) ?: continue
                val cnt = num(s.dict["N"]).toInt()
                val first = num(s.dict["First"]).toInt()
                val hl = Lex(data, 0, minOf(first, data.size))
                val nums = ArrayList<Int>(); val offs = ArrayList<Int>()
                for (k in 0 until cnt) {
                    val a = hl.obj() as? Double ?: break
                    val c = hl.obj() as? Double ?: break
                    nums.add(a.toInt()); offs.add(c.toInt())
                }
                for (k in nums.indices) {
                    if (objs.containsKey(nums[k])) continue
                    val at = first + offs[k]
                    if (at < 0 || at >= data.size) continue
                    objs[nums[k]] = try { Lex(data, at).obj().takeIf { it !== EOF } } catch (e: Exception) { null }
                }
            }
        }

        fun decode(s: Stream): ByteArray? {
            var data = s.data
            val f = res(s.dict["Filter"])
            val filters = when (f) { is Name -> listOf(f.n); is List<*> -> f.mapNotNull { (res(it) as? Name)?.n }; else -> emptyList() }
            val pr = res(s.dict["DecodeParms"])
            val parms = when (pr) { is List<*> -> pr.map { dict(it) }; else -> listOf(dict(pr)) }
            for ((i, name) in filters.withIndex()) {
                data = when (name) {
                    "FlateDecode", "Fl" -> predict(Inflate.zlib(data), parms.getOrNull(i))
                    "ASCIIHexDecode", "AHx" -> asciiHex(data)
                    "ASCII85Decode", "A85" -> ascii85(data)
                    "LZWDecode", "LZW" -> predict(lzw(data), parms.getOrNull(i))
                    else -> return null
                }
            }
            return data
        }

        private fun predict(d: ByteArray, p: Map<String, Any?>?): ByteArray {
            val pred = num(p?.get("Predictor"), 1.0).toInt()
            if (pred < 10) return d
            val colors = num(p?.get("Colors"), 1.0).toInt()
            val bpc = num(p?.get("BitsPerComponent"), 8.0).toInt()
            val cols = num(p?.get("Columns"), 1.0).toInt()
            val bpp = maxOf(1, colors * bpc / 8)
            val row = (colors * bpc * cols + 7) / 8
            val out = ArrayList<Byte>(d.size)
            var prev = ByteArray(row)
            var i = 0
            while (i + 1 + row <= d.size) {
                val t = d[i].toInt(); i++
                val cur = d.copyOfRange(i, i + row); i += row
                for (x in 0 until row) {
                    val a = if (x >= bpp) cur[x - bpp].toInt() and 0xFF else 0
                    val up = prev[x].toInt() and 0xFF
                    val c = if (x >= bpp) prev[x - bpp].toInt() and 0xFF else 0
                    val v = cur[x].toInt() and 0xFF
                    cur[x] = when (t) {
                        1 -> v + a; 2 -> v + up; 3 -> v + (a + up) / 2
                        4 -> { val pp = a + up - c; val pa = abs(pp - a); val pb = abs(pp - up); val pc = abs(pp - c)
                            v + if (pa <= pb && pa <= pc) a else if (pb <= pc) up else c }
                        else -> v
                    }.toByte()
                }
                for (x in cur) out.add(x)
                prev = cur
            }
            return out.toByteArray()
        }

        private fun asciiHex(d: ByteArray): ByteArray {
            val out = ArrayList<Byte>(); var hi = -1
            for (x in d) {
                val c = x.toInt()
                if (c == '>'.code) break
                val h = when (c) { in 48..57 -> c - 48; in 97..102 -> c - 87; in 65..70 -> c - 55; else -> -1 }
                if (h < 0) continue
                if (hi < 0) hi = h else { out.add((hi * 16 + h).toByte()); hi = -1 }
            }
            if (hi >= 0) out.add((hi * 16).toByte())
            return out.toByteArray()
        }

        private fun ascii85(d: ByteArray): ByteArray {
            val out = ArrayList<Byte>()
            var tuple = 0L; var cnt = 0
            var i = 0
            if (d.size >= 2 && d[0].toInt() == '<'.code && d[1].toInt() == '~'.code) i = 2
            while (i < d.size) {
                val c = d[i].toInt(); i++
                if (c == '~'.code) break
                if (c == 'z'.code && cnt == 0) { repeat(4) { out.add(0) }; continue }
                if (c < 33 || c > 117) continue
                tuple = tuple * 85 + (c - 33); cnt++
                if (cnt == 5) {
                    for (k in 3 downTo 0) out.add(((tuple shr (8 * k)) and 0xFF).toByte())
                    tuple = 0; cnt = 0
                }
            }
            if (cnt > 1) {
                for (k in cnt until 5) tuple = tuple * 85 + 84
                for (k in 3 downTo (5 - cnt)) out.add(((tuple shr (8 * k)) and 0xFF).toByte())
            }
            return out.toByteArray()
        }

        private fun lzw(d: ByteArray): ByteArray {
            val out = ArrayList<Byte>()
            val dict = ArrayList<ByteArray>()
            fun reset() { dict.clear(); for (k in 0 until 256) dict.add(byteArrayOf(k.toByte())); dict.add(ByteArray(0)); dict.add(ByteArray(0)) }
            reset()
            var bits = 9; var buf = 0L; var nb = 0; var prev: ByteArray? = null
            var i = 0
            while (true) {
                while (nb < bits && i < d.size) { buf = (buf shl 8) or (d[i].toLong() and 0xFF); nb += 8; i++ }
                if (nb < bits) break
                val code = ((buf shr (nb - bits)) and ((1L shl bits) - 1)).toInt(); nb -= bits
                if (code == 256) { reset(); bits = 9; prev = null; continue }
                if (code == 257) break
                val entry = if (code < dict.size) dict[code] else if (prev != null) prev + prev[0] else break
                for (x in entry) out.add(x)
                if (prev != null) dict.add(prev + entry[0])
                prev = entry
                if (dict.size + 1 >= (1 shl bits) && bits < 12) bits++
            }
            return out.toByteArray()
        }

        private fun isWs(c: Int) = c == 32 || c == 10 || c == 13 || c == 9 || c == 12 || c == 0
        private fun isDigit(c: Int) = c in 48..57
    }

    private fun ByteArray.startsWith(s: String, at: Int): Boolean {
        if (at + s.length > size) return false
        for (k in s.indices) if (this[at + k].toInt() != s[k].code) return false
        return true
    }

    private fun find(b: ByteArray, s: String, from: Int): Int {
        val first = s[0].code.toByte()
        var i = maxOf(0, from)
        val last = b.size - s.length
        while (i <= last) {
            if (b[i] == first && b.startsWith(s, i)) return i
            i++
        }
        return -1
    }

    // ---------------------------------------------------------------- fonts
    private class Font(val twoByte: Boolean, val uni: Map<Int, String>?, val widths: Map<Int, Double>, val dw: Double)

    private fun font(doc: Doc, o: Any?): Font {
        val d = doc.dict(o) ?: return Font(false, null, emptyMap(), 500.0)
        val sub = doc.name(d["Subtype"])
        val uni = (doc.res(d["ToUnicode"]) as? Stream)?.let { doc.decode(it) }?.let { cmap(it) }
        val widths = HashMap<Int, Double>()
        var dw = 500.0
        if (sub == "Type0") {
            val desc = doc.arr(d["DescendantFonts"])?.firstOrNull()?.let { doc.dict(it) }
            dw = doc.num(desc?.get("DW"), 1000.0)
            val w = doc.arr(desc?.get("W"))
            if (w != null) {
                var i = 0
                while (i < w.size) {
                    val c0 = (doc.res(w[i]) as? Double)?.toInt() ?: break
                    val nx = doc.res(w.getOrNull(i + 1))
                    if (nx is List<*>) {
                        for ((k, v) in nx.withIndex()) widths[c0 + k] = doc.num(v, dw)
                        i += 2
                    } else {
                        val c1 = (nx as? Double)?.toInt() ?: break
                        val wv = doc.num(w.getOrNull(i + 2), dw)
                        for (c in c0..minOf(c1, c0 + 65535)) widths[c] = wv
                        i += 3
                    }
                }
            }
            return Font(true, uni, widths, dw)
        }
        val fc = doc.num(d["FirstChar"], 0.0).toInt()
        doc.arr(d["Widths"])?.forEachIndexed { k, v -> widths[fc + k] = doc.num(v, 500.0) }
        if (sub == "Type3") {
            // glyph widths are in glyph space; FontMatrix usually 0.001
            val fm = doc.arr(d["FontMatrix"])?.map { doc.num(it) }
            val k = (fm?.getOrNull(0) ?: 0.001) * 1000
            for (key in widths.keys.toList()) widths[key] = widths[key]!! * k
        }
        return Font(false, uni, widths, dw)
    }

    /** ToUnicode CMap: code -> text (bfchar and bfrange). */
    private fun cmap(b: ByteArray): Map<Int, String> {
        val m = HashMap<Int, String>()
        val lx = Lex(b, 0)
        val stack = ArrayList<Any?>()
        fun code(s: Any?): Int? { val x = (s as? Str)?.b ?: return null; var v = 0; for (y in x) v = (v shl 8) or (y.toInt() and 0xFF); return v }
        fun text(s: Any?): String? {
            val x = (s as? Str)?.b ?: return null
            val sb = StringBuilder()
            var k = 0
            while (k + 1 < x.size) { sb.append((((x[k].toInt() and 0xFF) shl 8) or (x[k + 1].toInt() and 0xFF)).toChar()); k += 2 }
            if (x.size == 1) sb.append((x[0].toInt() and 0xFF).toChar())
            return sb.toString()
        }
        var mode = ""
        while (true) {
            val o = try { lx.obj() } catch (e: Exception) { break }
            if (o === EOF) break
            if (o is Kw) {
                when (o.k) {
                    "beginbfchar" -> { mode = "c"; stack.clear() }
                    "beginbfrange" -> { mode = "r"; stack.clear() }
                    "endbfchar" -> {
                        var k = 0
                        while (k + 1 < stack.size) { val c = code(stack[k]); val t = text(stack[k + 1]); if (c != null && t != null) m[c] = t; k += 2 }
                        mode = ""; stack.clear()
                    }
                    "endbfrange" -> {
                        var k = 0
                        while (k + 2 < stack.size) {
                            val a = code(stack[k]); val z = code(stack[k + 1]); val dst = stack[k + 2]
                            if (a != null && z != null && z - a < 70000) {
                                if (dst is List<*>) for (c in a..z) text(dst.getOrNull(c - a))?.let { m[c] = it }
                                else {
                                    val t = text(dst)
                                    if (t != null && t.isNotEmpty()) {
                                        for (c in a..z) m[c] = t.substring(0, t.length - 1) + (t.last().code + (c - a)).toChar()
                                    }
                                }
                            }
                            k += 3
                        }
                        mode = ""; stack.clear()
                    }
                }
                continue
            }
            if (mode.isNotEmpty()) stack.add(o)
        }
        return m
    }

    // ---------------------------------------------------------------- drawing
    private class Gs(var ctm: DoubleArray, var stroke: Int, var fill: Int, var tr: Int = 0,
                     var fontObj: Any? = null, var fs: Double = 12.0, var tc: Double = 0.0, var tw: Double = 0.0,
                     var th: Double = 1.0, var tl: Double = 0.0, var rise: Double = 0.0) {
        fun copy() = Gs(ctm.copyOf(), stroke, fill, tr, fontObj, fs, tc, tw, th, tl, rise)
    }

    private fun mul(m: DoubleArray, n: DoubleArray) = doubleArrayOf(
        m[0] * n[0] + m[1] * n[2], m[0] * n[1] + m[1] * n[3],
        m[2] * n[0] + m[3] * n[2], m[2] * n[1] + m[3] * n[3],
        m[4] * n[0] + m[5] * n[2] + n[4], m[4] * n[1] + m[5] * n[3] + n[5])

    private class Out {
        val sb = StringBuilder(1 shl 20)
        var lines = 0; var fills = 0; var texts = 0; var images = 0
        fun g(code: Int, v: String) { sb.append(code).append('\n').append(v).append('\n') }
        fun n(v: Double) = fixed(v, 4).let { if (it.contains('.')) it.trimEnd('0').trimEnd('.') else it }.let { if (it == "-0") "0" else it }
    }

    /** Same as [toDxf] for a file read as Latin-1 text (one character per byte), which iPhone hands over quickly. */
    @Throws(DxfException::class)
    fun toDxfLatin1(text: String): Result = toDxf(ByteArray(text.length) { text[it].code.toByte() })

    /** Converts the PDF; throws [DxfException] with a reason when it can't. */
    @Throws(DxfException::class)
    fun toDxf(bytes: ByteArray): Result =
        try { convert(bytes) } catch (e: DxfException) { throw e } catch (e: Throwable) {
            throw DxfException("This PDF could not be read (${e.message ?: e::class.simpleName}).")
        }

    private fun convert(bytes: ByteArray): Result {
        if (bytes.size < 8 || !bytes.copyOfRange(0, 1024.coerceAtMost(bytes.size)).decodeToString().contains("%PDF")) {
            throw DxfException("This file is not a PDF.")
        }
        val doc = Doc(bytes)
        doc.load()
        if (doc.encrypted) throw DxfException("This PDF is protected (encrypted), so its drawing can't be read. Save it again without a password and try again.")
        // pages in order
        val pages = ArrayList<Triple<Map<String, Any?>, Map<String, Any?>?, Pair<DoubleArray, Int>>>()
        val catalog = doc.objs.values.firstOrNull { (doc.dict(it)?.get("Type") as? Name)?.n == "Catalog" }?.let { doc.dict(it) }
        fun walk(node: Any?, res: Map<String, Any?>?, box: DoubleArray?, rot: Int, depth: Int) {
            if (depth > 40) return
            val d = doc.dict(node) ?: return
            val r = doc.dict(d["Resources"]) ?: res
            val mb = doc.arr(d["MediaBox"])?.map { doc.num(it) }?.takeIf { it.size == 4 }?.toDoubleArray() ?: box
            val ro = (doc.res(d["Rotate"]) as? Double)?.toInt() ?: rot
            when (doc.name(d["Type"])) {
                "Pages" -> doc.arr(d["Kids"])?.forEach { walk(it, r, mb, ro, depth + 1) }
                else -> if (d.containsKey("Contents") || doc.name(d["Type"]) == "Page") pages.add(Triple(d, r, Pair(mb ?: doubleArrayOf(0.0, 0.0, 612.0, 792.0), ro)))
            }
        }
        if (catalog != null) walk(catalog["Pages"], null, null, 0, 0)
        if (pages.isEmpty()) {
            for (k in doc.objs.keys.sorted()) {
                val d = doc.dict(doc.objs[k]) ?: continue
                if (doc.name(d["Type"]) == "Page") walk(d, null, null, 0, 0)
            }
        }
        if (pages.isEmpty()) throw DxfException("No pages were found in this PDF.")

        val out = Out()
        val mm = 25.4 / 72.0
        // DXF R12: opens in every AutoCAD and in this app
        out.g(0, "SECTION"); out.g(2, "HEADER")
        out.g(9, "\$ACADVER"); out.g(1, "AC1009")
        out.g(9, "\$INSUNITS"); out.g(70, "4")
        out.g(0, "ENDSEC")
        out.g(0, "SECTION"); out.g(2, "TABLES")
        out.g(0, "TABLE"); out.g(2, "LTYPE"); out.g(70, "1")
        out.g(0, "LTYPE"); out.g(2, "CONTINUOUS"); out.g(70, "0"); out.g(3, "Solid line"); out.g(72, "65"); out.g(73, "0"); out.g(40, "0.0")
        out.g(0, "ENDTAB")
        val layers = listOf("0" to 7, "PDF_PAGE" to 8, "PDF_LINES" to 7, "PDF_FILLS" to 7, "PDF_TEXT" to 7)
        out.g(0, "TABLE"); out.g(2, "LAYER"); out.g(70, layers.size.toString())
        for ((nm, c) in layers) { out.g(0, "LAYER"); out.g(2, nm); out.g(70, "0"); out.g(62, c.toString()); out.g(6, "CONTINUOUS") }
        out.g(0, "ENDTAB")
        out.g(0, "TABLE"); out.g(2, "STYLE"); out.g(70, "1")
        out.g(0, "STYLE"); out.g(2, "STANDARD"); out.g(70, "0"); out.g(40, "0.0"); out.g(41, "1.0"); out.g(50, "0.0"); out.g(71, "0"); out.g(42, "2.5"); out.g(3, "txt"); out.g(4, "")
        out.g(0, "ENDTAB")
        out.g(0, "ENDSEC")
        out.g(0, "SECTION"); out.g(2, "ENTITIES")

        var offX = 0.0
        val budget = intArrayOf(3_000_000)
        for ((page, res, boxRot) in pages) {
            val box = boxRot.first; val rot = ((boxRot.second % 360) + 360) % 360
            val x0 = minOf(box[0], box[2]); val y0 = minOf(box[1], box[3])
            val pw = abs(box[2] - box[0]); val ph = abs(box[3] - box[1])
            val (dw, dh) = if (rot == 90 || rot == 270) Pair(ph, pw) else Pair(pw, ph)
            // page point -> drawing mm
            val tx: (Double, Double) -> DoubleArray = { x, y ->
                val u = x - x0; val v = y - y0
                val (a, b) = when (rot) { 90 -> Pair(v, pw - u); 180 -> Pair(pw - u, ph - v); 270 -> Pair(ph - v, u); else -> Pair(u, v) }
                doubleArrayOf(offX + a * mm, b * mm)
            }
            // page frame
            polyline(out, "PDF_PAGE", 8, listOf(doubleArrayOf(offX, 0.0), doubleArrayOf(offX + dw * mm, 0.0),
                doubleArrayOf(offX + dw * mm, dh * mm), doubleArrayOf(offX, dh * mm)), true)
            val content = contents(doc, page["Contents"])
            if (content != null) {
                run(doc, content, res, Gs(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0), 0, 0), out, tx, pw * ph, 0, budget, rot)
            }
            offX += dw * mm + 20.0
        }
        out.g(0, "ENDSEC"); out.g(0, "EOF")
        return Result(out.sb.toString(), pages.size, out.lines, out.fills, out.texts, out.images)
    }

    private fun contents(doc: Doc, c: Any?): ByteArray? {
        val v = doc.res(c)
        val parts = when (v) {
            is Stream -> listOf(v)
            is List<*> -> v.mapNotNull { doc.res(it) as? Stream }
            else -> emptyList()
        }
        if (parts.isEmpty()) return null
        val all = ArrayList<ByteArray>()
        for (s in parts) doc.decode(s)?.let { all.add(it); all.add(byteArrayOf(10)) }
        var n = 0; for (a in all) n += a.size
        val r = ByteArray(n); var o = 0
        for (a in all) { a.copyInto(r, o); o += a.size }
        return r
    }

    private fun polyline(out: Out, layer: String, aci: Int, pts: List<DoubleArray>, closed: Boolean) {
        if (pts.size < 2) return
        if (pts.size == 2 && !closed) {
            out.g(0, "LINE"); out.g(8, layer); out.g(62, aci.toString())
            out.g(10, out.n(pts[0][0])); out.g(20, out.n(pts[0][1])); out.g(30, "0")
            out.g(11, out.n(pts[1][0])); out.g(21, out.n(pts[1][1])); out.g(31, "0")
        } else {
            out.g(0, "POLYLINE"); out.g(8, layer); out.g(62, aci.toString()); out.g(66, "1")
            out.g(10, "0"); out.g(20, "0"); out.g(30, "0"); out.g(70, if (closed) "1" else "0")
            for (p in pts) { out.g(0, "VERTEX"); out.g(8, layer); out.g(10, out.n(p[0])); out.g(20, out.n(p[1])); out.g(30, "0") }
            out.g(0, "SEQEND"); out.g(8, layer)
        }
    }

    private fun solid(out: Out, aci: Int, a: DoubleArray, b: DoubleArray, c: DoubleArray) {
        out.g(0, "SOLID"); out.g(8, "PDF_FILLS"); out.g(62, aci.toString())
        out.g(10, out.n(a[0])); out.g(20, out.n(a[1])); out.g(30, "0")
        out.g(11, out.n(b[0])); out.g(21, out.n(b[1])); out.g(31, "0")
        out.g(12, out.n(c[0])); out.g(22, out.n(c[1])); out.g(32, "0")
        out.g(13, out.n(c[0])); out.g(23, out.n(c[1])); out.g(33, "0")
    }

    /** Ear-clipping triangles of a simple polygon; null when it can't be split (self-crossing etc.). */
    private fun triangles(p: List<DoubleArray>): List<IntArray>? {
        val n = p.size
        if (n < 3 || n > 3000) return null
        var area = 0.0
        for (i in 0 until n) { val j = (i + 1) % n; area += p[i][0] * p[j][1] - p[j][0] * p[i][1] }
        val ccw = area > 0
        val idx = ArrayList<Int>((0 until n).toList())
        val res = ArrayList<IntArray>()
        fun cross(a: DoubleArray, b: DoubleArray, c: DoubleArray) = (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0])
        var guard = 0
        while (idx.size > 3 && guard++ < n * n) {
            var cut = false
            for (k in idx.indices) {
                val ia = idx[(k + idx.size - 1) % idx.size]; val ib = idx[k]; val ic = idx[(k + 1) % idx.size]
                val cr = cross(p[ia], p[ib], p[ic])
                if (if (ccw) cr <= 0 else cr >= 0) continue
                var inside = false
                for (m in idx) {
                    if (m == ia || m == ib || m == ic) continue
                    val c1 = cross(p[ia], p[ib], p[m]); val c2 = cross(p[ib], p[ic], p[m]); val c3 = cross(p[ic], p[ia], p[m])
                    if (if (ccw) (c1 >= 0 && c2 >= 0 && c3 >= 0) else (c1 <= 0 && c2 <= 0 && c3 <= 0)) { inside = true; break }
                }
                if (inside) continue
                res.add(intArrayOf(ia, ib, ic)); idx.removeAt(k); cut = true
                break
            }
            if (!cut) return null
        }
        if (idx.size == 3) res.add(intArrayOf(idx[0], idx[1], idx[2]))
        return res
    }

    private fun rgbOf(v: List<Double>): Int {
        fun c(x: Double) = (x.coerceIn(0.0, 1.0) * 255 + 0.5).toInt()
        return when (v.size) {
            1 -> { val g = c(v[0]); (g shl 16) or (g shl 8) or g }
            3 -> (c(v[0]) shl 16) or (c(v[1]) shl 8) or c(v[2])
            4 -> {
                val k = v[3]
                (c((1 - v[0]) * (1 - k)) shl 16) or (c((1 - v[1]) * (1 - k)) shl 8) or c((1 - v[2]) * (1 - k))
            }
            else -> 0
        }
    }

    private fun run(doc: Doc, data: ByteArray, res: Map<String, Any?>?, start: Gs, out: Out,
                    tx: (Double, Double) -> DoubleArray, pageArea: Double, depth: Int, budget: IntArray, rot: Int) {
        if (depth > 12) return
        val lx = Lex(data, 0)
        val ops = ArrayList<Any?>()
        var gs = start
        val stack = ArrayList<Gs>()
        // path in page points (after CTM), as subpaths
        val subs = ArrayList<ArrayList<DoubleArray>>()
        val closed = ArrayList<Boolean>()
        var cx = 0.0; var cy = 0.0; var sx = 0.0; var sy = 0.0
        var tm = doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
        var tlm = tm.copyOf()
        val fonts = HashMap<String, Font>()
        val xobj = doc.dict(res?.get("XObject"))
        val fontRes = doc.dict(res?.get("Font"))

        fun dev(x: Double, y: Double): DoubleArray {
            val m = gs.ctm
            return doubleArrayOf(x * m[0] + y * m[2] + m[4], x * m[1] + y * m[3] + m[5])
        }
        fun numAt(i: Int) = (ops.getOrNull(i) as? Double) ?: 0.0
        fun nums(): List<Double> = ops.filterIsInstance<Double>()
        fun cur() = subs.lastOrNull() ?: ArrayList<DoubleArray>().also { subs.add(it); closed.add(false) }
        fun curve(x1: Double, y1: Double, x2: Double, y2: Double, x3: Double, y3: Double) {
            val p0 = dev(cx, cy); val p1 = dev(x1, y1); val p2 = dev(x2, y2); val p3 = dev(x3, y3)
            val len = hypot(p1[0] - p0[0], p1[1] - p0[1]) + hypot(p2[0] - p1[0], p2[1] - p1[1]) + hypot(p3[0] - p2[0], p3[1] - p2[1])
            val n = ceil(sqrt(len) * 1.2).toInt().coerceIn(3, 32)
            val s = cur()
            for (k in 1..n) {
                val t = k.toDouble() / n; val u = 1 - t
                val a = u * u * u; val b = 3 * u * u * t; val c = 3 * u * t * t; val d = t * t * t
                s.add(doubleArrayOf(a * p0[0] + b * p1[0] + c * p2[0] + d * p3[0], a * p0[1] + b * p1[1] + c * p2[1] + d * p3[1]))
            }
            cx = x3; cy = y3
        }
        fun clearPath() { subs.clear(); closed.clear() }
        fun paint(stroke: Boolean, fill: Boolean, close: Boolean) {
            if (budget[0] <= 0) { clearPath(); return }
            if (close && closed.isNotEmpty()) closed[closed.size - 1] = true
            val mapped = subs.map { s -> s.map { tx(it[0], it[1]) } }
            if (fill) {
                val r = gs.fill
                val white = ((r shr 16) and 0xFF) > 244 && ((r shr 8) and 0xFF) > 244 && (r and 0xFF) > 244
                // paper-coloured fills and whole-page backgrounds are left out
                var bx0 = Double.MAX_VALUE; var by0 = Double.MAX_VALUE; var bx1 = -Double.MAX_VALUE; var by1 = -Double.MAX_VALUE
                for (s in subs) for (q in s) { bx0 = minOf(bx0, q[0]); by0 = minOf(by0, q[1]); bx1 = maxOf(bx1, q[0]); by1 = maxOf(by1, q[1]) }
                val big = (bx1 - bx0) * (by1 - by0) > pageArea * 0.85
                if (!white && !big) {
                    val aci = Aci.nearest(r)
                    val polys = mapped.filter { it.size >= 3 }
                    // holes (a shape inside another, as in letters): keep the outlines only
                    var holes = false
                    if (polys.size > 1) {
                        val boxes = polys.map { p -> doubleArrayOf(p.minOf { it[0] }, p.minOf { it[1] }, p.maxOf { it[0] }, p.maxOf { it[1] }) }
                        loop@ for (i in boxes.indices) for (j in boxes.indices) {
                            if (i != j && boxes[i][0] >= boxes[j][0] && boxes[i][2] <= boxes[j][2] && boxes[i][1] >= boxes[j][1] && boxes[i][3] <= boxes[j][3]) { holes = true; break@loop }
                        }
                    }
                    for (p in polys) {
                        val q4 = dedupe(p)
                        if (!holes && q4.size == 4 && convex(q4)) {
                            // one four-corner solid (no seam); DXF order is 1, 2, 4, 3
                            out.g(0, "SOLID"); out.g(8, "PDF_FILLS"); out.g(62, aci.toString())
                            out.g(10, out.n(q4[0][0])); out.g(20, out.n(q4[0][1])); out.g(30, "0")
                            out.g(11, out.n(q4[1][0])); out.g(21, out.n(q4[1][1])); out.g(31, "0")
                            out.g(12, out.n(q4[3][0])); out.g(22, out.n(q4[3][1])); out.g(32, "0")
                            out.g(13, out.n(q4[2][0])); out.g(23, out.n(q4[2][1])); out.g(33, "0")
                            out.fills++; budget[0]--
                            continue
                        }
                        val tri = if (holes) null else triangles(dedupe(p))
                        if (tri != null) {
                            val q = dedupe(p)
                            for (t in tri) { solid(out, aci, q[t[0]], q[t[1]], q[t[2]]); budget[0]-- }
                            out.fills++
                        } else if (!stroke) { polyline(out, "PDF_FILLS", aci, p, true); out.fills++; budget[0] -= p.size }
                    }
                }
            }
            if (stroke) {
                val aci = Aci.nearest(gs.stroke)
                for ((i, p) in mapped.withIndex()) {
                    val q = dedupe(p)
                    if (q.size < 2) continue
                    polyline(out, "PDF_LINES", aci, q, closed.getOrElse(i) { false })
                    out.lines++; budget[0] -= q.size
                }
            }
            clearPath()
        }
        fun fontOf(): Font? {
            val key = (gs.fontObj as? Name)?.n ?: return null
            return fonts.getOrPut(key) { font(doc, fontRes?.get(key)) }
        }
        fun show(bytesIn: ByteArray, adjust: List<Any?>?) {
            val f = fontOf() ?: Font(false, null, emptyMap(), 500.0)
            val sb = StringBuilder()
            val startTm = tm.copyOf()
            var adv = 0.0
            fun glyphs(b: ByteArray) {
                var k = 0
                while (k < b.size) {
                    val code: Int
                    if (f.twoByte && k + 1 < b.size) { code = ((b[k].toInt() and 0xFF) shl 8) or (b[k + 1].toInt() and 0xFF); k += 2 }
                    else { code = b[k].toInt() and 0xFF; k++ }
                    val t = f.uni?.get(code) ?: if (f.twoByte) (if (f.uni == null) "" else "") else Cp1252.decode(byteArrayOf(code.toByte()))
                    sb.append(t)
                    val w = (f.widths[code] ?: f.dw) / 1000.0
                    adv += (w * gs.fs + gs.tc + (if (!f.twoByte && code == 32) gs.tw else 0.0)) * gs.th
                }
            }
            if (adjust == null) glyphs(bytesIn) else for (a in adjust) {
                when (val v = doc.res(a)) {
                    is Str -> glyphs(v.b)
                    is Double -> { adv -= v / 1000.0 * gs.fs * gs.th; if (v < -200 && sb.isNotEmpty() && sb.last() != ' ') sb.append(' ') }
                }
            }
            tm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, adv, 0.0), tm)
            val text = sb.toString().replace("\u0000", "").trimEnd()
            if (text.isBlank() || gs.tr == 3 || budget[0] <= 0) return
            val m = mul(mul(doubleArrayOf(gs.fs * gs.th, 0.0, 0.0, gs.fs, 0.0, gs.rise), startTm), gs.ctm)
            val p = tx(m[4], m[5])
            val ux = tx(m[4] + m[0], m[5] + m[1]); val uy = tx(m[4] + m[2], m[5] + m[3])
            val wx = hypot(ux[0] - p[0], ux[1] - p[1]); val hy = hypot(uy[0] - p[0], uy[1] - p[1])
            if (hy < 1e-6) return
            val ang = atan2(ux[1] - p[1], ux[0] - p[0]) * 180 / kotlin.math.PI
            out.g(0, "TEXT"); out.g(8, "PDF_TEXT"); out.g(62, Aci.nearest(gs.fill).toString())
            out.g(10, out.n(p[0])); out.g(20, out.n(p[1])); out.g(30, "0")
            out.g(40, out.n(hy * 0.72))
            out.g(1, text.replace("\n", " ").replace("\r", " "))
            if (abs(ang) > 0.01) out.g(50, out.n(ang))
            val wf = wx / hy
            if (abs(wf - 1) > 0.02) out.g(41, out.n(wf))
            out.g(7, "STANDARD")
            out.texts++; budget[0]--
        }

        while (true) {
            val o = try { lx.obj() } catch (e: Exception) { break }
            if (o === EOF) break
            if (o !is Kw) { ops.add(o); continue }
            when (o.k) {
                "q" -> stack.add(gs.copy())
                "Q" -> if (stack.isNotEmpty()) gs = stack.removeAt(stack.size - 1)
                "cm" -> if (ops.size >= 6) gs.ctm = mul(DoubleArray(6) { numAt(ops.size - 6 + it) }, gs.ctm)
                "m" -> { cx = numAt(ops.size - 2); cy = numAt(ops.size - 1); sx = cx; sy = cy
                    subs.add(arrayListOf(dev(cx, cy))); closed.add(false) }
                "l" -> { cx = numAt(ops.size - 2); cy = numAt(ops.size - 1); cur().add(dev(cx, cy)) }
                "c" -> if (ops.size >= 6) { val b = ops.size - 6; curve(numAt(b), numAt(b + 1), numAt(b + 2), numAt(b + 3), numAt(b + 4), numAt(b + 5)) }
                "v" -> if (ops.size >= 4) { val b = ops.size - 4; curve(cx, cy, numAt(b), numAt(b + 1), numAt(b + 2), numAt(b + 3)) }
                "y" -> if (ops.size >= 4) { val b = ops.size - 4; curve(numAt(b), numAt(b + 1), numAt(b + 2), numAt(b + 3), numAt(b + 2), numAt(b + 3)) }
                "h" -> { if (closed.isNotEmpty()) closed[closed.size - 1] = true; cx = sx; cy = sy }
                "re" -> if (ops.size >= 4) {
                    val b = ops.size - 4
                    val x = numAt(b); val y = numAt(b + 1); val w = numAt(b + 2); val h = numAt(b + 3)
                    subs.add(arrayListOf(dev(x, y), dev(x + w, y), dev(x + w, y + h), dev(x, y + h))); closed.add(true)
                    cx = x; cy = y; sx = x; sy = y
                }
                "S" -> paint(true, false, false)
                "s" -> paint(true, false, true)
                "f", "F", "f*" -> paint(false, true, true)
                "B", "B*" -> paint(true, true, false)
                "b", "b*" -> paint(true, true, true)
                "n" -> clearPath()
                "G" -> gs.stroke = rgbOf(nums().takeLast(1))
                "g" -> gs.fill = rgbOf(nums().takeLast(1))
                "RG" -> gs.stroke = rgbOf(nums().takeLast(3))
                "rg" -> gs.fill = rgbOf(nums().takeLast(3))
                "K" -> gs.stroke = rgbOf(nums().takeLast(4))
                "k" -> gs.fill = rgbOf(nums().takeLast(4))
                "SC", "SCN" -> { val v = nums(); if (v.size in listOf(1, 3, 4) && ops.lastOrNull() !is Name) gs.stroke = rgbOf(v) }
                "sc", "scn" -> { val v = nums(); if (v.size in listOf(1, 3, 4) && ops.lastOrNull() !is Name) gs.fill = rgbOf(v) }
                "CS" -> gs.stroke = 0
                "cs" -> gs.fill = 0
                "BT" -> { tm = doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0); tlm = tm.copyOf() }
                "ET" -> {}
                "Tf" -> { gs.fontObj = ops.getOrNull(ops.size - 2); gs.fs = numAt(ops.size - 1) }
                "Tc" -> gs.tc = numAt(ops.size - 1)
                "Tw" -> gs.tw = numAt(ops.size - 1)
                "Tz" -> gs.th = numAt(ops.size - 1) / 100.0
                "TL" -> gs.tl = numAt(ops.size - 1)
                "Ts" -> gs.rise = numAt(ops.size - 1)
                "Tr" -> gs.tr = numAt(ops.size - 1).toInt()
                "Td" -> { tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, numAt(ops.size - 2), numAt(ops.size - 1)), tlm); tm = tlm.copyOf() }
                "TD" -> { gs.tl = -numAt(ops.size - 1); tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, numAt(ops.size - 2), numAt(ops.size - 1)), tlm); tm = tlm.copyOf() }
                "Tm" -> if (ops.size >= 6) { tlm = DoubleArray(6) { numAt(ops.size - 6 + it) }; tm = tlm.copyOf() }
                "T*" -> { tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, -gs.tl), tlm); tm = tlm.copyOf() }
                "Tj" -> (ops.lastOrNull() as? Str)?.let { show(it.b, null) }
                "'" -> { tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, -gs.tl), tlm); tm = tlm.copyOf(); (ops.lastOrNull() as? Str)?.let { show(it.b, null) } }
                "\"" -> { gs.tw = numAt(ops.size - 3); gs.tc = numAt(ops.size - 2)
                    tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, -gs.tl), tlm); tm = tlm.copyOf(); (ops.lastOrNull() as? Str)?.let { show(it.b, null) } }
                "TJ" -> (ops.lastOrNull() as? List<*>)?.let { show(ByteArray(0), it) }
                "Do" -> {
                    val nm = (ops.lastOrNull() as? Name)?.n
                    val s = nm?.let { doc.res(xobj?.get(it)) } as? Stream
                    if (s != null) {
                        when (doc.name(s.dict["Subtype"])) {
                            "Form" -> {
                                val m = doc.arr(s.dict["Matrix"])?.map { doc.num(it) }?.takeIf { it.size == 6 }?.toDoubleArray()
                                    ?: doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
                                val g2 = gs.copy(); g2.ctm = mul(m, gs.ctm)
                                val r2 = doc.dict(s.dict["Resources"]) ?: res
                                doc.decode(s)?.let { run(doc, it, r2, g2, out, tx, pageArea, depth + 1, budget, rot) }
                            }
                            "Image" -> out.images++
                        }
                    }
                }
                "BI" -> {
                    // inline picture: skip to EI
                    val e = find(data, "EI", lx.p)
                    lx.p = if (e < 0) data.size else e + 2
                    out.images++
                }
            }
            ops.clear()
        }
    }

    private fun convex(q: List<DoubleArray>): Boolean {
        var pos = false; var neg = false
        for (i in q.indices) {
            val a = q[i]; val b = q[(i + 1) % q.size]; val c = q[(i + 2) % q.size]
            val cr = (b[0] - a[0]) * (c[1] - b[1]) - (b[1] - a[1]) * (c[0] - b[0])
            if (cr > 1e-12) pos = true else if (cr < -1e-12) neg = true
        }
        return !(pos && neg)
    }

    private fun dedupe(p: List<DoubleArray>): List<DoubleArray> {
        val r = ArrayList<DoubleArray>(p.size)
        for (q in p) {
            val l = r.lastOrNull()
            if (l == null || abs(l[0] - q[0]) > 1e-6 || abs(l[1] - q[1]) > 1e-6) r.add(q)
        }
        if (r.size > 2 && abs(r[0][0] - r.last()[0]) < 1e-6 && abs(r[0][1] - r.last()[1]) < 1e-6) r.removeAt(r.size - 1)
        return r
    }
}
