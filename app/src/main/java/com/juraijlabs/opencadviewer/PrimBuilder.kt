package com.juraijlabs.opencadviewer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/** Converts DXF entities into flat drawing primitives (lines, fills, text) in local coordinates. */
class PrimBuilder(private val doc: CadDocument) {
    private var out = ArrayList<Prim>()

    private object Stop : RuntimeException()

    fun build(e: Entity): List<Prim> {
        out = ArrayList()
        if (doc.hidden(e)) return out
        try {
            emit(e.subs, doc.base, null, null, 0)
        } catch (ignored: Throwable) {
            // A broken entity should never stop the rest of the drawing from showing.
        }
        return out
    }

    private fun rad(deg: Double) = deg * PI / 180.0
    private fun num(q: DxfPair) = q.value.trim().toDoubleOrNull() ?: 0.0

    private fun layerOf(s: Sub, inh: Layer?): Layer {
        val name = s.s(8)?.trim() ?: "0"
        return if (name == "0" && inh != null) inh else doc.layer(name)
    }

    private fun colorOf(s: Sub, layer: Layer, inh: Int?): Int {
        s.s(420)?.trim()?.toIntOrNull()?.let { return it or 0xFF000000.toInt() }
        val c = s.i(62, 256)
        return when {
            c == 0 -> inh ?: Aci.FG
            c >= 256 || c < 0 -> layer.color
            else -> Aci.rgb(c)
        }
    }

    /** Object Coordinate System: for 2D work only the mirrored case (extrusion 0,0,-1) matters. */
    private fun ocs(m: Mat2, s: Sub): Mat2 = if (s.d(230, 1.0) < 0) m * Mat2.s(-1.0, 1.0) else m

    private fun line(layer: Layer, color: Int, f: FloatList, snaps: FloatArray) {
        if (f.n >= 4) out.add(LinePrim(layer, color, f.toArray(), snaps))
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
        val sn = FloatList(n * 2)
        for (i in 0 until n) sn.pt(m, xs[i], ys[i])
        line(layer, color, f, sn.toArray())
    }

    private fun emit(subs: List<Sub>, m: Mat2, inhL: Layer?, inhC: Int?, depth: Int) {
        val s = subs[0]
        val layer = layerOf(s, inhL)
        val color = colorOf(s, layer, inhC)
        when (s.type) {
            "LINE" -> {
                val f = FloatList(4)
                f.pt(m, s.d(10), s.d(20)); f.pt(m, s.d(11), s.d(21))
                line(layer, color, f, f.toArray())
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
            "INSERT" -> insert(subs, m, layer, color, inhL, inhC, depth)
            "DIMENSION" -> {
                if (depth > 12) return
                val b = doc.blocks[s.s(2)?.trim() ?: ""] ?: return
                val bm = m * Mat2.t(s.d(12), s.d(22))
                for (be in b.entities) emit(be.subs, bm, layer, color, depth + 1)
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
        }
    }

    private fun insert(subs: List<Sub>, m: Mat2, layer: Layer, color: Int, inhL: Layer?, inhC: Int?, depth: Int) {
        val s = subs[0]
        val b = doc.blocks[s.s(2)?.trim() ?: ""]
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
            for (r in 0 until rows) for (c in 0 until cols) {
                val mi = pre * Mat2.t(c * cs, r * rs) * Mat2.s(sx, sy) * Mat2.t(-b.bx, -b.by)
                for (be in b.entities) {
                    if (be.type == "ATTDEF") continue
                    emit(be.subs, mi, layer, color, depth + 1)
                }
            }
        }
        for (a in subs.drop(1)) if (a.type == "ATTRIB") emit(listOf(a), m, inhL, inhC, depth)
    }

    private fun text(s: Sub, m: Mat2, layer: Layer, color: Int) {
        if (s.type == "ATTRIB" && (s.i(70) and 1) != 0) return
        val raw = s.s(1) ?: return
        val t = TextUtil.decode(raw)
        if (t.isBlank()) return
        val h = s.d(40, 1.0)
        val rot = rad(s.d(50))
        var wf = s.d(41, 1.0)
        if (wf <= 0) wf = 1.0
        val hj = s.i(72)
        val vj = if (s.type == "ATTRIB") s.i(74) else s.i(73)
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
        lines: List<String>, hAlign: Int, dy0: Double, step: Double, layer: Layer, color: Int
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
                lines, hAlign, dy0.toFloat(), step.toFloat()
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
        val flip = s.d(230, 1.0) < 0
        val nx = if (flip) my else -my
        val ny = if (flip) -mx else mx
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
                f.pt(m, hx[deg] / ww, hy[deg] / ww)
            }
        } else if (fx.n >= 2) {
            for (i in 0 until fx.n) f.pt(m, fx[i], fy[i])
        } else {
            for (i in 0 until nc) f.pt(m, cx[i], cy[i])
        }
        val sn = FloatList(4)
        if (f.n >= 4) { sn.add2(f.a[0], f.a[1]); sn.add2(f.a[f.n - 2], f.a[f.n - 1]) }
        line(layer, color, f, sn.toArray())
    }

    /** Solid-filled hatches only (pattern hatches are skipped in v1). */
    private fun hatch(s: Sub, m: Mat2, layer: Layer, color: Int) {
        if (s.i(70) != 1) return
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

        val polys = ArrayList<FloatArray>()
        try {
            repeat(loops.coerceIn(0, 1000)) {
                val flag = next(92).toInt()
                val f = FloatList(64)
                if ((flag and 2) != 0) {
                    val hasB = next(72).toInt() != 0
                    next(73)
                    val nv = next(93).toInt()
                    val xs = DList(); val ys = DList(); val bs = DList()
                    repeat(nv) {
                        xs.add(next(10)); ys.add(next(20))
                        bs.add(if (hasB) peek(42, 0.0) else 0.0)
                    }
                    if (xs.n >= 2) {
                        f.pt(o, xs[0], ys[0])
                        for (k in 0 until xs.n) {
                            val j = (k + 1) % xs.n
                            bulgeSeg(f, o, xs[k], ys[k], xs[j], ys[j], bs[k])
                        }
                    }
                } else {
                    val ne = next(93).toInt()
                    repeat(ne) {
                        when (next(72).toInt()) {
                            1 -> {
                                val x1 = next(10); val y1 = next(20); val x2 = next(11); val y2 = next(21)
                                if (f.n == 0) f.pt(o, x1, y1)
                                f.pt(o, x2, y2)
                            }
                            2 -> {
                                val cx = next(10); val cy = next(20); val r = next(40)
                                val sa = next(50); val ea = next(51)
                                val ccw = peek(73, 1.0) != 0.0
                                if (ccw) {
                                    val a0 = rad(sa); var a1 = rad(ea)
                                    while (a1 <= a0) a1 += 2 * PI
                                    arc(f, o, cx, cy, r, a0, a1, true)
                                } else {
                                    val a0 = -rad(sa); var a1 = -rad(ea)
                                    while (a1 >= a0) a1 -= 2 * PI
                                    arc(f, o, cx, cy, r, a0, a1, true)
                                }
                            }
                            else -> throw Stop
                        }
                    }
                }
                if (f.n >= 6) polys.add(f.toArray())
            }
        } catch (ignored: Stop) {
        }
        if (polys.isNotEmpty()) out.add(FillPrim(layer, color, polys))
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
                    out.add(cur.toString()); cur.setLength(0)
                }
                if (cur.isNotEmpty()) cur.append(' ')
                cur.append(word)
            }
            out.add(cur.toString())
        }
        return out
    }
}
