package com.juraijlabs.opencadviewer

import kotlin.math.abs

object DxfReader {

    /** Reads a DXF from its raw bytes (UTF-8 or Windows-1252). */
    @Throws(DxfException::class)
    fun read(bytes: ByteArray): CadDocument {
        if (bytes.size >= 22 && bytes.copyOfRange(0, 18).decodeToString() == "AutoCAD Binary DXF") return readBinary(bytes)
        val (text, utf8) = decodeDxf(bytes)
        return readText(text, utf8)
    }

    /** A new, empty drawing in millimetres (DXF R12, which every AutoCAD opens), ready to draw on. */
    fun blank(): CadDocument {
        val sb = StringBuilder()
        fun g(c: Int, v: String) { sb.append(c).append('\n').append(v).append('\n') }
        g(0, "SECTION"); g(2, "HEADER")
        g(9, "\$ACADVER"); g(1, "AC1009")
        g(9, "\$INSUNITS"); g(70, "4")
        g(9, "\$EXTMIN"); g(10, "0.0"); g(20, "0.0"); g(30, "0.0")
        g(9, "\$EXTMAX"); g(10, "10000.0"); g(20, "7000.0"); g(30, "0.0")
        g(0, "ENDSEC")
        g(0, "SECTION"); g(2, "TABLES")
        g(0, "TABLE"); g(2, "LTYPE"); g(70, "1")
        g(0, "LTYPE"); g(2, "CONTINUOUS"); g(70, "0"); g(3, "Solid line"); g(72, "65"); g(73, "0"); g(40, "0.0")
        g(0, "ENDTAB")
        g(0, "TABLE"); g(2, "LAYER"); g(70, "1")
        g(0, "LAYER"); g(2, "0"); g(70, "0"); g(62, "7"); g(6, "CONTINUOUS")
        g(0, "ENDTAB")
        g(0, "TABLE"); g(2, "STYLE"); g(70, "1")
        g(0, "STYLE"); g(2, "STANDARD"); g(70, "0"); g(40, "0.0"); g(41, "1.0"); g(50, "0.0"); g(71, "0"); g(42, "2.5"); g(3, "txt"); g(4, "")
        g(0, "ENDTAB")
        g(0, "ENDSEC")
        g(0, "SECTION"); g(2, "BLOCKS"); g(0, "ENDSEC")
        g(0, "SECTION"); g(2, "ENTITIES"); g(0, "ENDSEC")
        g(0, "EOF")
        return readText(sb.toString(), true)
    }

