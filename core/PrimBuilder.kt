package com.juraijlabs.opencadviewer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Converts DXF entities into flat drawing primitives (lines, fills, text) in local coordinates. */
class PrimBuilder(private val doc: CadDocument) {
    private var out = ArrayList<Prim>()

    private object Stop : RuntimeException()

    /** Dash pattern of the entity being drawn (local units), or null for a solid line. */
    private var curLt: DoubleArray? = null

    fun build(e: Entity, base: Mat2, allowPaper: Boolean): List<Prim> {
        out = ArrayList()
        if (!allowPaper && doc.hidden(e)) return out
        try {
            emit(e.subs, base, null, null, null, 0)
        } catch (ignored: Throwable) {
            // A broken entity should never stop the rest of the drawing from showing.
        }
        return out
    }

    private fun rad(deg: Double) = deg * PI / 180.0
    private fun num(q: DxfPair) = if (q.isNum) q.num else FastNum.parse(q.value) ?: 0.0

    private fun layerOf(s: Sub, inh: Layer?): Layer {
        val name = s.s(8)?.trim() ?: "0"
        return if (name == "0" && inh != null) inh else doc.layer(name)
    }

    private fun colorOf(s: Sub, layer: Layer, inh: Int?): Int {
        val base = s.s(420)?.trim()?.toIntOrNull()?.let { it or 0xFF000000.toInt() } ?: run {
            val c = s.i(62, 256)
            when {
                c == 0 -> inh ?: Aci.FG
                c >= 256 || c < 0 -> layer.color
                else -> Aci.rgb(c)
            }
        }
        // Transparency (code 440 = 0x020000AA, AA = opacity 0..255). Not applied to colour 7.
        val t = s.s(440)?.trim()?.toLongOrNull()?.toInt() ?: return base
        if ((t ushr 24) != 2 || base == Aci.FG || base == Aci.BG) return base
        val a = (t and 0xFF).coerceIn(25, 255)
        return (base and 0x00FFFFFF) or (a shl 24)
    }

    /** Object Coordinate System: for 2D work only the mirrored case (extrusion 0,0,-1) matters. */
    /**
     * Object Coordinate System (AutoCAD's arbitrary axis algorithm), seen from above: an object drawn in a plane
     * that is tilted or stands upright (extrusion 210/220/230 not 0,0,1) is projected onto the plan, as AutoCAD
     * and DWG FastView show it. An upright block (an elevation drawn inside a 3D model) collapses to its edge
     * instead of lying flat on the plan.
     */
    private fun ocs(m: Mat2, s: Sub): Mat2 {
        var nx = s.d(210, 0.0); var ny = s.d(220, 0.0); var nz = s.d(230, 1.0)
        val len = sqrt(nx * nx + ny * ny + nz * nz)
        if (len < 1e-12) return m
        nx /= len; ny /= len; nz /= len
        if (abs(nx) < 1e-12 && abs(ny) < 1e-12) return if (nz < 0) m * Mat2.s(-1.0, 1.0) else m
        // Ax = (|Nx| < 1/64 and |Ny| < 1/64 ? Wy : Wz) x N, normalised; Ay = N x Ax
        var ax: Double; var ay: Double; var az: Double
        if (abs(nx) < 1.0 / 64 && abs(ny) < 1.0 / 64) { ax = nz; ay = 0.0; az = -nx } // (0,1,0) x N
        else { ax = -ny; ay = nx; az = 0.0 } // (0,0,1) x N
        val al = sqrt(ax * ax + ay * ay + az * az)
        ax /= al; ay /= al; az /= al
        val bx = ny * az - nz * ay
        val by = nz * ax - nx * az
        // elevation: LWPOLYLINE keeps it in 38, the others as the Z of their first point
        val z = if (s.type == "LWPOLYLINE") s.d(38, 0.0) else s.d(30, 0.0)
        return m * Mat2(ax, ay, bx, by, z * nx, z * ny)
    }

    private fun line(layer: Layer, color: Int, f: FloatList, snaps: FloatArray) {
        if (f.n < 4) return
        val lt = curLt
        if (lt != null) {
            val segs = dash(f, lt)
            if (segs != null) { out.add(SegPrim(layer, color, segs, snaps)); return }
        }
        out.add(LinePrim(layer, color, f.toArray(), snaps))
    }

    /** Line type of an entity, scaled to local units; null = draw solid. */
    private fun ltOf(s: Sub, layer: Layer, inhLt: String?, m: Mat2): DoubleArray? {
        val pat = doc.ltypes[ltName(s, layer, inhLt)] ?: return null
        val k = doc.ltscale * s.d(48, 1.0) * sqrt(abs(m.det))
        if (k <= 0 || !k.isFinite()) return null
        return DoubleArray(pat.size) { pat[it] * k }
    }

    private fun ltName(s: Sub, layer: Layer, inhLt: String?): String {
        val name = s.s(6)?.trim()?.uppercase() ?: "BYLAYER"
        return when (name) { "BYLAYER" -> layer.linetype; "BYBLOCK" -> inhLt ?: "CONTINUOUS"; else -> name }
    }

