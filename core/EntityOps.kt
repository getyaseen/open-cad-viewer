package com.juraijlabs.opencadviewer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin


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

    /**
     * Rotates (degrees, anticlockwise) and scales an entity about a base point, editing its DXF groups:
     * points, direction vectors, angles, radii/heights and block scales. Mirrored (OCS) objects are handled.
     */
    fun transform(e: Entity, bx: Double, by: Double, angDeg: Double, sc: Double): Entity {
        val rad = angDeg * PI / 180
        val cs = cos(rad); val sn = sin(rad)
        val out = ArrayList<DxfPair>(e.raw.size)
        val parentFlip = e.subs[0].d(230, 1.0) < 0
        for (sub in e.subs) {
            val t = sub.type
            val flip = (if (t == "VERTEX") parentFlip else sub.d(230, 1.0) < 0) && t in OCS
            val p = sub.p
            var i = 0
            var edge = 0 // hatch edge type (72), to tell ellipse-axis vectors from end points
            while (i < p.size) {
                val q = p[i]
                val c = q.code
                if (t == "HATCH" && c == 72) edge = q.value.trim().toIntOrNull() ?: 0
                // x/y pairs (codes 10..18 followed by 20..28)
                if (c in 10..18 && i + 1 < p.size && p[i + 1].code == c + 10) {
                    val x0 = q.value.trim().toDoubleOrNull()
                    val y0 = p[i + 1].value.trim().toDoubleOrNull()
                    if (x0 != null && y0 != null) {
                        val vector = isVector(t, c) || (t == "HATCH" && c == 11 && edge == 3) ||
                            ((t == "WIPEOUT" || t == "IMAGE") && (c == 11 || c == 12))
                        var x = if (flip) -x0 else x0
                        val y = y0
                        val rx: Double; val ry: Double
                        if (vector) {
                            rx = (x * cs - y * sn) * sc; ry = (x * sn + y * cs) * sc
                        } else {
                            val dx = x - bx; val dy = y - by
                            rx = bx + (dx * cs - dy * sn) * sc; ry = by + (dx * sn + dy * cs) * sc
                        }
                        x = if (flip) -rx else rx
                        out.add(DxfPair(c, fmt(x))); out.add(DxfPair(c + 10, fmt(ry)))
                        i += 2
                        continue
                    }
                }
                // hatch pattern lines: base point (43,44) and offset vector (45,46)
                if (t == "HATCH" && (c == 43 || c == 45) && i + 1 < p.size && p[i + 1].code == c + 1) {
                    val x0 = q.value.trim().toDoubleOrNull()
                    val y0 = p[i + 1].value.trim().toDoubleOrNull()
                    if (x0 != null && y0 != null) {
                        val x = if (flip) -x0 else x0
                        var rx: Double; val ry: Double
                        if (c == 45) { rx = (x * cs - y0 * sn) * sc; ry = (x * sn + y0 * cs) * sc }
                        else { val dx = x - bx; val dy = y0 - by; rx = bx + (dx * cs - dy * sn) * sc; ry = by + (dx * sn + dy * cs) * sc }
                        if (flip) rx = -rx
                        out.add(DxfPair(c, fmt(rx))); out.add(DxfPair(c + 1, fmt(ry)))
                        i += 2
                        continue
                    }
                }
                val v = q.value.trim().toDoubleOrNull()
                if (v != null) {
                    val dAng = if (flip) -angDeg else angDeg
                    val isAngle = when (t) {
                        "ARC" -> c == 50 || c == 51
                        "TEXT", "ATTRIB", "ATTDEF", "MTEXT", "INSERT" -> c == 50
                        "DIMENSION" -> c == 50 || c == 51 || c == 53
                        "HATCH" -> c == 52 || c == 53 || ((edge == 2 || edge == 3) && (c == 50 || c == 51))
                        else -> false
                    }
                    if (isAngle) { out.add(DxfPair(c, fmt(v + dAng))); i++; continue }
                    val isLength = when (t) {
                        "CIRCLE", "ARC" -> c == 40
                        "TEXT", "ATTRIB", "ATTDEF" -> c == 40
                        "MTEXT" -> c == 40 || c == 41
                        "INSERT" -> c == 41 || c == 42 || c == 43
                        "LWPOLYLINE" -> c == 40 || c == 41 || c == 43
                        "HATCH" -> c == 41 || c == 49 || (edge == 2 && c == 40)
                        else -> false
                    }
                    if (isLength && sc != 1.0) { out.add(DxfPair(c, fmt(v * sc))); i++; continue }
                }
                out.add(q)
                i++
            }
        }
        return Entity(out)
    }

    /** Sets the AutoCAD colour (ACI 1..255, or 256 = ByLayer) of an entity's main record. */
    fun setColor(e: Entity, aci: Int): Entity {
        val out = ArrayList<DxfPair>(e.raw.size + 1)
        var first = true
        var done = false
        for (q in e.raw) {
            if (q.code == 0 && out.isNotEmpty()) first = false
            if (first && (q.code == 62 || q.code == 420 || q.code == 430)) continue
            out.add(q)
            if (first && !done && q.code == 8) { out.add(DxfPair(62, aci.toString())); done = true }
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

    /** pts = x0,y0,x1,y1,... in world coordinates; bulges (optional) one per vertex for arc segments. */
    fun polyline(doc: CadDocument, pts: DoubleArray, layer: String, color: Int?,
                 closed: Boolean = false, bulges: DoubleArray? = null): Entity {
        val n = pts.size / 2
        if (doc.isR12) {
            val l = head(doc, "POLYLINE", layer, color)
            l.add(DxfPair(66, "1")); l.xyz(10, 0.0, 0.0); l.add(DxfPair(70, if (closed) "1" else "0"))
            for (k in 0 until n) {
                l.addAll(head(doc, "VERTEX", layer, color))
                l.xyz(10, pts[2 * k], pts[2 * k + 1])
                bulges?.getOrNull(k)?.let { if (it != 0.0) l.add(DxfPair(42, fmt(it))) }
            }
            l.addAll(head(doc, "SEQEND", layer, color))
            return Entity(l)
        }
        val l = head(doc, "LWPOLYLINE", layer, color)
        l.add(DxfPair(100, "AcDbPolyline"))
        l.add(DxfPair(90, n.toString()))
        l.add(DxfPair(70, if (closed) "1" else "0"))
        for (k in 0 until n) {
            l.add(DxfPair(10, fmt(pts[2 * k]))); l.add(DxfPair(20, fmt(pts[2 * k + 1])))
            bulges?.getOrNull(k)?.let { if (it != 0.0) l.add(DxfPair(42, fmt(it))) }
        }
        return Entity(l)
    }

    /** Filled triangle (arrow heads), as a SOLID. */
    fun solid(doc: CadDocument, x1: Double, y1: Double, x2: Double, y2: Double, x3: Double, y3: Double, layer: String, color: Int?): Entity {
        val l = head(doc, "SOLID", layer, color)
        if (!doc.isR12) l.add(DxfPair(100, "AcDbTrace"))
        l.xyz(10, x1, y1); l.xyz(11, x2, y2); l.xyz(12, x3, y3); l.xyz(13, x3, y3)
        return Entity(l)
    }

    /** Rotated text, centred on (x, y) when [centred]. */
    fun textAt(doc: CadDocument, x: Double, y: Double, h: Double, str: String, rotDeg: Double, centred: Boolean,
               layer: String, color: Int?): Entity {
        val l = head(doc, "TEXT", layer, color)
        if (!doc.isR12) l.add(DxfPair(100, "AcDbText"))
        l.xyz(10, x, y)
        l.add(DxfPair(40, fmt(h)))
        l.add(DxfPair(1, str.replace('\n', ' ')))
        if (rotDeg != 0.0) l.add(DxfPair(50, fmt(rotDeg)))
        if (centred) { l.add(DxfPair(72, "1")); l.xyz(11, x, y) }
        if (!doc.isR12) l.add(DxfPair(100, "AcDbText"))
        if (centred) l.add(DxfPair(73, "0"))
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