    /** Reads DXF text that the caller has already decoded. */
    @Throws(DxfException::class)
    fun readText(decoded: String, utf8: Boolean): CadDocument {
        val text = if (decoded.startsWith("\uFEFF")) decoded.substring(1) else decoded
        val pairs = ArrayList<DxfPair>(text.length / 10)
        val pool = PairPool()
        var pos = 0
        var lineNo = 0
        val len = text.length
        fun nextLine(): String? {
            if (pos >= len) return null
            var e = text.indexOf('\n', pos)
            if (e < 0) e = len
            var end = e
            if (end > pos && text[end - 1] == '\r') end--
            val s = text.substring(pos, end)
            pos = e + 1
            lineNo++
            return s
        }
        var badLines = 0
        var firstBad = ""
        while (true) {
            // group code line, read in place (no string made for it)
            if (pos >= len) break
            var e0 = text.indexOf('\n', pos)
            if (e0 < 0) e0 = len
            var a0 = pos; var b0 = e0
            while (a0 < b0 && text[a0] <= ' ') a0++
            while (b0 > a0 && text[b0 - 1] <= ' ') b0--
            var code: Int? = null
            if (a0 < b0 && b0 - a0 <= 6) {
                var k = a0; var neg = false
                if (text[k] == '-') { neg = true; k++ }
                var v = 0; var ok = k < b0
                while (k < b0) { val dg = text[k] - '0'; if (dg < 0 || dg > 9) { ok = false; break }; v = v * 10 + dg; k++ }
                if (ok) code = if (neg) -v else v
            }
            if (code != null) { pos = e0 + 1; lineNo++ }
            if (code == null && a0 >= b0) { pos = e0 + 1; lineNo++; continue }
            val c = if (code == null) nextLine() ?: break else ""
            val ct = if (code == null) c.trim() else ""
            if (code == null) {
                // Usually a text value that contains a line break: join it back onto the previous value.
                if (pairs.isEmpty()) {
                    throw DxfException("This file is not a DXF drawing (line 1 starts with \"${ct.take(40)}\").")
                }
                badLines++
                if (firstBad.isEmpty()) firstBad = "line $lineNo: \"${ct.take(40)}\""
                if (badLines > 5000) {
                    throw DxfException("This DXF file is damaged or in an unknown format (first problem at $firstBad).")
                }
                val last = pairs.removeAt(pairs.size - 1)
                pairs.add(DxfPair(last.code, last.value + "\n" + c))
                continue
            }
            // value line: equal (code, value) pairs are shared (most values repeat), which saves a lot of memory
            if (pos >= len) break
            var e1 = text.indexOf('\n', pos)
            if (e1 < 0) e1 = len
            var end1 = e1
            if (end1 > pos && text[end1 - 1] == '\r') end1--
            val pr = pool.get(code, text, pos, end1)
            pos = e1 + 1; lineNo++
            pairs.add(pr)
            if (code == 0 && pr.value.trim() == "EOF") break
        }
        if (pairs.none { it.code == 0 && it.value.trim() == "SECTION" }) {
            throw DxfException("No drawing data found in this file" + (if (firstBad.isNotEmpty()) " (first problem at $firstBad)." else "."))
        }
        if (pairs.isEmpty()) throw DxfException("The file is empty.")
        return build(pairs)
    }