    /** Cuts a polyline into dashes. Returns null when the pattern is too fine to show (drawn solid). */
    private fun dash(f: FloatList, pat: DoubleArray): FloatArray? {
        var period = 0.0
        for (v in pat) period += abs(v)
        if (period <= 0) return null
        var total = 0.0
        var k = 0
        while (k + 3 < f.n) { total += hypot((f.a[k + 2] - f.a[k]).toDouble(), (f.a[k + 3] - f.a[k + 1]).toDouble()); k += 2 }
        if (total / period > 20000) return null
        val o = FloatList(64)
        val dot = period * 0.01
        var idx = 0
        var rem = abs(pat[0])
        k = 0
        while (k + 3 < f.n) {
            val x0 = f.a[k].toDouble(); val y0 = f.a[k + 1].toDouble()
            val x1 = f.a[k + 2].toDouble(); val y1 = f.a[k + 3].toDouble()
            val len = hypot(x1 - x0, y1 - y0)
            k += 2
            if (len <= 0) continue
            val ux = (x1 - x0) / len; val uy = (y1 - y0) / len
            var pos = 0.0
            var guard = 0
            while (pos < len && guard++ < 100000) {
                val v = pat[idx]
                if (v == 0.0) {
                    o.add2((x0 + ux * pos).toFloat(), (y0 + uy * pos).toFloat())
                    o.add2((x0 + ux * (pos + dot)).toFloat(), (y0 + uy * (pos + dot)).toFloat())
                    idx = (idx + 1) % pat.size; rem = abs(pat[idx]); continue
                }
                val step = min(rem, len - pos)
                if (v > 0) {
                    o.add2((x0 + ux * pos).toFloat(), (y0 + uy * pos).toFloat())
                    o.add2((x0 + ux * (pos + step)).toFloat(), (y0 + uy * (pos + step)).toFloat())
                }
                pos += step
                rem -= step
                if (rem <= 1e-12) { idx = (idx + 1) % pat.size; rem = abs(pat[idx]) }
            }
        }
        return o.toArray()
    }

    private fun snapsOf(m: Mat2, vararg v: Double): FloatArray {
        val f = FloatList(v.size)
        var k = 0
        while (k + 1 < v.size) { f.pt(m, v[k], v[k + 1]); k += 2 }
        return f.toArray()
    }

    private fun arc(f: FloatList, m: Mat2, cx: Double, cy: Double, r: Double, a0: Double, a1: Double, includeStart: Boolean) {
        val sweep = a1 - a0
        val n = max(4, ceil(abs(sweep) / (2 * PI) * 96).toInt()).coerceAtMost(512)
        for (k in (if (includeStart) 0 else 1)..n) {
            val a = a0 + sweep * k / n
            f.pt(m, cx + r * cos(a), cy + r * sin(a))
        }
    }

    private fun bulgeSeg(f: FloatList, m: Mat2, x1: Double, y1: Double, x2: Double, y2: Double, b: Double) {
        if (abs(b) < 1e-9) { f.pt(m, x2, y2); return }
        val theta = 4 * atan(b)
        val dx = x2 - x1
        val dy = y2 - y1
        val k = (1 - b * b) / (4 * b)
        val cx = (x1 + x2) / 2 - dy * k
        val cy = (y1 + y2) / 2 + dx * k
        val r = hypot(x1 - cx, y1 - cy)
        val a0 = atan2(y1 - cy, x1 - cx)
        arc(f, m, cx, cy, r, a0, a0 + theta, false)
    }

    private fun polyOut(m: Mat2, xs: DList, ys: DList, bs: DList, closed: Boolean, layer: Layer, color: Int) {
        val n = xs.n
        if (n < 2) return
        val f = FloatList(n * 4)
        f.pt(m, xs[0], ys[0])
        val segs = if (closed) n else n - 1
        for (i in 0 until segs) {
            val j = (i + 1) % n
            bulgeSeg(f, m, xs[i], ys[i], xs[j], ys[j], bs[i])
        }
        val sn = FloatList(n * 4)
        for (i in 0 until n) sn.pt(m, xs[i], ys[i])
        // midpoints of straight segments
        for (i in 0 until segs) {
            val j = (i + 1) % n
            if (bs[i] == 0.0) sn.pt(m, (xs[i] + xs[j]) / 2, (ys[i] + ys[j]) / 2)
        }
        line(layer, color, f, sn.toArray())
    }

