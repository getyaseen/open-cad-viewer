package com.juraijlabs.opencadviewer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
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
    /** A measurement label: [text] centred on (x, y), [size] px high, on a rounded [bg] box. */
    fun label(x: Float, y: Float, text: String, color: Int, bg: Int, size: Float)
}

/** A finished measurement left on the drawing (like DWG FastView), in the space it was taken in. */
class Mark(
    val kind: Int, val pts: MutableList<DoubleArray>, var label: String, val layout: Layout?,
    var lx: Double, var ly: Double, val ent: Entity? = null, val vp: Viewport? = null
) {
    internal var rec: Rec? = null
}

/** One line of the measurement results list (updated when a measurement is stretched). */
class Rec(var text: String)

/** Printing options read by [displayColor]. */
object PrintMode {
    /** When true (on a light background), every drawing colour prints black, as in a monochrome plot. */
    var mono = false
}

/** Final colour to show for a drawing colour (handles colour 7 / white on a light background, tints). */
fun displayColor(c: Int, dark: Boolean): Int {
    val fg = if (dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
    val a = c ushr 24
    if (PrintMode.mono && !dark) {
        return when {
            c == Aci.BG -> 0xFFFFFFFF.toInt()
            a != 0xFF && a != 0 -> (c and 0xFF000000.toInt()) or 0x404040
            else -> 0xFF000000.toInt()
        }
    }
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
    /**
     * The drawing split in draw order wherever a wipeout (background mask) comes after other objects, so the mask
     * hides what is under it as in AutoCAD. Platforms draw each part with [drawBatch] in turn.
     */
    internal val parts = ArrayList<Batch>()
    private var segIdx: SegIndex? = null
    private var ptIdx: PointIndex? = null
    internal val segIndex: SegIndex get() = segIdx ?: SegIndex(this).also { segIdx = it }
    internal val pointIndex: PointIndex get() = ptIdx ?: PointIndex(this).also { ptIdx = it }

    /** Adds [extra]'s parts, snaps and extents (new objects drawn on top); the snap grids are rebuilt when next needed. */
    internal fun append(extra: Batch) {
        parts.addAll(extra.parts)
        snaps.addAll(extra.snaps.toArray())
        if (extra.minX <= extra.maxX) { ext(extra.minX, extra.minY); ext(extra.maxX, extra.maxY) }
        // the grids keep covering the old parts; the few new ones are checked directly (no slow rebuild)
    }
    fun partCount(): Int = parts.size
    fun partAt(i: Int): Batch = parts[i]
    val fills = ArrayList<FillItem>()
    val texts = ArrayList<TextPrim>()
    internal val snaps = FloatList(1024)
    /** Snap points of model geometry seen through layout viewports, kept in double precision. */
    internal var vpSnaps = DList(1024)
    var minX = Float.MAX_VALUE; internal set
    var minY = Float.MAX_VALUE; internal set
    var maxX = -Float.MAX_VALUE; internal set
    var maxY = -Float.MAX_VALUE; internal set
    /** For a part: bounds of what it holds and the size of its biggest object (to skip it when off screen or sub-pixel). */
    internal var bx0 = -Float.MAX_VALUE; internal var by0 = -Float.MAX_VALUE
    internal var bx1 = Float.MAX_VALUE; internal var by1 = Float.MAX_VALUE
    internal var feat = Float.MAX_VALUE
    /** Extents used to fit the view: the main drawing, without far-away stray objects. */
    internal var fitBox: FloatArray? = null

    /** False when this part is entirely off screen, or every object in it would be smaller than a pixel. */
    internal fun visibleAt(s: Float, tx: Float, ty: Float, w: Int, h: Int): Boolean {
        if (feat * s < 0.6f) return false
        if (bx0 == -Float.MAX_VALUE) return true
        val x0 = bx0 * s + tx; val x1 = bx1 * s + tx
        val y0 = -by1 * s + ty; val y1 = -by0 * s + ty
        return !(x1 < -2f || x0 > w + 2f || y1 < -2f || y0 > h + 2f)
    }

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
        const val ANGLE = 12; const val RADIUS = 13; const val LENGTH = 14; const val ROTATE = 15; const val SCALE = 16
        const val RECT = 17; const val CLOUD = 18; const val ARROW = 19; const val DIM = 20
        const val POLYLINE = 21; const val ARC = 22; const val ELLIPSE = 23; const val CONT = 24
        const val DIM_LINEAR = 25; const val DIM_RADIUS = 26; const val DIM_DIAMETER = 27; const val DIM_ANGULAR = 28
        const val OFFSET = 29; const val LAYER_OFF = 30; const val LAYER_ISO = 31; const val LAYER_CUR = 32
        const val PDF_AREA = 33
        /** Tools that add new objects: allowed on the active layout (MF) too, as in DWG FastView. */
        val CREATE_TOOLS = setOf(PEN, NOTE, LINE, CIRCLE, TEXT, RECT, CLOUD, ARROW, DIM, POLYLINE, ARC, ELLIPSE,
            DIM_LINEAR, DIM_RADIUS, DIM_DIAMETER, DIM_ANGULAR)

        /** Length units that can be converted, as millimetres per unit. */
        val UNIT_MM = linkedMapOf("mm" to 1.0, "cm" to 10.0, "m" to 1000.0, "in" to 25.4, "ft" to 304.8)

        /** AutoCAD colours offered in colour pickers: name to colour number (256 = ByLayer). */
        val COLORS = listOf("Red" to 1, "Yellow" to 2, "Green" to 3, "Cyan" to 4, "Blue" to 5, "Magenta" to 6,
            "White / black" to 7, "Grey" to 8, "Orange" to 30, "ByLayer" to 256)
    }

    /** Unit measurements are shown in ("" = the drawing's own unit). */
    var showUnit = ""
        set(v) { field = v; redraw() }
    /** Unit assumed for drawings saved without one ("" = unitless). */
    var assumeUnit = ""
    /** Decimal places for measurements. */
    var decimals = 3
    /** Colour (AutoCAD colour number) of new markup: pen, notes, rectangles, clouds, arrows. */
    var markupColor = 1

    private val marks = ArrayList<Mark>()
    private val records = ArrayList<Rec>()

    /** Every measurement taken since the drawing opened, newest last. */
    fun recordList(): List<String> = records.map { it.text }
    fun clearRecords() { records.clear() }
    /** Removes the measurements shown on the drawing. */
    fun clearMarks() {
        marks.clear(); pts.clear()
        undoStack.removeAll { it.mark != null }; redoStack.removeAll { it.mark != null }
        redraw(); status("Measurements cleared")
    }
    val markCount: Int get() = marks.size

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
    /** One undoable step: a drawing edit (the objects before it) or a measurement added. */
    private class Step(val entities: ArrayList<Entity>?, val mark: Mark?)
    private val undoStack = ArrayList<Step>()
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
    /** Changes only when batches are rebuilt (not when switching between Model and layouts): platforms key their caches on it. */
    var cacheVersion = 0
        private set
    private val layoutBatches = HashMap<Layout, Batch>()
    /** Model snap points seen through each layout's viewports (slow to collect; kept until the model changes). */
    private val layoutVpSnaps = HashMap<Layout, DList>()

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
        marks.clear(); records.clear()
        rebuild()
        if (width > 0) fit() else needFit = true
    }

    /** Starts a new, empty drawing (in mm) to draw on; save it as DXF. Picks the Line tool. */
    fun startNewDrawing() {
        setDocument(DxfReader.blank())
        selectTool(LINE)
    }

    /** Closes the drawing (Quit): back to an empty view. */
    fun closeDocument() {
        doc = null
        layoutCur = null
        batch = null; modelBatch = null; layoutBatch = null
        vpBatches.clear(); layoutBatches.clear(); layoutVpSnaps.clear()
        selection.clear(); undoStack.clear(); redoStack.clear(); pts.clear(); stroke = null; loupe = null
        marks.clear(); records.clear(); layerHistory.clear()
        cursor = null; cursorPoint = null; offsetEnt = null
        cacheVersion++; version++
        redraw()
    }

    fun setSize(w: Int, h: Int) {
        width = w; height = h
        if (needFit && w > 0) { needFit = false; fit() }
    }

    fun selectTool(t: Int) {
        if (tool == POLYLINE && pts.size >= 2) commitPolyline(false)
        lastAim = null
        pendingSize = null
        tool = t
        pts.clear(); stroke = null; loupe = null; offsetEnt = null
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
        // Switching reuses the drawings already prepared, so going between MF and Model is instant after the first time.
        select()
        fit()
        hint()
    }

    private fun modelPrims(d: CadDocument, skip: Set<String>): Sequence<Prim> =
        d.entities.asSequence()
            .filter { !d.hidden(it) && d.layer(it.layerName).visible && it.layerName !in skip }
            .flatMap { d.primsOf(it).asSequence() }

    /**
     * Groups the drawing into parts for fast drawing: by draw run (a wipeout after other objects starts a new run so
     * it covers them), by tile of a 16 x 16 grid, and by object size (steps of 4x). Parts off screen, or whose
     * objects are all under a pixel at the current zoom, are skipped, so big drawings stay smooth.
     */
    private fun makeBatch(prims: Sequence<Prim>, skip: Set<String>): Batch {
        val b = Batch()
        val list = ArrayList<Prim>()
        for (p in prims) if (p.layer.visible && p.layer.name !in skip) list.add(p)
        val n = list.size
        // per object bounds
        val bb = FloatArray(n * 4)
        for (i in 0 until n) {
            var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
            fun e(x: Float, y: Float) { if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y }
            when (val p = list[i]) {
                is LinePrim -> { val a = p.pts; var k = 0; while (k + 1 < a.size) { e(a[k], a[k + 1]); k += 2 } }
                is SegPrim -> { val a = p.segs; var k = 0; while (k + 1 < a.size) { e(a[k], a[k + 1]); k += 2 } }
                is FillPrim -> for (poly in p.polys) { var k = 0; while (k + 1 < poly.size) { e(poly[k], poly[k + 1]); k += 2 } }
                is TextPrim -> {
                    val r = p.h * (1 + p.maxChars * abs(p.wf)) * (1 + p.lines.size * p.step)
                    e(p.x - r, p.y - r); e(p.x + r, p.y + r)
                }
            }
            if (x0 > x1) { x0 = 0f; x1 = 0f; y0 = 0f; y1 = 0f }
            bb[4 * i] = x0; bb[4 * i + 1] = y0; bb[4 * i + 2] = x1; bb[4 * i + 3] = y1
            if (list[i] !is TextPrim) { b.ext(x0, y0); b.ext(x1, y1) } else { val t = list[i] as TextPrim; b.ext(t.x, t.y) }
        }
        // the main drawing (for the grid and for fitting the view): objects near the bulk, not far-away strays
        val fit = robustBox(bb, n, list)
        b.fitBox = fit
        val gx0 = fit?.get(0) ?: b.minX; val gy0 = fit?.get(1) ?: b.minY
        val gw = ((fit?.get(2) ?: b.maxX) - gx0).coerceAtLeast(1e-6f) / 16f
        val gh = ((fit?.get(3) ?: b.maxY) - gy0).coerceAtLeast(1e-6f) / 16f
        var run = HashMap<Int, Batch>()
        var runHasLines = false
        fun partFor(i: Int): Batch {
            val x0 = bb[4 * i]; val y0 = bb[4 * i + 1]; val x1 = bb[4 * i + 2]; val y1 = bb[4 * i + 3]
            val size = maxOf(x1 - x0, y1 - y0, 1e-9f)
            val cls = (ln(size.toDouble()) / ln(4.0)).toInt().coerceIn(-60, 60)
            val tx = (((x0 + x1) / 2 - gx0) / gw).toInt().coerceIn(0, 15)
            val ty = (((y0 + y1) / 2 - gy0) / gh).toInt().coerceIn(0, 15)
            val key = ((cls + 64) shl 8) or (ty shl 4) or tx
            val part = run.getOrPut(key) {
                Batch().also { it.bx0 = Float.MAX_VALUE; it.by0 = Float.MAX_VALUE; it.bx1 = -Float.MAX_VALUE; it.by1 = -Float.MAX_VALUE; it.feat = 0f; b.parts.add(it) }
            }
            if (x0 < part.bx0) part.bx0 = x0; if (y0 < part.by0) part.by0 = y0
            if (x1 > part.bx1) part.bx1 = x1; if (y1 > part.by1) part.by1 = y1
            val f = if (list[i] is TextPrim) (list[i] as TextPrim).h * 0.4f else size
            if (f > part.feat) part.feat = f
            return part
        }
        for (i in 0 until n) {
            val p = list[i]
            when (p) {
                is LinePrim -> {
                    val fl = partFor(i).segMap.getOrPut(p.color) { FloatList(256) }
                    val a = p.pts
                    var k = 0
                    while (k + 3 < a.size) { fl.add(a[k]); fl.add(a[k + 1]); fl.add(a[k + 2]); fl.add(a[k + 3]); k += 2 }
                    b.snaps.addAll(p.snaps); runHasLines = true
                }
                is SegPrim -> {
                    val fl = partFor(i).segMap.getOrPut(p.color) { FloatList(256) }
                    val a = p.segs
                    var k = 0
                    while (k + 3 < a.size) { fl.add(a[k]); fl.add(a[k + 1]); fl.add(a[k + 2]); fl.add(a[k + 3]); k += 4 }
                    b.snaps.addAll(p.snaps); runHasLines = true
                }
                is FillPrim -> {
                    // A wipeout after lines or text must cover them: start a new run drawn on top.
                    if (p.color == Aci.BG && runHasLines) { run = HashMap(); runHasLines = false }
                    partFor(i).fills.add(FillItem(p.color, p.polys))
                }
                is TextPrim -> {
                    // no snap points on text: measuring must land on geometry, not on labels
                    partFor(i).texts.add(p); runHasLines = true
                }
            }
        }
        if (b.parts.isEmpty()) b.parts.add(Batch())
        for (part in b.parts) for (fl in part.segMap.values) fl.trim()
        b.snaps.trim()
        return b
    }

    /**
     * Box around the bulk of the drawing: the middle 99% of objects (by centre), widened, then grown to every object
     * that touches it. Far-away strays (a stray point kilometres off) are left out, so the view fits what matters.
     */
    private fun robustBox(bb: FloatArray, n: Int, list: List<Prim>): FloatArray? {
        if (n == 0) return null
        // centres of up to 20 000 objects spread through the list (enough for the percentiles, and quick)
        val stp = maxOf(1, n / 20000)
        val m0 = (n + stp - 1) / stp
        val sx = FloatArray(m0); val sy = FloatArray(m0)
        var q = 0; var i0 = 0
        while (i0 < n && q < m0) { sx[q] = (bb[4 * i0] + bb[4 * i0 + 2]) / 2; sy[q] = (bb[4 * i0 + 1] + bb[4 * i0 + 3]) / 2; q++; i0 += stp }
        sx.sort(0, q); sy.sort(0, q)
        val lo = (q * 0.005).toInt(); val hi = (q - 1 - lo).coerceAtLeast(lo)
        val w = (sx[hi] - sx[lo]).coerceAtLeast(1e-6f); val h = (sy[hi] - sy[lo]).coerceAtLeast(1e-6f)
        val m = maxOf(w, h) * 0.6f
        val ax0 = sx[lo] - m; val ax1 = sx[hi] + m; val ay0 = sy[lo] - m; val ay1 = sy[hi] + m
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        for (i in 0 until n) {
            if (bb[4 * i + 2] < ax0 || bb[4 * i] > ax1 || bb[4 * i + 3] < ay0 || bb[4 * i + 1] > ay1) continue
            val t = list[i] as? TextPrim
            if (t != null) { x0 = minOf(x0, t.x); x1 = maxOf(x1, t.x); y0 = minOf(y0, t.y); y1 = maxOf(y1, t.y); continue }
            x0 = minOf(x0, bb[4 * i]); y0 = minOf(y0, bb[4 * i + 1]); x1 = maxOf(x1, bb[4 * i + 2]); y1 = maxOf(y1, bb[4 * i + 3])
        }
        return if (x0 <= x1) floatArrayOf(x0, y0, x1, y1) else null
    }

    /** Re-collects everything visible (after layer changes or edits). */
    /** Rebuilds everything after the drawing or layers changed. */
    fun rebuild() {
        val d = doc ?: run { batch = null; modelBatch = null; layoutBatch = null; redraw(); return }
        // the active layout's objects follow the drawing (objects can be added on it)
        for (l in d.layouts) if (l.editable) {
            val now = d.entities.filter { it.paper }
            if (now.size != l.entities.size || now.indices.any { now[it] !== l.entities[it] }) { l.entities = now; l.prims = null }
        }
        modelBatch = makeBatch(modelPrims(d, emptySet()), emptySet())
        vpBatches.clear()
        layoutBatches.clear()
        layoutVpSnaps.clear()
        cacheVersion++
        select()
    }

    /** Shows Model or the current layout, building the layout's batch the first time only. */
    private fun select() {
        val d = doc ?: return
        val l = layoutCur
        d.paperTarget = l?.editable == true
        if (l == null) {
            layoutBatch = null
            batch = modelBatch
        } else {
            val lb = layoutBatches.getOrPut(l) {
                val lb = makeBatch(d.layoutPrims(l).asSequence(), emptySet())
                for (vp in l.viewports) {
                    lb.ext((vp.cx - vp.w / 2).toFloat(), (vp.cy - vp.h / 2).toFloat())
                    lb.ext((vp.cx + vp.w / 2).toFloat(), (vp.cy + vp.h / 2).toFloat())
                }
                l.limits?.let { lb.ext(it[0].toFloat(), it[1].toFloat()); lb.ext(it[2].toFloat(), it[3].toFloat()) }
                // Snap to model geometry seen through each viewport, not only to the sheet's own lines.
                layoutVpSnaps[l]?.let { lb.vpSnaps = it; return@getOrPut lb }
                for (vp in l.viewports) {
                    val vb = vpBatch(d, vp) ?: continue
                    val px = vp.cx - vp.k * (vp.mx - d.originX)
                    val py = vp.cy - vp.k * (vp.my - d.originY)
                    val a = vb.snaps.a
                    var i = 0
                    while (i + 1 < vb.snaps.n) {
                        val sx = vp.k * a[i] + px
                        val sy = vp.k * a[i + 1] + py
                        if (abs(sx - vp.cx) <= vp.w / 2 && abs(sy - vp.cy) <= vp.h / 2) { lb.vpSnaps.add(sx); lb.vpSnaps.add(sy) }
                        i += 2
                    }
                }
                layoutVpSnaps[l] = lb.vpSnaps
                lb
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
        if (b.minX > b.maxX) {
            // nothing drawn yet: show about 12 m across, with 0,0 near the lower left
            scale = width / 12000f
            tx = width / 2f - 5000f * scale
            ty = height / 2f + 3000f * scale
            redraw(); return
        }
        val fb = if (layoutCur == null) b.fitBox else null
        val fx0 = fb?.get(0) ?: b.minX; val fy0 = fb?.get(1) ?: b.minY
        val fx1 = fb?.get(2) ?: b.maxX; val fy1 = fb?.get(3) ?: b.maxY
        val w = (fx1 - fx0).coerceAtLeast(1e-6f)
        val h = (fy1 - fy0).coerceAtLeast(1e-6f)
        scale = min(width / w, height / h) * 0.92f
        val cx = (fx0 + fx1) / 2
        val cy = (fy0 + fy1) / 2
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

    /**
     * View for printing on a page of [pw] x [ph] points: [scale, tx, ty]. [whole] fits the whole drawing
     * (or layout sheet); otherwise the part on screen ([vw] x [vh]) is fitted to the page.
     */
    fun pdfView(pw: Float, ph: Float, vw: Int, vh: Int, whole: Boolean): FloatArray {
        val a = pdfArea
        if (a != null && usePdfArea && pdfAreaLayout === layoutCur) {
            val w = (a[2] - a[0]).coerceAtLeast(1e-6f); val h = (a[3] - a[1]).coerceAtLeast(1e-6f)
            val s = min(pw / w, ph / h)
            clipNext = true
            return floatArrayOf(s, pw / 2 - (a[0] + a[2]) / 2 * s, ph / 2 + (a[1] + a[3]) / 2 * s)
        }
        val b = batch
        if (whole && b != null && b.minX <= b.maxX) {
            var x0 = b.minX; var x1 = b.maxX; var y0 = b.minY; var y1 = b.maxY
            layoutCur?.limits?.let { x0 = it[0].toFloat(); y0 = it[1].toFloat(); x1 = it[2].toFloat(); y1 = it[3].toFloat() }
            val w = (x1 - x0).coerceAtLeast(1e-6f); val h = (y1 - y0).coerceAtLeast(1e-6f)
            val s = min(pw / w, ph / h)
            return floatArrayOf(s, pw / 2 - (x0 + x1) / 2 * s, ph / 2 + (y0 + y1) / 2 * s)
        }
        val k = min(pw / vw.coerceAtLeast(1), ph / vh.coerceAtLeast(1))
        return floatArrayOf(scale * k, tx * k + (pw - vw * k) / 2, ty * k + (ph - vh * k) / 2)
    }

    /** Selection, measuring marks, magnifier crosshair and pen stroke only. */
    fun renderOverlays(p: Painter) = drawOverlays(p)

    // ---- PDF of a chosen area
    /** The area picked for the PDF, in the current space (x0, y0, x1, y1). */
    private var pdfArea: FloatArray? = null
    /** True while the PDF should cover only [pdfArea]. */
    var usePdfArea = false
    private var pdfAreaShown = false
    private var clipNext = false
    private var areaDone: (() -> Unit)? = null
    private var toolBeforeArea = PAN

    /** True when an area has been picked for the current view (Model or this layout). */
    fun hasPdfArea(): Boolean = pdfArea != null && pdfAreaLayout === layoutCur
    private var pdfAreaLayout: Layout? = null

    /** Paper direction that suits the picked area: true landscape, false portrait, null no area. */
    fun pdfAreaLandscape(): Boolean? {
        val a = pdfArea ?: return null
        if (!usePdfArea || pdfAreaLayout !== layoutCur) return null
        return (a[2] - a[0]) >= (a[3] - a[1])
    }

    /** Lets the user tap two corners of the area to print; [done] runs once both are picked. */
    fun pickPdfArea(done: () -> Unit) {
        if (doc == null) return
        if (tool != PDF_AREA) toolBeforeArea = tool
        areaDone = done
        tool = PDF_AREA
        pts.clear(); lastAim = null
        status("Tap one corner of the area to save as PDF, then the opposite corner (or drag the cursor)")
        redraw()
    }

    /** Stops picking an area (Cancel). */
    fun cancelPdfArea() {
        if (tool == PDF_AREA) { tool = toolBeforeArea; pts.clear(); hint() }
        areaDone = null; pdfAreaShown = false
        redraw()
    }

    /** Hides the blue frame of the picked area again (after saving). */
    fun hidePdfArea() { pdfAreaShown = false; redraw() }

    /** Draws the drawing (no overlays) with any view; used for the screen, magnifier, PNG and PDF. */
    /** Number of drawing parts in the current view; grows by the new objects when something is drawn. */
    val partCount: Int get() = batch?.parts?.size ?: 0

    /**
     * Draws only the parts from [fromPart] on (objects just drawn), on top of a picture of the view made earlier,
     * so adding a line doesn't redraw the whole drawing.
     */
    fun renderAppended(p: Painter, fromPart: Int, s: Float, tx: Float, ty: Float, dark: Boolean, w: Int, h: Int) {
        val b = batch ?: return
        for (i in fromPart until b.parts.size) if (b.parts[i].visibleAt(s, tx, ty, w, h)) p.drawBatch(b.parts[i], s, tx, ty, dark, w, h)
    }

    fun renderView(p: Painter, s: Float, tx: Float, ty: Float, dark: Boolean, w: Int, h: Int) {
        val a = pdfArea
        if (clipNext && a != null) {
            clipNext = false
            p.clear(if (dark) 0xFF121212.toInt() else 0xFFFFFFFF.toInt())
            p.pushClip(a[0] * s + tx, -a[3] * s + ty, a[2] * s + tx, -a[1] * s + ty)
            renderInner(p, s, tx, ty, dark, w, h)
            p.popClip()
            return
        }
        renderInner(p, s, tx, ty, dark, w, h)
    }

    private fun renderInner(p: Painter, s: Float, tx: Float, ty: Float, dark: Boolean, w: Int, h: Int) {
        val d = doc
        val l = layoutCur
        if (d == null || l == null) {
            p.clear(if (dark) 0xFF121212.toInt() else 0xFFFFFFFF.toInt())
            modelBatch?.let { drawParts(p, it, s, tx, ty, dark, w, h) }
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
            val vs = (vp.k * s).toFloat(); val vtx = (px * s + tx).toFloat(); val vty = (ty - py * s).toFloat()
            drawParts(p, b, vs, vtx, vty, dark, w, h)
            p.popClip()
        }
        layoutBatch?.let { drawParts(p, it, s, tx, ty, dark, w, h) }
    }

    /**
     * Draws a batch's parts. Counted by index from a size read once, so a drawing may be painted on another thread
     * while new objects are being added (they are painted next time).
     */
    private fun drawParts(p: Painter, b: Batch, s: Float, tx: Float, ty: Float, dark: Boolean, w: Int, h: Int) {
        val ps = b.parts
        val n = ps.size
        for (i in 0 until n) {
            val part = ps.getOrNull(i) ?: break
            if (part.visibleAt(s, tx, ty, w, h)) p.drawBatch(part, s, tx, ty, dark, w, h)
        }
    }

    /**
     * Gets ready everything drawing the current view needs (viewport batches of the layout). Call on the main
     * thread before handing [renderView] to a background thread, so that thread only reads.
     */
    fun prepareView() {
        val d = doc ?: return
        val l = layoutCur ?: return
        for (vp in l.viewports) vpBatch(d, vp)
    }

    private fun sx(x: Double) = (x * scale + tx).toFloat()
    private fun sy(y: Double) = (-y * scale + ty).toFloat()

    private fun primScreen(p: Painter, pr: Prim, color: Int, width: Float) = primScreen(p, pr, color, width, scale, tx, ty)

    private fun primScreen(p: Painter, pr: Prim, color: Int, width: Float, scale: Float, tx: Float, ty: Float) {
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
        val meas = measCol
        for (e in selection) for (pr in d.primsOf(e)) primScreen(p, pr, sel, 3 * dp)
        // live preview while rotating, moving or copying with the drag cursor
        val cp = cursorPoint
        if (cp != null && pts.size == 1 && selection.isNotEmpty() && tool in setOf(ROTATE, MOVE, COPY)) {
            val b0 = pts[0]
            val ang = if (tool == ROTATE) atan2(cp[1] - b0[1], cp[0] - b0[0]) else 0.0
            val cs = cos(ang).toFloat(); val sn = sin(ang).toFloat()
            val bx = b0[0].toFloat(); val by = b0[1].toFloat()
            val dx = if (tool == ROTATE) 0f else (cp[0] - b0[0]).toFloat()
            val dy = if (tool == ROTATE) 0f else (cp[1] - b0[1]).toFloat()
            val col = 0xC04DE8F0.toInt()
            fun seg(x0: Float, y0: Float, x1: Float, y1: Float) {
                val ax = bx + (x0 - bx) * cs - (y0 - by) * sn + dx; val ay = by + (x0 - bx) * sn + (y0 - by) * cs + dy
                val ex = bx + (x1 - bx) * cs - (y1 - by) * sn + dx; val ey = by + (x1 - bx) * sn + (y1 - by) * cs + dy
                p.line(ax * scale + tx, ty - ay * scale, ex * scale + tx, ty - ey * scale, col, 1.5f * dp)
            }
            var count = 0
            loop@ for (e in selection) for (pr in d.primsOf(e)) {
                val arr = when (pr) { is LinePrim -> pr.pts; is SegPrim -> pr.segs; else -> null } ?: continue
                val step = if (pr is LinePrim) 2 else 4
                var k = 0
                while (k + 3 < arr.size) { seg(arr[k], arr[k + 1], arr[k + 2], arr[k + 3]); k += step; if (++count > 20000) break@loop }
            }
            p.line(sx(b0[0]), sy(b0[1]), sx(cp[0]), sy(cp[1]), col, 1f * dp)
            if (tool == ROTATE) p.label((sx(b0[0]) + sx(cp[0])) / 2, (sy(b0[1]) + sy(cp[1])) / 2 - 22 * dp,
                fixed(ang * 180 / PI, 1) + "°", 0xFFFFFFFF.toInt(), labelBg, 18 * dp)
        }
        for (m in marks) if (m.layout === layoutCur) drawMark(p, d, m)
        pdfArea?.let { af ->
            val a = DoubleArray(4) { af[it].toDouble() }
            if ((tool == PDF_AREA || pdfAreaShown) && pdfAreaLayout === layoutCur) p.polygon(floatArrayOf(sx(a[0]), sy(a[1]), sx(a[2]), sy(a[1]), sx(a[2]), sy(a[3]), sx(a[0]), sy(a[3])),
                0x2242A5F5, 0xFF42A5F5.toInt(), 2 * dp)
        }
        if (pts.isNotEmpty() && tool == PDF_AREA) {
            val a = pts[0]; val c = cursorPoint ?: lastAim
            if (c != null) p.polygon(floatArrayOf(sx(a[0]), sy(a[1]), sx(c[0]), sy(a[1]), sx(c[0]), sy(c[1]), sx(a[0]), sy(c[1])),
                0x2242A5F5, 0xFF42A5F5.toInt(), 2 * dp)
        }
        if (pts.isNotEmpty()) {
            if (tool == RECT || tool == CLOUD || tool == PDF_AREA) {
                // nothing extra: the first corner dot is enough
            } else if (tool == AREA && pts.size >= 3) {
                val xy = FloatArray(pts.size * 2)
                for (k in pts.indices) { xy[2 * k] = sx(pts[k][0]); xy[2 * k + 1] = sy(pts[k][1]) }
                p.polygon(xy, 0x46FFB74D, meas, 2 * dp)
            } else {
                for (k in 0 until pts.size - 1) p.line(sx(pts[k][0]), sy(pts[k][1]), sx(pts[k + 1][0]), sy(pts[k + 1][1]), meas, 2 * dp)
            }
            for (q in pts) marker(p, sx(q[0]), sy(q[1]))
        }
        cursor?.let { c ->
            val q = cursorPoint ?: return@let
            val x = sx(q[0]); val y = sy(q[1])
            val r = 22 * dp
            p.line(x - r, y, x + r, y, measCol, 1.5f * dp)
            p.line(x, y - r, x, y + r, measCol, 1.5f * dp)
            if (lastSnapKind == 1) p.strokeRect(x - 6 * dp, y - 6 * dp, x + 6 * dp, y + 6 * dp, 0xFF00E676.toInt(), 1.5f * dp)
            else if (lastSnapKind == 2) {
                p.line(x - 6 * dp, y - 6 * dp, x + 6 * dp, y + 6 * dp, 0xFF00E676.toInt(), 1.5f * dp)
                p.line(x - 6 * dp, y + 6 * dp, x + 6 * dp, y - 6 * dp, 0xFF00E676.toInt(), 1.5f * dp)
            }
            val last = pts.lastOrNull()
            if (last != null && tool != COORD) {
                p.line(sx(last[0]), sy(last[1]), x, y, measCol, 2 * dp)
                if (tool == AREA && pts.size >= 2) p.line(x, y, sx(pts[0][0]), sy(pts[0][1]), measCol, 1 * dp)
                val live = when (tool) {
                    DIST, DIM -> evaluate(DIST, listOf(last, q))?.label
                    AREA -> if (pts.size >= 2) evaluate(AREA, pts + listOf(q))?.label else evaluate(DIST, listOf(last, q))?.label
                    ANGLE -> if (pts.size == 2) evaluate(ANGLE, pts + listOf(q))?.label else null
                    else -> evaluate(DIST, listOf(last, q))?.label
                }
                if (live != null) p.label((sx(last[0]) + x) / 2, (sy(last[1]) + y) / 2 - 24 * dp, live, 0xFFFFFFFF.toInt(), labelBg, 20 * dp)
            }
        }
        loupe?.let { lp ->
            val q = snap(lp[0], lp[1])
            val x = sx(q[0]); val y = sy(q[1])
            val r = 28 * dp
            val green = 0xFF00E676.toInt()
            p.line(x - r, y, x + r, y, green, 1.5f * dp)
            p.line(x, y - r, x, y + r, green, 1.5f * dp)
            if (lastSnapKind == 1) p.strokeRect(x - 6 * dp, y - 6 * dp, x + 6 * dp, y + 6 * dp, green, 1.5f * dp)
            else if (lastSnapKind == 2) {
                p.line(x - 6 * dp, y - 6 * dp, x + 6 * dp, y + 6 * dp, green, 1.5f * dp)
                p.line(x - 6 * dp, y + 6 * dp, x + 6 * dp, y - 6 * dp, green, 1.5f * dp)
            }
        }
        stroke?.let { st ->
            var k = 0
            while (k + 3 < st.n) {
                p.line(st.a[k] * scale + tx, -st.a[k + 1] * scale + ty, st.a[k + 2] * scale + tx, -st.a[k + 3] * scale + ty, 0xFFFF0000.toInt(), 2 * dp)
                k += 2
            }
        }
    }

    private val measCol = 0xFF4DE8F0.toInt()   // DWG FastView's cyan
    private val labelBg = 0x99000000.toInt()

    /** End marker like DWG FastView: a circle with a cross. */
    private fun marker(p: Painter, x: Float, y: Float) {
        val r = 7 * dp
        p.circle(x, y, r, measCol, false, 2 * dp)
        p.line(x - r * 1.5f, y, x + r * 1.5f, y, measCol, 1.5f * dp)
        p.line(x, y - r * 1.5f, x, y + r * 1.5f, measCol, 1.5f * dp)
    }

    private fun drawMark(p: Painter, d: CadDocument, m: Mark) {
        val w = 2 * dp
        val q = m.pts
        when (m.kind) {
            DIST, DIM -> if (q.size == 2) {
                p.line(sx(q[0][0]), sy(q[0][1]), sx(q[1][0]), sy(q[1][1]), measCol, w)
                for (r in q) marker(p, sx(r[0]), sy(r[1]))
            }
            AREA -> {
                val xy = FloatArray(q.size * 2)
                for (k in q.indices) { xy[2 * k] = sx(q[k][0]); xy[2 * k + 1] = sy(q[k][1]) }
                p.polygon(xy, 0x404DE8F0, measCol, w)
                for (r in q) marker(p, sx(r[0]), sy(r[1]))
            }
            ANGLE -> if (q.size == 3) {
                val v = q[1]
                p.line(sx(v[0]), sy(v[1]), sx(q[0][0]), sy(q[0][1]), measCol, w)
                p.line(sx(v[0]), sy(v[1]), sx(q[2][0]), sy(q[2][1]), measCol, w)
                // small arc between the two sides
                val a0 = atan2(q[0][1] - v[1], q[0][0] - v[0])
                var sweep = atan2(q[2][1] - v[1], q[2][0] - v[0]) - a0
                while (sweep <= -PI) sweep += 2 * PI
                while (sweep > PI) sweep -= 2 * PI
                val r = 26 * dp
                var px = sx(v[0]) + r * cos(a0).toFloat(); var py = sy(v[1]) - r * sin(a0).toFloat()
                for (k in 1..16) {
                    val a = a0 + sweep * k / 16
                    val nx = sx(v[0]) + r * cos(a).toFloat(); val ny = sy(v[1]) - r * sin(a).toFloat()
                    p.line(px, py, nx, ny, measCol, w)
                    px = nx; py = ny
                }
            }
            COORD -> q.firstOrNull()?.let { p.circle(sx(it[0]), sy(it[1]), 4 * dp, measCol, true, 0f) }
            RADIUS, LENGTH -> m.ent?.let { e ->
                val vp = m.vp
                if (vp == null) for (pr in d.primsOf(e)) primScreen(p, pr, measCol, 3 * dp)
                else {
                    val px = vp.cx - vp.k * (vp.mx - d.originX)
                    val py = vp.cy - vp.k * (vp.my - d.originY)
                    for (pr in d.primsOf(e)) primScreen(p, pr, measCol, 3 * dp, (vp.k * scale).toFloat(), (px * scale + tx).toFloat(), (ty - py * scale).toFloat())
                }
            }
        }
        val lx = sx(m.lx); var ly = sy(m.ly)
        // big number above the line, as in DWG FastView
        ly -= if (m.kind == AREA) 0f else 24 * dp
        p.label(lx, ly, m.label, 0xFFFFFFFF.toInt(), labelBg, 20 * dp)
    }

    private fun recText(label: String) = label.replace('\n', ' ') + (layoutCur?.let { " (layout ${it.name})" } ?: "")

    private fun record(kind: Int, list: List<DoubleArray>, label: String, lx: Double, ly: Double, ent: Entity? = null, vp: Viewport? = null) {
        val m = Mark(kind, list.map { it.copyOf() }.toMutableList(), label, layoutCur, lx, ly, ent, vp)
        val r = Rec(recText(label))
        m.rec = r
        marks.add(m)
        if (marks.size > 100) marks.removeAt(0)
        records.add(r)
        redoStack.clear()
        undoStack.add(Step(null, m))
        trimUndo()
        if (records.size > 500) records.removeAt(0)
    }

    // ------------------------------------------------------------------ measurement results

    private class Eval(val status: String, val label: String, val lx: Double, val ly: Double)

    /** Works out a measurement from its points (local coordinates of the current space). */
    private fun evaluate(kind: Int, q: List<DoubleArray>): Eval? {
        val d = doc ?: return null
        val inLayout = layoutCur != null
        when (kind) {
            DIST -> {
                if (q.size < 2) return null
                val dx = q[1][0] - q[0][0]
                val dy = q[1][1] - q[0][1]
                val ang = angText(atan2(dy, dx))
                val mx = (q[0][0] + q[1][0]) / 2; val my = (q[0][1] + q[1][1]) / 2
                if (!inLayout) {
                    val len = lenText(hypot(dx, dy))
                    return Eval("Distance $len   ΔX ${lenText(abs(dx))}   ΔY ${lenText(abs(dy))}   Angle $ang", f3(hypot(dx, dy) * convFactor().first), mx, my)
                }
                // In a layout, points inside a viewport are measured in drawing units (model size); the sheet size is shown too.
                val sheet = f3(hypot(dx, dy))
                val vp = measureVp(q) ?: return Eval("Distance $sheet (sheet)   ΔX ${f3(abs(dx))}   ΔY ${f3(abs(dy))}   Angle $ang", sheet, mx, my)
                val k = vp.k
                val f = convFactor().first
                return Eval("Distance ${lenText(hypot(dx, dy) / k)}   ΔX ${lenText(abs(dx) / k)}   ΔY ${lenText(abs(dy) / k)}   Angle $ang   (sheet $sheet, viewport 1:${trimmed(1 / k, 2)})",
                    f3(hypot(dx, dy) / k * f), mx, my)
            }
            AREA -> {
                if (q.size < 3) return null
                var a = 0.0; var per = 0.0; var cx = 0.0; var cy = 0.0
                for (k in q.indices) {
                    val p = q[k]; val r = q[(k + 1) % q.size]
                    a += p[0] * r[1] - r[0] * p[1]
                    per += hypot(r[0] - p[0], r[1] - p[1])
                    cx += p[0]; cy += p[1]
                }
                a = abs(a) / 2
                if (!inLayout) return Eval("Area ${areaText(a)}   Perimeter ${lenText(per)}", areaText(a).substringBefore("  ("), cx / q.size, cy / q.size)
                val vp = measureVp(q) ?: return Eval("Area ${f3(a)} (sheet)   Perimeter ${f3(per)}", f3(a), cx / q.size, cy / q.size)
                val k = vp.k
                return Eval("Area ${areaText(a / (k * k))}   Perimeter ${lenText(per / k)}   (sheet ${f3(a)})",
                    areaText(a / (k * k)).substringBefore("  ("), cx / q.size, cy / q.size)
            }
            ANGLE -> {
                if (q.size < 3) return null
                val v = q[1]
                var ang = atan2(q[2][1] - v[1], q[2][0] - v[0]) - atan2(q[0][1] - v[1], q[0][0] - v[0])
                while (ang < 0) ang += 2 * PI
                if (ang > PI) ang = 2 * PI - ang
                val txt = angText(ang)
                return Eval("Angle $txt   (outside ${angText(2 * PI - ang)})", txt, v[0], v[1])
            }
            COORD -> {
                val p = q.firstOrNull() ?: return null
                val vp = measureVp(listOf(p))
                val label = if (vp != null) "X ${f3(vp.mx + (p[0] - vp.cx) / vp.k)}  Y ${f3(vp.my + (p[1] - vp.cy) / vp.k)}"
                    else "X ${f3(p[0] + (if (inLayout) 0.0 else d.originX))}  Y ${f3(p[1] + (if (inLayout) 0.0 else d.originY))}"
                return Eval(label + if (vp == null && inLayout) " (sheet)" else "", label, p[0], p[1])
            }
        }
        return null
    }

    // ------------------------------------------------------------------ drag cursor (DWG FastView style)

    /** Finger position while placing a point by dragging; the cursor sits above-left of the finger so it stays visible. */
    private var cursor: FloatArray? = null
    private var cursorPoint: DoubleArray? = null
    private val POINT_TOOLS = setOf(DIST, AREA, ANGLE, COORD, LINE, CIRCLE, RECT, CLOUD, ARROW, DIM, MOVE, COPY, ROTATE, SCALE,
        POLYLINE, ARC, ELLIPSE, CONT, DIM_LINEAR, DIM_ANGULAR, PDF_AREA)

    /** True when one-finger drags place points with a cursor (two fingers then move and zoom). */
    fun usesCursor(): Boolean = doc != null && tool in POINT_TOOLS

    private fun cursorScreen(x: Float, y: Float) = floatArrayOf(x - 28 * dp, y - 72 * dp)

    fun cursorStart(x: Float, y: Float) { cursorMove(x, y) }

    fun cursorMove(x: Float, y: Float) {
        if (!usesCursor()) return
        val c = cursorScreen(x, y)
        cursor = c
        cursorPoint = snap(c[0], c[1])
        lastAim = cursorPoint
        val last = pts.lastOrNull()
        val q = cursorPoint!!
        when {
            last != null && tool == DIST -> evaluate(DIST, listOf(last, q))?.let { status(it.status) }
            tool == AREA && pts.size >= 2 -> evaluate(AREA, pts + listOf(q))?.let { status(it.status) }
            tool == COORD -> evaluate(COORD, listOf(q))?.let { status(it.status) }
            else -> status("Lift your finger to place the point. Use two fingers to move the drawing")
        }
        redraw()
    }

    /** Places the point under the cursor. */
    fun cursorEnd() {
        val c = cursor ?: return
        cursor = null; cursorPoint = null
        tap(c[0], c[1])
    }

    fun cursorCancel() { cursor = null; cursorPoint = null; redraw() }
    val cursorActive: Boolean get() = cursor != null

    /** Screen position of the cursor (for the platform magnifier), or null. */
    fun cursorAt(): FloatArray? = cursor?.copyOf()

    // ------------------------------------------------------------------ stretching a measurement

    private var grabMark: Mark? = null
    private var grabIndex = -1
    private var grabPending = false

    /**
     * Touch down: if it lands on a point of a measurement (finished, or one being made), that point
     * can be dragged to a new place, like DWG FastView. Returns true when a point was grabbed; the platform
     * then calls [grabMove] once the finger really moves (else [grabEnd] and treat it as a tap).
     */
    fun grabStart(x: Float, y: Float): Boolean {
        if (doc == null || tool !in setOf(DIST, AREA, ANGLE, COORD, LINE, CIRCLE, RECT, CLOUD, ARROW, DIM)) return false
        val reach = 26 * dp
        var best = reach * reach
        grabMark = null; grabIndex = -1; grabPending = false
        for ((i, p) in pts.withIndex()) {
            val dx = sx(p[0]) - x; val dy = sy(p[1]) - y
            val d2 = dx * dx + dy * dy
            if (d2 < best) { best = d2; grabIndex = i; grabPending = true }
        }
        if (tool in setOf(DIST, AREA, ANGLE, COORD)) {
            for (m in marks.asReversed()) {
                if (m.layout !== layoutCur || m.kind != tool) continue
                for ((i, p) in m.pts.withIndex()) {
                    val dx = sx(p[0]) - x; val dy = sy(p[1]) - y
                    val d2 = dx * dx + dy * dy
                    if (d2 < best) { best = d2; grabIndex = i; grabPending = false; grabMark = m }
                }
            }
        }
        if (grabIndex >= 0) {
            val q = if (grabPending) pts[grabIndex] else grabMark!!.pts[grabIndex]
            grabDx = sx(q[0]) - x; grabDy = sy(q[1]) - y
        }
        return grabIndex >= 0
    }

    private var grabDx = 0f
    private var grabDy = 0f

    val grabbing: Boolean get() = grabIndex >= 0

    fun grabMove(x: Float, y: Float) {
        if (grabIndex < 0) return
        // the point follows the finger at an offset, so it stays visible (as in DWG FastView)
        val c = floatArrayOf(x + grabDx, y + grabDy)
        loupe = c
        val p = snap(c[0], c[1])
        val m = grabMark
        if (grabPending) {
            if (grabIndex < pts.size) pts[grabIndex] = p
            evaluate(tool, pts)?.let { status(it.status) }
        } else if (m != null && grabIndex < m.pts.size) {
            m.pts[grabIndex] = p
            evaluate(m.kind, m.pts)?.let { e ->
                m.label = e.label; m.lx = e.lx; m.ly = e.ly
                m.rec?.text = recText(e.label)
                status(e.status)
            }
        }
        redraw()
    }

    fun grabEnd() {
        if (grabIndex < 0) return
        grabIndex = -1; grabMark = null; grabPending = false
        loupe = null
        redraw()
    }

    // ------------------------------------------------------------------ pen & magnifier

    fun penBegin(x: Float, y: Float) {
        if (doc == null || !canDrawHere() || tool != PEN) return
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
            val ox = if (layoutCur != null) 0.0 else d.originX
            val oy = if (layoutCur != null) 0.0 else d.originY
            val arr = DoubleArray(st.n) { i -> st.a[i].toDouble() + if (i % 2 == 0) ox else oy }
            add(EntityOps.polyline(d, arr, "MARKUP", markupColor))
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
        val prefix = layoutCur?.let { "Layout \"${it.name}\". " } ?: ""
        val hold = " Or drag: a cursor appears above your finger, lift to place the point. Two fingers move and zoom."
        status(prefix + when (tool) {
            PAN -> "Drag to move, pinch to zoom, double-tap to zoom in"
            SELECT -> "Tap objects to select them. Tap empty space to clear"
            DIST -> "Tap two points. Points snap to corners, ends and centres.$hold"
            AREA -> "Tap the corners of the area.$hold"
            COORD -> "Tap a point to read its X and Y.$hold"
            PEN -> "Draw with one finger. Use two fingers to zoom"
            NOTE -> "Tap where the note should go"
            LINE -> "Tap the start point, then the end point. For an exact length use By value in the panel on the right.$hold"
            CIRCLE -> "Tap the centre, then a point on the circle. For an exact radius use By value in the panel on the right"
            TEXT -> "Tap where the text should go"
            ANGLE -> "Tap a point on the first side, then the corner, then a point on the second side.$hold"
            RADIUS -> "Tap a circle or arc to read its radius, diameter and length"
            LENGTH -> "Tap an object to read its length (and area when it is closed)"
            RECT -> "Tap the first corner of the rectangle.$hold"
            CLOUD -> "Tap the first corner of the revision cloud.$hold"
            ARROW -> "Tap where the arrow should point.$hold"
            POLYLINE -> "Tap the points of the polyline. Tap the first point to close it, the last point again to finish.$hold"
            ARC -> "Arc through three points: tap the start.$hold"
            ELLIPSE -> "Tap the centre of the ellipse.$hold"
            CONT -> "Continuous distance: tap the first point, then each next point.$hold"
            DIM_LINEAR -> "Linear (horizontal or vertical) dimension: tap the first point.$hold"
            DIM_RADIUS -> "Tap a circle or arc where the radius dimension should point"
            DIM_DIAMETER -> "Tap a circle or arc where the diameter dimension should point"
            DIM_ANGULAR -> "Angle dimension: tap a point on the first side, then the corner, then the second side.$hold"
            OFFSET -> "Tap a line, circle, arc or polyline to offset"
            LAYER_OFF -> "Tap an object to turn its layer off"
            LAYER_ISO -> "Tap an object to keep only its layer on"
            LAYER_CUR -> "Tap an object to make its layer current (new objects go on it)"
            DIM -> "Tap the first point to dimension.$hold"
            else -> if (selection.isEmpty()) "Select objects first with the Select tool" else "Tap the base point"
        })
    }

    private fun f3(v: Double): String = trimmed(v, decimals)
    private fun unit(): String =
        if (layoutCur != null) " (sheet)" else doc?.unitName?.let { if (it.isEmpty()) "" else " $it" } ?: ""

    /** Unit of the drawing's model space (saved unit, else the assumed one). */
    fun drawingUnit(): String = doc?.unitName?.ifEmpty { assumeUnit } ?: assumeUnit

    private fun convFactor(): Pair<Double, String> {
        val src = drawingUnit()
        val dst = showUnit.ifEmpty { src }
        val a = UNIT_MM[src]; val b = UNIT_MM[dst]
        return if (a != null && b != null) Pair(a / b, dst) else Pair(1.0, src)
    }

    /** A length in drawing units, as text with its unit; [model] false = sheet units of a layout. */
    fun lenText(v: Double, model: Boolean = true): String {
        if (!model) return "${f3(v)} (sheet)"
        val (f, u) = convFactor()
        return f3(v * f) + if (u.isEmpty()) "" else " $u"
    }

    fun areaText(a: Double, model: Boolean = true): String {
        if (!model) return "${f3(a)} (sheet)"
        val (f, u) = convFactor()
        val v = a * f * f
        val mm = UNIT_MM[u]
        val extra = if (mm != null && u != "m") "  (${f3(v * mm * mm / 1e6)} m²)" else ""
        return f3(v) + (if (u.isEmpty()) "" else " $u²") + extra
    }

    private fun angText(rad: Double): String {
        var a = rad * 180 / PI
        if (a < 0) a += 360
        return fixed(a, 2.coerceAtMost(decimals)) + "°"
    }

    /** 0 = free point, 1 = on an end/corner/centre/midpoint, 2 = on a line. */
    private var lastSnapKind = 0
    private val lastSnapHit: Boolean get() = lastSnapKind != 0

    /**
     * Where a tap lands (local coordinates): the nearest end, corner, centre or midpoint within reach of
     * the finger; failing that, the nearest point on a line close by (so wall-to-wall distances work);
     * otherwise the tapped point itself.
     */
    private fun snap(x: Float, y: Float): DoubleArray {
        lastSnapKind = 0
        val b = batch ?: return localOf(x, y)
        val p = localOf(x, y)
        val tolPx = 22 * dp
        val tol = (tolPx / scale)
        var best = tolPx * tolPx
        var hitD: DoubleArray? = null
        // ends, corners, centres, midpoints (only those near the finger, through the grid)
        val pi = b.pointIndex
        val px0 = p[0].toFloat(); val py0 = p[1].toFloat()
        pi.grid?.let { g ->
            val a = b.snaps.a
            g.query(px0 - tol, py0 - tol, px0 + tol, py0 + tol) { i ->
                val dx = a[2 * i] * scale + tx - x
                val dy = -a[2 * i + 1] * scale + ty - y
                val d2 = dx * dx + dy * dy
                if (d2 < best) { best = d2; hitD = doubleArrayOf(a[2 * i].toDouble(), a[2 * i + 1].toDouble()) }
            }
        }
        run {
            // snap points added after the grid was built (objects just drawn)
            val a = b.snaps.a
            for (i in pi.pointCount until b.snaps.n / 2) {
                val dx = a[2 * i] * scale + tx - x
                val dy = -a[2 * i + 1] * scale + ty - y
                val d2 = dx * dx + dy * dy
                if (d2 < best) { best = d2; hitD = doubleArrayOf(a[2 * i].toDouble(), a[2 * i + 1].toDouble()) }
            }
        }
        pi.vpGrid?.let { g ->
            val va = b.vpSnaps.a
            g.query(px0 - tol, py0 - tol, px0 + tol, py0 + tol) { i ->
                val dx = (va[2 * i] * scale + tx - x).toFloat()
                val dy = (-va[2 * i + 1] * scale + ty - y).toFloat()
                val d2 = dx * dx + dy * dy
                if (d2 < best) { best = d2; hitD = doubleArrayOf(va[2 * i], va[2 * i + 1]) }
            }
        }
        hitD?.let { lastSnapKind = 1; return it }
        // nearest point on a visible line
        val lineTol = (12 * dp / scale).toDouble()
        var bestD = lineTol
        var hit: DoubleArray? = null
        fun scanSeg(arr: FloatArray, o: Int, k2: Double, ox: Double, oy: Double) {
            val ax = arr[o] * k2 + ox; val ay = arr[o + 1] * k2 + oy
            val ex = arr[o + 2] * k2 + ox; val ey = arr[o + 3] * k2 + oy
            val vx = ex - ax; val vy = ey - ay
            val l2 = vx * vx + vy * vy
            val t = if (l2 == 0.0) 0.0 else (((p[0] - ax) * vx + (p[1] - ay) * vy) / l2).coerceIn(0.0, 1.0)
            val qx = ax + t * vx; val qy = ay + t * vy
            val dd = hypot(p[0] - qx, p[1] - qy)
            if (dd < bestD) { bestD = dd; hit = doubleArrayOf(qx, qy) }
        }
        fun scan(b2: Batch, si: SegIndex, k2: Double, ox: Double, oy: Double) {
            // parts drawn after the grid was built
            for (pi2 in si.partCount until b2.parts.size) for (fl in b2.parts[pi2].segMap.values) {
                var o = 0
                while (o + 3 < fl.n) { scanSeg(fl.a, o, k2, ox, oy); o += 4 }
            }
            val g = si.grid ?: return
            // query in batch coordinates: batch -> local = arr * k2 + (ox, oy)
            val bx = ((p[0] - ox) / k2).toFloat(); val by = ((p[1] - oy) / k2).toFloat()
            val r = (lineTol / k2).toFloat()
            g.query(bx - r, by - r, bx + r, by + r) { id ->
                val arr = si.arrays[si.arrayOf[id]]; val o = si.offsetOf[id]
                val ax = arr[o] * k2 + ox; val ay = arr[o + 1] * k2 + oy
                val ex = arr[o + 2] * k2 + ox; val ey = arr[o + 3] * k2 + oy
                val vx = ex - ax; val vy = ey - ay
                val l2 = vx * vx + vy * vy
                val t = if (l2 == 0.0) 0.0 else (((p[0] - ax) * vx + (p[1] - ay) * vy) / l2).coerceIn(0.0, 1.0)
                val qx = ax + t * vx; val qy = ay + t * vy
                val dd = hypot(p[0] - qx, p[1] - qy)
                if (dd < bestD) { bestD = dd; hit = doubleArrayOf(qx, qy) }
            }
        }
        scan(b, b.segIndex, 1.0, 0.0, 0.0)
        val d = doc
        val l = layoutCur
        if (d != null && l != null) {
            val vp = measureVp(listOf(p))
            if (vp != null) {
                val vb = vpBatch(d, vp)
                if (vb != null) {
                    val px = vp.cx - vp.k * (vp.mx - d.originX)
                    val py = vp.cy - vp.k * (vp.my - d.originY)
                    scan(vb, vb.segIndex, vp.k, px, py)
                }
            }
        }
        hit?.let { lastSnapKind = 2; return it }
        return p
    }

    private fun segDist(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
        val vx = bx - ax; val vy = by - ay
        val l2 = vx * vx + vy * vy
        var t = if (l2 == 0.0) 0.0 else ((px - ax) * vx + (py - ay) * vy) / l2
        t = t.coerceIn(0.0, 1.0)
        return hypot(px - (ax + t * vx), py - (ay + t * vy))
    }

    private fun hit(x: Float, y: Float): Entity? {
        val p = localOf(x, y)
        return hitLocal(p[0], p[1], (20 * dp / scale).toDouble())?.first
    }

    /** Distance from a point to a prim (MAX_VALUE if far); [seg] receives the nearest segment's start index. */
    private fun primDist(pr: Prim, px: Double, py: Double, tol: Double, seg: IntArray?): Double {
        return when (pr) {
            is LinePrim -> {
                var m = Double.MAX_VALUE
                val a = pr.pts
                var k = 0
                while (k + 3 < a.size) {
                    val s = segDist(px, py, a[k].toDouble(), a[k + 1].toDouble(), a[k + 2].toDouble(), a[k + 3].toDouble())
                    if (s < m) { m = s; seg?.set(0, k) }
                    k += 2
                }
                m
            }
            is SegPrim -> {
                var m = Double.MAX_VALUE
                val a = pr.segs
                var k = 0
                while (k + 3 < a.size) {
                    val s = segDist(px, py, a[k].toDouble(), a[k + 1].toDouble(), a[k + 2].toDouble(), a[k + 3].toDouble())
                    if (s < m) { m = s; seg?.set(0, k) }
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
                        val s = segDist(px, py, poly[k].toDouble(), poly[k + 1].toDouble(), poly[j].toDouble(), poly[j + 1].toDouble())
                        if (s < m) m = s
                        k += 2
                    }
                }
                m
            }
            is TextPrim -> {
                val r = hypot(px - pr.x, py - pr.y)
                val reach = maxOf(tol, (pr.maxChars * pr.h * 0.6 * abs(pr.wf)))
                if (r < reach) r * 0.5 * tol / reach else Double.MAX_VALUE
            }
        }
    }

    /** Nearest circle or arc (even inside blocks) to a model-local point: [entity, arc data]. */
    private fun hitArc(px: Double, py: Double, tol: Double): Pair<Entity, DoubleArray>? {
        val d = doc ?: return null
        var best = tol
        var found: Pair<Entity, DoubleArray>? = null
        val seg = IntArray(1)
        for (e in d.entities) {
            if (d.hidden(e) || !d.layer(e.layerName).visible) continue
            for (pr in d.primsOf(e)) {
                if (pr !is LinePrim || !pr.layer.visible) continue
                val dist = primDist(pr, px, py, tol, seg)
                if (dist < best) {
                    val a = arcAt(pr, seg[0]) ?: continue
                    best = dist; found = Pair(e, a)
                }
            }
        }
        return found
    }

    /** Nearest model object to a model-local point, with the prim that was hit. */
    private fun hitLocal(px: Double, py: Double, tol: Double, linesOnly: Boolean = false): Pair<Entity, Prim>? {
        val d = doc ?: return null
        var best = tol
        var found: Pair<Entity, Prim>? = null
        for (e in d.entities) {
            if (d.hidden(e) || !d.layer(e.layerName).visible) continue
            for (pr in d.primsOf(e)) {
                if (!pr.layer.visible) continue
                if (linesOnly && pr !is LinePrim && pr !is SegPrim) continue
                val dist = primDist(pr, px, py, tol, null)
                if (dist < best) { best = dist; found = Pair(e, pr) }
            }
        }
        return found
    }

    /**
     * Model-local point and pick tolerance for a screen tap: in a layout the tap is carried
     * through the viewport under it into model space. Returns null in a layout outside every viewport.
     */
    private fun modelPick(x: Float, y: Float): Triple<DoubleArray, Double, Viewport?>? {
        val d = doc ?: return null
        val loc = localOf(x, y)
        val tol = (20 * dp / scale).toDouble()
        val l = layoutCur ?: return Triple(loc, tol, null)
        val vp = measureVp(listOf(loc)) ?: return null
        val px = vp.cx - vp.k * (vp.mx - d.originX)
        val py = vp.cy - vp.k * (vp.my - d.originY)
        if (l.viewports.isEmpty()) return null
        return Triple(doubleArrayOf((loc[0] - px) / vp.k, (loc[1] - py) / vp.k), tol / vp.k, vp)
    }

    private fun circumcircle(ax: Double, ay: Double, bx: Double, by: Double, cx: Double, cy: Double): DoubleArray? {
        val dd = 2 * (ax * (by - cy) + bx * (cy - ay) + cx * (ay - by))
        if (abs(dd) < 1e-18) return null
        val a2 = ax * ax + ay * ay; val b2 = bx * bx + by * by; val c2 = cx * cx + cy * cy
        val ux = (a2 * (by - cy) + b2 * (cy - ay) + c2 * (ay - by)) / dd
        val uy = (a2 * (cx - bx) + b2 * (ax - cx) + c2 * (bx - ax)) / dd
        return doubleArrayOf(ux, uy, hypot(ax - ux, ay - uy))
    }

    /**
     * Finds the arc that the tapped curve follows: works for circles, arcs, polyline arcs and curves
     * inside blocks, because it reads the drawn shape. Returns [cx, cy, r, sweepRadians, closed(0/1)].
     */
    private fun arcAt(pr: LinePrim, k0: Int): DoubleArray? {
        val a = pr.pts
        val n = a.size / 2
        if (n < 4) return null
        val i0 = k0 / 2
        fun px(i: Int) = a[2 * i].toDouble()
        fun py(i: Int) = a[2 * i + 1].toDouble()
        val lo0 = (i0 - 2).coerceAtLeast(0)
        val hi0 = (lo0 + 4).coerceAtMost(n - 1)
        val mid = (lo0 + hi0) / 2
        val c = circumcircle(px(lo0), py(lo0), px(mid), py(mid), px(hi0), py(hi0)) ?: return null
        val r = c[2]
        val tol = r * 2e-3 + 1e-9
        fun on(i: Int) = abs(hypot(px(i) - c[0], py(i) - c[1]) - r) <= tol
        for (i in lo0..hi0) if (!on(i)) return null
        var lo = lo0; var hi = hi0
        while (lo > 0 && on(lo - 1)) lo--
        while (hi < n - 1 && on(hi + 1)) hi++
        var sweep = 0.0
        for (i in lo until hi) {
            var da = atan2(py(i + 1) - c[1], px(i + 1) - c[0]) - atan2(py(i) - c[1], px(i) - c[0])
            while (da <= -PI) da += 2 * PI
            while (da > PI) da -= 2 * PI
            sweep += da
        }
        if (abs(sweep) < 0.02) return null
        val closed = abs(abs(sweep) - 2 * PI) < 1e-3 * 2 * PI
        return doubleArrayOf(c[0], c[1], r, abs(sweep), if (closed) 1.0 else 0.0)
    }

    private val redoStack = ArrayList<Step>()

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
        undoStack.add(Step(ArrayList(d.entities), null))
        trimUndo()
    }

    /** Keeps at most 30 drawing snapshots (memory) and 200 steps in all. */
    private fun trimUndo() {
        while (undoStack.size > 200) undoStack.removeAt(0)
        var snaps = undoStack.count { it.entities != null }
        while (snaps > 30) {
            val i = undoStack.indexOfFirst { it.entities != null }
            undoStack.removeAt(i); snaps--
        }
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
        added(listOf(e))
    }

    /**
     * Fast path after new objects were added: only they are prepared and laid on top of the drawing, instead of
     * rebuilding the whole drawing (which made drawing on big files slow). Undo and edits still rebuild fully.
     */
    private fun added(list: List<Entity>) {
        val d = doc ?: return
        val mb = modelBatch
        d.modified = true
        if (list.any { it.paper }) {
            // objects on the layout: their drawing is laid on top of the layout's
            for (l in d.layouts) if (l.editable) {
                l.entities = d.entities.filter { it.paper }
                val newPrims = list.filter { it.paper }.flatMap { PrimBuilder(d).build(it, Mat2.I, true) }
                l.prims = l.prims?.let { it + newPrims }
                val lb = layoutBatches[l]
                if (lb != null) lb.append(makeBatch(newPrims.asSequence(), emptySet())) else layoutBatches.remove(l)
            }
            select()
        } else if (mb != null) {
            val extra = makeBatch(list.asSequence().filter { !d.hidden(it) && d.layer(it.layerName).visible }
                .flatMap { d.primsOf(it).asSequence() }, emptySet())
            mb.append(extra)
            for ((frozen, vb) in vpBatches) {
                vb.append(makeBatch(list.asSequence().filter { !d.hidden(it) && d.layer(it.layerName).visible && it.layerName !in frozen }
                    .flatMap { d.primsOf(it).asSequence() }, frozen))
            }
            select()
        } else rebuild()
        onEdited?.invoke()
    }

    /**
     * Undo, like DWG FastView: first a point you are still placing, then the last measurement or edit, in the
     * order they were made.
     */
    fun undo() {
        val d = doc ?: return
        if (pts.isNotEmpty()) {
            pts.removeAt(pts.size - 1)
            status(if (pts.isEmpty()) "Point removed" else "Last point removed")
            redraw(); return
        }
        if (undoStack.isEmpty()) { status("Nothing to undo"); return }
        val st = undoStack.removeAt(undoStack.size - 1)
        val m = st.mark
        if (m != null) {
            marks.remove(m); m.rec?.let { records.remove(it) }
            redoStack.add(st)
            status("Measurement removed")
            redraw(); return
        }
        redoStack.add(Step(ArrayList(d.entities), null))
        d.entities = st.entities!!
        selection.clear()
        edited()
        status("Undone")
    }

    fun redo() {
        val d = doc ?: return
        if (redoStack.isEmpty()) { status("Nothing to redo"); return }
        val st = redoStack.removeAt(redoStack.size - 1)
        val m = st.mark
        if (m != null) {
            marks.add(m); m.rec?.let { records.add(it) }
            undoStack.add(st)
            status("Measurement back")
            redraw(); return
        }
        undoStack.add(Step(ArrayList(d.entities), null))
        d.entities = st.entities!!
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

    private val MEASURE_TOOLS = setOf(PAN, DIST, AREA, COORD, ANGLE, RADIUS, LENGTH, CONT)

    /** New objects can be drawn in Model, and on the layout whose objects are saved with the drawing. */
    fun canDrawHere(): Boolean = layoutCur?.editable ?: true

    /** Colour for new objects (AutoCAD colour number; null = ByLayer). */
    var drawColor: Int? = null

    /**
     * The Colour button: sets the colour of new drawings and markup and, when objects are selected,
     * recolours them too (DWG FastView's Color).
     */
    fun setCurrentColor(aci: Int) {
        drawColor = if (aci == 256) null else aci
        markupColor = if (aci == 256) 1 else aci
        if (selection.isNotEmpty()) setSelectionColor(aci)
        else status("New objects will be ${COLORS.firstOrNull { it.second == aci }?.first ?: "colour $aci"}")
    }

    // Layer tools
    private val layerHistory = ArrayList<Map<String, Boolean>>()

    private fun saveLayerState() {
        val d = doc ?: return
        layerHistory.add(d.layers.mapValues { it.value.visible })
        if (layerHistory.size > 20) layerHistory.removeAt(0)
    }

    /** Layer Previous: undoes the last layer change made with these tools. */
    fun layerPrevious() {
        val d = doc ?: return
        val st = layerHistory.removeLastOrNull() ?: run { status("No earlier layer state"); return }
        for ((n, v) in st) d.layers[n]?.visible = v
        layersChanged("Layers restored")
    }

    /** Turn All Layers On. */
    fun allLayersOn() {
        val d = doc ?: return
        saveLayerState()
        for (l in d.layers.values) l.visible = true
        d.applyLayerChanges()
        layersChanged("All layers on")
    }

    /** New layer: creates it and makes it current. */
    fun addLayer(name: String, aci: Int = 7) {
        val d = doc ?: return
        val n = name.trim()
        if (n.isEmpty()) return
        d.ensureLayer(n, aci)
        d.currentLayer = n
        status("Layer \"$n\" created and made current")
    }

    private fun layersChanged(msg: String) {
        rebuild()
        status(msg)
    }

    private fun addAll(list: List<Entity>) {
        val d = doc ?: return
        if (list.isEmpty()) return
        pushUndo()
        d.entities.addAll(list)
        added(list)
    }

    /** Applies [f] to every selected object as one undoable edit. */
    private fun editSelection(f: (Entity) -> Entity) {
        val d = doc ?: return
        pushUndo()
        val list = d.entities
        val newSel = LinkedHashSet<Entity>()
        for (i in list.indices) if (list[i] in selection) {
            val e2 = f(list[i])
            list[i] = e2
            newSel.add(e2)
        }
        selection.clear(); selection.addAll(newSel)
        edited()
    }

    /** Colour for the selected objects (AutoCAD colour number, 256 = ByLayer). */
    fun setSelectionColor(aci: Int) {
        if (doc == null) return
        if (selection.isEmpty()) { status("Select objects first with the Select tool"); return }
        val n = selection.size
        editSelection { EntityOps.setColor(it, aci) }
        status("Colour changed on $n object${if (n == 1) "" else "s"}")
        redraw()
    }

    /** Where the drag cursor last pointed (gives the direction for a typed length). */
    private var lastAim: DoubleArray? = null

    /**
     * Reads a typed length such as "5m", "5000", "12.5 ft", "3'" or "250 cm", with an optional angle after "<"
     * ("5m<90"). Returns [length in drawing units, angle in degrees or NaN]; no unit = the unit shown in measurements.
     */
    private fun parseLength(text: String): DoubleArray? {
        val t = text.trim().lowercase().replace(',', '.')
        val parts = t.split('<')
        val m = Regex("""^\s*([0-9]*\.?[0-9]+)\s*(mm|cm|m|in|"|ft|')?\s*$""").find(parts[0]) ?: return null
        val v = m.groupValues[1].toDoubleOrNull() ?: return null
        val unit = when (m.groupValues[2]) { "\"" -> "in"; "'" -> "ft"; else -> m.groupValues[2] }
        val drawing = drawingUnit().ifEmpty { "mm" }
        val typed = unit.ifEmpty { showUnit.ifEmpty { drawing } }
        val a = UNIT_MM[typed]; val b = UNIT_MM[drawing]
        val len = if (a != null && b != null) v * a / b else v
        val ang = parts.getOrNull(1)?.trim()?.removeSuffix("°")?.toDoubleOrNull() ?: Double.NaN
        return doubleArrayOf(len, ang)
    }

    /** Drawing units to the current space (sheet units through a viewport on a layout). */
    private fun toSpace(len: Double, at: DoubleArray): Double {
        if (layoutCur == null) return len
        val vp = measureVp(listOf(at)) ?: return len
        return len * vp.k
    }

    /** True while a line, polyline, circle or rectangle has its first point: the app then shows a "Type length" button. */
    private val SIZE_TOOLS = setOf(LINE, POLYLINE, CIRCLE, RECT)
    /** Size typed in the side panel before any point was tapped; drawn from the next tapped point. */
    private var pendingSize: String? = null

    /** Labels of the side panel's boxes for the current tool (empty: no panel). */
    fun panelLabels(): List<String> = when (tool) {
        LINE, POLYLINE -> listOf("Length (e.g. 5m, 5000)", "Angle ° (0 right, 90 up)")
        CIRCLE -> listOf("Radius (e.g. 2.5m)")
        RECT -> listOf("Width (e.g. 5m)", "Height (e.g. 3m)")
        else -> emptyList()
    }

    /** Drops a size typed in the side panel that is waiting for its start point (back to drawing by hand). */
    fun clearPendingSize() {
        if (pendingSize != null) { pendingSize = null; hint() }
    }

    fun panelTitle(): String = when (tool) {
        LINE -> "Exact line"; POLYLINE -> "Exact segment"; CIRCLE -> "Exact circle"; RECT -> "Exact rectangle"; else -> ""
    }

    /**
     * OK in the side panel. With a start point already tapped the shape is drawn at once (direction: angle box,
     * else where the cursor pointed, else to the right). Otherwise it is drawn from the next tapped point.
     */
    fun applyPanel(values: List<String>) {
        val d = doc ?: return
        if (tool !in SIZE_TOOLS) return
        val v0 = values.getOrNull(0)?.trim().orEmpty()
        val v1 = values.getOrNull(1)?.trim().orEmpty()
        val a = parseLength(v0)?.get(0)
        if (a == null || a <= 0) { status("Type a size such as 5m, 5000 or 12ft"); return }
        val str = when (tool) {
            RECT -> {
                val b = parseLength(v1)?.get(0)
                if (b == null || b <= 0) { status("Type the height too, e.g. 3m"); return }
                "$v0 x $v1"
            }
            CIRCLE -> v0
            else -> {
                if (v1.isNotEmpty() && v1.replace("°", "").trim().toDoubleOrNull() == null) { status("Angle must be a number, e.g. 90"); return }
                if (v1.isEmpty()) v0 else v0 + "<" + v1.replace("°", "").trim()
            }
        }
        if (pts.isNotEmpty()) { applyTypedLength(d, str); redraw(); return }
        pendingSize = str
        status(when (tool) {
            CIRCLE -> "Now tap the centre: a circle of radius ${lenText(a)} is drawn there"
            RECT -> "Now tap the first corner: the rectangle is drawn from there"
            else -> "Now tap the start point: a ${lenText(a)} line is drawn from there" + (if (v1.isEmpty()) " to the right" else " at $v1°")
        })
    }

    fun canTypeLength(): Boolean = doc != null && tool in setOf(LINE, POLYLINE, CIRCLE, RECT)

    /**
     * The "Length" button: type an exact size (5m, 5000, 12 ft, with "<angle" if wanted).
     * Line / Polyline: the next segment from the last point (direction = where the cursor last pointed);
     * Circle: the radius; Rectangle: "width x height". With one line, circle or arc selected: changes its size.
     */
    fun enterLength() {
        val d = doc ?: return
        val single = selection.singleOrNull()
        if (tool in setOf(LINE, POLYLINE, CIRCLE, RECT) && pts.isNotEmpty()) {
            val title = when (tool) {
                CIRCLE -> "Radius (e.g. 2.5m or 2500)"
                RECT -> "Width x height (e.g. 5m x 3m)"
                else -> "Length (e.g. 5m, 5000, 12ft; angle: 5m<90)"
            }
            onAskText?.invoke(title) { str -> applyTypedLength(d, str) }
            return
        }
        if (single != null && single.type in setOf("LINE", "CIRCLE", "ARC") && layoutCur == null) {
            onAskText?.invoke(if (single.type == "LINE") "New length of the line (e.g. 5m)" else "New radius (e.g. 2.5m)") { str ->
                val v = parseLength(str)?.get(0)
                if (v == null || v <= 0) { status("Type a length such as 5m or 5000"); return@invoke }
                val s0 = single.subs[0]
                val e2 = if (single.type == "LINE") {
                    val x1 = s0.d(10); val y1 = s0.d(20); val x2 = s0.d(11); val y2 = s0.d(21)
                    val l = hypot(x2 - x1, y2 - y1).let { if (it == 0.0) 1.0 else it }
                    EntityOps.setValues(single, mapOf(11 to x1 + (x2 - x1) / l * v, 21 to y1 + (y2 - y1) / l * v))
                } else EntityOps.setValues(single, mapOf(40 to v))
                editSelection { if (it === single) e2 else it }
                status(if (single.type == "LINE") "Line is now ${lenText(v)} (start point kept)" else "Radius is now ${lenText(v)}")
                redraw()
            }
            return
        }
        if (tool in setOf(LINE, POLYLINE, CIRCLE, RECT)) {
            status(if (tool == CIRCLE) "First tap the centre, then tap \"123 Type length\" and enter the radius"
                   else "First tap the start point, then tap \"123 Type length\" and enter the size (e.g. 5m, or 5m<90 for straight up)")
            return
        }
        status("Start a line, polyline, circle or rectangle (tap its first point), or select one line or circle, then tap Length")
    }

    private fun applyTypedLength(d: CadDocument, str: String) {
        val ox = if (layoutCur != null) 0.0 else d.originX
        val oy = if (layoutCur != null) 0.0 else d.originY
        val start = pts.lastOrNull() ?: return
        if (tool == RECT) {
            val nums = str.lowercase().split('x', '*', '×').mapNotNull { parseLength(it)?.get(0) }
            if (nums.size != 2 || nums[0] <= 0 || nums[1] <= 0) { status("Type width x height, e.g. 5m x 3m"); return }
            val aim = lastAim
            val sxn = if (aim != null && aim[0] < start[0]) -1 else 1
            val syn = if (aim != null && aim[1] < start[1]) -1 else 1
            val w = toSpace(nums[0], start) * sxn; val h = toSpace(nums[1], start) * syn
            val x0 = minOf(start[0], start[0] + w) + ox; val x1 = maxOf(start[0], start[0] + w) + ox
            val y0 = minOf(start[1], start[1] + h) + oy; val y1 = maxOf(start[1], start[1] + h) + oy
            pts.clear()
            d.ensureLayer("MARKUP", 1)
            add(EntityOps.polyline(d, doubleArrayOf(x0, y0, x1, y0, x1, y1, x0, y1), "0", drawColor, closed = true))
            status("Rectangle ${lenText(nums[0])} x ${lenText(nums[1])} added")
            return
        }
        val r = parseLength(str)
        if (r == null || r[0] <= 0) { status("Type a length such as 5m, 5000 or 12ft"); return }
        val len = toSpace(r[0], start)
        if (tool == CIRCLE) {
            pts.clear()
            add(EntityOps.circle(d, start[0] + ox, start[1] + oy, len, "0", drawColor))
            status("Circle with radius ${lenText(r[0])} added. Tap a new centre")
            return
        }
        // direction: typed angle, else towards the cursor, else along the previous segment, else to the right
        val ang = when {
            !r[1].isNaN() -> r[1] * PI / 180
            lastAim != null && hypot(lastAim!![0] - start[0], lastAim!![1] - start[1]) > 0 -> atan2(lastAim!![1] - start[1], lastAim!![0] - start[0])
            pts.size >= 2 -> atan2(start[1] - pts[pts.size - 2][1], start[0] - pts[pts.size - 2][0])
            else -> 0.0
        }
        val end = doubleArrayOf(start[0] + len * cos(ang), start[1] + len * sin(ang))
        if (tool == POLYLINE) {
            pts.add(end)
            status("Segment ${lenText(r[0])} added (${pts.size} points). Type the next length or tap; tap the last point again to finish")
            redraw()
            return
        }
        add(EntityOps.line(d, start[0] + ox, start[1] + oy, end[0] + ox, end[1] + oy, "0", drawColor))
        pts.clear(); pts.add(end)
        status("Line ${lenText(r[0])} at ${fixed(ang * 180 / PI, 1)}° added. Type the next size in the panel and tap OK, or tap a point. Drag its end to adjust")
    }

    private var contTotal = 0.0
    private var offsetEnt: Entity? = null
    private var offsetDist = 0.0

    /** A length measured in the current space, as drawing units (through the viewport when on a layout). */
    private fun modelLen(v: Double, q: List<DoubleArray>): Double {
        if (layoutCur == null) return v
        val vp = measureVp(q) ?: return v
        return v / vp.k
    }

    /**
     * Dimension made of lines, arrow heads and text on layer DIMENSIONS: measures [len] along (ux, uy) between
     * a and b, with the dimension line through p. Text shows the size in drawing units.
     */
    private fun buildDim(a: DoubleArray, b: DoubleArray, ux: Double, uy: Double, p: DoubleArray, ox: Double, oy: Double, len: Double): List<Entity> {
        val d = doc!!
        val nx = -uy; val ny = ux
        val offA = (p[0] - a[0]) * nx + (p[1] - a[1]) * ny
        val offB = (p[0] - b[0]) * nx + (p[1] - b[1]) * ny
        val a2x = a[0] + nx * offA; val a2y = a[1] + ny * offA
        val b2x = b[0] + nx * offB; val b2y = b[1] + ny * offB
        // arrows point outwards from the middle
        val dirx = b2x - a2x; val diry = b2y - a2y
        val dl = hypot(dirx, diry).let { if (it == 0.0) 1.0 else it }
        val vx = dirx / dl; val vy = diry / dl
        val th = (12 * dp / scale).toDouble().coerceAtMost(dl / 3)
        val L = "DIMENSIONS"
        d.ensureLayer(L, 3)
        val c = drawColor
        val list = ArrayList<Entity>()
        list.add(EntityOps.line(d, a2x + ox, a2y + oy, b2x + ox, b2y + oy, L, c))
        fun ext(px0: Double, py0: Double, off: Double) {
            if (abs(off) < 1e-12) return
            val sg = if (off >= 0) 1 else -1
            list.add(EntityOps.line(d, px0 + nx * th * 0.3 * sg + ox, py0 + ny * th * 0.3 * sg + oy,
                px0 + nx * (off + th * 0.6 * sg) + ox, py0 + ny * (off + th * 0.6 * sg) + oy, L, c))
        }
        ext(a[0], a[1], offA); ext(b[0], b[1], offB)
        val wv = th * 0.18
        list.add(EntityOps.solid(d, a2x + ox, a2y + oy, a2x + vx * th - vy * wv + ox, a2y + vy * th + vx * wv + oy, a2x + vx * th + vy * wv + ox, a2y + vy * th - vx * wv + oy, L, c))
        list.add(EntityOps.solid(d, b2x + ox, b2y + oy, b2x - vx * th - vy * wv + ox, b2y - vy * th + vx * wv + oy, b2x - vx * th + vy * wv + ox, b2y - vy * th - vx * wv + oy, L, c))
        // text above the line, reading left to right
        var ang = atan2(vy, vx) * 180 / PI
        var sgn = 1.0
        if (ang > 90.001 || ang <= -90) { ang += 180; sgn = -1.0 }
        if (ang >= 180) ang -= 360
        val up = th * 0.4 * sgn
        val mx = (a2x + b2x) / 2 + -vy * up; val my = (a2y + b2y) / 2 + vx * up
        val (f, _) = convFactor()
        val txt = f3(modelLen(len, listOf(a, b)) * f)
        list.add(EntityOps.textAt(d, mx + ox, my + oy, th, txt, ang, true, L, c))
        return list
    }

    /** Finishes a polyline being drawn ([closed]: join the last point to the first). */
    private fun commitPolyline(closed: Boolean) {
        val d = doc ?: return
        if (pts.size < 2) { pts.clear(); redraw(); return }
        val ox = if (layoutCur != null) 0.0 else d.originX
        val oy = if (layoutCur != null) 0.0 else d.originY
        val arr = DoubleArray(pts.size * 2) { i -> pts[i / 2][i % 2] + if (i % 2 == 0) ox else oy }
        val n = pts.size
        pts.clear()
        add(EntityOps.polyline(d, arr, "0", drawColor, closed))
        status("Polyline added ($n points${if (closed) ", closed" else ""}). Tap to start another")
    }

    private fun parseNum(t: String): Double? = t.trim().replace(',', '.').removeSuffix("°").removeSuffix("x").trim().toDoubleOrNull()

    fun tap(x: Float, y: Float) {
        val d = doc ?: return
        val inLayout = layoutCur != null
        if (inLayout && tool !in MEASURE_TOOLS && tool != PDF_AREA && !(tool in CREATE_TOOLS && canDrawHere()) && tool !in setOf(LAYER_OFF, LAYER_ISO, LAYER_CUR)) {
            status(if (tool in CREATE_TOOLS) "This layout's objects are kept in a part of the file the app can't change. Draw in Model or on the main layout"
                   else "Selecting and editing objects work in Model. Drawing, markup and measuring work here too")
            return
        }
        val ox = if (inLayout) 0.0 else d.originX
        val oy = if (inLayout) 0.0 else d.originY
        val mk = markupColor
        val pend = pendingSize
        if (pend != null && pts.isEmpty() && tool in SIZE_TOOLS) {
            // A size was typed in the side panel first: this tap is the start point, the shape is drawn now.
            pts.add(snap(x, y)); lastAim = null; pendingSize = null
            applyTypedLength(d, pend)
            redraw()
            return
        }
        if (tool == PDF_AREA) {
            val p = localOf(x, y)
            if (pts.isEmpty()) { pts.add(p); lastAim = null; status("Now tap the opposite corner"); redraw(); return }
            val q = pts[0]
            pts.clear()
            if (abs(sx(p[0]) - sx(q[0])) < 8 * dp || abs(sy(p[1]) - sy(q[1])) < 8 * dp) {
                status("That area is too small. Tap one corner, then the opposite corner"); redraw(); return
            }
            pdfArea = floatArrayOf(min(p[0], q[0]).toFloat(), min(p[1], q[1]).toFloat(), maxOf(p[0], q[0]).toFloat(), maxOf(p[1], q[1]).toFloat())
            pdfAreaLayout = layoutCur
            usePdfArea = true; pdfAreaShown = true
            tool = toolBeforeArea
            hint()
            val cb = areaDone; areaDone = null
            redraw()
            cb?.invoke()
            return
        }
        when (tool) {
            SELECT -> {
                val e = hit(x, y)
                if (e == null) selection.clear() else if (!selection.remove(e)) selection.add(e)
                status(if (selection.isEmpty()) "Nothing selected" else "${selection.size} selected. Use Move, Copy, Rotate, Scale, Colour or Delete")
            }
            DIST -> {
                if (pts.size >= 2) pts.clear()
                pts.add(snap(x, y))
                if (pts.size == 2) {
                    val e = evaluate(DIST, pts)!!
                    status(e.status + "   (drag an end to adjust)")
                    record(DIST, pts, e.label, e.lx, e.ly)
                    pts.clear()
                } else status("Tap the second point")
            }
            AREA -> {
                pts.add(snap(x, y))
                if (pts.size >= 3) {
                    // Tapping the first corner again closes and keeps the area.
                    val first = pts[0]
                    val last = pts.last()
                    val closing = pts.size >= 4 && hypot(sx(first[0]) - sx(last[0]), sy(first[1]) - sy(last[1])) < 14 * dp
                    if (closing) pts.removeAt(pts.size - 1)
                    val e = evaluate(AREA, pts)!!
                    if (closing) {
                        record(AREA, pts, e.label, e.lx, e.ly)
                        pts.clear()
                        status("${e.status}   (kept on the drawing; drag a corner to adjust)")
                    } else status("${e.status}   (${pts.size} points; tap the first point to finish)")
                } else status("Point ${pts.size} set. Tap more corners")
            }
            COORD -> {
                pts.clear()
                val p = snap(x, y)
                val e = evaluate(COORD, listOf(p))!!
                status(e.status)
                record(COORD, listOf(p), e.label, p[0], p[1])
            }
            ANGLE -> {
                pts.add(snap(x, y))
                when (pts.size) {
                    1 -> status("Tap the corner")
                    2 -> status("Tap a point on the second side")
                    else -> {
                        val e = evaluate(ANGLE, pts)!!
                        status(e.status)
                        record(ANGLE, pts, e.label, e.lx, e.ly)
                        pts.clear()
                    }
                }
            }
            RADIUS, LENGTH -> {
                val pick = modelPick(x, y) ?: run { status("Tap inside a viewport, or switch to Model"); return }
                val (mp, tol, vp) = pick
                val h = hitLocal(mp[0], mp[1], tol, linesOnly = true) ?: run { status("No object there. Tap closer to a line"); return }
                val (e, pr) = h
                val loc = localOf(x, y)
                if (tool == RADIUS) {
                    val hp = hitArc(mp[0], mp[1], tol)
                    val arc = hp?.second
                    if (arc == null) { status("That isn't a circle or arc"); return }
                    val r = arc[2]
                    val txt = if (arc[4] == 1.0)
                        "R ${lenText(r)}   Ø ${lenText(2 * r)}   Circumference ${lenText(2 * PI * r)}   Area ${areaText(PI * r * r)}"
                    else "R ${lenText(r)}   Ø ${lenText(2 * r)}   Arc length ${lenText(r * arc[3])}   Angle ${angText(arc[3])}"
                    status(txt)
                    record(RADIUS, emptyList(), "R ${lenText(r)}", loc[0], loc[1], hp!!.first, vp)
                } else {
                    var len = 0.0
                    var area = 0.0
                    var closedAll = true
                    var lineCount = 0
                    for (q in d.primsOf(e)) {
                        val a = when (q) { is LinePrim -> q.pts; is SegPrim -> q.segs; else -> null } ?: continue
                        lineCount++
                        val step = if (q is LinePrim) 2 else 4
                        var k = 0
                        while (k + 3 < a.size) {
                            len += hypot((a[k + 2] - a[k]).toDouble(), (a[k + 3] - a[k + 1]).toDouble())
                            k += step
                        }
                        if (q is LinePrim && a.size >= 6 && a[0] == a[a.size - 2] && a[1] == a[a.size - 1]) {
                            var s2 = 0.0
                            k = 0
                            while (k + 3 < a.size) { s2 += a[k].toDouble() * a[k + 3] - a[k + 2].toDouble() * a[k + 1]; k += 2 }
                            area += abs(s2) / 2
                        } else closedAll = false
                    }
                    val what = when (e.type) {
                        "INSERT" -> "Block ${e.subs[0].s(2) ?: ""}: total line length"
                        "LWPOLYLINE", "POLYLINE" -> "Polyline length"
                        "LINE" -> "Line length"
                        "ARC" -> "Arc length"
                        "CIRCLE" -> "Circumference"
                        else -> "Length"
                    }
                    val areaPart = if (closedAll && lineCount > 0 && area > 0) "   Area ${areaText(area)}" else ""
                    status("$what ${lenText(len)}$areaPart")
                    record(LENGTH, emptyList(), "L ${lenText(len)}", loc[0], loc[1], e, vp)
                }
            }
            LINE -> {
                val p = snap(x, y)
                if (pts.isEmpty()) { pts.add(p); status("Tap the end point") } else {
                    val a = pts.last()
                    add(EntityOps.line(d, a[0] + ox, a[1] + oy, p[0] + ox, p[1] + oy, "0", drawColor))
                    pts.clear(); pts.add(p)
                    status("Line added (${lenText(modelLen(hypot(p[0] - a[0], p[1] - a[1]), listOf(a, p)))}). Tap the next point, type a length with Length, or pick another tool to stop")
                }
            }
            CIRCLE -> {
                val p = snap(x, y)
                if (pts.isEmpty()) { pts.add(p); status("Tap a point on the circle") } else {
                    val c = pts[0]
                    val r = hypot(p[0] - c[0], p[1] - c[1])
                    pts.clear()
                    if (r > 0) add(EntityOps.circle(d, c[0] + ox, c[1] + oy, r, "0", drawColor))
                    status("Circle added (radius ${lenText(r)}). Tap a new centre")
                }
            }
            TEXT, NOTE -> {
                val p = snap(x, y)
                val note = tool == NOTE
                val h = (if (note) 16 else 14) * dp / scale
                onAskText?.invoke(if (note) "Add note" else "Add text") { str ->
                    if (str.isNotBlank()) {
                        if (note) d.ensureLayer("MARKUP", 1)
                        add(EntityOps.text(d, p[0] + ox, p[1] + oy, h.toDouble(), str.trim(), if (note) "MARKUP" else "0", if (note) mk else drawColor))
                        status(if (note) "Note added" else "Text added")
                    }
                }
            }
            RECT, CLOUD -> {
                val p = snap(x, y)
                if (pts.isEmpty()) { pts.add(p); status("Tap the opposite corner") } else {
                    val a = pts[0]
                    pts.clear()
                    val x0 = minOf(a[0], p[0]) + ox; val x1 = maxOf(a[0], p[0]) + ox
                    val y0 = minOf(a[1], p[1]) + oy; val y1 = maxOf(a[1], p[1]) + oy
                    if (x1 - x0 <= 0 || y1 - y0 <= 0) { status("Tap two different corners"); return }
                    d.ensureLayer("MARKUP", 1)
                    if (tool == RECT) {
                        add(EntityOps.polyline(d, doubleArrayOf(x0, y0, x1, y0, x1, y1, x0, y1), "MARKUP", mk, closed = true))
                        status("Rectangle added. Tap a new first corner")
                    } else {
                        // Revision cloud: arcs along the edges, about 22 screen points each, bulging outwards.
                        val chord = (22 * dp / scale).toDouble().coerceAtMost(minOf(x1 - x0, y1 - y0) / 2)
                        val xs = ArrayList<Double>(); val bs = ArrayList<Double>()
                        val corners = listOf(doubleArrayOf(x0, y0), doubleArrayOf(x1, y0), doubleArrayOf(x1, y1), doubleArrayOf(x0, y1))
                        for (k in 0 until 4) {
                            val c0 = corners[k]; val c1 = corners[(k + 1) % 4]
                            val len = hypot(c1[0] - c0[0], c1[1] - c0[1])
                            val n = (len / chord).toInt().coerceAtLeast(1)
                            for (i in 0 until n) {
                                xs.add(c0[0] + (c1[0] - c0[0]) * i / n); xs.add(c0[1] + (c1[1] - c0[1]) * i / n)
                                bs.add(0.6) // anticlockwise outline: positive bulge = arcs bulge outwards
                            }
                        }
                        add(EntityOps.polyline(d, xs.toDoubleArray(), "MARKUP", mk, closed = true, bulges = bs.toDoubleArray()))
                        status("Revision cloud added. Tap a new first corner")
                    }
                }
            }
            ARROW -> {
                val p = snap(x, y)
                if (pts.isEmpty()) { pts.add(p); status("Tap where the arrow's tail (and note) should go") } else {
                    val tip = pts[0]
                    pts.clear()
                    val len = hypot(p[0] - tip[0], p[1] - tip[1])
                    if (len <= 0) return
                    val head = (12 * dp / scale).toDouble().coerceAtMost(len / 2)
                    val ux = (p[0] - tip[0]) / len; val uy = (p[1] - tip[1]) / len
                    val bx = tip[0] + ux * head; val by = tip[1] + uy * head
                    val wv = head * 0.35
                    d.ensureLayer("MARKUP", 1)
                    val parts = listOf(
                        EntityOps.line(d, bx + ox, by + oy, p[0] + ox, p[1] + oy, "MARKUP", mk),
                        EntityOps.solid(d, tip[0] + ox, tip[1] + oy, bx - uy * wv + ox, by + ux * wv + oy, bx + uy * wv + ox, by - ux * wv + oy, "MARKUP", mk)
                    )
                    val th = (14 * dp / scale).toDouble()
                    onAskText?.invoke("Arrow note (leave empty for none)") { str ->
                        val all = ArrayList(parts)
                        if (str.isNotBlank()) {
                            val right = ux >= 0 // text runs away from the arrow's tip
                            val tx0 = p[0] + (if (right) th * 0.4 else -th * 0.4)
                            all.add(EntityOps.textAt(d, tx0 + ox, p[1] - th / 2 + oy, th, str.trim(), 0.0, false, "MARKUP", mk))
                            if (!right) {
                                // right-align by estimating the width
                                val w = str.trim().length * th * 0.6
                                all[all.size - 1] = EntityOps.textAt(d, tx0 - w + ox, p[1] - th / 2 + oy, th, str.trim(), 0.0, false, "MARKUP", mk)
                            }
                        }
                        addAll(all)
                        status("Arrow added")
                    }
                }
            }
            DIM, DIM_LINEAR -> {
                val p = snap(x, y)
                pts.add(p)
                when (pts.size) {
                    1 -> status("Tap the second point")
                    2 -> status(if (tool == DIM) "Tap where the dimension line should go"
                                else "Tap where the dimension line should go: above/below for a horizontal size, left/right for a vertical one")
                    else -> {
                        val a = pts[0]; val b = pts[1]
                        pts.clear()
                        var ux: Double; var uy: Double
                        if (tool == DIM) {
                            val len = hypot(b[0] - a[0], b[1] - a[1])
                            if (len <= 0) { status("Tap two different points"); return }
                            ux = (b[0] - a[0]) / len; uy = (b[1] - a[1]) / len
                        } else {
                            val mx = (a[0] + b[0]) / 2; val my = (a[1] + b[1]) / 2
                            if (abs(p[1] - my) >= abs(p[0] - mx)) { ux = 1.0; uy = 0.0 } else { ux = 0.0; uy = 1.0 }
                        }
                        val len = abs((b[0] - a[0]) * ux + (b[1] - a[1]) * uy)
                        if (len <= 0) { status("Those points have no size in that direction"); return }
                        addAll(buildDim(a, b, ux, uy, p, ox, oy, len))
                        status("Dimension ${lenText(modelLen(len, listOf(a, b)))} added. Tap the next first point")
                    }
                }
            }
            POLYLINE -> {
                val p = snap(x, y)
                if (pts.size >= 2 && hypot(sx(p[0]) - sx(pts[0][0]), sy(p[1]) - sy(pts[0][1])) < 14 * dp) {
                    commitPolyline(true); return
                }
                if (pts.isNotEmpty() && hypot(sx(p[0]) - sx(pts.last()[0]), sy(p[1]) - sy(pts.last()[1])) < 6 * dp) {
                    commitPolyline(false); return
                }
                pts.add(p)
                status(if (pts.size == 1) "Tap the next point" else
                    "${pts.size} points. Tap the first point to close, tap the last point again (or pick another tool) to finish")
            }
            ARC -> {
                pts.add(snap(x, y))
                when (pts.size) {
                    1 -> status("Tap a point on the arc")
                    2 -> status("Tap the end of the arc")
                    else -> {
                        val (p1, p2, p3) = Triple(pts[0], pts[1], pts[2])
                        pts.clear()
                        val c = circumcircle(p1[0], p1[1], p2[0], p2[1], p3[0], p3[1]) ?: run { status("The three points are in a line"); return }
                        val ccw = (p2[0] - p1[0]) * (p3[1] - p1[1]) - (p2[1] - p1[1]) * (p3[0] - p1[0]) > 0
                        fun deg(q: DoubleArray) = atan2(q[1] - c[1], q[0] - c[0]) * 180 / PI
                        val a0 = if (ccw) deg(p1) else deg(p3)
                        val a1 = if (ccw) deg(p3) else deg(p1)
                        add(EntityOps.arc(d, c[0] + ox, c[1] + oy, c[2], a0, a1, "0", drawColor))
                        status("Arc added (radius ${lenText(modelLen(c[2], listOf(p1, p3)))}). Tap a new start point")
                    }
                }
            }
            ELLIPSE -> {
                pts.add(snap(x, y))
                when (pts.size) {
                    1 -> status("Tap the end of one axis")
                    2 -> status("Tap the other axis (its distance from the first)")
                    else -> {
                        val c = pts[0]; val e1 = pts[1]; val e2 = pts[2]
                        pts.clear()
                        var mx = e1[0] - c[0]; var my = e1[1] - c[1]
                        val a = hypot(mx, my)
                        if (a <= 0) { status("Tap a point away from the centre"); return }
                        // distance of the third point from the first axis
                        var bLen = abs((e2[0] - c[0]) * (-my / a) + (e2[1] - c[1]) * (mx / a))
                        if (bLen <= 0) bLen = hypot(e2[0] - c[0], e2[1] - c[1])
                        if (bLen <= 0) { status("Tap a point away from the first axis"); return }
                        var ratio = bLen / a
                        if (ratio > 1) { val nx = -my / a * bLen; val ny = mx / a * bLen; mx = nx; my = ny; ratio = a / bLen }
                        add(EntityOps.ellipse(d, c[0] + ox, c[1] + oy, mx, my, ratio, "0", drawColor))
                        status("Ellipse added. Tap a new centre")
                    }
                }
            }
            CONT -> {
                val p = snap(x, y)
                if (pts.isEmpty()) { pts.add(p); contTotal = 0.0; status("Tap the next point. Each part is measured and a running total is kept"); return }
                val last = pts.last()
                val e = evaluate(DIST, listOf(last, p)) ?: return
                record(DIST, listOf(last, p), e.label, e.lx, e.ly)
                contTotal += modelLen(hypot(p[0] - last[0], p[1] - last[1]), listOf(last, p))
                pts.clear(); pts.add(p)
                status("Part ${e.label}   Total ${lenText(contTotal)}   (pick another tool to stop)")
            }
            DIM_RADIUS, DIM_DIAMETER -> {
                val pick = modelPick(x, y)
                val tapLoc = localOf(x, y)
                val (mp, tol, vp) = pick ?: run { status("Tap a circle or arc"); return }
                val arc = hitArc(mp[0], mp[1], tol)?.second ?: run { status("That isn't a circle or arc"); return }
                // circle in the current space
                val k = vp?.k ?: 1.0
                val dd = doc!!
                val cx: Double; val cy: Double
                if (vp != null) {
                    val px = vp.cx - vp.k * (vp.mx - dd.originX); val py = vp.cy - vp.k * (vp.my - dd.originY)
                    cx = arc[0] * k + px; cy = arc[1] * k + py
                } else { cx = arc[0]; cy = arc[1] }
                val r = arc[2] * k
                val ang = atan2(tapLoc[1] - cy, tapLoc[0] - cx)
                val ex = cx + r * cos(ang); val ey = cy + r * sin(ang)
                val th = (12 * dp / scale).toDouble()
                val L = "DIMENSIONS"
                d.ensureLayer(L, 3)
                val list = ArrayList<Entity>()
                val dia = tool == DIM_DIAMETER
                val sx0 = if (dia) cx - r * cos(ang) else cx; val sy0 = if (dia) cy - r * sin(ang) else cy
                // leader through the circle, continuing outside to the text
                val ox2 = ex + th * 2.5 * cos(ang); val oy2 = ey + th * 2.5 * sin(ang)
                list.add(EntityOps.line(d, sx0 + ox, sy0 + oy, ox2 + ox, oy2 + oy, L, drawColor))
                val wv = th * 0.18
                val ux = cos(ang); val uy = sin(ang)
                list.add(EntityOps.solid(d, ex + ox, ey + oy, ex - ux * th - uy * wv + ox, ey - uy * th + ux * wv + oy, ex - ux * th + uy * wv + ox, ey - uy * th - ux * wv + oy, L, drawColor))
                if (dia) {
                    val bx = cx - r * ux; val by = cy - r * uy
                    list.add(EntityOps.solid(d, bx + ox, by + oy, bx + ux * th - uy * wv + ox, by + uy * th + ux * wv + oy, bx + ux * th + uy * wv + ox, by + uy * th - ux * wv + oy, L, drawColor))
                }
                val (f, _) = convFactor()
                val value = (if (dia) 2 * arc[2] else arc[2]) * f
                val txt = (if (dia) "Ø" else "R") + f3(value)
                val right = cos(ang) >= 0
                val tw = txt.length * th * 0.6
                list.add(EntityOps.textAt(d, (if (right) ox2 + th * 0.3 else ox2 - th * 0.3 - tw) + ox, oy2 - th / 2 + oy, th, txt, 0.0, false, L, drawColor))
                addAll(list)
                status("${if (dia) "Diameter" else "Radius"} dimension $txt added")
            }
            DIM_ANGULAR -> {
                pts.add(snap(x, y))
                when (pts.size) {
                    1 -> status("Tap the corner")
                    2 -> status("Tap a point on the second side")
                    else -> {
                        val p1 = pts[0]; val v = pts[1]; val p3 = pts[2]
                        pts.clear()
                        val a1 = atan2(p1[1] - v[1], p1[0] - v[0]); val a3 = atan2(p3[1] - v[1], p3[0] - v[0])
                        var sweep = a3 - a1
                        while (sweep <= -PI) sweep += 2 * PI
                        while (sweep > PI) sweep -= 2 * PI
                        val start = if (sweep >= 0) a1 else a3
                        val ang = abs(sweep)
                        val r = minOf(hypot(p1[0] - v[0], p1[1] - v[1]), hypot(p3[0] - v[0], p3[1] - v[1])) * 0.6
                        if (r <= 0) { status("Tap points away from the corner"); return }
                        val L = "DIMENSIONS"
                        d.ensureLayer(L, 3)
                        val th = (12 * dp / scale).toDouble()
                        val mid = start + ang / 2
                        val list = ArrayList<Entity>()
                        list.add(EntityOps.arc(d, v[0] + ox, v[1] + oy, r, start * 180 / PI, (start + ang) * 180 / PI, L, drawColor))
                        val txt = fixed(ang * 180 / PI, 2.coerceAtMost(decimals)) + "°"
                        val tr = r + th
                        val tw = txt.length * th * 0.6
                        list.add(EntityOps.textAt(d, v[0] + tr * cos(mid) + ox - (if (cos(mid) < 0) tw else 0.0), v[1] + tr * sin(mid) + oy - th / 2, th, txt, 0.0, false, L, drawColor))
                        addAll(list)
                        status("Angle dimension $txt added")
                    }
                }
            }
            OFFSET -> {
                val oe = offsetEnt
                if (oe == null) {
                    val e = hit(x, y) ?: run { status("Tap a line, circle, arc or polyline to offset"); return }
                    if (e.type !in setOf("LINE", "CIRCLE", "ARC", "LWPOLYLINE")) { status("Offset works on lines, circles, arcs and straight polylines"); return }
                    selection.clear(); selection.add(e)
                    onAskText?.invoke("Offset distance (${drawingUnit().ifEmpty { "drawing units" }})") { str ->
                        val v = parseNum(str)
                        if (v == null || v <= 0) { status("Enter a distance"); selection.clear(); redraw(); return@invoke }
                        offsetEnt = e; offsetDist = v
                        status("Tap the side to offset towards")
                        redraw()
                    }
                } else {
                    val p = localOf(x, y)
                    val res = EntityOps.offset(d, oe, offsetDist, p[0] + ox, p[1] + oy)
                    offsetEnt = null
                    selection.clear()
                    if (res == null) status("This object can't be offset (curved polyline or tilted plane)")
                    else { add(res); status("Offset added. Tap the next object") }
                }
            }
            LAYER_OFF, LAYER_ISO, LAYER_CUR -> {
                val pick = modelPick(x, y) ?: run { status("Tap an object inside a viewport, or in Model"); return }
                val (mp, tol, _) = pick
                val e = hitLocal(mp[0], mp[1], tol)?.first ?: run { status("No object there"); return }
                val name = e.layerName
                when (tool) {
                    LAYER_CUR -> { d.currentLayer = name; status("Current layer: $name (new objects go on it)") }
                    LAYER_OFF -> { saveLayerState(); d.layer(name).visible = false; layersChanged("Layer \"$name\" turned off. Layer Previous brings it back") }
                    else -> {
                        saveLayerState()
                        for (l in d.layers.values) l.visible = l.name == name
                        layersChanged("Only layer \"$name\" is on. Layer Previous or Turn All Layers On brings the rest back")
                    }
                }
            }
            MOVE, COPY, ROTATE, SCALE -> {
                if (selection.isEmpty()) { status("Select objects first with the Select tool"); return }
                val p = snap(x, y)
                if (tool == ROTATE && pts.isNotEmpty()) {
                    val b0 = pts[0]
                    val near = hypot(sx(p[0]) - sx(b0[0]), sy(p[1]) - sy(b0[1])) < 20 * dp
                    if (!near) {
                        // second point sets the angle (measured anticlockwise from the base point's right)
                        val ang = atan2(p[1] - b0[1], p[0] - b0[0]) * 180 / PI
                        pts.clear()
                        val n = selection.size
                        editSelection { EntityOps.transform(it, b0[0] + ox, b0[1] + oy, ang, 1.0) }
                        status("Rotated $n object${if (n == 1) "" else "s"} by ${fixed(ang, 2)}°. Tap a new base point to rotate again")
                        redraw()
                        return
                    }
                }
                if (tool == ROTATE && pts.isEmpty()) {
                    pts.add(p)
                    status("Drag or tap to set the angle (the selection turns with it). Tap the base point again to type an angle")
                    redraw()
                    return
                }
                if (tool == ROTATE || tool == SCALE) {
                    val bx = (if (tool == ROTATE) pts[0][0] else p[0]) + ox; val by = (if (tool == ROTATE) pts[0][1] else p[1]) + oy
                    pts.clear(); pts.add(p)
                    redraw()
                    val n = selection.size
                    val rot = tool == ROTATE
                    onAskText?.invoke(if (rot) "Rotate by (degrees, anticlockwise)" else "Scale by (e.g. 2 or 0.5)") { str ->
                        pts.clear()
                        val v = parseNum(str)
                        if (v == null || (!rot && v <= 0)) { status("Enter a number"); redraw(); return@invoke }
                        editSelection { if (rot) EntityOps.transform(it, bx, by, v, 1.0) else EntityOps.transform(it, bx, by, 0.0, v) }
                        status((if (rot) "Rotated" else "Scaled") + " $n object${if (n == 1) "" else "s"}. Tap a new base point to do it again")
                        redraw()
                    }
                    return
                }
                if (pts.isEmpty()) { pts.add(p); status("Tap the destination point") } else {
                    val dx = p[0] - pts[0][0]
                    val dy = p[1] - pts[0][1]
                    pts.clear()
                    val n = selection.size
                    if (tool == MOVE) {
                        editSelection { EntityOps.translate(it, dx, dy) }
                        status("Moved $n object${if (n == 1) "" else "s"}. Tap a new base point to move again")
                    } else {
                        val copies = selection.map { EntityOps.copy(d, it, dx, dy) }
                        addAll(copies)
                        status("Copied $n object${if (n == 1) "" else "s"}. Tap a new base point to copy again")
                    }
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