    /** Builds the drawing from its (code, value) pairs, read from text or binary DXF. */
    @Throws(DxfException::class)
    private fun build(pairs: ArrayList<DxfPair>): CadDocument {

        var version = "AC1009"
        var handSeedIdx = -1
        var handSeed = 0L
        var units = 0
        var extMin: DoubleArray? = null
        var extMax: DoubleArray? = null
        val layers = LinkedHashMap<String, Layer>()
        var layerEnd = -1
        var layer0: List<DxfPair>? = null
        var msOwner: String? = null
        val blocks = HashMap<String, Block>()
        var entities = ArrayList<Entity>()
        var entStart = -1
        var entEnd = -1
        var ltscale = 1.0
        var tilemode = 1
        val ltypes = HashMap<String, DoubleArray>()
        val styleWidth = HashMap<String, Double>()
        val brNames = HashMap<String, String>()
        val layerHandles = HashMap<String, String>()
        class LayoutRec(val name: String, val order: Int, val br: String, val limits: DoubleArray?)
        val layoutRecs = ArrayList<LayoutRec>()
        val dicts = HashMap<String, HashMap<String, String>>()
        val filters = HashMap<String, Sub>()

        val n = pairs.size
        var i = 0
        while (i < n) {
            val p = pairs[i]
            if (p.code == 0 && p.value.trim() == "SECTION" && i + 1 < n) {
                val name = pairs[i + 1].value.trim()
                i += 2
                when (name) {
                    "HEADER" -> {
                        while (i < n && !isEnd(pairs[i])) {
                            val q = pairs[i]
                            if (q.code == 9 && i + 1 < n) {
                                when (q.value.trim()) {
                                    "\$ACADVER" -> version = pairs[i + 1].value.trim()
                                    "\$HANDSEED" -> {
                                        handSeedIdx = i + 1
                                        handSeed = pairs[i + 1].value.trim().toLongOrNull(16) ?: 0L
                                    }
                                    "\$INSUNITS" -> units = pairs[i + 1].value.trim().toIntOrNull() ?: 0
                                    "\$EXTMIN" -> extMin = readPt(pairs, i + 1)
                                    "\$EXTMAX" -> extMax = readPt(pairs, i + 1)
                                    "\$TILEMODE" -> tilemode = pairs[i + 1].value.trim().toIntOrNull() ?: 1
                                    "\$LTSCALE" -> ltscale = FastNum.parse(pairs[i + 1].value)?.takeIf { it > 0 } ?: 1.0
                                }
                            }
                            i++
                        }
                    }
                    "TABLES" -> {
                        while (i < n && !isEnd(pairs[i])) {
                            val q = pairs[i]
                            if (q.code == 0 && q.value.trim() == "TABLE") {
                                val tname = if (i + 1 < n && pairs[i + 1].code == 2) pairs[i + 1].value.trim() else ""
                                i++
                                while (i < n && pairs[i].code != 0) i++
                                while (i < n && !isEndTab(pairs[i]) && !isEnd(pairs[i])) {
                                    val st = i
                                    val etype = pairs[i].value.trim()
                                    i++
                                    while (i < n && pairs[i].code != 0) i++
                                    val entry = pairs.subList(st, i)
                                    val sub = Sub(etype, entry)
                                    if (tname == "LAYER" && etype == "LAYER") {
                                        val nm = sub.s(2)?.trim()
                                        if (nm != null) {
                                            val c = sub.i(62, 7)
                                            val fl = sub.i(70)
                                            val tc = sub.s(420)?.trim()?.toIntOrNull()?.let { it or 0xFF000000.toInt() }
                                            val aci = abs(c).let { if (it == 0) 7 else it }
                                            val ly = Layer(nm, aci, tc, c >= 0 && (fl and 1) == 0)
                                            ly.linetype = sub.s(6)?.trim()?.uppercase() ?: "CONTINUOUS"
                                            ly.frozen = (fl and 1) != 0
                                            layers[nm] = ly
                                            sub.s(5)?.trim()?.let { layerHandles[it] = nm }
                                            if (nm == "0") layer0 = entry
                                        }
                                    } else if (tname == "BLOCK_RECORD" && etype == "BLOCK_RECORD") {
                                        val bn = sub.s(2)?.trim()
                                        val h = sub.s(5)?.trim()
                                        if (bn != null && h != null) brNames[h] = bn
                                        if (bn?.equals("*Model_Space", ignoreCase = true) == true) msOwner = h
                                    } else if (tname == "LTYPE" && etype == "LTYPE") {
                                        val nm = sub.s(2)?.trim()?.uppercase()
                                        if (nm != null) {
                                            val dl = ArrayList<Double>()
                                            for (q in entry) if (q.code == 49) dl.add(FastNum.parse(q.value) ?: 0.0)
                                            if (dl.isNotEmpty() && dl.any { it != 0.0 }) ltypes[nm] = dl.toDoubleArray()
                                        }
                                    } else if (tname == "STYLE" && etype == "STYLE") {
                                        val nm = sub.s(2)?.trim()?.uppercase()
                                        val wf = sub.d(41, 1.0)
                                        if (nm != null && wf > 0) styleWidth[nm] = wf
                                    }
                                }
                                if (i < n && isEndTab(pairs[i])) {
                                    if (tname == "LAYER") layerEnd = i
                                    i++
                                }
                            } else i++
                        }
                    }
                    "BLOCKS" -> {
                        while (i < n && !isEnd(pairs[i])) {
                            val q = pairs[i]
                            if (q.code == 0 && q.value.trim() == "BLOCK") {
                                val st = i
                                i++
                                while (i < n && pairs[i].code != 0) i++
                                val hdr = Sub("BLOCK", pairs.subList(st, i))
                                val bname = hdr.s(2)?.trim() ?: ""
                                val r = readEntities(pairs, i) { t -> t == "ENDBLK" || t == "ENDSEC" }
                                i = r.second
                                blocks[bname] = Block(bname, hdr.d(10), hdr.d(20), r.first)
                                if (i < n && pairs[i].value.trim() == "ENDBLK") i++
                            } else i++
                        }
                    }
                    "ENTITIES" -> {
                        entStart = i
                        val r = readEntities(pairs, i) { t -> t == "ENDSEC" }
                        entities = r.first
                        i = r.second
                        entEnd = i
                    }
                    "OBJECTS" -> {
                        while (i < n && !isEnd(pairs[i])) {
                            val q = pairs[i]
                            if (q.code == 0 && q.value.trim() == "LAYOUT") {
                                val st = i
                                i++
                                while (i < n && pairs[i].code != 0) i++
                                val o = pairs.subList(st, i)
                                val sub = Sub("LAYOUT", o)
                                val k = o.indexOfFirst { it.code == 100 && it.value.trim() == "AcDbLayout" }
                                val br = if (k >= 0) o.subList(k, o.size).firstOrNull { it.code == 330 }?.value?.trim() else null
                                val ls = if (k >= 0) Sub("L", o.subList(k, o.size)) else sub
                                val name = ls.s(1)?.trim()?.ifEmpty { null } ?: "Layout"
                                val lim = if (k >= 0) doubleArrayOf(ls.d(10), ls.d(20), ls.d(11), ls.d(21)) else null
                                if (br != null && !name.equals("Model", true)) layoutRecs.add(LayoutRec(name, ls.i(71), br, lim))
                            } else if (q.code == 0 && (q.value.trim() == "DICTIONARY" || q.value.trim() == "SPATIAL_FILTER")) {
                                val st = i
                                i++
                                while (i < n && pairs[i].code != 0) i++
                                val o = pairs.subList(st, i)
                                val h = o.firstOrNull { it.code == 5 }?.value?.trim()
                                if (h != null) {
                                    if (q.value.trim() == "SPATIAL_FILTER") filters[h] = Sub("SPATIAL_FILTER", o)
                                    else {
                                        val m = HashMap<String, String>()
                                        var key: String? = null
                                        for (x in o) when (x.code) {
                                            3 -> key = x.value.trim()
                                            350, 360 -> if (key != null) { m[key!!] = x.value.trim(); key = null }
                                        }
                                        dicts[h] = m
                                    }
                                }
                            } else i++
                        }
                    }
                    else -> while (i < n && !isEnd(pairs[i])) i++
                }
            } else i++
        }

        // Origin: centre of the drawing, so float coordinates stay precise on big site plans.
        var ox = 0.0
        var oy = 0.0
        val mn = extMin
        val mx = extMax
        if (mn != null && mx != null && ok(mn) && ok(mx) && mx[0] >= mn[0] && mx[1] >= mn[1]) {
            ox = (mn[0] + mx[0]) / 2
            oy = (mn[1] + mx[1]) / 2
        } else {
            val msb = blocks.entries.firstOrNull { it.key.equals("*Model_Space", true) }?.value?.entities ?: emptyList()
            val first = (entities.filter { !it.paper } + msb + entities).firstOrNull { it.subs[0].has(10) }
            if (first != null) { ox = first.subs[0].d(10); oy = first.subs[0].d(20) }
        }

        // Make sure new handles never collide with existing ones.
        var maxH = 0L
        for (q in pairs) if (q.code == 5 || q.code == 105) {
            val h = q.value.trim().toLongOrNull(16) ?: continue
            if (h > maxH) maxH = h
        }
        if (handSeed <= maxH) handSeed = maxH + 1

        val doc = CadDocument(
            pairs, version, layers, blocks, entities, entStart, entEnd,
            handSeedIdx, handSeed, layerEnd, layer0, msOwner, units, ox, oy
        )
        doc.ltscale = ltscale
        doc.ltypes.putAll(ltypes)
        doc.styleWidth.putAll(styleWidth)
        doc.layerHandles.putAll(layerHandles)
        val paperEnts = entities.filter { it.paper }
        // XCLIP: a block reference's extension dictionary -> ACAD_FILTER -> SPATIAL -> SPATIAL_FILTER.
        for ((xd, m) in dicts) {
            val f = m["ACAD_FILTER"]?.let { dicts[it] }?.get("SPATIAL")?.let { filters[it] } ?: continue
            clipPolygon(f)?.let { doc.clips[xd] = it }
        }
        for (r in layoutRecs.sortedBy { it.order }) {
            val bn = brNames[r.br] ?: continue
            val ents = if (bn.equals("*Paper_Space", true)) paperEnts else blocks[bn]?.entities ?: emptyList()
            if (ents.isEmpty()) continue
            val lim = r.limits?.takeIf { it[2] - it[0] > 0 && it[3] - it[1] > 0 && it.all { v -> abs(v) < 1e9 } }
            val l = Layout(r.name, r.order, ents, lim)
            if (bn.equals("*Paper_Space", true)) { l.editable = true; doc.psOwner = r.br }
            doc.layouts.add(l)
            if (tilemode == 0 && bn.equals("*Paper_Space", true)) doc.startLayout = l
        }
        if (doc.layouts.isEmpty() && paperEnts.isNotEmpty()) {
            doc.layouts.add(Layout("Layout1", 1, paperEnts, null).also { it.editable = true })
            if (tilemode == 0) doc.startLayout = doc.layouts[0]
        }
        val model = entities.count { !it.paper }
        val paper = entities.size - model
        val msBlock = blocks.entries.firstOrNull { it.key.equals("*Model_Space", true) }?.value
        when {
            model > 0 -> if (paper > 0) doc.info = " (+$paper in layouts)"
            msBlock != null && msBlock.entities.isNotEmpty() -> {
                // Some converters store the drawing inside the *Model_Space block instead of ENTITIES.
                doc.entities = ArrayList(msBlock.entities)
                doc.info = " (from the model block)"
                doc.readOnlyReason = "This drawing's layout can't be saved back as DXF yet. You can still view, measure and share it."
            }
            paper > 0 -> {
                doc.showPaper = true
                doc.info = " (layout view: model space is empty)"
            }
            else -> doc.info = " • ${blocks.size} blocks, ${pairs.size} groups, sections: ${if (entStart < 0) "no ENTITIES" else "ENTITIES empty"}"
        }
        return doc
    }