    private fun emit(subs: List<Sub>, m: Mat2, inhL: Layer?, inhC: Int?, inhLt: String?, depth: Int) {
        val s = subs[0]
        val layer = layerOf(s, inhL)
        val color = colorOf(s, layer, inhC)
        curLt = ltOf(s, layer, inhLt, m)
        val lt = ltName(s, layer, inhLt)
        when (s.type) {
            "LINE" -> {
                val f = FloatList(4)
                f.pt(m, s.d(10), s.d(20)); f.pt(m, s.d(11), s.d(21))
                // snap to both ends and the midpoint
                line(layer, color, f, floatArrayOf(f.a[0], f.a[1], f.a[2], f.a[3], (f.a[0] + f.a[2]) / 2, (f.a[1] + f.a[3]) / 2))
            }
            "CIRCLE" -> {
                val o = ocs(m, s)
                val cx = s.d(10); val cy = s.d(20); val r = s.d(40)
                val f = FloatList(200)
                arc(f, o, cx, cy, r, 0.0, 2 * PI, true)
                line(layer, color, f, snapsOf(o, cx, cy, cx + r, cy, cx - r, cy, cx, cy + r, cx, cy - r))
            }
            "ARC" -> {
                val o = ocs(m, s)
                val cx = s.d(10); val cy = s.d(20); val r = s.d(40)
                val a0 = rad(s.d(50))
                var a1 = rad(s.d(51))
                while (a1 <= a0) a1 += 2 * PI
                val f = FloatList(200)
                arc(f, o, cx, cy, r, a0, a1, true)
                line(layer, color, f, snapsOf(o, cx, cy, cx + r * cos(a0), cy + r * sin(a0), cx + r * cos(a1), cy + r * sin(a1)))
            }
            "LWPOLYLINE" -> {
                val xs = DList(); val ys = DList(); val bs = DList()
                for (q in s.p) when (q.code) {
                    10 -> { xs.add(num(q)); ys.add(0.0); bs.add(0.0) }
                    20 -> ys.setLast(num(q))
                    42 -> bs.setLast(num(q))
                }
                polyOut(ocs(m, s), xs, ys, bs, (s.i(70) and 1) != 0, layer, color)
            }
            "POLYLINE" -> {
                val fl = s.i(70)
                if ((fl and (16 or 64)) != 0) return // 3D meshes / polyface: not drawn in v1
                val o = if ((fl and 8) != 0) m else ocs(m, s)
                val xs = DList(); val ys = DList(); val bs = DList()
                for (v in subs) {
                    if (v.type != "VERTEX") continue
                    if ((v.i(70) and 16) != 0) continue // spline frame control point
                    xs.add(v.d(10)); ys.add(v.d(20)); bs.add(v.d(42))
                }
                polyOut(o, xs, ys, bs, (fl and 1) != 0, layer, color)
            }
            "TEXT", "ATTRIB" -> text(s, m, layer, color)
            "MTEXT" -> mtext(s, m, layer, color)
            "INSERT" -> insert(subs, m, layer, color, lt, inhL, inhC, inhLt, depth)
            "DIMENSION" -> {
                if (depth > 12) return
                val b = doc.blocks[s.s(2)?.trim() ?: ""] ?: return
                val bm = m * Mat2.t(s.d(12), s.d(22))
                for (be in b.entities) emit(be.subs, bm, layer, color, lt, depth + 1)
            }
            "ELLIPSE" -> ellipse(s, m, layer, color)
            "SPLINE" -> spline(s, m, layer, color)
            "SOLID", "TRACE" -> {
                val o = ocs(m, s)
                val x3 = if (s.has(13)) s.d(13) else s.d(12)
                val y3 = if (s.has(23)) s.d(23) else s.d(22)
                val f = FloatList(8)
                f.pt(o, s.d(10), s.d(20)); f.pt(o, s.d(11), s.d(21)); f.pt(o, x3, y3); f.pt(o, s.d(12), s.d(22))
                out.add(FillPrim(layer, color, listOf(f.toArray())))
            }
            "3DFACE" -> {
                val f = FloatList(10)
                f.pt(m, s.d(10), s.d(20)); f.pt(m, s.d(11), s.d(21)); f.pt(m, s.d(12), s.d(22))
                f.pt(m, s.d(13), s.d(23)); f.pt(m, s.d(10), s.d(20))
                line(layer, color, f, f.toArray())
            }
            "LEADER" -> {
                val f = FloatList(16)
                var x = 0.0
                for (q in s.p) when (q.code) {
                    10 -> x = num(q)
                    20 -> f.pt(m, x, num(q))
                }
                line(layer, color, f, f.toArray())
            }
            "HATCH" -> hatch(s, m, layer, color)
            "WIPEOUT" -> wipeout(s, m, layer)
        }
    }

    private fun insert(subs: List<Sub>, m: Mat2, layer: Layer, color: Int, lt: String, inhL: Layer?, inhC: Int?, inhLt: String?, depth: Int) {
        val s = subs[0]
        val b = doc.blocks[s.s(2)?.trim() ?: ""]
        // A block placed on a frozen layer shows nothing (AutoCAD rule), even its parts on other layers.
        if (layer.frozen && !layer.visible) return
        if (b != null && depth <= 12) {
            val o = ocs(m, s)
            val sx = s.d(41, 1.0)
            val sy = s.d(42, 1.0)
            val rot = rad(s.d(50))
            val cols = s.i(70, 1).coerceIn(1, 100)
            val rows = s.i(71, 1).coerceIn(1, 100)
            val cs = s.d(44)
            val rs = s.d(45)
            val pre = o * Mat2.t(s.d(10), s.d(20)) * Mat2.r(rot)
            val clip = if (doc.clips.isEmpty()) null else s.s(360)?.trim()?.let { doc.clips[it] }
            for (r in 0 until rows) for (c in 0 until cols) {
                val mi = pre * Mat2.t(c * cs, r * rs) * Mat2.s(sx, sy) * Mat2.t(-b.bx, -b.by)
                val start = out.size
                for (be in b.entities) {
                    if (be.type == "ATTDEF") continue
                    emit(be.subs, mi, layer, color, lt, depth + 1)
                }
                if (clip != null) {
                    // XCLIP: keep only what lies inside the clip outline (block coordinates -> drawing).
                    val poly = FloatArray(clip.size)
                    for (k in 0 until clip.size / 2) {
                        poly[2 * k] = mi.x(clip[2 * k], clip[2 * k + 1]).toFloat()
                        poly[2 * k + 1] = mi.y(clip[2 * k], clip[2 * k + 1]).toFloat()
                    }
                    Clipper.apply(out, start, poly)
                }
            }
        }
        for (a in subs.drop(1)) if (a.type == "ATTRIB") emit(listOf(a), m, inhL, inhC, inhLt, depth)
    }

