package com.juraijlabs.opencadviewer

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * A uniform grid over a batch, so snapping and picking look only at what is near the finger instead of
 * every line in the drawing (large drawings have millions of segments). Items are numbered 0 until count;
 * an item that spans many cells goes in a short "big" list that every query visits.
 */
internal class GridIndex(
    private val x0: Float, private val y0: Float, x1: Float, y1: Float, count: Int,
    bbox: (Int, FloatArray) -> Unit
) {
    private val n = sqrt(count / 4.0).toInt().coerceIn(4, 1024)
    private val cw = max((x1 - x0) / n, 1e-9f)
    private val ch = max((y1 - y0) / n, 1e-9f)
    private val start = IntArray(n * n + 1)
    private val items: IntArray
    private val big: IntArray

    private fun cx(x: Float) = ((x - x0) / cw).toInt().coerceIn(0, n - 1)
    private fun cy(y: Float) = ((y - y0) / ch).toInt().coerceIn(0, n - 1)

    init {
        val bb = FloatArray(4)
        val counts = IntArray(n * n)
        var bigCount = 0
        for (i in 0 until count) {
            bbox(i, bb)
            val ax = cx(bb[0]); val bx = cx(bb[2]); val ay = cy(bb[1]); val by = cy(bb[3])
            if ((bx - ax + 1) * (by - ay + 1) > 64) { bigCount++; continue }
            for (gy in ay..by) for (gx in ax..bx) counts[gy * n + gx]++
        }
        for (c in 0 until n * n) start[c + 1] = start[c] + counts[c]
        items = IntArray(start[n * n])
        big = IntArray(bigCount)
        val fill = start.copyOf(n * n)
        var bi = 0
        for (i in 0 until count) {
            bbox(i, bb)
            val ax = cx(bb[0]); val bx = cx(bb[2]); val ay = cy(bb[1]); val by = cy(bb[3])
            if ((bx - ax + 1) * (by - ay + 1) > 64) { big[bi++] = i; continue }
            for (gy in ay..by) for (gx in ax..bx) items[fill[gy * n + gx]++] = i
        }
    }

    /** Calls [visit] for every item whose cells touch the box (an item may be visited more than once). */
    fun query(qx0: Float, qy0: Float, qx1: Float, qy1: Float, visit: (Int) -> Unit) {
        for (i in big) visit(i)
        val ax = cx(min(qx0, qx1)); val bx = cx(max(qx0, qx1))
        val ay = cy(min(qy0, qy1)); val by = cy(max(qy0, qy1))
        for (gy in ay..by) for (gx in ax..bx) {
            val c = gy * n + gx
            for (k in start[c] until start[c + 1]) visit(items[k])
        }
    }
}

/** Segments of all parts of a batch, numbered, with a grid over them. */
internal class SegIndex(b: Batch) {
    /** Parts covered by the grid; parts added later (new drawing) are checked one by one. */
    val partCount = b.parts.size
    val arrays = ArrayList<FloatArray>()
    val arrayOf: IntArray
    val offsetOf: IntArray
    val grid: GridIndex?

    init {
        var total = 0
        for (part in b.parts.take(partCount)) for (fl in part.segMap.values) { arrays.add(fl.a); total += fl.n / 4 }
        arrayOf = IntArray(total)
        offsetOf = IntArray(total)
        var id = 0
        var ai = 0
        for (part in b.parts.take(partCount)) for (fl in part.segMap.values) {
            var k = 0
            while (k + 3 < fl.n) { arrayOf[id] = ai; offsetOf[id] = k; id++; k += 4 }
            ai++
        }
        grid = if (total == 0 || b.minX > b.maxX) null else GridIndex(b.minX, b.minY, b.maxX, b.maxY, total) { i, bb ->
            val a = arrays[arrayOf[i]]; val o = offsetOf[i]
            bb[0] = min(a[o], a[o + 2]); bb[1] = min(a[o + 1], a[o + 3])
            bb[2] = max(a[o], a[o + 2]); bb[3] = max(a[o + 1], a[o + 3])
        }
    }
}

/** Snap points (float, batch coordinates) and viewport snap points (double, sheet coordinates). */
internal class PointIndex(b: Batch) {
    /** Snap points covered by the grid (pairs); later ones are checked one by one. */
    val pointCount = b.snaps.n / 2
    val grid: GridIndex?
    val vpGrid: GridIndex?

    init {
        val a = b.snaps.a
        val n = b.snaps.n / 2
        grid = if (n == 0 || b.minX > b.maxX) null else GridIndex(b.minX, b.minY, b.maxX, b.maxY, n) { i, bb ->
            bb[0] = a[2 * i]; bb[1] = a[2 * i + 1]; bb[2] = bb[0]; bb[3] = bb[1]
        }
        val v = b.vpSnaps.a
        val m = b.vpSnaps.n / 2
        vpGrid = if (m == 0 || b.minX > b.maxX) null else GridIndex(b.minX, b.minY, b.maxX, b.maxY, m) { i, bb ->
            bb[0] = v[2 * i].toFloat(); bb[1] = v[2 * i + 1].toFloat(); bb[2] = bb[0]; bb[3] = bb[1]
        }
    }
}