    private fun ok(p: DoubleArray) = p.all { it.isFinite() && abs(it) < 1e12 }

    private fun isEnd(p: DxfPair) = p.code == 0 && p.value.trim() == "ENDSEC"
    private fun isEndTab(p: DxfPair) = p.code == 0 && p.value.trim() == "ENDTAB"

    private fun readPt(pairs: List<DxfPair>, from: Int): DoubleArray? {
        var x: Double? = null
        var y: Double? = null
        var k = from
        while (k < pairs.size && k < from + 4) {
            val q = pairs[k]
            if (q.code == 10) x = FastNum.parse(q.value)
            if (q.code == 20) y = FastNum.parse(q.value)
            if (q.code == 9 || q.code == 0) break
            k++
        }
        return if (x != null && y != null) doubleArrayOf(x, y) else null
    }

    /** Reads entities from [from] until a code-0 pair whose value matches [stop]. Returns (list, index of stop pair). */
    private fun readEntities(pairs: List<DxfPair>, from: Int, stop: (String) -> Boolean): Pair<ArrayList<Entity>, Int> {
        val n = pairs.size
        val list = ArrayList<Entity>()
        var i = from
        while (i < n && pairs[i].code != 0) i++
        while (i < n) {
            val p = pairs[i]
            val type = p.value.trim()
            if (p.code == 0 && stop(type)) break
            var j = i + 1
            var hasAttribs = false
            while (j < n && pairs[j].code != 0) {
                if (pairs[j].code == 66 && pairs[j].value.trim() == "1") hasAttribs = true
                j++
            }
            if (type == "POLYLINE" || (type == "INSERT" && hasAttribs)) {
                var k = j
                while (k < n) {
                    val t = pairs[k].value.trim()
                    if (t == "SEQEND") {
                        k++
                        while (k < n && pairs[k].code != 0) k++
                        break
                    } else if (t == "VERTEX" || t == "ATTRIB") {
                        k++
                        while (k < n && pairs[k].code != 0) k++
                    } else break
                }
                j = k
            }
            list.add(Entity(pairs.subList(i, j)))
            i = j
        }
        return Pair(list, i)
    }