    /** WIPEOUT: a mask painted in the background colour over what was drawn before it. */
    private fun wipeout(s: Sub, m: Mat2, layer: Layer) {
        val ix = s.d(10); val iy = s.d(20)
        val ux = s.d(11); val uy = s.d(21)
        val vx = s.d(12); val vy = s.d(22)
        val px = DList(); val py = DList()
        var seen = false
        for (q in s.p) {
            if (q.code == 14) { px.add(num(q)); py.add(0.0); seen = true }
            else if (q.code == 24 && seen) py.setLast(num(q))
        }
        var xs = px; var ys = py
        if (px.n == 2) { // rectangle given by two corners
            xs = DList(); ys = DList()
            xs.add(px[0]); ys.add(py[0]); xs.add(px[1]); ys.add(py[0]); xs.add(px[1]); ys.add(py[1]); xs.add(px[0]); ys.add(py[1])
        }
        if (xs.n < 3) {
            xs = DList(); ys = DList()
            xs.add(-0.5); ys.add(-0.5); xs.add(0.5); ys.add(-0.5); xs.add(0.5); ys.add(0.5); xs.add(-0.5); ys.add(0.5)
        }
        val f = FloatList(xs.n * 2)
        for (k in 0 until xs.n) {
            // pixel space: image is 1x1, origin at its top-left corner
            val a = xs[k] + 0.5; val b = 0.5 - ys[k]
            f.pt(m, ix + ux * a + vx * b, iy + uy * a + vy * b)
        }
        out.add(FillPrim(layer, Aci.BG, listOf(f.toArray())))
    }

    private fun text(s: Sub, m: Mat2, layer: Layer, color: Int) {
        if (s.type == "ATTRIB" && (s.i(70) and 1) != 0) return
        // AutoCAD 2018+ multiline attribute: the real text is an embedded MTEXT after "101 Embedded Object".
        if (s.type == "ATTRIB") {
            val k = s.p.indexOfFirst { it.code == 101 }
            if (k >= 0) { mtext(Sub("MTEXT", s.p.subList(k + 1, s.p.size)), m, layer, color); return }
        }
        val raw = s.s(1) ?: return
        val t = TextUtil.decode(raw)
        if (t.isBlank()) return
        val h = s.d(40, 1.0)
        val rot = rad(s.d(50))
        val styleWf = doc.styleWidth[s.s(7)?.trim()?.uppercase() ?: "STANDARD"] ?: 1.0
        var wf = s.d(41, styleWf)
        if (wf <= 0) wf = 1.0
        val hj = s.i(72)
        val vj = if (s.type == "ATTRIB") s.i(74) else s.i(73)
        // AutoCAD saves the computed start of aligned text in 10 and the alignment point in 11. Their distance
        // gives the text's real width in AutoCAD's font; drawing from 10 stretched to that width puts the text
        // exactly where AutoCAD (and DWG FastView) shows it, even with a different font on the phone.
        if (hj in 1..5 && s.has(10) && s.has(11)) {
            val dx = s.d(11) - s.d(10); val dy = s.d(21) - s.d(20)
            val along = abs(dx * cos(rot) + dy * sin(rot))
            val w = when (hj) { 1, 4 -> 2 * along; else -> along }
            if (w > h * 0.05) {
                emitText(ocs(m, s), s.d(10), s.d(20), h, rot, wf, listOf(t), 0, 0.0, 1.667, layer, color, w)
                return
            }
        }
        val useAlign = (hj != 0 || vj != 0) && hj != 3 && hj != 5 && s.has(11)
        val px = if (useAlign) s.d(11) else s.d(10)
        val py = if (useAlign) s.d(21) else s.d(20)
        val hAlign = when (hj) { 1, 4 -> 1; 2 -> 2; else -> 0 }
        val dy0 = if (hj == 4) -0.5 else when (vj) { 1 -> 0.3; 2 -> -0.5; 3 -> -1.0; else -> 0.0 }
        emitText(ocs(m, s), px, py, h, rot, wf, listOf(t), hAlign, dy0, 1.667, layer, color)
    }

