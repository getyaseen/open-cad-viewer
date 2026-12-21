package com.juraijlabs.opencadviewer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/*
 * Shared viewer logic (used by the iPhone app): view position, tools, snapping, measuring,
 * editing with undo, layouts with viewports, find text, pen and magnifier.
 * Drawing goes through [Painter], which each platform implements.
 * Screen coordinates are in points/pixels with y pointing down; drawing coordinates have y up.
 */

/** What the platform must be able to draw. Colours are ARGB ints (see [displayColor]). */
interface Painter {
    fun clear(color: Int)
    fun fillRect(x0: Float, y0: Float, x1: Float, y1: Float, color: Int)
    fun strokeRect(x0: Float, y0: Float, x1: Float, y1: Float, color: Int, width: Float)
    fun pushClip(x0: Float, y0: Float, x1: Float, y1: Float)
    fun popClip()
    /** Draws a [Batch] where screen = (x * s + tx, -y * s + ty). Platforms may cache per batch. */
    fun drawBatch(batch: Batch, s: Float, tx: Float, ty: Float, dark: Boolean, w: Int, h: Int)
    fun line(x0: Float, y0: Float, x1: Float, y1: Float, color: Int, width: Float)
    fun circle(x: Float, y: Float, r: Float, color: Int, fill: Boolean, width: Float)
    /** Screen-space polygon x0,y0,x1,y1,...; a colour of 0 means "don't fill" / "don't stroke". */
    fun polygon(xy: FloatArray, fill: Int, stroke: Int, width: Float)
}