    /**
     * Clip outline of an XCLIP (SPATIAL_FILTER), in block-definition coordinates: x0,y0,x1,y1,...
     * The stored points are mapped through the filter's "inverse insert" matrix (the first of the two
     * 3x4 matrices at the end). Two points mean a rectangle. Null when clipping is switched off.
     */
    private fun clipPolygon(f: Sub): DoubleArray? {
        if (f.i(71, 1) == 0) return null
        val px = ArrayList<Double>(); val py = ArrayList<Double>()
        val m40 = ArrayList<Double>()
        var afterNormal = false
        for (q in f.p) when (q.code) {
            10 -> if (!afterNormal) px.add(FastNum.parse(q.value) ?: 0.0)
            20 -> if (!afterNormal) py.add(FastNum.parse(q.value) ?: 0.0)
            210 -> afterNormal = true
            40 -> m40.add(FastNum.parse(q.value) ?: 0.0)
        }
        val n = minOf(px.size, py.size)
        if (n < 2) return null
        var xs = px.subList(0, n).toMutableList(); var ys = py.subList(0, n).toMutableList()
        if (n == 2) {
            val x0 = minOf(xs[0], xs[1]); val x1 = maxOf(xs[0], xs[1])
            val y0 = minOf(ys[0], ys[1]); val y1 = maxOf(ys[0], ys[1])
            xs = mutableListOf(x0, x1, x1, x0); ys = mutableListOf(y0, y0, y1, y1)
        }
        val inv = if (m40.size >= 24) m40.subList(m40.size - 24, m40.size - 12) else null
        val out = DoubleArray(xs.size * 2)
        for (k in xs.indices) {
            val x = xs[k]; val y = ys[k]
            out[2 * k] = if (inv != null) inv[0] * x + inv[1] * y + inv[3] else x
            out[2 * k + 1] = if (inv != null) inv[4] * x + inv[5] * y + inv[7] else y
        }
        return out
    }