    private fun mtext(s: Sub, m: Mat2, layer: Layer, color: Int) {
        val sb = StringBuilder()
        for (q in s.p) if (q.code == 3) sb.append(q.value)
        sb.append(s.s(1) ?: "")
        val h = s.d(40, 1.0)
        // A colour written inside the text ({\C1;...}) at its start colours the whole text.
        val color = TextUtil.leadColor(sb.toString())?.let { if (it < 0) it else Aci.rgb(it) } ?: color
        var lines = TextUtil.mtext(sb.toString()).split('\n')
        val width = s.d(41)
        if (width > 0) lines = TextUtil.wrap(lines, width, h)
        if (lines.all { it.isBlank() }) return
        val att = s.i(71, 1).coerceIn(1, 9)
        val rot = if (s.has(11)) atan2(s.d(21), s.d(11)) else rad(s.d(50))
        val ls = s.d(44, 1.0).let { if (it <= 0) 1.0 else it } * 1.667
        val total = (lines.size - 1) * ls
        val row = (att - 1) / 3
        val col = (att - 1) % 3
        val dy0 = when (row) { 0 -> -1.0; 1 -> (1 + total) / 2 - 1; else -> total }
        emitText(m, s.d(10), s.d(20), h, rot, 1.0, lines, col, dy0, ls, layer, color)
    }

    private fun emitText(
        m: Mat2, px: Double, py: Double, h: Double, rot: Double, wf: Double,
        lines: List<String>, hAlign: Int, dy0: Double, step: Double, layer: Layer, color: Int, fitW: Double = 0.0
    ) {
        val ax = m.x(px, py)
        val ay = m.y(px, py)
        val cr = cos(rot); val sr = sin(rot)
        val dirX = m.a * cr + m.c * sr
        val dirY = m.b * cr + m.d * sr
        val upX = -m.a * sr + m.c * cr
        val upY = -m.b * sr + m.d * cr
        val upLen = hypot(upX, upY)
        val dirLen = hypot(dirX, dirY)
        if (upLen <= 0 || dirLen <= 0) return
        out.add(
            TextPrim(
                layer, color, ax.toFloat(), ay.toFloat(), (h * upLen).toFloat(),
                atan2(dirY, dirX).toFloat(), (wf * dirLen / upLen).toFloat(), m.det < 0,
                lines, hAlign, dy0.toFloat(), step.toFloat(), (fitW * dirLen).toFloat()
            )
        )
    }

    private fun ellipse(s: Sub, m: Mat2, layer: Layer, color: Int) {
        val cx = s.d(10); val cy = s.d(20)
        val mx = s.d(11); val my = s.d(21)
        val ratio = s.d(40, 1.0)
        val t0 = s.d(41, 0.0)
        var t1 = s.d(42, 2 * PI)
        while (t1 <= t0) t1 += 2 * PI
        // minor axis = extrusion x major axis (works for any extrusion, seen from above)
        val ex = s.d(210, 0.0); val ey = s.d(220, 0.0); val ez = s.d(230, 1.0)
        val el = sqrt(ex * ex + ey * ey + ez * ez).let { if (it < 1e-12) 1.0 else it }
        val mz = s.d(31, 0.0)
        val nx = (ey * mz - ez * my) / el
        val ny = (ez * mx - ex * mz) / el
        val n = max(8, ((t1 - t0) / (2 * PI) * 96).toInt())
        val f = FloatList(n * 2 + 2)
        for (k in 0..n) {
            val t = t0 + (t1 - t0) * k / n
            f.pt(m, cx + cos(t) * mx + sin(t) * nx * ratio, cy + cos(t) * my + sin(t) * ny * ratio)
        }
        line(layer, color, f, snapsOf(m, cx, cy))
    }

    private fun spline(s: Sub, m: Mat2, layer: Layer, color: Int) {
        val deg = s.i(71, 3)
        val knots = DList(); val cx = DList(); val cy = DList(); val w = DList(); val fx = DList(); val fy = DList()
        for (q in s.p) when (q.code) {
            40 -> knots.add(num(q))
            41 -> w.add(num(q))
            10 -> { cx.add(num(q)); cy.add(0.0) }
            20 -> cy.setLast(num(q))
            11 -> { fx.add(num(q)); fy.add(0.0) }
            21 -> fy.setLast(num(q))
        }
        val f = FloatList(256)
        val nc = cx.n
        if (nc >= 2 && deg >= 1 && knots.n == nc + deg + 1) {
            nurbs(deg, knots, cx, cy, w) { x, y -> f.pt(m, x, y) }
        } else if (fx.n >= 2) {
            for (i in 0 until fx.n) f.pt(m, fx[i], fy[i])
        } else {
            for (i in 0 until nc) f.pt(m, cx[i], cy[i])
        }
        val sn = FloatList(4)
        if (f.n >= 4) { sn.add2(f.a[0], f.a[1]); sn.add2(f.a[f.n - 2], f.a[f.n - 1]) }
        line(layer, color, f, sn.toArray())
    }

    /** Evaluates a NURBS curve (de Boor) and calls [put] for each sample point. */
    private fun nurbs(deg: Int, knots: DList, cx: DList, cy: DList, w: DList, put: (Double, Double) -> Unit) {
        val nc = cx.n
        val samples = (nc * 10).coerceIn(32, 2000)
        val t0 = knots[deg]
        val t1 = knots[nc]
        val hx = DoubleArray(deg + 1); val hy = DoubleArray(deg + 1); val hw = DoubleArray(deg + 1)
        for (k in 0..samples) {
            val t = t0 + (t1 - t0) * k / samples
            var span = deg
            while (span < nc - 1 && t >= knots[span + 1]) span++
            for (j in 0..deg) {
                val idx = span - deg + j
                val ww = if (w.n == nc) w[idx] else 1.0
                hx[j] = cx[idx] * ww; hy[j] = cy[idx] * ww; hw[j] = ww
            }
            for (r in 1..deg) {
                for (j in deg downTo r) {
                    val i0 = span - deg + j
                    val den = knots[i0 + deg - r + 1] - knots[i0]
                    val a = if (den == 0.0) 0.0 else (t - knots[i0]) / den
                    hx[j] = (1 - a) * hx[j - 1] + a * hx[j]
                    hy[j] = (1 - a) * hy[j - 1] + a * hy[j]
                    hw[j] = (1 - a) * hw[j - 1] + a * hw[j]
                }
            }
            val ww = if (hw[deg] == 0.0) 1.0 else hw[deg]
            put(hx[deg] / ww, hy[deg] / ww)
        }
    }

