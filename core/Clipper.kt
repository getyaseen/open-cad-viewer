package com.juraijlabs.opencadviewer

/** Cuts drawn primitives to a closed outline (used for XCLIP-ed block references). */
object Clipper {
    private fun inside(poly: FloatArray, x: Float, y: Float): Boolean {
        var c = false
        val n = poly.size / 2
        var j = n - 1
        for (i in 0 until n) {
            val xi = poly[2 * i]; val yi = poly[2 * i + 1]
            val xj = poly[2 * j]; val yj = poly[2 * j + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) c = !c
            j = i
        }
        return c
    }

    /** Pieces of segment a->b inside the outline, appended to [res] as x0,y0,x1,y1. */
    private fun clipSeg(poly: FloatArray, ax: Float, ay: Float, bx: Float, by: Float, res: FloatList) {
        val n = poly.size / 2
        val ts = FloatList(8)
        ts.add(0f)
        val dx = bx - ax; val dy = by - ay
        var j = n - 1
        for (i in 0 until n) {
            val px = poly[2 * j]; val py = poly[2 * j + 1]
            val ex = poly[2 * i] - px; val ey = poly[2 * i + 1] - py
            val den = dx * ey - dy * ex
            if (den != 0f) {
                val t = ((px - ax) * ey - (py - ay) * ex) / den
                val u = ((px - ax) * dy - (py - ay) * dx) / den
                if (t > 0f && t < 1f && u >= 0f && u <= 1f) ts.add(t)
            }
            j = i
        }
        ts.add(1f)
        val t = ts.toArray(); t.sort()
        for (k in 0 until t.size - 1) {
            val t0 = t[k]; val t1 = t[k + 1]
            if (t1 - t0 <= 1e-7f) continue
            val tm = (t0 + t1) / 2
            if (!inside(poly, ax + dx * tm, ay + dy * tm)) continue
            val x0 = ax + dx * t0; val y0 = ay + dy * t0
            val x1 = ax + dx * t1; val y1 = ay + dy * t1
            res.add2(x0, y0); res.add2(x1, y1)
        }
    }

    private fun keepSnaps(poly: FloatArray, s: FloatArray): FloatArray {
        val r = FloatList(s.size)
        var k = 0
        while (k + 1 < s.size) { if (inside(poly, s[k], s[k + 1])) r.add2(s[k], s[k + 1]); k += 2 }
        return r.toArray()
    }

    private fun bounds(a: FloatArray): FloatArray {
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        var k = 0
        while (k + 1 < a.size) { val x = a[k]; val y = a[k + 1]; if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y; k += 2 }
        return floatArrayOf(x0, y0, x1, y1)
    }

    /** Sutherland–Hodgman against one edge set; exact for convex outlines (rectangles). */
    private fun clipPoly(poly: FloatArray, conv: Boolean, ccw: Boolean, p: FloatArray): FloatArray? {
        if (!conv) {
            // Non-convex outline: keep the shape only if its centre is inside.
            val b = bounds(p)
            return if (inside(poly, (b[0] + b[2]) / 2, (b[1] + b[3]) / 2)) p else null
        }
        var cur = p
        val n = poly.size / 2
        for (i in 0 until n) {
            val j = (i + 1) % n
            val ax = poly[2 * i]; val ay = poly[2 * i + 1]; val bx = poly[2 * j]; val by = poly[2 * j + 1]
            fun side(x: Float, y: Float): Float { val v = (bx - ax) * (y - ay) - (by - ay) * (x - ax); return if (ccw) v else -v }
            val r = FloatList(cur.size + 8)
            val m = cur.size / 2
            if (m == 0) return null
            for (k in 0 until m) {
                val x1 = cur[2 * k]; val y1 = cur[2 * k + 1]
                val k2 = (k + 1) % m
                val x2 = cur[2 * k2]; val y2 = cur[2 * k2 + 1]
                val s1 = side(x1, y1); val s2 = side(x2, y2)
                if (s1 >= 0) r.add2(x1, y1)
                if ((s1 >= 0) != (s2 >= 0)) { val t = s1 / (s1 - s2); r.add2(x1 + (x2 - x1) * t, y1 + (y2 - y1) * t) }
            }
            cur = r.toArray()
        }
        return if (cur.size >= 6) cur else null
    }

    fun apply(out: ArrayList<Prim>, start: Int, poly: FloatArray) {
        if (poly.size < 6 || start >= out.size) return
        // convexity and orientation of the outline
        val n = poly.size / 2
        var area = 0f; var pos = false; var neg = false
        for (i in 0 until n) {
            val a = i; val b = (i + 1) % n; val c = (i + 2) % n
            area += poly[2 * a] * poly[2 * b + 1] - poly[2 * b] * poly[2 * a + 1]
            val cr = (poly[2 * b] - poly[2 * a]) * (poly[2 * c + 1] - poly[2 * b + 1]) - (poly[2 * b + 1] - poly[2 * a + 1]) * (poly[2 * c] - poly[2 * b])
            if (cr > 0) pos = true else if (cr < 0) neg = true
        }
        val conv = !(pos && neg); val ccw = area > 0
        val cb = bounds(poly)
        val kept = ArrayList<Prim>(out.size - start)
        for (i in start until out.size) {
            val p = out[i]
            when (p) {
                is LinePrim -> {
                    val b = bounds(p.pts)
                    if (b[2] < cb[0] || b[0] > cb[2] || b[3] < cb[1] || b[1] > cb[3]) continue
                    val segs = FloatList(p.pts.size * 2)
                    var k = 0
                    while (k + 3 < p.pts.size) { clipSeg(poly, p.pts[k], p.pts[k + 1], p.pts[k + 2], p.pts[k + 3], segs); k += 2 }
                    if (segs.n >= 4) kept.add(SegPrim(p.layer, p.color, segs.toArray(), keepSnaps(poly, p.snaps)))
                }
                is SegPrim -> {
                    val segs = FloatList(p.segs.size)
                    var k = 0
                    while (k + 3 < p.segs.size) { clipSeg(poly, p.segs[k], p.segs[k + 1], p.segs[k + 2], p.segs[k + 3], segs); k += 4 }
                    if (segs.n >= 4) kept.add(SegPrim(p.layer, p.color, segs.toArray(), keepSnaps(poly, p.snaps)))
                }
                is FillPrim -> {
                    val ps = p.polys.mapNotNull { clipPoly(poly, conv, ccw, it) }
                    if (ps.isNotEmpty()) kept.add(FillPrim(p.layer, p.color, ps))
                }
                is TextPrim -> if (inside(poly, p.x, p.y)) kept.add(p)
            }
        }
        while (out.size > start) out.removeAt(out.size - 1)
        out.addAll(kept)
    }
}