    /**
     * Reads a binary DXF (as LibreDWG writes it straight from a DWG): no text to split or numbers to parse, so big
     * drawings open much faster. Value sizes follow the group code, as in AutoCAD / LibreDWG.
     */
    @Throws(DxfException::class)
    fun readBinary(b: ByteArray): CadDocument {
        val n = b.size
        var p = 22
        // R13 and older use one-byte group codes (255 + two bytes for big ones)
        val wide = n > p + 1 && b[p].toInt() == 0 && b[p + 1].toInt() == 0
        val pairs = ArrayList<DxfPair>(n / 12)
        val pool = BinPool()
        var utf8 = false
        var nextIsVer = false
        fun u8(i: Int) = b[i].toInt() and 0xFF
        fun i16(i: Int) = (u8(i) or (u8(i + 1) shl 8)).toShort().toInt()
        fun i32(i: Int) = u8(i) or (u8(i + 1) shl 8) or (u8(i + 2) shl 16) or (u8(i + 3) shl 24)
        fun i64(i: Int): Long { var v = 0L; for (k in 7 downTo 0) v = (v shl 8) or u8(i + k).toLong(); return v }
        try {
            while (p < n) {
                val code: Int
                if (wide) { code = i16(p); p += 2 }
                else { val c = u8(p); p++; if (c == 255) { code = i16(p); p += 2 } else code = c }
                val pr: DxfPair = when (binType(code)) {
                    'S' -> {
                        var e = p
                        while (e < n && b[e].toInt() != 0) e++
                        val v = pool.str(code, b, p, e, utf8)
                        p = e + 1
                        v
                    }
                    'D' -> { val v = pool.num(code, Double.fromBits(i64(p)), false); p += 8; v }
                    'h' -> { val v = pool.num(code, i16(p).toDouble(), true); p += 2; v }
                    'i' -> { val v = pool.num(code, i32(p).toDouble(), true); p += 4; v }
                    'q' -> { val v = pool.num(code, i64(p).toDouble(), true); p += 8; v }
                    'b' -> { val v = pool.num(code, u8(p).toDouble(), true); p += 1; v }
                    'B' -> {
                        val l = u8(p)
                        val sb = StringBuilder(l * 2)
                        for (k in 0 until l) { val x = u8(p + 1 + k); sb.append("0123456789ABCDEF"[x shr 4]).append("0123456789ABCDEF"[x and 15]) }
                        p += 1 + l
                        DxfPair(code, sb.toString())
                    }
                    else -> throw DxfException("This binary DXF has an unknown group code $code.")
                }
                if (nextIsVer && code == 1) {
                    val v = pr.value.trim()
                    utf8 = v.length >= 6 && v.startsWith("AC") && (v.substring(2).toIntOrNull() ?: 0) >= 1021
                }
                nextIsVer = code == 9 && pr.value == "\$ACADVER"
                pairs.add(pr)
                if (code == 0 && pr.value == "EOF") break
            }
        } catch (e: IndexOutOfBoundsException) {
            // cut short: keep what was read
        }
        if (pairs.none { it.code == 0 && it.value == "SECTION" }) throw DxfException("No drawing data found in this file.")
        return build(pairs)
    }