    /** Hatch: solid fills, and pattern lines (brick, concrete, ANSI...) clipped to the boundary. */
    private fun hatch(s: Sub, m: Mat2, layer: Layer, color: Int) {
        val solid = s.i(70) == 1
        val o = ocs(m, s)
        val p = s.p
        var i = p.indexOfFirst { it.code == 91 }
        if (i < 0) return
        val loops = num(p[i]).toInt()
        i++
        fun next(code: Int): Double {
            while (i < p.size && p[i].code != code) i++
            if (i >= p.size) throw Stop
            return num(p[i++])
        }
        fun peek(code: Int, def: Double): Double =
            if (i < p.size && p[i].code == code) num(p[i++]) else def

        // Boundary loops in object coordinates (x,y pairs).
        val polys = ArrayList<DoubleArray>()
        fun arcPts(d: DList, cx: Double, cy: Double, r: Double, a0: Double, a1: Double) {
            val sweep = a1 - a0
            val n = max(4, ceil(abs(sweep) / (2 * PI) * 72).toInt()).coerceAtMost(360)
            for (k in 0..n) { val a = a0 + sweep * k / n; d.add(cx + r * cos(a)); d.add(cy + r * sin(a)) }
        }
        try {
            repeat(loops.coerceIn(0, 2000)) {
                val flag = next(92).toInt()
                val d = DList(64)
                if ((flag and 2) != 0) {
                    val hasB = next(72).toInt() != 0
                    next(73)
                    val nv = next(93).toInt()
                    val xs = DList(); val ys = DList(); val bs = DList()
                    repeat(nv) {
                        xs.add(next(10)); ys.add(next(20))
                        bs.add(if (hasB) peek(42, 0.0) else 0.0)
                    }
                    for (k in 0 until xs.n) {
                        val j = (k + 1) % xs.n
                        d.add(xs[k]); d.add(ys[k])
                        val b = bs[k]
                        if (abs(b) > 1e-9) {
                            val theta = 4 * atan(b)
                            val dx = xs[j] - xs[k]; val dy = ys[j] - ys[k]
                            val kk = (1 - b * b) / (4 * b)
                            val cx = (xs[k] + xs[j]) / 2 - dy * kk
                            val cy = (ys[k] + ys[j]) / 2 + dx * kk
                            val a0 = atan2(ys[k] - cy, xs[k] - cx)
                            arcPts(d, cx, cy, hypot(xs[k] - cx, ys[k] - cy), a0, a0 + theta)
                        }
                    }
                } else {
                    val ne = next(93).toInt()
                    repeat(ne) {
                        when (next(72).toInt()) {
                            1 -> {
                                val x1 = next(10); val y1 = next(20); val x2 = next(11); val y2 = next(21)
                                if (d.n == 0) { d.add(x1); d.add(y1) }
                                d.add(x2); d.add(y2)
                            }
                            2 -> {
                                val cx = next(10); val cy = next(20); val r = next(40)
                                val sa = rad(next(50)); val ea = rad(next(51))
                                if (peek(73, 1.0) != 0.0) {
                                    var a1 = ea
                                    while (a1 <= sa) a1 += 2 * PI
                                    arcPts(d, cx, cy, r, sa, a1)
                                } else {
                                    var a1 = -ea
                                    while (a1 >= -sa) a1 -= 2 * PI
                                    arcPts(d, cx, cy, r, -sa, a1)
                                }
                            }
                            3 -> {
                                val cx = next(10); val cy = next(20); val mx = next(11); val my = next(21)
                                val ratio = next(40)
                                val sa = rad(next(50)); val ea = rad(next(51))
                                val ccw = peek(73, 1.0) != 0.0
                                val t0 = if (ccw) sa else -sa
                                var t1 = if (ccw) ea else -ea
                                if (ccw) { while (t1 <= t0) t1 += 2 * PI } else { while (t1 >= t0) t1 -= 2 * PI }
                                val n = max(8, (abs(t1 - t0) / (2 * PI) * 72).toInt())
                                for (k in 0..n) {
                                    val t = t0 + (t1 - t0) * k / n
                                    d.add(cx + cos(t) * mx - sin(t) * my * ratio)
                                    d.add(cy + cos(t) * my + sin(t) * mx * ratio)
                                }
                            }
                            4 -> {
                                val deg = next(94).toInt()
                                val rational = next(73) != 0.0
                                next(74)
                                val nk = next(95).toInt()
                                val ncp = next(96).toInt()
                                val kn = DList(); val cx = DList(); val cy = DList(); val w = DList()
                                repeat(nk) { kn.add(next(40)) }
                                repeat(ncp) {
                                    cx.add(next(10)); cy.add(next(20))
                                    if (rational) w.add(peek(42, 1.0))
                                }
                                val nfit = peek(97, 0.0).toInt()
                                val fx = DList(); val fy = DList()
                                repeat(nfit) { fx.add(next(11)); fy.add(next(21)) }
                                if (ncp >= 2 && deg >= 1 && kn.n == ncp + deg + 1) {
                                    nurbs(deg, kn, cx, cy, w) { x, y -> d.add(x); d.add(y) }
                                } else if (fx.n >= 2) {
                                    for (k in 0 until fx.n) { d.add(fx[k]); d.add(fy[k]) }
                                } else {
                                    for (k in 0 until cx.n) { d.add(cx[k]); d.add(cy[k]) }
                                }
                            }
                            else -> throw Stop
                        }
                    }
                }
                if (d.n >= 6) polys.add(d.a.copyOf(d.n))
            }
        } catch (ignored: Stop) {
        }
        if (polys.isEmpty()) return

        fun toLocal(poly: DoubleArray): FloatArray {
            val f = FloatList(poly.size)
            var k = 0
            while (k + 1 < poly.size) { f.pt(o, poly[k], poly[k + 1]); k += 2 }
            return f.toArray()
        }
        if (solid) {
            out.add(FillPrim(layer, color, polys.map { toLocal(it) }))
            return
        }

        // Pattern definition lines (already scaled and rotated in the DXF).
        val lines = ArrayList<DoubleArray>() // angle, bx, by, ox, oy, dashes...
        try {
            val nl = next(78).toInt()
            repeat(nl.coerceIn(0, 100)) {
                val ang = rad(next(53))
                val bx = next(43); val by = next(44)
                val ox = next(45); val oy = next(46)
                val nd = peek(79, 0.0).toInt()
                val row = DoubleArray(5 + nd)
                row[0] = ang; row[1] = bx; row[2] = by; row[3] = ox; row[4] = oy
                for (k in 0 until nd) row[5 + k] = next(49)
                lines.add(row)
            }
        } catch (ignored: Stop) {
        }
        val segs = if (lines.isEmpty()) null else patternSegs(polys, lines)
        if (segs == null) {
            // Too dense to draw line by line: show a light tint of the area instead.
            val tint = if (color == Aci.FG) 0x40808080 else (color and 0x00FFFFFF) or 0x40000000
            out.add(FillPrim(layer, tint, polys.map { toLocal(it) }))
            return
        }
        val f = FloatList(segs.n)
        var k = 0
        while (k + 1 < segs.n) { f.pt(o, segs.a[k], segs.a[k + 1]); k += 2 }
        out.add(SegPrim(layer, color, f.toArray(), FloatArray(0)))
    }

