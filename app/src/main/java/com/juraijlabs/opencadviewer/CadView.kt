package com.juraijlabs.opencadviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Magnifier
import java.io.OutputStream
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.min

/**
 * The drawing area on Android: all viewer logic (tools, measuring, snapping, layouts, editing)
 * lives in the shared [CadCore], the same one the iPhone app uses. This view only paints and
 * turns touches into CadCore calls.
 */
class CadView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val dp = resources.displayMetrics.density
    val core = CadCore(dp)

    val doc: CadDocument? get() = core.doc
    var tool: Int
        get() = core.tool
        set(v) = core.selectTool(v)
    var darkBg: Boolean
        get() = core.dark
        set(v) { core.dark = v; invalidate() }

    var onStatus: ((String) -> Unit)?
        get() = core.onStatus
        set(v) { core.onStatus = v }
    var onAskText: ((String, (String) -> Unit) -> Unit)?
        get() = core.onAskText
        set(v) { core.onAskText = v }
    var onEdited: (() -> Unit)?
        get() = core.onEdited
        set(v) { core.onEdited = v }

    val layout: Layout? get() = core.layout

    init {
        core.onRedraw = { invalidate() }
    }

    fun setDocument(d: CadDocument) { front?.bmp?.recycle(); front = null; core.setDocument(d) }
    fun showLayout(l: Layout?) = core.showLayout(l)
    fun rebuild() = core.rebuild()
    fun fit() = core.fit()
    fun undo() = core.undo()
    fun redo() = core.redo()
    fun deleteSelection() = core.deleteSelection()
    fun findText(q: String): List<Found> = core.findText(q)
    fun showFound(f: Found) = core.showFound(f)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        core.setSize(w, h)
    }

    // ---------------------------------------------------------------- painting

    /** Per-batch drawing data (float arrays and fill paths), rebuilt when the drawing changes. */
    private class BatchCache(b: Batch) {
        val segColors = IntArray(b.segGroupCount()) { b.segColor(it) }
        val segs = Array(b.segGroupCount()) { b.segFloats(it) }
        val fills: List<Pair<Int, Path>> = (0 until b.fillCount()).map { i ->
            val f = b.fillAt(i)
            val path = Path().apply { fillType = Path.FillType.EVEN_ODD }
            for (poly in f.polys) {
                if (poly.size < 6) continue
                path.moveTo(poly[0], poly[1])
                var k = 2
                while (k + 1 < poly.size) { path.lineTo(poly[k], poly[k + 1]); k += 2 }
                path.close()
            }
            Pair(f.color, path)
        }
    }

    private val caches = IdentityHashMap<Batch, BatchCache>()
    private var cacheVersion = -1

    private fun cacheFor(b: Batch): BatchCache = synchronized(caches) {
        if (cacheVersion != core.cacheVersion) { caches.clear(); cacheVersion = core.cacheVersion }
        caches.getOrPut(b) { BatchCache(b) }
    }

    /** [cull] (vector PDF): only lines and fills that fall inside the clip are written, which keeps files small. */
    private inner class AndroidPainter(val canvas: Canvas, val cull: Boolean = false) : Painter {
        private val clip = android.graphics.Rect()
        private val viewM = Matrix()
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0f }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.SANS_SERIF }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        private val rect = RectF()

        override fun clear(color: Int) = canvas.drawColor(color)

        override fun fillRect(x0: Float, y0: Float, x1: Float, y1: Float, color: Int) {
            fillPaint.color = color
            canvas.drawRect(min(x0, x1), min(y0, y1), maxOf(x0, x1), maxOf(y0, y1), fillPaint)
        }

        override fun strokeRect(x0: Float, y0: Float, x1: Float, y1: Float, color: Int, width: Float) {
            strokePaint.color = color; strokePaint.strokeWidth = width
            canvas.drawRect(min(x0, x1), min(y0, y1), maxOf(x0, x1), maxOf(y0, y1), strokePaint)
        }

        override fun pushClip(x0: Float, y0: Float, x1: Float, y1: Float) {
            canvas.save()
            canvas.clipRect(min(x0, x1), min(y0, y1), maxOf(x0, x1), maxOf(y0, y1))
        }

        override fun popClip() = canvas.restore()

        override fun drawBatch(batch: Batch, s: Float, tx: Float, ty: Float, dark: Boolean, w: Int, h: Int) {
            val c = cacheFor(batch)
            viewM.setValues(floatArrayOf(s, 0f, tx, 0f, -s, ty, 0f, 0f, 1f))
            canvas.save()
            canvas.concat(viewM)
            var cx0 = -Float.MAX_VALUE; var cy0 = -Float.MAX_VALUE; var cx1 = Float.MAX_VALUE; var cy1 = Float.MAX_VALUE
            if (cull && canvas.getClipBounds(clip)) {
                // clip bounds in the drawing's own units (after the matrix), widened a little
                cx0 = clip.left - 2f; cx1 = clip.right + 2f; cy0 = clip.top - 2f; cy1 = clip.bottom + 2f
            }
            if (!cull) {
                for ((col, path) in c.fills) { fillPaint.color = displayColor(col, dark); canvas.drawPath(path, fillPaint) }
            } else for (fi in 0 until batch.fillCount()) {
                val f = batch.fillAt(fi)
                val path = Path().apply { fillType = Path.FillType.EVEN_ODD }
                var any = false
                for (poly in f.polys) {
                    if (poly.size < 6) continue
                    var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
                    var k = 0
                    while (k + 1 < poly.size) { minX = min(minX, poly[k]); maxX = maxOf(maxX, poly[k]); minY = min(minY, poly[k + 1]); maxY = maxOf(maxY, poly[k + 1]); k += 2 }
                    if (maxX < cx0 || minX > cx1 || maxY < cy0 || minY > cy1) continue
                    path.moveTo(poly[0], poly[1])
                    k = 2
                    while (k + 1 < poly.size) { path.lineTo(poly[k], poly[k + 1]); k += 2 }
                    path.close(); any = true
                }
                if (any) { fillPaint.color = displayColor(f.color, dark); canvas.drawPath(path, fillPaint) }
            }
            for (i in c.segs.indices) {
                linePaint.color = displayColor(c.segColors[i], dark)
                var a = c.segs[i]
                if (cull) {
                    val keep = FloatArray(a.size)
                    var m = 0
                    var k = 0
                    while (k + 3 < a.size) {
                        val x0 = a[k]; val y0 = a[k + 1]; val x1 = a[k + 2]; val y1 = a[k + 3]
                        if (!(maxOf(x0, x1) < cx0 || min(x0, x1) > cx1 || maxOf(y0, y1) < cy0 || min(y0, y1) > cy1)) {
                            keep[m] = x0; keep[m + 1] = y0; keep[m + 2] = x1; keep[m + 3] = y1; m += 4
                        }
                        k += 4
                    }
                    if (m == 0) continue
                    a = keep.copyOf(m)
                }
                var off = 0
                while (off < a.size) {
                    val cnt = min(a.size - off, 65536)
                    canvas.drawLines(a, off, cnt, linePaint)
                    off += cnt
                }
            }
            canvas.restore()

            for (i in 0 until batch.textCount()) {
                val t = batch.textAt(i)
                val hs = t.h * s
                if (hs < 2f || hs > 4000f) continue
                val sx = t.x * s + tx
                val sy = -t.y * s + ty
                val reach = t.maxChars * hs * abs(t.wf) + hs * (2 + t.lines.size * t.step)
                if (sx + reach < 0 || sx - reach > w || sy + reach < 0 || sy - reach > h) continue
                textPaint.color = displayColor(t.color, dark)
                textPaint.textSize = hs
                textPaint.textAlign = when (t.hAlign) { 1 -> Paint.Align.CENTER; 2 -> Paint.Align.RIGHT; else -> Paint.Align.LEFT }
                // Text with a known AutoCAD width is stretched to it, so it lines up as in AutoCAD.
                var kx = t.wf
                if (t.fitW > 0f && t.lines.size == 1) {
                    val mw = textPaint.measureText(t.lines[0])
                    if (mw > 0f) kx = (t.fitW * s / mw).coerceIn(t.wf * 0.4f, t.wf * 2.5f)
                }
                canvas.save()
                canvas.translate(sx, sy)
                if (t.rot != 0f) canvas.rotate(-Math.toDegrees(t.rot.toDouble()).toFloat())
                canvas.scale(kx, if (t.mirror) -1f else 1f)
                for (k in t.lines.indices) {
                    val up = (t.dy0 - k * t.step) * hs
                    canvas.drawText(t.lines[k], 0f, -up, textPaint)
                }
                canvas.restore()
            }
        }

        override fun line(x0: Float, y0: Float, x1: Float, y1: Float, color: Int, width: Float) {
            strokePaint.color = color; strokePaint.strokeWidth = width
            canvas.drawLine(x0, y0, x1, y1, strokePaint)
        }

        override fun circle(x: Float, y: Float, r: Float, color: Int, fill: Boolean, width: Float) {
            if (fill) { fillPaint.color = color; canvas.drawCircle(x, y, r, fillPaint) }
            else { strokePaint.color = color; strokePaint.strokeWidth = width; canvas.drawCircle(x, y, r, strokePaint) }
        }

        override fun polygon(xy: FloatArray, fill: Int, stroke: Int, width: Float) {
            if (xy.size < 4) return
            val path = Path()
            path.moveTo(xy[0], xy[1])
            var k = 2
            while (k + 1 < xy.size) { path.lineTo(xy[k], xy[k + 1]); k += 2 }
            path.close()
            if (fill != 0) { fillPaint.color = fill; canvas.drawPath(path, fillPaint) }
            if (stroke != 0) { strokePaint.color = stroke; strokePaint.strokeWidth = width; canvas.drawPath(path, strokePaint) }
        }

        override fun label(x: Float, y: Float, text: String, color: Int, bg: Int, size: Float) {
            textPaint.textSize = size
            textPaint.textAlign = Paint.Align.CENTER
            val lines = text.split('\n')
            val wMax = lines.maxOf { textPaint.measureText(it) }
            val lh = size * 1.2f
            val pad = size * 0.4f
            val hTot = lh * lines.size
            rect.set(x - wMax / 2 - pad, y - hTot / 2 - pad / 2, x + wMax / 2 + pad, y + hTot / 2 + pad / 2)
            fillPaint.color = bg
            canvas.drawRoundRect(rect, size * 0.35f, size * 0.35f, fillPaint)
            textPaint.color = color
            for ((i, l) in lines.withIndex()) {
                val base = y - hTot / 2 + lh * i + size * 0.95f
                canvas.drawText(l, x, base, textPaint)
            }
        }
    }

    // The drawing is kept as a picture a little larger than the screen. While panning and zooming the picture is
    // only moved and scaled (instant); the sharp picture for the new view is painted on a background thread and
    // swapped in when ready, so the screen never waits for the drawing. Measurements and the cursor are drawn on
    // top every frame.
    private class Pic(val bmp: Bitmap, val scale: Float, val tx: Float, val ty: Float, val margin: Int,
                      val version: Int, val dark: Boolean, val w: Int, val h: Int, val parts: Int, val cache: Int, val layout: Layout?)

    private var front: Pic? = null
    private var interacting = false
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    /** Held while painting the drawing anywhere (screen thread, PDF, picture), so two paints never mix settings. */
    private val paintLock = Any()
    private val renderThread = android.os.HandlerThread("cad-render").apply { start() }
    private val renderHandler = android.os.Handler(renderThread.looper)
    private var rendering = false
    private var wanted = false
    private var spare: Bitmap? = null

    private fun matches(p: Pic, w: Int, h: Int) = p.w == w && p.h == h && p.dark == core.dark && p.layout === core.layout

    /** Asks for a sharp picture of the current view (one paint at a time; the latest view wins). */
    private fun requestRender() {
        if (rendering) { wanted = true; return }
        val w = width; val h = height
        if (w <= 0 || h <= 0 || core.doc == null) return
        rendering = true; wanted = false
        core.prepareView()
        val m = (minOf(w, h) * 0.25f).toInt()
        val s = core.scale; val tx = core.tx; val ty = core.ty; val dark = core.dark
        val ver = core.version; val parts = core.partCount; val cache = core.cacheVersion; val lay = core.layout
        val bw = w + 2 * m; val bh = h + 2 * m
        var bmp = spare?.takeIf { it.width == bw && it.height == bh && !it.isRecycled }
        spare = null
        if (bmp == null) bmp = try { Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888) } catch (e: OutOfMemoryError) { null }
        if (bmp == null) { rendering = false; return }
        val target = bmp
        renderHandler.post {
            var ok = true
            try {
                synchronized(paintLock) {
                    core.renderView(AndroidPainter(Canvas(target)), s, tx + m, ty + m, dark, bw, bh)
                }
            } catch (t: Throwable) { ok = false }
            post {
                rendering = false
                if (ok && core.doc != null) {
                    val old = front
                    front = Pic(target, s, tx, ty, m, ver, dark, w, h, parts, cache, lay)
                    if (old != null && old.bmp.width == bw && old.bmp.height == bh) spare = old.bmp else old?.bmp?.recycle()
                } else spare = target
                invalidate()
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width; val h = height
        if (w <= 0 || h <= 0) return
        val bg = if (core.dark) 0xFF121212.toInt() else 0xFFFFFFFF.toInt()
        if (core.doc == null) {
            front?.bmp?.recycle(); front = null
            core.renderView(AndroidPainter(canvas), core.scale, core.tx, core.ty, core.dark, w, h)
            core.renderOverlays(AndroidPainter(canvas))
            return
        }
        val f0 = front?.takeIf { matches(it, w, h) }
        var f = f0
        // Something was just drawn and nothing else changed: paint only the new objects onto the picture, at once.
        if (f0 != null && !interacting && f0.version != core.version && f0.scale == core.scale && f0.tx == core.tx && f0.ty == core.ty &&
            f0.cache == core.cacheVersion && f0.parts in 1 until core.partCount && !rendering) {
            synchronized(paintLock) {
                core.renderAppended(AndroidPainter(Canvas(f0.bmp)), f0.parts, f0.scale, f0.tx + f0.margin, f0.ty + f0.margin, core.dark, f0.bmp.width, f0.bmp.height)
            }
            val f1 = Pic(f0.bmp, f0.scale, f0.tx, f0.ty, f0.margin, core.version, f0.dark, f0.w, f0.h, core.partCount, f0.cache, f0.layout)
            front = f1
            f = f1
        }
        if (f != null) {
            val exact = f.scale == core.scale && f.tx == core.tx && f.ty == core.ty && f.version == core.version
            if (exact) {
                canvas.drawBitmap(f.bmp, -f.margin.toFloat(), -f.margin.toFloat(), null)
            } else {
                canvas.drawColor(bg)
                val k = core.scale / f.scale
                canvas.save()
                canvas.translate(core.tx - (f.tx + f.margin) * k, core.ty - (f.ty + f.margin) * k)
                canvas.scale(k, k)
                canvas.drawBitmap(f.bmp, 0f, 0f, bmpPaint)
                canvas.restore()
                // a new sharp picture is painted in the background (also while the finger still moves)
                requestRender()
            }
        } else {
            canvas.drawColor(bg)
            requestRender()
        }
        core.renderOverlays(AndroidPainter(canvas))
    }

    // ---------------------------------------------------------------- gestures

    private val scaleDet = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        var lx = 0f
        var ly = 0f
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            lx = detector.focusX; ly = detector.focusY
            core.penCancel()
            return true
        }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            interacting = true
            core.zoomAt(detector.focusX, detector.focusY, detector.scaleFactor)
            core.panBy(detector.focusX - lx, detector.focusY - ly)
            lx = detector.focusX; ly = detector.focusY
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            interacting = true
            core.panBy(-distanceX, -distanceY)
            return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (!core.isPanTool()) core.tap(e.x, e.y)
            return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (core.isPanTool()) core.tap(e.x, e.y)
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            // Press and hold in measure/draw tools: a magnifier appears; slide to the exact point, lift to place it.
            if (core.loupeStart(e.x, e.y)) {
                magnifier?.show(e.x, e.y)
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            core.doubleTap(e.x, e.y)
            return true
        }
    })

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

    // Dragging the end of a measurement stretches it (like DWG FastView); a touch that doesn't move is a tap.
    private var cMoved = false
    private var cMulti = false
    private var grab = false
    private var grabMoved = false
    private var downX = 0f
    private var downY = 0f

    private fun handleGrab(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                grab = core.grabStart(ev.x, ev.y)
                grabMoved = false
                downX = ev.x; downY = ev.y
                return grab
            }
            MotionEvent.ACTION_MOVE -> {
                if (!grab) return false
                if (!grabMoved && kotlin.math.hypot(ev.x - downX, ev.y - downY) > 8 * dp) {
                    grabMoved = true
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                }
                if (grabMoved) { core.grabMove(ev.x, ev.y); magnifier?.show(ev.x, ev.y) }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!grab) return false
                grab = false
                magnifier?.dismiss()
                core.grabEnd()
                if (!grabMoved) core.tap(ev.x, ev.y)
                return true
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                if (!grab) return false
                grab = false
                magnifier?.dismiss()
                core.grabEnd()
                return ev.actionMasked == MotionEvent.ACTION_CANCEL
            }
        }
        return grab
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        // When the last finger lifts, the moved picture is redrawn sharp.
        if ((ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) && interacting) {
            interacting = false
            invalidate()
        }
        if (handleGrab(ev)) return true
        if (core.loupeActive) {
            gestures.onTouchEvent(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> { core.loupeMove(ev.x, ev.y); magnifier?.show(ev.x, ev.y) }
                MotionEvent.ACTION_UP -> { magnifier?.dismiss(); core.loupeEnd(ev.x, ev.y) }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> { magnifier?.dismiss(); core.loupeCancel() }
            }
            return true
        }
        scaleDet.onTouchEvent(ev)
        // Measure and draw tools: one finger drags a cursor above the finger (like DWG FastView);
        // lifting places the point; a touch that doesn't move is a tap. Two fingers move and zoom.
        if (core.usesCursor()) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { cMoved = false; cMulti = false; downX = ev.x; downY = ev.y }
                MotionEvent.ACTION_POINTER_DOWN -> { cMulti = true; core.cursorCancel(); magnifier?.dismiss() }
                MotionEvent.ACTION_MOVE -> if (!cMulti && ev.pointerCount == 1) {
                    if (!cMoved && kotlin.math.hypot(ev.x - downX, ev.y - downY) > 8 * dp) cMoved = true
                    if (cMoved) {
                        core.cursorMove(ev.x, ev.y)
                        core.cursorAt()?.let { magnifier?.show(it[0], it[1]) }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    magnifier?.dismiss()
                    if (!cMulti) { if (cMoved) core.cursorEnd() else core.tap(ev.x, ev.y) }
                }
                MotionEvent.ACTION_CANCEL -> { magnifier?.dismiss(); core.cursorCancel() }
            }
            return true
        }
        if (core.tool == CadCore.PEN && core.doc != null && core.canDrawHere()) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> core.penBegin(ev.x, ev.y)
                MotionEvent.ACTION_POINTER_DOWN -> core.penCancel()
                MotionEvent.ACTION_MOVE -> if (ev.pointerCount == 1) core.penMove(ev.x, ev.y)
                MotionEvent.ACTION_UP -> core.penEnd()
                MotionEvent.ACTION_CANCEL -> core.penCancel()
            }
            return true
        }
        if (!scaleDet.isInProgress) gestures.onTouchEvent(ev)
        return true
    }

    // ---------------------------------------------------------------- export

    fun exportBitmap(): Bitmap {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(w * 2, h * 2, Bitmap.Config.ARGB_8888)
        synchronized(paintLock) {
            core.renderView(AndroidPainter(Canvas(bmp)), core.scale * 2, core.tx * 2, core.ty * 2, core.dark, w * 2, h * 2)
        }
        return bmp
    }

    /**
     * Writes a one-page PDF. [paper] is a size in points (A4 = 595 x 842); [landscape] null = match the screen;
     * [mono] prints every colour in black; [whole] fits the whole drawing instead of the current view.
     * [quality] 0 (default): lossless picture at up to 300 dpi, text stays sharp (a few MB);
     * 1: small JPEG picture at 200 dpi; 2: vector lines, only those on the page.
     */
    fun exportPdf(os: OutputStream, paper: Pair<Int, Int> = Pair(595, 842), landscape: Boolean? = null,
                  mono: Boolean = false, whole: Boolean = false, quality: Int = 0) {
        // the screen's background painter waits meanwhile (black-and-white and area settings are shared)
        synchronized(paintLock) { exportPdfNow(os, paper, landscape, mono, whole, quality) }
    }

    private fun exportPdfNow(os: OutputStream, paper: Pair<Int, Int>, landscape: Boolean?, mono: Boolean, whole: Boolean, quality: Int) {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val land = landscape ?: core.pdfAreaLandscape() ?: (w >= h)
        val pw = if (land) maxOf(paper.first, paper.second) else min(paper.first, paper.second)
        val ph = if (land) min(paper.first, paper.second) else maxOf(paper.first, paper.second)
        val margin = 18f
        val v = core.pdfView(pw - 2 * margin, ph - 2 * margin, w, h, whole)
        PrintMode.mono = mono
        try {
            if (quality == 0 || quality == 1) {
                // lossless: up to 300 dpi (~25 million pixels at most); small: 200 dpi (~16 million)
                val dpi = if (quality == 0) 300f else 200f
                val maxPx = if (quality == 0) 20_000_000f else 16_000_000f
                val k = min(dpi / 72f, kotlin.math.sqrt(maxPx / (pw.toFloat() * ph)))
                val iw = (pw * k).toInt().coerceAtLeast(1); val ih = (ph * k).toInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(iw, ih, Bitmap.Config.ARGB_8888)
                val c = Canvas(bmp)
                c.drawColor(0xFFFFFFFF.toInt())
                c.translate(margin * k, margin * k)
                c.clipRect(0f, 0f, (pw - 2 * margin) * k, (ph - 2 * margin) * k)
                core.renderView(AndroidPainter(c), v[0] * k, v[1] * k, v[2] * k, false, ((pw - 2 * margin) * k).toInt(), ((ph - 2 * margin) * k).toInt())
                if (quality == 1) {
                    val jpg = java.io.ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 82, jpg)
                    bmp.recycle()
                    os.write(PdfWriter.jpegPage(jpg.toByteArray(), iw, ih, pw.toFloat(), ph.toFloat()))
                    return
                }
                // lossless: RGB rows through zlib, one row at a time (little extra memory)
                val zip = java.io.ByteArrayOutputStream()
                val def = java.util.zip.Deflater(6)
                java.util.zip.DeflaterOutputStream(zip, def, 1 shl 16).use { z ->
                    val row = IntArray(iw)
                    val rgb = ByteArray(iw * 3)
                    for (y in 0 until ih) {
                        bmp.getPixels(row, 0, iw, 0, y, iw, 1)
                        for (x in 0 until iw) {
                            val c = row[x]
                            rgb[3 * x] = (c shr 16).toByte(); rgb[3 * x + 1] = (c shr 8).toByte(); rgb[3 * x + 2] = c.toByte()
                        }
                        z.write(rgb)
                    }
                }
                def.end()
                bmp.recycle()
                os.write(PdfWriter.flatePage(zip.toByteArray(), iw, ih, pw.toFloat(), ph.toFloat()))
                return
            }
            val pdf = PdfDocument()
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(pw, ph, 1).create())
            val c = page.canvas
            c.drawColor(0xFFFFFFFF.toInt())
            c.save()
            c.translate(margin, margin)
            c.clipRect(0f, 0f, pw - 2 * margin, ph - 2 * margin)
            core.renderView(AndroidPainter(c, cull = true), v[0], v[1], v[2], false, (pw - 2 * margin).toInt(), (ph - 2 * margin).toInt())
            c.restore()
            pdf.finishPage(page)
            pdf.writeTo(os)
            pdf.close()
        } finally { PrintMode.mono = false }
    }
}