    /** Value kind of a group code: S text, D real, h int16, i int32, q int64, b byte, B binary chunk. */
    private fun binType(gc: Int): Char = when {
        gc < 0 -> 'S'
        gc <= 9 -> 'S'
        gc <= 59 -> 'D'
        gc <= 79 -> 'h'
        gc <= 99 -> 'i'
        gc <= 105 -> 'S'
        gc <= 109 -> '?'
        gc <= 149 -> 'D'
        gc <= 169 -> 'q'
        gc <= 179 -> 'h'
        gc <= 209 -> '?'
        gc <= 269 -> 'D'
        gc <= 289 -> 'h'
        gc <= 299 -> 'b'
        gc <= 309 -> 'S'
        gc <= 319 -> 'B'
        gc <= 369 -> 'S'
        gc <= 389 -> 'h'
        gc <= 399 -> 'S'
        gc <= 409 -> 'h'
        gc <= 419 -> 'S'
        gc <= 429 -> 'i'
        gc <= 439 -> 'S'
        gc <= 459 -> 'i'
        gc <= 469 -> 'D'
        gc <= 479 -> 'S'
        gc == 999 -> 'S'
        gc < 1000 -> '?'
        gc == 1004 -> 'B'
        gc <= 1009 -> 'S'
        gc <= 1059 -> 'D'
        gc <= 1070 -> 'h'
        gc == 1071 -> 'i'
        else -> '?'
    }

    /** Shares equal pairs from binary DXF: texts by their bytes, numbers by their value. */
    private class BinPool {
        private var keys = arrayOfNulls<DxfPair>(1 shl 16)
        private var count = 0