    /** Clips each pattern line family against the boundary (even-odd) and applies its dashes. */
    private fun patternSegs(polys: List<DoubleArray>, lines: List<DoubleArray>): DList? {
        var minX = Double.MAX_VALUE; var minY = Double.MAX_VALUE
        var maxX = -Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
        for (poly in polys) {
            var k = 0
            while (k + 1 < poly.size) {
                minX = min(minX, poly[k]); maxX = max(maxX, poly[k])
                minY = min(minY, poly[k + 1]); maxY = max(maxY, poly[k + 1])
                k += 2
            }
        }
        val out = DList(1024)
        val ts = DList(32)
        for (ln in lines) {
            val dx = cos(ln[0]); val dy = sin(ln[0])
            val nx = -dy; val ny = dx
            val bx = ln[1]; val by = ln[2]
            val step = nx * ln[3] + ny * ln[4]   // spacing between parallel lines
            val shift = dx * ln[3] + dy * ln[4]  // how far each next line's dashes shift
            if (abs(step) < 1e-12) continue
            var sMin = Double.MAX_VALUE; var sMax = -Double.MAX_VALUE
            for (cx in doubleArrayOf(minX, maxX)) for (cy in doubleArrayOf(minY, maxY)) {
                val sv = nx * (cx - bx) + ny * (cy - by)
                sMin = min(sMin, sv); sMax = max(sMax, sv)
            }
            val k0 = floor(min(sMin / step, sMax / step)).toLong()
            val k1 = ceil(max(sMin / step, sMax / step)).toLong()
            if (k1 - k0 > 4000) return null
            val dashes = ln.copyOfRange(5, ln.size)
            var period = 0.0
            for (v in dashes) period += abs(v)
            for (kk in k0..k1) {
                val ox = bx + kk * ln[3]; val oy = by + kk * ln[4]
                ts.n = 0
                for (poly in polys) {
                    val np = poly.size / 2
                    for (e in 0 until np) {
                        val px = poly[2 * e]; val py = poly[2 * e + 1]
                        val e2 = (e + 1) % np
                        val qx = poly[2 * e2]; val qy = poly[2 * e2 + 1]
                        val s1 = nx * (px - ox) + ny * (py - oy)
                        val s2 = nx * (qx - ox) + ny * (qy - oy)
                        if ((s1 > 0) != (s2 > 0)) {
                            val u = s1 / (s1 - s2)
                            ts.add(dx * (px + (qx - px) * u - ox) + dy * (py + (qy - py) * u - oy))
                        }
                    }
                }
                if (ts.n < 2) continue
                val arr = ts.a.copyOf(ts.n)
                arr.sort()
                var j = 0
                while (j + 1 < arr.size) {
                    val a = arr[j]; val b = arr[j + 1]
                    j += 2
                    if (dashes.isEmpty() || period <= 0) {
                        out.add(ox + dx * a); out.add(oy + dy * a); out.add(ox + dx * b); out.add(oy + dy * b)
                    } else {
                        // The dash pattern starts at this line's origin, shifted along by kk*shift.
                        val phase0 = kk * shift
                        var cyc = floor((a - phase0) / period)
                        var guard = 0
                        while (phase0 + cyc * period < b && guard++ < 20000) {
                            var pos = phase0 + cyc * period
                            for (v in dashes) {
                                val len = abs(v)
                                val e0 = pos
                                val e1 = pos + (if (v == 0.0) period * 0.01 else len)
                                if (v >= 0 && e1 > a && e0 < b) {
                                    val s0 = max(e0, a); val s1 = min(e1, b)
                                    out.add(ox + dx * s0); out.add(oy + dy * s0); out.add(ox + dx * s1); out.add(oy + dy * s1)
                                }
                                pos += len
                            }
                            cyc += 1.0
                        }
                    }
                    if (out.n > 800_000) return null
                }
            }
        }
        return out
    }
}