/** Final colour to show for a drawing colour (handles colour 7 / white on a light background, tints). */
fun displayColor(c: Int, dark: Boolean): Int {
    val fg = if (dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
    val a = c ushr 24
    return when {
        c == Aci.FG -> fg
        c == Aci.BG -> if (dark) 0xFF121212.toInt() else 0xFFFFFFFF.toInt()
        a != 0xFF && a != 0 -> c
        !dark && (c or 0xFF000000.toInt()) == 0xFFFFFFFF.toInt() -> 0xFF000000.toInt()
        else -> c or 0xFF000000.toInt()
    }
}

class FillItem(val color: Int, val polys: List<FloatArray>)

/** Everything visible, grouped for fast drawing. Coordinates are local drawing units. */
class Batch {
    internal val segMap = LinkedHashMap<Int, FloatList>()
    val fills = ArrayList<FillItem>()
    val texts = ArrayList<TextPrim>()
    internal val snaps = FloatList(1024)
    var minX = Float.MAX_VALUE; internal set
    var minY = Float.MAX_VALUE; internal set
    var maxX = -Float.MAX_VALUE; internal set
    var maxY = -Float.MAX_VALUE; internal set

    internal fun ext(x: Float, y: Float) {
        if (x < minX) minX = x
        if (x > maxX) maxX = x
        if (y < minY) minY = y
        if (y > maxY) maxY = y
    }

    private var keys: List<Int>? = null
    private fun keyList(): List<Int> = keys ?: segMap.keys.toList().also { keys = it }

    /** Line groups: each has one colour and pairs of points (x0,y0,x1,y1 per segment). */
    fun segGroupCount(): Int = segMap.size
    fun segColor(i: Int): Int = keyList()[i]
    fun segFloats(i: Int): FloatArray = segMap[keyList()[i]]!!.toArray()

    fun fillCount(): Int = fills.size
    fun fillAt(i: Int): FillItem = fills[i]
    fun textCount(): Int = texts.size
    fun textAt(i: Int): TextPrim = texts[i]
}

class Found(val label: String, val entity: Entity, val text: TextPrim)

class CadCore(private val dp: Float) {
    companion object {
        const val PAN = 0; const val SELECT = 1; const val DIST = 2; const val AREA = 3; const val COORD = 4
        const val PEN = 5; const val NOTE = 6; const val LINE = 7; const val CIRCLE = 8; const val TEXT = 9
        const val MOVE = 10; const val COPY = 11
    }

    var doc: CadDocument? = null
        private set
    var dark = true
    var onStatus: ((String) -> Unit)? = null
    var onAskText: ((String, (String) -> Unit) -> Unit)? = null
    var onEdited: (() -> Unit)? = null
    var onRedraw: (() -> Unit)? = null

    var scale = 1f; private set
    var tx = 0f; private set
    var ty = 0f; private set
    private var width = 0
    private var height = 0
    private var needFit = false

    var tool = PAN
        private set
    private val selection = LinkedHashSet<Entity>()
    private val undoStack = ArrayList<ArrayList<Entity>>()
    private val pts = ArrayList<DoubleArray>()
    private var stroke: FloatList? = null
    private var loupe: FloatArray? = null

    private var layoutCur: Layout? = null
    val layout: Layout? get() = layoutCur

    private var batch: Batch? = null
    private var modelBatch: Batch? = null
    private var layoutBatch: Batch? = null
    private val vpBatches = HashMap<Set<String>, Batch>()

    /** Goes up each time the visible drawing is rebuilt (platforms clear their caches). */
    var version = 0
        private set

    private fun redraw() { onRedraw?.invoke() }
    private fun status(s: String) { onStatus?.invoke(s) }

    // ------------------------------------------------------------------ document

    /** Builds everything a drawing needs before it is shown (safe to call on a background thread). */
    fun prepare(d: CadDocument) {
        for (e in d.entities) if (!d.hidden(e)) d.primsOf(e)
        d.startLayout?.let { d.layoutPrims(it) }
    }

    fun setDocument(d: CadDocument) {
        doc = d
        // Open on the layout sheet when the drawing was saved that way (like AutoCAD and DWG FastView).
        layoutCur = d.startLayout
        selection.clear(); undoStack.clear(); redoStack.clear(); pts.clear(); stroke = null; loupe = null
        rebuild()
        if (width > 0) fit() else needFit = true
    }

    fun setSize(w: Int, h: Int) {
        width = w; height = h
        if (needFit && w > 0) { needFit = false; fit() }
    }

    fun selectTool(t: Int) {
        tool = t
        pts.clear(); stroke = null; loupe = null
        hint()
        redraw()
    }

    fun isPanTool(): Boolean = tool == PAN || tool == SELECT
    val selectionCount: Int get() = selection.size
    val modified: Boolean get() = doc?.modified == true

    /** Layers sorted by name, for the layer list. */
    fun layerList(): List<Layer> = doc?.layers?.values?.sortedBy { it.name.lowercase() } ?: emptyList()

    fun showLayout(l: Layout?) {
        layoutCur = l
        selection.clear(); pts.clear(); stroke = null
        rebuild()
        fit()
        hint()
    }

    private fun modelPrims(d: CadDocument, skip: Set<String>): Sequence<Prim> =
        d.entities.asSequence()
            .filter { !d.hidden(it) && d.layer(it.layerName).visible && it.layerName !in skip }
            .flatMap { d.primsOf(it).asSequence() }

    private fun makeBatch(prims: Sequence<Prim>, skip: Set<String>): Batch {
        val b = Batch()
        for (p in prims) {
            if (!p.layer.visible || p.layer.name in skip) continue
            when (p) {
                is LinePrim -> {
                    val fl = b.segMap.getOrPut(p.color) { FloatList(4096) }
                    val a = p.pts
                    var k = 0
                    while (k + 3 < a.size) {
                        fl.add(a[k]); fl.add(a[k + 1]); fl.add(a[k + 2]); fl.add(a[k + 3])
                        b.ext(a[k], a[k + 1])
                        k += 2
                    }
                    if (a.size >= 2) b.ext(a[a.size - 2], a[a.size - 1])
                    b.snaps.addAll(p.snaps)
                }
                is SegPrim -> {
                    val fl = b.segMap.getOrPut(p.color) { FloatList(4096) }
                    val a = p.segs
                    var k = 0
                    while (k + 3 < a.size) {
                        fl.add(a[k]); fl.add(a[k + 1]); fl.add(a[k + 2]); fl.add(a[k + 3])
                        b.ext(a[k], a[k + 1]); b.ext(a[k + 2], a[k + 3])
                        k += 4
                    }
                    b.snaps.addAll(p.snaps)
                }
                is FillPrim -> {
                    for (poly in p.polys) {
                        var k = 0
                        while (k + 1 < poly.size) { b.ext(poly[k], poly[k + 1]); k += 2 }
                    }
                    b.fills.add(FillItem(p.color, p.polys))
                }
                is TextPrim -> {
                    b.texts.add(p)
                    b.snaps.add2(p.x, p.y)
                    b.ext(p.x, p.y)
                }
            }
        }
        return b
    }

    /** Re-collects everything visible (after layer changes or edits). */
    fun rebuild() {
        val d = doc ?: run { batch = null; modelBatch = null; layoutBatch = null; redraw(); return }
        modelBatch = makeBatch(modelPrims(d, emptySet()), emptySet())
        vpBatches.clear()
        val l = layoutCur
        if (l == null) {
            layoutBatch = null
            batch = modelBatch
        } else {
            val lb = makeBatch(d.layoutPrims(l).asSequence(), emptySet())
            for (vp in l.viewports) {
                lb.ext((vp.cx - vp.w / 2).toFloat(), (vp.cy - vp.h / 2).toFloat())
                lb.ext((vp.cx + vp.w / 2).toFloat(), (vp.cy + vp.h / 2).toFloat())
            }
            l.limits?.let { lb.ext(it[0].toFloat(), it[1].toFloat()); lb.ext(it[2].toFloat(), it[3].toFloat()) }
            // Snap to model geometry seen through each viewport, not only to the sheet's own lines.
            for (vp in l.viewports) {
                val vb = vpBatch(d, vp) ?: continue
                val px = vp.cx - vp.k * (vp.mx - d.originX)
                val py = vp.cy - vp.k * (vp.my - d.originY)
                val a = vb.snaps.a
                var i = 0
                while (i + 1 < vb.snaps.n) {
                    val sx = vp.k * a[i] + px
                    val sy = vp.k * a[i + 1] + py
                    if (abs(sx - vp.cx) <= vp.w / 2 && abs(sy - vp.cy) <= vp.h / 2) lb.snaps.add2(sx.toFloat(), sy.toFloat())
                    i += 2
                }
            }
            layoutBatch = lb
            batch = lb
        }
        version++
        redraw()
    }

    private fun vpBatch(d: CadDocument, vp: Viewport): Batch? {
        if (vp.frozen.isEmpty()) return modelBatch
        return vpBatches.getOrPut(vp.frozen) { makeBatch(modelPrims(d, vp.frozen), vp.frozen) }
    }

    fun fit() {
        val b = batch ?: return
        if (width == 0 || height == 0) { needFit = true; return }
        if (b.minX > b.maxX) { scale = 1f; tx = width / 2f; ty = height / 2f; redraw(); return }
        val w = (b.maxX - b.minX).coerceAtLeast(1e-6f)
        val h = (b.maxY - b.minY).coerceAtLeast(1e-6f)
        scale = min(width / w, height / h) * 0.92f
        val cx = (b.minX + b.maxX) / 2
        val cy = (b.minY + b.maxY) / 2
        tx = width / 2f - cx * scale
        ty = height / 2f + cy * scale
        redraw()
    }

    // ------------------------------------------------------------------ view

    fun zoomAt(fx: Float, fy: Float, f: Float) {
        val ns = (scale * f).coerceIn(1e-9f, 1e9f)
        val k = ns / scale
        tx = fx - (fx - tx) * k
        ty = fy - (fy - ty) * k
        scale = ns
        redraw()
    }

    fun panBy(dx: Float, dy: Float) {
        tx += dx; ty += dy
        redraw()
    }

    /** Local drawing point under a screen point: [x, y]. */
    fun localOf(x: Float, y: Float): DoubleArray = doubleArrayOf(((x - tx) / scale).toDouble(), ((ty - y) / scale).toDouble())

    // ------------------------------------------------------------------ drawing

    fun render(p: Painter, w: Int, h: Int) {
        renderView(p, scale, tx, ty, dark, w, h)
        drawOverlays(p)
    }

    /** Selection, measuring marks, magnifier crosshair and pen stroke only. */
    fun renderOverlays(p: Painter) = drawOverlays(p)

    /** Draws the drawing (no overlays) with any view; used for the screen, magnifier, PNG and PDF. */
    fun renderView(p: Painter, s: Float, tx: Float, ty: Float, dark: Boolean, w: Int, h: Int) {
        val d = doc
        val l = layoutCur
        if (d == null || l == null) {
            p.clear(if (dark) 0xFF121212.toInt() else 0xFFFFFFFF.toInt())
            modelBatch?.let { p.drawBatch(it, s, tx, ty, dark, w, h) }
            return
        }
        val sheet = if (dark) 0xFF121212.toInt() else 0xFFFFFFFF.toInt()
        p.clear(if (dark) 0xFF28282C.toInt() else 0xFFD2D2D6.toInt())
        l.limits?.let {
            val x0 = it[0].toFloat() * s + tx; val x1 = it[2].toFloat() * s + tx
            val y0 = -it[3].toFloat() * s + ty; val y1 = -it[1].toFloat() * s + ty
            p.fillRect(x0, y0, x1, y1, sheet)
            p.strokeRect(x0, y0, x1, y1, 0xFF888888.toInt(), 1f)
        }
        for (vp in l.viewports) {
            val b = vpBatch(d, vp) ?: continue
            val x0 = ((vp.cx - vp.w / 2) * s + tx).toFloat()
            val x1 = ((vp.cx + vp.w / 2) * s + tx).toFloat()
            val y0 = (-(vp.cy + vp.h / 2) * s + ty).toFloat()
            val y1 = (-(vp.cy - vp.h / 2) * s + ty).toFloat()
            if (l.limits == null) p.fillRect(x0, y0, x1, y1, sheet)
            p.pushClip(x0, y0, x1, y1)
            val px = vp.cx - vp.k * (vp.mx - d.originX)
            val py = vp.cy - vp.k * (vp.my - d.originY)
            p.drawBatch(b, (vp.k * s).toFloat(), (px * s + tx).toFloat(), (ty - py * s).toFloat(), dark, w, h)
            p.popClip()
        }
        layoutBatch?.let { p.drawBatch(it, s, tx, ty, dark, w, h) }
    }

    private fun sx(x: Double) = (x * scale + tx).toFloat()
    private fun sy(y: Double) = (-y * scale + ty).toFloat()

    private fun primScreen(p: Painter, pr: Prim, color: Int, width: Float) {
        when (pr) {
            is LinePrim -> {
                val a = pr.pts
                var k = 0
                while (k + 3 < a.size) {
                    p.line(a[k] * scale + tx, -a[k + 1] * scale + ty, a[k + 2] * scale + tx, -a[k + 3] * scale + ty, color, width)
                    k += 2
                }
            }
            is SegPrim -> {
                val a = pr.segs
                var k = 0
                while (k + 3 < a.size) {
                    p.line(a[k] * scale + tx, -a[k + 1] * scale + ty, a[k + 2] * scale + tx, -a[k + 3] * scale + ty, color, width)
                    k += 4
                }
            }
            is FillPrim -> for (poly in pr.polys) {
                val xy = FloatArray(poly.size)
                var k = 0
                while (k + 1 < poly.size) { xy[k] = poly[k] * scale + tx; xy[k + 1] = -poly[k + 1] * scale + ty; k += 2 }
                p.polygon(xy, 0, color, width)
            }
            is TextPrim -> {
                val x0 = pr.x * scale + tx
                val y0 = -pr.y * scale + ty
                val len = pr.maxChars * pr.h * 0.6f * abs(pr.wf) * scale
                p.line(x0, y0, x0 + len * cos(pr.rot), y0 - len * sin(pr.rot), color, width)
            }
        }
    }

    private fun drawOverlays(p: Painter) {
        val d = doc ?: return
        val sel = 0xFF00B0FF.toInt()
        val meas = 0xFFFFB74D.toInt()
        for (e in selection) for (pr in d.primsOf(e)) primScreen(p, pr, sel, 3 * dp)
        if (pts.isNotEmpty()) {
            if (tool == AREA && pts.size >= 3) {
                val xy = FloatArray(pts.size * 2)
                for (k in pts.indices) { xy[2 * k] = sx(pts[k][0]); xy[2 * k + 1] = sy(pts[k][1]) }
                p.polygon(xy, 0x46FFB74D, meas, 2 * dp)
            } else {
                for (k in 0 until pts.size - 1) p.line(sx(pts[k][0]), sy(pts[k][1]), sx(pts[k + 1][0]), sy(pts[k + 1][1]), meas, 2 * dp)
            }
            for (q in pts) p.circle(sx(q[0]), sy(q[1]), 5 * dp, meas, true, 0f)
        }
        loupe?.let { lp ->
            val q = snap(lp[0], lp[1])
            val x = sx(q[0]); val y = sy(q[1])
            val r = 28 * dp
            val green = 0xFF00E676.toInt()
            p.line(x - r, y, x + r, y, green, 1.5f * dp)
            p.line(x, y - r, x, y + r, green, 1.5f * dp)
            if (lastSnapHit) p.strokeRect(x - 6 * dp, y - 6 * dp, x + 6 * dp, y + 6 * dp, green, 1.5f * dp)
        }
        stroke?.let { st ->
            var k = 0
            while (k + 3 < st.n) {
                p.line(st.a[k] * scale + tx, -st.a[k + 1] * scale + ty, st.a[k + 2] * scale + tx, -st.a[k + 3] * scale + ty, 0xFFFF0000.toInt(), 2 * dp)
                k += 2
            }
        }
    }

    // ------------------------------------------------------------------ pen & magnifier

    fun penBegin(x: Float, y: Float) {
        if (doc == null || layoutCur != null || tool != PEN) return
        stroke = FloatList(256)
        penMove(x, y)
    }

    fun penMove(x: Float, y: Float) {
        val st = stroke ?: return
        if (st.n >= 2) {
            val px = st.a[st.n - 2] * scale + tx
            val py = -st.a[st.n - 1] * scale + ty
            if (hypot(px - x, py - y) < 3 * dp) return
        }
        st.add2((x - tx) / scale, (ty - y) / scale)
        redraw()
    }

    fun penEnd() {
        val st = stroke ?: return
        stroke = null
        val d = doc ?: return
        if (st.n >= 4) {
            d.ensureLayer("MARKUP", 1)
            val arr = DoubleArray(st.n) { i -> st.a[i].toDouble() + if (i % 2 == 0) d.originX else d.originY }
            add(EntityOps.polyline(d, arr, "MARKUP", 1))
        }
        redraw()
    }

    fun penCancel() { stroke = null; redraw() }

    /** Press-and-hold magnifier: returns false if the current tool doesn't use one. */
    fun loupeStart(x: Float, y: Float): Boolean {
        if (isPanTool() || tool == PEN || doc == null) return false
        loupe = floatArrayOf(x, y)
        redraw()
        return true
    }

    fun loupeMove(x: Float, y: Float) {
        val lp = loupe ?: return
        lp[0] = x; lp[1] = y
        redraw()
    }

    fun loupeEnd(x: Float, y: Float) {
        if (loupe == null) return
        loupe = null
        tap(x, y)
    }

    fun loupeCancel() { loupe = null; redraw() }
    val loupeActive: Boolean get() = loupe != null

    // ------------------------------------------------------------------ tools

    private fun hint() {
        val prefix = layoutCur?.let { "Layout \"${it.name}\" (measures in sheet units). " } ?: ""
        val hold = " Press and hold for a magnifier."
        status(prefix + when (tool) {
            PAN -> "Drag to move, pinch to zoom, double-tap to zoom in"
            SELECT -> "Tap objects to select them. Tap empty space to clear"
            DIST -> "Tap two points. Points snap to corners, ends and centres.$hold"
            AREA -> "Tap the corners of the area.$hold"
            COORD -> "Tap a point to read its X and Y.$hold"
            PEN -> "Draw with one finger. Use two fingers to zoom"
            NOTE -> "Tap where the note should go"
            LINE -> "Tap the start point.$hold"
            CIRCLE -> "Tap the centre"
            TEXT -> "Tap where the text should go"
            else -> if (selection.isEmpty()) "Select objects first with the Select tool" else "Tap the base point"
        })
    }

    private fun f3(v: Double): String = trimmed(v, 3)
    private fun unit(): String =
        if (layoutCur != null) " (sheet)" else doc?.unitName?.let { if (it.isEmpty()) "" else " $it" } ?: ""

    private var lastSnapHit = false

    /** Nearest snap point within reach of the finger, otherwise the tapped point (local coordinates). */
    private fun snap(x: Float, y: Float): DoubleArray {
        lastSnapHit = false
        val b = batch ?: return localOf(x, y)
        val tol = 24 * dp
        var best = tol * tol
        var bi = -1
        val a = b.snaps.a
        var k = 0
        while (k + 1 < b.snaps.n) {
            val dx = a[k] * scale + tx - x
            val dy = -a[k + 1] * scale + ty - y
            val d2 = dx * dx + dy * dy
            if (d2 < best) { best = d2; bi = k }
            k += 2
        }
        lastSnapHit = bi >= 0
        return if (bi >= 0) doubleArrayOf(a[bi].toDouble(), a[bi + 1].toDouble()) else localOf(x, y)
    }

    private fun segDist(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
        val vx = bx - ax; val vy = by - ay
        val l2 = vx * vx + vy * vy
        var t = if (l2 == 0.0) 0.0 else ((px - ax) * vx + (py - ay) * vy) / l2
        t = t.coerceIn(0.0, 1.0)
        return hypot(px - (ax + t * vx), py - (ay + t * vy))
    }

    private fun hit(x: Float, y: Float): Entity? {
        val d = doc ?: return null
        val p = localOf(x, y)
        val tol = (20 * dp / scale).toDouble()
        var best = tol
        var found: Entity? = null
        for (e in d.entities) {
            if (d.hidden(e) || !d.layer(e.layerName).visible) continue
            for (pr in d.primsOf(e)) {
                if (!pr.layer.visible) continue
                val dist = when (pr) {
                    is LinePrim -> {
                        var m = Double.MAX_VALUE
                        val a = pr.pts
                        var k = 0
                        while (k + 3 < a.size) {
                            val s = segDist(p[0], p[1], a[k].toDouble(), a[k + 1].toDouble(), a[k + 2].toDouble(), a[k + 3].toDouble())
                            if (s < m) m = s
                            k += 2
                        }
                        m
                    }
                    is SegPrim -> {
                        var m = Double.MAX_VALUE
                        val a = pr.segs
                        var k = 0
                        while (k + 3 < a.size) {
                            val s = segDist(p[0], p[1], a[k].toDouble(), a[k + 1].toDouble(), a[k + 2].toDouble(), a[k + 3].toDouble())
                            if (s < m) m = s
                            k += 4
                        }
                        m
                    }
                    is FillPrim -> {
                        var m = Double.MAX_VALUE
                        for (poly in pr.polys) {
                            var k = 0
                            while (k + 1 < poly.size) {
                                val j = if (k + 3 < poly.size) k + 2 else 0
                                val s = segDist(p[0], p[1], poly[k].toDouble(), poly[k + 1].toDouble(), poly[j].toDouble(), poly[j + 1].toDouble())
                                if (s < m) m = s
                                k += 2
                            }
                        }
                        m
                    }
                    is TextPrim -> {
                        val r = hypot(p[0] - pr.x, p[1] - pr.y)
                        val reach = maxOf(tol, (pr.maxChars * pr.h * 0.6 * abs(pr.wf)))
                        if (r < reach) r * 0.5 * tol / reach else Double.MAX_VALUE
                    }
                }
                if (dist < best) { best = dist; found = e }
            }
        }
        return found
    }

    private val redoStack = ArrayList<ArrayList<Entity>>()

    /** In a layout, points inside one viewport are measured in model units (like AutoCAD and DWG FastView). */
    private fun measureVp(list: List<DoubleArray>): Viewport? {
        val l = layoutCur ?: return null
        return l.viewports.filter { vp -> list.all { abs(it[0] - vp.cx) <= vp.w / 2 + 1e-9 && abs(it[1] - vp.cy) <= vp.h / 2 + 1e-9 } }
            .minByOrNull { it.w * it.h }
    }

    private fun modelUnit(): String = doc?.unitName?.let { if (it.isEmpty()) "" else " $it" } ?: ""

    private fun pushUndo() {
        val d = doc ?: return
        redoStack.clear()
        undoStack.add(ArrayList(d.entities))
        if (undoStack.size > 20) undoStack.removeAt(0)
    }

    private fun edited() {
        val d = doc ?: return
        d.modified = true
        rebuild()
        onEdited?.invoke()
    }

    private fun add(e: Entity) {
        val d = doc ?: return
        pushUndo()
        d.entities.add(e)
        edited()
    }

    fun undo() {
        val d = doc ?: return
        if (undoStack.isEmpty()) { status("Nothing to undo"); return }
        redoStack.add(ArrayList(d.entities))
        d.entities = undoStack.removeAt(undoStack.size - 1)
        selection.clear(); pts.clear()
        edited()
        status("Undone")
    }

    fun redo() {
        val d = doc ?: return
        if (redoStack.isEmpty()) { status("Nothing to redo"); return }
        undoStack.add(ArrayList(d.entities))
        d.entities = redoStack.removeAt(redoStack.size - 1)
        selection.clear(); pts.clear()
        edited()
        status("Redone")
    }

    fun deleteSelection() {
        val d = doc ?: return
        if (selection.isEmpty()) { status("Select objects first with the Select tool"); return }
        pushUndo()
        val n = selection.size
        d.entities.removeAll(selection)
        selection.clear()
        edited()
        status("Deleted $n object${if (n == 1) "" else "s"}")
    }

    /** Double tap: zoom in with Pan/Select, otherwise it counts as a tap. */
    fun doubleTap(x: Float, y: Float) {
        if (isPanTool()) zoomAt(x, y, 2f) else tap(x, y)
    }

    fun tap(x: Float, y: Float) {
        val d = doc ?: return
        val inLayout = layoutCur != null
        if (inLayout && tool !in setOf(PAN, DIST, AREA, COORD)) {
            status("Editing and markup work in Model. Switch back to Model under Layouts")
            return
        }
        val ox = if (inLayout) 0.0 else d.originX
        val oy = if (inLayout) 0.0 else d.originY
        when (tool) {
            SELECT -> {
                val e = hit(x, y)
                if (e == null) selection.clear() else if (!selection.remove(e)) selection.add(e)
                status(if (selection.isEmpty()) "Nothing selected" else "${selection.size} selected. Use Move, Copy or Delete")
            }
            DIST -> {
                if (pts.size >= 2) pts.clear()
                pts.add(snap(x, y))
                if (pts.size == 2) {
                    val vp = measureVp(pts)
                    val sc = if (vp != null) 1 / vp.k else 1.0
                    val u = if (vp != null || layoutCur == null) modelUnit() else unit()
                    val dx = (pts[1][0] - pts[0][0]) * sc
                    val dy = (pts[1][1] - pts[0][1]) * sc
                    var ang = atan2(dy, dx) * 180 / PI
                    if (ang < 0) ang += 360
                    status("Distance ${f3(hypot(dx, dy))}$u   ΔX ${f3(dx)}   ΔY ${f3(dy)}   Angle ${fixed(ang, 1)}°")
                } else status("Tap the second point")
            }
            AREA -> {
                pts.add(snap(x, y))
                if (pts.size >= 3) {
                    var a = 0.0
                    var per = 0.0
                    for (k in pts.indices) {
                        val p = pts[k]
                        val q = pts[(k + 1) % pts.size]
                        a += p[0] * q[1] - q[0] * p[1]
                        per += hypot(q[0] - p[0], q[1] - p[1])
                    }
                    val vp = measureVp(pts)
                    val sc = if (vp != null) 1 / vp.k else 1.0
                    a = abs(a) / 2 * sc * sc
                    per *= sc
                    val u = if (vp != null || !inLayout) d.unitName else ""
                    val extra = when (u) {
                        "mm" -> "  (${f3(a / 1e6)} m²)"
                        "cm" -> "  (${f3(a / 1e4)} m²)"
                        "ft" -> "  (${f3(a * 0.09290304)} m²)"
                        else -> ""
                    }
                    status("Area ${f3(a)}${if (u.isEmpty()) "" else " $u²"}$extra   Perimeter ${f3(per)}${if (vp != null) modelUnit() else unit()}   (${pts.size} points; pick the tool again to restart)")
                } else status("Point ${pts.size} set. Tap more corners")
            }
            COORD -> {
                pts.clear()
                val p = snap(x, y)
                pts.add(p)
                val vp = measureVp(listOf(p))
                if (vp != null) status("X ${f3(vp.mx + (p[0] - vp.cx) / vp.k)}   Y ${f3(vp.my + (p[1] - vp.cy) / vp.k)}${modelUnit()}")
                else status("X ${f3(p[0] + ox)}   Y ${f3(p[1] + oy)}")
            }
            LINE -> {
                val p = snap(x, y)
                if (pts.isEmpty()) { pts.add(p); status("Tap the end point") } else {
                    val a = pts.last()
                    add(EntityOps.line(d, a[0] + ox, a[1] + oy, p[0] + ox, p[1] + oy, "0", null))
                    pts.clear(); pts.add(p)
                    status("Line added. Tap the next point, or pick another tool to stop")
                }
            }
            CIRCLE -> {
                val p = snap(x, y)
                if (pts.isEmpty()) { pts.add(p); status("Tap a point on the circle") } else {
                    val c = pts[0]
                    val r = hypot(p[0] - c[0], p[1] - c[1])
                    pts.clear()
                    if (r > 0) add(EntityOps.circle(d, c[0] + ox, c[1] + oy, r, "0", null))
                    status("Circle added (radius ${f3(r)}${unit()}). Tap a new centre")
                }
            }
            TEXT, NOTE -> {
                val p = snap(x, y)
                val note = tool == NOTE
                val h = (if (note) 16 else 14) * dp / scale
                onAskText?.invoke(if (note) "Add note" else "Add text") { str ->
                    if (str.isNotBlank()) {
                        if (note) d.ensureLayer("MARKUP", 1)
                        add(EntityOps.text(d, p[0] + ox, p[1] + oy, h.toDouble(), str.trim(), if (note) "MARKUP" else "0", if (note) 1 else null))
                        status(if (note) "Note added" else "Text added")
                    }
                }
            }
            MOVE, COPY -> {
                if (selection.isEmpty()) { status("Select objects first with the Select tool"); return }
                val p = snap(x, y)
                if (pts.isEmpty()) { pts.add(p); status("Tap the destination point") } else {
                    val dx = p[0] - pts[0][0]
                    val dy = p[1] - pts[0][1]
                    pts.clear()
                    pushUndo()
                    val n = selection.size
                    if (tool == MOVE) {
                        val list = d.entities
                        val newSel = LinkedHashSet<Entity>()
                        for (i in list.indices) if (list[i] in selection) {
                            val moved = EntityOps.translate(list[i], dx, dy)
                            list[i] = moved
                            newSel.add(moved)
                        }
                        selection.clear(); selection.addAll(newSel)
                        status("Moved $n object${if (n == 1) "" else "s"}. Tap a new base point to move again")
                    } else {
                        val copies = selection.map { EntityOps.copy(d, it, dx, dy) }
                        d.entities.addAll(copies)
                        status("Copied $n object${if (n == 1) "" else "s"}. Tap a new base point to copy again")
                    }
                    edited()
                }
            }
        }
        redraw()
    }

    // ------------------------------------------------------------------ find

    /** Text in model space containing [q] (case-insensitive), up to 200 matches. */
    fun findText(q: String): List<Found> {
        val d = doc ?: return emptyList()
        val res = ArrayList<Found>()
        for (e in d.entities) {
            if (d.hidden(e)) continue
            for (p in d.primsOf(e)) {
                if (p is TextPrim && p.lines.any { it.contains(q, ignoreCase = true) }) {
                    res.add(Found(p.lines.joinToString(" ").take(70), e, p))
                    if (res.size >= 200) return res
                }
            }
        }
        return res
    }

    /** Zooms to a found text and highlights it. */
    fun showFound(f: Found) {
        if (layoutCur != null) showLayout(null)
        selection.clear(); selection.add(f.entity)
        scale = (22 * dp / f.text.h.coerceAtLeast(1e-6f)).coerceIn(1e-9f, 1e9f)
        tx = width / 2f - f.text.x * scale
        ty = height / 2f + f.text.y * scale
        status("Found: " + f.text.lines.joinToString(" ").take(80))
        redraw()
    }

    fun layoutList(): List<Layout> = doc?.layouts?.toList() ?: emptyList()

    /** True when [saveText] output must be encoded as UTF-8 (else Windows-1252). */
    fun saveIsUtf8(): Boolean = doc?.let { DxfWriter.isUtf8(it) } ?: true

    /** Writes the current drawing as DXF text chunks. */
    @Throws(DxfException::class)
    fun saveText(sink: (String) -> Unit) {
        val d = doc ?: throw DxfException("Open a drawing first")
        DxfWriter.writeText(d, ArrayList(d.entities), sink)
    }

    fun markSaved() { doc?.modified = false }

    /** Status line shown after a drawing opens. */
    fun summary(): String {
        val d = doc ?: return ""
        val count = d.entities.count { !d.hidden(it) }
        val u = if (d.unitName.isEmpty()) "" else " • units ${d.unitName}"
        val lay = if (d.layouts.isEmpty()) "" else " • ${d.layouts.size} layout${if (d.layouts.size == 1) "" else "s"}"
        val start = d.startLayout?.let { " • showing layout \"${it.name}\" (Model is under Layouts)" } ?: ""
        return "$count objects${d.info} • AutoCAD ${d.versionLabel}$u$lay$start"
    }
}
