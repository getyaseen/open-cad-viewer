package com.juraijlabs.opencadviewer


/** Edits work on the raw DXF groups, so everything the app doesn't understand is kept untouched. */
object EntityOps {
    private val OCS = setOf("CIRCLE", "ARC", "LWPOLYLINE", "POLYLINE", "VERTEX", "TEXT", "ATTRIB", "INSERT", "SOLID", "TRACE", "HATCH")

    /** Codes 11-18 that are direction vectors, not points, for these types. */
    private fun isVector(type: String, code: Int) = when (type) {
        "ELLIPSE", "MTEXT", "XLINE", "RAY" -> code == 11 || code == 21
        "SPLINE" -> code == 12 || code == 22 || code == 13 || code == 23
        else -> false
    }

    fun fmt(v: Double): String {
        val t = trimmed(v, 10)
        return if (t == "-0") "0" else t
    }

    fun translate(e: Entity, dx: Double, dy: Double): Entity {
        val out = ArrayList<DxfPair>(e.raw.size)
        val parentFlip = e.subs[0].d(230, 1.0) < 0
        for (sub in e.subs) {
            val flip = if (sub.type == "VERTEX") parentFlip else sub.d(230, 1.0) < 0
            val ocs = sub.type in OCS
            for (q in sub.p) {
                val c = q.code
                if ((c in 10..18 || c in 20..28) && !isVector(sub.type, c)) {
                    val v = q.value.trim().toDoubleOrNull()
                    if (v != null) {
                        val d = if (c >= 20) dy else if (ocs && flip) -dx else dx
                        out.add(DxfPair(c, fmt(v + d)))
                        continue
                    }
                }
                out.add(q)
            }
        }
        return Entity(out)
    }

    fun copy(doc: CadDocument, e: Entity, dx: Double, dy: Double): Entity {
        val moved = translate(e, dx, dy)
        if (!doc.usesHandles || moved.subs[0].s(5) == null) return moved
        val out = ArrayList<DxfPair>(moved.raw.size)
        var first = ""
        for ((k, sub) in moved.subs.withIndex()) {
            val h = doc.newHandle()
            if (k == 0) first = h
            var in102 = false
            var ownerDone = false
            for (q in sub.p) {
                if (q.code == 102) { in102 = q.value.trim().startsWith("{"); continue }
                if (in102 || q.code == 360) continue
                when (q.code) {
                    5 -> out.add(DxfPair(5, h))
                    330 -> if (k > 0 && !ownerDone) { out.add(DxfPair(330, first)); ownerDone = true } else out.add(q)
                    else -> out.add(q)
                }
            }
        }
        return Entity(out)
    }

    private fun head(doc: CadDocument, type: String, layer: String, color: Int?): ArrayList<DxfPair> {
        val l = arrayListOf(DxfPair(0, type))
        if (doc.usesHandles) l.add(DxfPair(5, doc.newHandle()))
        if (!doc.isR12) {
            doc.msOwner?.let { l.add(DxfPair(330, it)) }
            l.add(DxfPair(100, "AcDbEntity"))
        }
        l.add(DxfPair(8, layer))
        if (color != null) l.add(DxfPair(62, color.toString()))
        return l
    }

    private fun ArrayList<DxfPair>.xyz(cx: Int, x: Double, y: Double) {
        add(DxfPair(cx, fmt(x))); add(DxfPair(cx + 10, fmt(y))); add(DxfPair(cx + 20, "0"))
    }

    fun line(doc: CadDocument, x1: Double, y1: Double, x2: Double, y2: Double, layer: String, color: Int?): Entity {
        val l = head(doc, "LINE", layer, color)
        if (!doc.isR12) l.add(DxfPair(100, "AcDbLine"))
        l.xyz(10, x1, y1); l.xyz(11, x2, y2)
        return Entity(l)
    }

    fun circle(doc: CadDocument, x: Double, y: Double, r: Double, layer: String, color: Int?): Entity {
        val l = head(doc, "CIRCLE", layer, color)
        if (!doc.isR12) l.add(DxfPair(100, "AcDbCircle"))
        l.xyz(10, x, y)
        l.add(DxfPair(40, fmt(r)))
        return Entity(l)
    }

    fun text(doc: CadDocument, x: Double, y: Double, h: Double, str: String, layer: String, color: Int?): Entity {
        val l = head(doc, "TEXT", layer, color)
        if (!doc.isR12) l.add(DxfPair(100, "AcDbText"))
        l.xyz(10, x, y)
        l.add(DxfPair(40, fmt(h)))
        l.add(DxfPair(1, str.replace('\n', ' ').replace('\r', ' ')))
        if (!doc.isR12) l.add(DxfPair(100, "AcDbText"))
        return Entity(l)
    }