object TextUtil {
    private val uni = Regex("\\\\U\\+([0-9A-Fa-f]{4})")

    fun decode(s: String): String {
        var t = s
        if (t.contains("%%")) {
            t = t.replace("%%c", "Ø", true).replace("%%d", "°", true).replace("%%p", "±", true)
                .replace("%%u", "", true).replace("%%o", "", true).replace("%%%", "%")
        }
        if (t.contains("\\U+")) t = uni.replace(t) { it.groupValues[1].toInt(16).toChar().toString() }
        return t
    }

    /** Strips MTEXT formatting codes, keeping paragraph breaks as '\n'. */
    /**
     * Colour set by a \C (colour number) or \c (true colour) code before any visible character:
     * an AutoCAD colour number, or an ARGB colour (negative Int). Null when there is none.
     */
    fun leadColor(raw: String): Int? {
        var i = 0
        val n = raw.length
        var found: Int? = null
        while (i < n) {
            val c = raw[i]
            if (c == '{' || c == '}') { i++; continue }
            if (c != '\\' || i + 1 >= n) return found
            val k = raw[i + 1]
            val end = raw.indexOf(';', i)
            if (end < 0) return found
            when (k) {
                'C' -> raw.substring(i + 2, end).trim().toIntOrNull()?.let { if (it in 1..255) found = it }
                'c' -> raw.substring(i + 2, end).trim().toIntOrNull()?.let { v ->
                    // \c is a BGR true colour
                    val r = v and 0xFF; val g = (v shr 8) and 0xFF; val b = (v shr 16) and 0xFF
                    found = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
                }
                'f', 'F', 'H', 'W', 'Q', 'T', 'A', 'p' -> {}
                else -> return found
            }
            i = end + 1
        }
        return found
    }

    fun mtext(raw: String): String {
        val sb = StringBuilder()
        var i = 0
        val n = raw.length
        while (i < n) {
            val c = raw[i]
            if (c == '\\' && i + 1 < n) {
                when (val k = raw[i + 1]) {
                    'P' -> { sb.append('\n'); i += 2 }
                    '~' -> { sb.append(' '); i += 2 }
                    '\\', '{', '}' -> { sb.append(k); i += 2 }
                    'L', 'l', 'O', 'o', 'K', 'k', 'N' -> i += 2
                    'U' -> {
                        if (raw.startsWith("\\U+", i) && i + 7 <= n) {
                            val cp = raw.substring(i + 3, i + 7).toIntOrNull(16)
                            if (cp != null) { sb.append(cp.toChar()); i += 7 } else i += 2
                        } else i += 2
                    }
                    'S' -> {
                        val end = raw.indexOf(';', i)
                        if (end < 0) i = n else {
                            sb.append(raw.substring(i + 2, end).replace('^', '/').replace('#', '/'))
                            i = end + 1
                        }
                    }
                    else -> {
                        val end = raw.indexOf(';', i)
                        i = if (end < 0) n else end + 1
                    }
                }
            } else if (c == '{' || c == '}') {
                i++
            } else {
                sb.append(c); i++
            }
        }
        return decode(sb.toString())
    }

    /** Rough word wrap for MTEXT boxes (average character width ~0.6 x height). */
    fun wrap(lines: List<String>, width: Double, h: Double): List<String> {
        val maxChars = max(1, (width / (0.6 * h)).toInt())
        val out = ArrayList<String>()
        for (line in lines) {
            if (line.length <= maxChars) { out.add(line); continue }
            val cur = StringBuilder()
            for (word in line.split(' ')) {
                if (cur.isNotEmpty() && cur.length + 1 + word.length > maxChars) {
                    out.add(cur.toString()); cur.clear()
                }
                if (cur.isNotEmpty()) cur.append(' ')
                cur.append(word)
            }
            out.add(cur.toString())
        }
        return out
    }
}