        fun str(code: Int, b: ByteArray, a: Int, e: Int, utf8: Boolean): DxfPair {
            val n = e - a
            var ascii = n <= 24
            if (ascii) for (k in a until e) if (b[k] < 0) { ascii = false; break }
            if (!ascii) {
                val v = if (utf8) b.decodeToString(a, e) else Cp1252.decode(b.copyOfRange(a, e))
                return DxfPair(code, v)
            }
            var h = code * 31 + n
            for (k in a until e) h = h * 31 + b[k]
            h = h xor (h ushr 16)
            val mask = keys.size - 1
            var i = h and mask
            while (true) {
                val x = keys[i] ?: break
                if (x.code == code && !x.isNum && x.value.length == n && same(b, a, x.value)) return x
                i = (i + 1) and mask
            }
            val sb = CharArray(n) { (b[a + it].toInt() and 0xFF).toChar() }
            val pr = DxfPair(code, sb.concatToString())
            put(i, pr)
            return pr
        }

        fun num(code: Int, v: Double, int: Boolean): DxfPair {
            val bits = v.toRawBits()
            var h = code * 31 + (bits xor (bits ushr 32)).toInt() + (if (int) 7 else 0)
            h = h xor (h ushr 16)
            val mask = keys.size - 1
            var i = h and mask
            while (true) {
                val x = keys[i] ?: break
                if (x.code == code && x.isNum && x.isInt == int && x.num.toRawBits() == bits) return x
                i = (i + 1) and mask
            }
            val pr = DxfPair.number(code, v, int)
            put(i, pr)
            return pr
        }

        private fun same(b: ByteArray, a: Int, s: String): Boolean {
            for (k in s.indices) if (b[a + k].toInt() != s[k].code) return false
            return true
        }

        private fun put(i: Int, pr: DxfPair) {
            keys[i] = pr
            if (++count * 2 > keys.size) {
                // too many to share (mostly unique coordinates): start a fresh table to keep it quick
                if (keys.size >= (1 shl 21)) { keys = arrayOfNulls(1 shl 16); count = 0; return }
                val old = keys
                keys = arrayOfNulls(old.size * 2)
                count = 0
                for (x in old) if (x != null) reinsert(x)
            }
        }

        private fun reinsert(x: DxfPair) {
            val mask = keys.size - 1
            var h: Int
            if (x.isNum) {
                val bits = x.num.toRawBits()
                h = x.code * 31 + (bits xor (bits ushr 32)).toInt() + (if (x.isInt) 7 else 0)
            } else {
                h = x.code * 31 + x.value.length
                for (ch in x.value) h = h * 31 + ch.code.toByte()
            }
            h = h xor (h ushr 16)
            var i = h and mask
            while (keys[i] != null) i = (i + 1) and mask
            keys[i] = x
            count++
        }
    }

    /** Shares equal short (code, value) pairs while reading, without making a string for repeats. */
    private class PairPool {
        private var keys = arrayOfNulls<DxfPair>(1 shl 16)
        private var count = 0

        fun get(code: Int, t: String, a: Int, b: Int): DxfPair {
            val n = b - a
            if (n > 24) return DxfPair(code, t.substring(a, b))
            var h = code * 31 + n
            for (k in a until b) h = h * 31 + t[k].code
            h = h xor (h ushr 16)
            var mask = keys.size - 1
            var i = h and mask
            while (true) {
                val e = keys[i] ?: break
                if (e.code == code && e.value.length == n && same(t, a, e.value, n)) return e
                i = (i + 1) and mask
            }
            val pr = DxfPair(code, t.substring(a, b))
            keys[i] = pr
            if (++count * 2 > keys.size) grow()
            return pr
        }

        private fun same(t: String, a: Int, v: String, n: Int): Boolean {
            for (k in 0 until n) if (t[a + k] != v[k]) return false
            return true
        }

        private fun grow() {
            val old = keys
            keys = arrayOfNulls(old.size * 2)
            val mask = keys.size - 1
            for (e in old) {
                if (e == null) continue
                var h = e.code * 31 + e.value.length
                for (ch in e.value) h = h * 31 + ch.code
                h = h xor (h ushr 16)
                var i = h and mask
                while (keys[i] != null) i = (i + 1) and mask
                keys[i] = e
            }
        }
    }
}
