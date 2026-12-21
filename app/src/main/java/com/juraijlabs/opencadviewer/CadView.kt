package com.juraijlabs.opencadviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.widget.Magnifier
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.io.OutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

class CadView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    enum class Tool { PAN, SELECT, DIST, AREA, COORD, PEN, NOTE, LINE, CIRCLE, TEXT, MOVE, COPY }

    var doc: CadDocument? = null
        private set
    var tool = Tool.PAN
        set(v) { field = v; pts.clear(); stroke = null; hint(); invalidate() }
    var darkBg = true
        set(v) { field = v; invalidate() }

    var onStatus: ((String) -> Unit)? = null
    var onAskText: ((String, (String) -> Unit) -> Unit)? = null
    var onEdited: (() -> Unit)? = null

    private var scale = 1f
    private var tx = 0f
    private var ty = 0f
    private val dp = resources.displayMetrics.density
    private var batch: Batch? = null
    private var needFit = false

    val selection = LinkedHashSet<Entity>()
    private val undo = ArrayList<ArrayList<Entity>>()
    private val pts = ArrayList<DoubleArray>() // tool points, local coordinates
    private var stroke: FloatList? = null      // pen stroke, local coordinates

    private val viewM = Matrix()
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0f }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.SANS_SERIF }
    private val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * dp; color = Color.rgb(0, 176, 255) }
    private val measPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * dp; color = Color.rgb(255, 183, 77) }
    private val areaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.argb(70, 255, 183, 77) }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.rgb(255, 183, 77) }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * dp; color = Color.rgb(0, 230, 118) }
    private val penPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * dp; color = Color.RED }

    private class Batch {
        val segs = HashMap<Int, FloatList>()
        val fills = ArrayList<Pair<Int, Path>>()
        val texts = ArrayList<TextPrim>()
        val snaps = FloatList(1024)
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        fun ext(x: Float, y: Float) {
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
        }
    }

    // ---------------------------------------------------------------- document

    fun setDocument(d: CadDocument) {
        doc = d
        layoutCur = d.startLayout
        selection.clear(); undo.clear(); redoStack.clear(); pts.clear(); stroke = null
        rebuild()
        if (width > 0) fit() else needFit = true
    }

    /** The layout being shown, or null for model space. */
    private var layoutCur: Layout? = null
    val layout: Layout? get() = layoutCur

    fun showLayout(l: Layout?) {
        layoutCur = l
        selection.clear(); pts.clear(); stroke = null
        rebuild()
        fit()
        hint()
    }

    private var modelBatch: Batch? = null
    private var layoutBatch: Batch? = null
    private val vpBatches = HashMap<Set<String>, Batch>()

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
                    val fl = b.segs.getOrPut(p.color) { FloatList(4096) }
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
                    val fl = b.segs.getOrPut(p.color) { FloatList(4096) }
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
                    val path = Path().apply { fillType = Path.FillType.EVEN_ODD }
                    for (poly in p.polys) {
                        if (poly.size < 6) continue
                        path.moveTo(poly[0], poly[1])
                        var k = 2
                        while (k + 1 < poly.size) { path.lineTo(poly[k], poly[k + 1]); b.ext(poly[k], poly[k + 1]); k += 2 }
                        path.close()
                    }
                    b.fills.add(Pair(p.color, path))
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

    /** Re-collects everything visible (call after layer changes or edits). */
    fun rebuild() {
        val d = doc ?: run { batch = null; modelBatch = null; layoutBatch = null; invalidate(); return }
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
        invalidate()
    }

    private fun vpBatch(d: CadDocument, vp: Viewport): Batch? {
        if (vp.frozen.isEmpty()) return modelBatch
        return vpBatches.getOrPut(vp.frozen) { makeBatch(modelPrims(d, vp.frozen), vp.frozen) }
    }

    fun fit() {
        val b = batch ?: return
        if (width == 0 || height == 0) { needFit = true; return }
        if (b.minX > b.maxX) { scale = 1f; tx = width / 2f; ty = height / 2f; invalidate(); return }
        val w = (b.maxX - b.minX).coerceAtLeast(1e-6f)
        val h = (b.maxY - b.minY).coerceAtLeast(1e-6f)
        scale = min(width / w, height / h) * 0.92f
        val cx = (b.minX + b.maxX) / 2
        val cy = (b.minY + b.maxY) / 2
        tx = width / 2f - cx * scale
        ty = height / 2f + cy * scale
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (needFit && w > 0) { needFit = false; fit() }
    }

    // ---------------------------------------------------------------- drawing

    override fun onDraw(canvas: Canvas) {
        render(canvas, scale, tx, ty, darkBg, width, height)
        drawOverlays(canvas)
    }

    private fun col(c: Int, fg: Int, dark: Boolean): Int = when {
        c == Aci.FG -> fg
        c == Aci.BG -> if (dark) Color.rgb(18, 18, 18) else Color.WHITE
        (c ushr 24) != 0xFF && (c ushr 24) != 0 -> c // translucent tint (dense hatch)
        !dark && (c or 0xFF000000.toInt()) == Color.WHITE -> Color.BLACK
        else -> c or 0xFF000000.toInt()
    }

    private val sheetPaint = Paint().apply { style = Paint.Style.FILL }
    private val sheetEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f; color = Color.GRAY }

    private fun render(canvas: Canvas, s: Float, tx: Float, ty: Float, dark: Boolean, w: Int, h: Int) {
        val d = doc
        val l = layoutCur
        if (d == null || l == null) {
            canvas.drawColor(if (dark) Color.rgb(18, 18, 18) else Color.WHITE)
            modelBatch?.let { drawBatch(canvas, it, s, tx, ty, dark, w, h) }
            return
        }
        // Layout: grey desk, the sheet, the model seen through each viewport, then the sheet's own objects.
        canvas.drawColor(if (dark) Color.rgb(40, 40, 44) else Color.rgb(210, 210, 214))
        l.limits?.let {
            sheetPaint.color = if (dark) Color.rgb(18, 18, 18) else Color.WHITE
            val x0 = it[0].toFloat() * s + tx; val x1 = it[2].toFloat() * s + tx
            val y0 = -it[3].toFloat() * s + ty; val y1 = -it[1].toFloat() * s + ty
            canvas.drawRect(x0, y0, x1, y1, sheetPaint)
            canvas.drawRect(x0, y0, x1, y1, sheetEdge)
        }
        for (vp in l.viewports) {
            val b = vpBatch(d, vp) ?: continue
            val x0 = ((vp.cx - vp.w / 2) * s + tx).toFloat()
            val x1 = ((vp.cx + vp.w / 2) * s + tx).toFloat()
            val y0 = (-(vp.cy + vp.h / 2) * s + ty).toFloat()
            val y1 = (-(vp.cy - vp.h / 2) * s + ty).toFloat()
            if (l.limits == null) {
                sheetPaint.color = if (dark) Color.rgb(18, 18, 18) else Color.WHITE
                canvas.drawRect(x0, y0, x1, y1, sheetPaint)
            }
            canvas.save()
            canvas.clipRect(x0, y0, x1, y1)
            // paper = k * modelLocal + p   (modelLocal = model world - drawing origin)
            val px = vp.cx - vp.k * (vp.mx - d.originX)
            val py = vp.cy - vp.k * (vp.my - d.originY)
            drawBatch(canvas, b, (vp.k * s).toFloat(), (px * s + tx).toFloat(), (ty - py * s).toFloat(), dark, w, h)
            canvas.restore()
        }
        layoutBatch?.let { drawBatch(canvas, it, s, tx, ty, dark, w, h) }
    }

    /** Draws a batch where screen = (x*s + tx, -y*s + ty). */
    private fun drawBatch(canvas: Canvas, b: Batch, s: Float, tx: Float, ty: Float, dark: Boolean, w: Int, h: Int) {
        val fg = if (dark) Color.WHITE else Color.BLACK
        viewM.setValues(floatArrayOf(s, 0f, tx, 0f, -s, ty, 0f, 0f, 1f))
        canvas.save()
        canvas.concat(viewM)
        for ((c, path) in b.fills) { fillPaint.color = col(c, fg, dark); canvas.drawPath(path, fillPaint) }
        for ((c, fl) in b.segs) {
            linePaint.color = col(c, fg, dark)
            var off = 0
            while (off < fl.n) {
                val cnt = min(fl.n - off, 65536)
                canvas.drawLines(fl.a, off, cnt, linePaint)
                off += cnt
            }
        }
        canvas.restore()

        for (t in b.texts) {
            val hs = t.h * s
            if (hs < 2f || hs > 4000f) continue
            val sx = t.x * s + tx
            val sy = -t.y * s + ty
            val reach = t.maxChars * hs * abs(t.wf) + hs * (2 + t.lines.size * t.step)
            if (sx + reach < 0 || sx - reach > w || sy + reach < 0 || sy - reach > h) continue
            textPaint.color = col(t.color, fg, dark)
            textPaint.textSize = hs
            textPaint.textAlign = when (t.hAlign) { 1 -> Paint.Align.CENTER; 2 -> Paint.Align.RIGHT; else -> Paint.Align.LEFT }
            canvas.save()
            canvas.translate(sx, sy)
            if (t.rot != 0f) canvas.rotate(-Math.toDegrees(t.rot.toDouble()).toFloat())
            canvas.scale(t.wf, if (t.mirror) -1f else 1f)
            for (k in t.lines.indices) {
                val up = (t.dy0 - k * t.step) * hs
                canvas.drawText(t.lines[k], 0f, -up, textPaint)
            }
            canvas.restore()
        }
    }

    private fun sx(x: Double) = (x * scale + tx).toFloat()
    private fun sy(y: Double) = (-y * scale + ty).toFloat()

    private fun drawPrimScreen(c: Canvas, p: Prim, paint: Paint) {
        when (p) {
            is LinePrim -> {
                val a = p.pts
                var k = 0
                while (k + 3 < a.size) {
                    c.drawLine(a[k] * scale + tx, -a[k + 1] * scale + ty, a[k + 2] * scale + tx, -a[k + 3] * scale + ty, paint)
                    k += 2
                }
            }
            is SegPrim -> {
                val a = p.segs
                var k = 0
                while (k + 3 < a.size) {
                    c.drawLine(a[k] * scale + tx, -a[k + 1] * scale + ty, a[k + 2] * scale + tx, -a[k + 3] * scale + ty, paint)
                    k += 4
                }
            }
            is FillPrim -> for (poly in p.polys) {
                var k = 0
                while (k + 1 < poly.size) {
                    val j = if (k + 3 < poly.size) k + 2 else 0
                    c.drawLine(poly[k] * scale + tx, -poly[k + 1] * scale + ty, poly[j] * scale + tx, -poly[j + 1] * scale + ty, paint)
                    k += 2
                }
            }
            is TextPrim -> {
                val x0 = p.x * scale + tx
                val y0 = -p.y * scale + ty
                val len = p.maxChars * p.h * 0.6f * abs(p.wf) * scale
                c.drawLine(x0, y0, x0 + len * cos(p.rot), y0 - len * sin(p.rot), paint)
            }
        }
    }

    private fun drawOverlays(c: Canvas) {
        val d = doc ?: return
        for (e in selection) for (p in d.primsOf(e)) drawPrimScreen(c, p, selPaint)
        if (pts.isNotEmpty()) {
            if (tool == Tool.AREA && pts.size >= 3) {
                val path = Path()
                path.moveTo(sx(pts[0][0]), sy(pts[0][1]))
                for (k in 1 until pts.size) path.lineTo(sx(pts[k][0]), sy(pts[k][1]))
                path.close()
                c.drawPath(path, areaPaint)
                c.drawPath(path, measPaint)
            } else {
                for (k in 0 until pts.size - 1) c.drawLine(sx(pts[k][0]), sy(pts[k][1]), sx(pts[k + 1][0]), sy(pts[k + 1][1]), measPaint)
            }
            for (p in pts) c.drawCircle(sx(p[0]), sy(p[1]), 5 * dp, dotPaint)
        }
        loupe?.let { lp ->
            val p = snap(lp[0], lp[1])
            val x = sx(p[0]); val y = sy(p[1])
            val r = 28 * dp
            c.drawLine(x - r, y, x + r, y, crossPaint)
            c.drawLine(x, y - r, x, y + r, crossPaint)
            if (lastSnapHit) c.drawRect(x - 6 * dp, y - 6 * dp, x + 6 * dp, y + 6 * dp, crossPaint)
        }
        stroke?.let { st ->
            var k = 0
            while (k + 3 < st.n) {
                c.drawLine(st.a[k] * scale + tx, -st.a[k + 1] * scale + ty, st.a[k + 2] * scale + tx, -st.a[k + 3] * scale + ty, penPaint)
                k += 2
            }
        }
    }

    // ---------------------------------------------------------------- gestures

    private fun zoomAt(fx: Float, fy: Float, f: Float) {
        val ns = (scale * f).coerceIn(1e-9f, 1e9f)
        val k = ns / scale
        tx = fx - (fx - tx) * k
        ty = fy - (fy - ty) * k
        scale = ns
    }

    private val scaleDet = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        var lx = 0f
        var ly = 0f
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            lx = detector.focusX; ly = detector.focusY
            stroke = null
            return true
        }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomAt(detector.focusX, detector.focusY, detector.scaleFactor)
            tx += detector.focusX - lx; ty += detector.focusY - ly
            lx = detector.focusX; ly = detector.focusY
            invalidate()
            return true
        }
    })

    private fun panTool() = tool == Tool.PAN || tool == Tool.SELECT

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            tx -= distanceX; ty -= distanceY
            invalidate()
            return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (!panTool()) onTap(e.x, e.y)
            return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (panTool()) onTap(e.x, e.y)
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            // Press and hold in measure/draw tools: a magnifier appears; slide to the exact point, lift to place it.
            if (!panTool() && tool != Tool.PEN && doc != null) {
                loupe = floatArrayOf(e.x, e.y)
                magnifier?.show(e.x, e.y)
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                invalidate()
            }
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (panTool()) { zoomAt(e.x, e.y, 2f); invalidate() } else onTap(e.x, e.y)
            return true
        }
    })

    /** Finger position while the magnifier is showing. */
    private var loupe: FloatArray? = null

    private val magnifier: Magnifier? by lazy {
        when {
            Build.VERSION.SDK_INT >= 29 -> Magnifier.Builder(this)
                .setInitialZoom(3f)
                .setSize((150 * dp).toInt(), (110 * dp).toInt())
                .setCornerRadius(18 * dp)
                .setDefaultSourceToMagnifierOffset(0, -(120 * dp).toInt())
                .build()
            Build.VERSION.SDK_INT >= 28 -> @Suppress("DEPRECATION") Magnifier(this)
            else -> null
        }
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val lp = loupe
        if (lp != null) {
            gestures.onTouchEvent(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> { lp[0] = ev.x; lp[1] = ev.y; magnifier?.show(ev.x, ev.y) }
                MotionEvent.ACTION_UP -> { loupe = null; magnifier?.dismiss(); onTap(ev.x, ev.y) }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> { loupe = null; magnifier?.dismiss() }
            }
            invalidate()
            return true
        }
        scaleDet.onTouchEvent(ev)
        if (tool == Tool.PEN && doc != null && layoutCur == null) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { stroke = FloatList(256); addStroke(ev.x, ev.y) }
                MotionEvent.ACTION_POINTER_DOWN -> stroke = null
                MotionEvent.ACTION_MOVE -> if (ev.pointerCount == 1) stroke?.let { addStroke(ev.x, ev.y) }
                MotionEvent.ACTION_UP -> { stroke?.let { if (it.n >= 4) commitPen(it) }; stroke = null }
                MotionEvent.ACTION_CANCEL -> stroke = null
            }
            invalidate()
            return true
        }
        if (!scaleDet.isInProgress) gestures.onTouchEvent(ev)
        return true
    }

    private fun addStroke(x: Float, y: Float) {
        val st = stroke ?: return
        val lx = (x - tx) / scale
        val ly = (ty - y) / scale
        if (st.n >= 2) {
            val px = st.a[st.n - 2] * scale + tx
            val py = -st.a[st.n - 1] * scale + ty
            if (hypot(px - x, py - y) < 3 * dp) return
        }
        st.add2(lx, ly)
    }

    // ---------------------------------------------------------------- tools

    private fun status(s: String) { onStatus?.invoke(s) }

    private fun hint() {
        val prefix = layoutCur?.let { "Layout \"${it.name}\" (measures in sheet units). " } ?: ""
        val hold = " Press and hold for a magnifier."
        status(prefix +
            when (tool) {
                Tool.PAN -> "Drag to move, pinch to zoom, double-tap to zoom in"
                Tool.SELECT -> "Tap objects to select them. Tap empty space to clear"
                Tool.DIST -> "Tap two points. Points snap to corners, ends and centres.$hold"
                Tool.AREA -> "Tap the corners of the area.$hold"
                Tool.COORD -> "Tap a point to read its X and Y.$hold"
                Tool.PEN -> "Draw with one finger. Use two fingers to zoom"
                Tool.NOTE -> "Tap where the note should go"
                Tool.LINE -> "Tap the start point.$hold"
                Tool.CIRCLE -> "Tap the centre"
                Tool.TEXT -> "Tap where the text should go"
                Tool.MOVE, Tool.COPY ->
                    if (selection.isEmpty()) "Select objects first with the Select tool" else "Tap the base point"
            }
        )
    }

    private fun f3(v: Double): String = String.format(Locale.US, "%.3f", v).trimEnd('0').trimEnd('.')
    private fun unit(): String =
        if (layoutCur != null) " (sheet)" else doc?.unitName?.let { if (it.isEmpty()) "" else " $it" } ?: ""

    private fun toLocal(x: Float, y: Float) = doubleArrayOf(((x - tx) / scale).toDouble(), ((ty - y) / scale).toDouble())

    /** Nearest snap point within reach of the finger, otherwise the tapped point. */
    private var lastSnapHit = false

    private fun snap(x: Float, y: Float): DoubleArray {
        lastSnapHit = false
        val b = batch ?: return toLocal(x, y)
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
        return if (bi >= 0) doubleArrayOf(a[bi].toDouble(), a[bi + 1].toDouble()) else toLocal(x, y)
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
        val p = toLocal(x, y)
        val tol = 20 * dp / scale
        var best = tol.toDouble()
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
                        val reach = maxOf(tol.toDouble(), (pr.maxChars * pr.h * 0.6 * abs(pr.wf)).toDouble())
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
        undo.add(ArrayList(d.entities))
        if (undo.size > 20) undo.removeAt(0)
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
        if (undo.isEmpty()) { status("Nothing to undo"); return }
        redoStack.add(ArrayList(d.entities))
        d.entities = undo.removeAt(undo.size - 1)
        selection.clear(); pts.clear()
        edited()
        status("Undone")
    }

    fun redo() {
        val d = doc ?: return
        if (redoStack.isEmpty()) { status("Nothing to redo"); return }
        undo.add(ArrayList(d.entities))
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

    private fun commitPen(st: FloatList) {
        val d = doc ?: return
        d.ensureLayer("MARKUP", 1)
        val arr = DoubleArray(st.n) { i -> st.a[i].toDouble() + if (i % 2 == 0) d.originX else d.originY }
        add(EntityOps.polyline(d, arr, "MARKUP", 1))
    }

    private fun onTap(x: Float, y: Float) {
        val d = doc ?: return
        val inLayout = layoutCur != null
        if (inLayout && tool !in setOf(Tool.PAN, Tool.DIST, Tool.AREA, Tool.COORD)) {
            status("Editing and markup work in Model. Switch back with ⋮ → Layouts → Model")
            return
        }
        val ox = if (inLayout) 0.0 else d.originX
        val oy = if (inLayout) 0.0 else d.originY
        when (tool) {
            Tool.PAN, Tool.PEN -> {}
            Tool.SELECT -> {
                val e = hit(x, y)
                if (e == null) selection.clear() else if (!selection.remove(e)) selection.add(e)
                status(if (selection.isEmpty()) "Nothing selected" else "${selection.size} selected. Use Move, Copy or Delete")
            }
            Tool.DIST -> {
                if (pts.size >= 2) pts.clear()
                pts.add(snap(x, y))
                if (pts.size == 2) {
                    val vp = measureVp(pts)
                    val sc = if (vp != null) 1 / vp.k else 1.0
                    val u = if (vp != null || layoutCur == null) modelUnit() else unit()
                    val dx = (pts[1][0] - pts[0][0]) * sc
                    val dy = (pts[1][1] - pts[0][1]) * sc
                    val ang = Math.toDegrees(atan2(dy, dx)).let { if (it < 0) it + 360 else it }
                    status("Distance ${f3(hypot(dx, dy))}$u   ΔX ${f3(dx)}   ΔY ${f3(dy)}   Angle ${String.format(Locale.US, "%.1f", ang)}°")
                } else status("Tap the second point")
            }
            Tool.AREA -> {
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
                    val u = if (vp != null || layoutCur == null) d.unitName else ""
                    val extra = when (u) {
                        "mm" -> "  (${f3(a / 1e6)} m²)"
                        "cm" -> "  (${f3(a / 1e4)} m²)"
                        "ft" -> "  (${f3(a * 0.09290304)} m²)"
                        else -> ""
                    }
                    status("Area ${f3(a)}${if (u.isEmpty()) "" else " $u²"}$extra   Perimeter ${f3(per)}${if (vp != null) modelUnit() else unit()}   (${pts.size} points; pick the tool again to restart)")
                } else status("Point ${pts.size} set. Tap more corners")
            }
            Tool.COORD -> {
                pts.clear()
                val p = snap(x, y)
                pts.add(p)
                val vp = measureVp(listOf(p))
                if (vp != null) status("X ${f3(vp.mx + (p[0] - vp.cx) / vp.k)}   Y ${f3(vp.my + (p[1] - vp.cy) / vp.k)}${modelUnit()}")
                else status("X ${f3(p[0] + ox)}   Y ${f3(p[1] + oy)}")
            }
            Tool.LINE -> {
                val p = snap(x, y)
                if (pts.isEmpty()) { pts.add(p); status("Tap the end point") } else {
                    val a = pts.last()
                    add(EntityOps.line(d, a[0] + ox, a[1] + oy, p[0] + ox, p[1] + oy, "0", null))
                    pts.clear(); pts.add(p)
                    status("Line added. Tap the next point, or pick another tool to stop")
                }
            }
            Tool.CIRCLE -> {
                val p = snap(x, y)
                if (pts.isEmpty()) { pts.add(p); status("Tap a point on the circle") } else {
                    val c = pts[0]
                    val r = hypot(p[0] - c[0], p[1] - c[1])
                    pts.clear()
                    if (r > 0) add(EntityOps.circle(d, c[0] + ox, c[1] + oy, r, "0", null))
                    status("Circle added (radius ${f3(r)}${unit()}). Tap a new centre")
                }
            }
            Tool.TEXT, Tool.NOTE -> {
                val p = snap(x, y)
                val note = tool == Tool.NOTE
                val h = (if (note) 16 else 14) * dp / scale
                onAskText?.invoke(if (note) "Add note" else "Add text") { str ->
                    if (str.isNotBlank()) {
                        if (note) d.ensureLayer("MARKUP", 1)
                        add(EntityOps.text(d, p[0] + ox, p[1] + oy, h.toDouble(), str.trim(), if (note) "MARKUP" else "0", if (note) 1 else null))
                        status(if (note) "Note added" else "Text added")
                    }
                }
            }
            Tool.MOVE, Tool.COPY -> {
                if (selection.isEmpty()) { status("Select objects first with the Select tool"); return }
                val p = snap(x, y)
                if (pts.isEmpty()) { pts.add(p); status("Tap the destination point") } else {
                    val dx = p[0] - pts[0][0]
                    val dy = p[1] - pts[0][1]
                    pts.clear()
                    pushUndo()
                    val n = selection.size
                    if (tool == Tool.MOVE) {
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
        invalidate()
    }

    // ---------------------------------------------------------------- find

    /** Text in model space containing [q] (case-insensitive), up to 200 matches. */
    fun findText(q: String): List<Pair<Entity, TextPrim>> {
        val d = doc ?: return emptyList()
        val res = ArrayList<Pair<Entity, TextPrim>>()
        for (e in d.entities) {
            if (d.hidden(e)) continue
            for (p in d.primsOf(e)) {
                if (p is TextPrim && p.lines.any { it.contains(q, ignoreCase = true) }) {
                    res.add(Pair(e, p))
                    if (res.size >= 200) return res
                }
            }
        }
        return res
    }

    /** Zooms to a found text and highlights it. */
    fun showFound(e: Entity, t: TextPrim) {
        if (layoutCur != null) showLayout(null)
        selection.clear(); selection.add(e)
        scale = (22 * dp / t.h.coerceAtLeast(1e-6f)).coerceIn(1e-9f, 1e9f)
        tx = width / 2f - t.x * scale
        ty = height / 2f + t.y * scale
        status("Found: " + t.lines.joinToString(" ").take(80))
        invalidate()
    }

    // ---------------------------------------------------------------- export

    fun exportBitmap(): Bitmap {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(w * 2, h * 2, Bitmap.Config.ARGB_8888)
        render(Canvas(bmp), scale * 2, tx * 2, ty * 2, darkBg, w * 2, h * 2)
        return bmp
    }

    /** Writes the current view as a one-page PDF on a white background. */
    fun exportPdf(os: OutputStream) {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val landscape = w >= h
        val pw = if (landscape) 842 else 595
        val ph = if (landscape) 595 else 842
        val k = min(pw.toFloat() / w, ph.toFloat() / h)
        val ox = (pw - w * k) / 2
        val oy = (ph - h * k) / 2
        val pdf = PdfDocument()
        val page = pdf.startPage(PdfDocument.PageInfo.Builder(pw, ph, 1).create())
        render(page.canvas, scale * k, tx * k + ox, ty * k + oy, false, pw, ph)
        pdf.finishPage(page)
        pdf.writeTo(os)
        pdf.close()
    }

}