    /** pts = x0,y0,x1,y1,... in world coordinates */
    fun polyline(doc: CadDocument, pts: DoubleArray, layer: String, color: Int?): Entity {
        val n = pts.size / 2
        if (doc.isR12) {
            val l = head(doc, "POLYLINE", layer, color)
            l.add(DxfPair(66, "1")); l.xyz(10, 0.0, 0.0); l.add(DxfPair(70, "0"))
            for (k in 0 until n) {
                l.addAll(head(doc, "VERTEX", layer, color))
                l.xyz(10, pts[2 * k], pts[2 * k + 1])
            }
            l.addAll(head(doc, "SEQEND", layer, color))
            return Entity(l)
        }
        val l = head(doc, "LWPOLYLINE", layer, color)
        l.add(DxfPair(100, "AcDbPolyline"))
        l.add(DxfPair(90, n.toString()))
        l.add(DxfPair(70, "0"))
        for (k in 0 until n) {
            l.add(DxfPair(10, fmt(pts[2 * k]))); l.add(DxfPair(20, fmt(pts[2 * k + 1])))
        }
        return Entity(l)
    }
}

object DxfWriter {
    /** True when this drawing's DXF is written as UTF-8 (AutoCAD 2007 and newer); else Windows-1252. */
    fun isUtf8(doc: CadDocument) = doc.versionNum >= 1021

    /** Writes the DXF as text chunks (about 64 KB each); the caller encodes them (see [isUtf8]). */
    @Throws(DxfException::class)
    fun writeText(doc: CadDocument, entities: List<Entity>, sink: (String) -> Unit) {
        if (doc.entStart < 0 || doc.entEnd < 0) throw DxfException("This drawing has no ENTITIES section, so it can't be saved.")
        val extra = extraLayers(doc, entities)
        val utf8 = isUtf8(doc)
        val sb = StringBuilder(70000)
        fun put(q: DxfPair) {
            sb.append(q.code.toString().padStart(3)).append("\r\n")
            sb.append(if (utf8) q.value else esc(q.value)).append("\r\n")
            if (sb.length > 65536) { sink(sb.toString()); sb.clear() }
        }
        val pairs = doc.pairs
        for (i in 0 until doc.entStart) {
            if (i == doc.layerEndTabIdx) extra.forEach { put(it) }
            if (i == doc.handSeedIdx) put(DxfPair(5, doc.handSeed.toString(16).uppercase()))
            else put(pairs[i])
        }
        for (e in entities) for (q in e.raw) put(q)
        for (i in doc.entEnd until pairs.size) put(pairs[i])
        if (sb.isNotEmpty()) sink(sb.toString())
    }

    /** Writes the DXF as encoded bytes. */
    @Throws(DxfException::class)
    fun write(doc: CadDocument, entities: List<Entity>, sink: (ByteArray) -> Unit) {
        val utf8 = isUtf8(doc)
        writeText(doc, entities) { sink(if (utf8) it.encodeToByteArray() else Cp1252.encode(it)) }
    }

    /** Characters Windows-1252 can't hold are written as AutoCAD \U+XXXX codes. */
    private fun esc(v: String): String {
        var ok = true
        for (ch in v) if (Cp1252.byteOf(ch) < 0) { ok = false; break }
        if (ok) return v
        val sb = StringBuilder()
        for (ch in v) {
            if (Cp1252.byteOf(ch) >= 0) sb.append(ch) else sb.append("\\U+").append(hex4(ch.code))
        }
        return sb.toString()
    }

    /** New layers (like MARKUP) are cloned from layer "0" so AutoCAD gets a complete table record. */
    private fun extraLayers(doc: CadDocument, entities: List<Entity>): List<DxfPair> {
        val res = ArrayList<DxfPair>()
        if (doc.layerEndTabIdx < 0) return res
        val used = entities.map { it.layerName }.toHashSet()
        for ((name, aci) in doc.addedLayers) {
            if (name !in used) continue
            val tpl = doc.layer0Pairs
            if (doc.isR12 || tpl == null) {
                res.add(DxfPair(0, "LAYER")); res.add(DxfPair(2, name)); res.add(DxfPair(70, "0"))
                res.add(DxfPair(62, aci.toString())); res.add(DxfPair(6, "CONTINUOUS"))
                continue
            }
            var in102 = false
            for (q in tpl) {
                if (q.code == 102) { in102 = q.value.trim().startsWith("{"); continue }
                if (in102 || q.code == 360) continue
                res.add(
                    when (q.code) {
                        5 -> DxfPair(5, doc.newHandle())
                        2 -> DxfPair(2, name)
                        62 -> DxfPair(62, aci.toString())
                        70 -> DxfPair(70, "0")
                        else -> q
                    }
                )
            }
        }
        return res
    }
}
