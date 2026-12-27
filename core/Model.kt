package com.juraijlabs.opencadviewer

import kotlin.math.cos
import kotlin.math.sin

/** One DXF group: a group code and its value line. */
class DxfPair private constructor(val code: Int, private var text: String?, val num: Double, private val kind: Byte) {
    constructor(code: Int, value: String) : this(code, value, Double.NaN, 0)

    /** True for a number read from binary DXF (kept as a number, so it isn't parsed again). */
    val isNum: Boolean get() = kind.toInt() != 0
    val isInt: Boolean get() = kind.toInt() == 2

    /** The value as DXF text (numbers are written out the first time they are asked for). */
    val value: String
        get() = text ?: (if (kind.toInt() == 2) num.toLong().toString() else numText(num)).also { text = it }

    companion object {
        fun number(code: Int, v: Double, int: Boolean) = DxfPair(code, null, v, if (int) 2 else 1)

        private fun numText(v: Double): String {
            if (v == kotlin.math.floor(v) && kotlin.math.abs(v) < 1e15) return v.toLong().toString() + ".0"
            return v.toString()
        }
    }
}

class Layer(val name: String, var aci: Int, var trueColor: Int?, var visible: Boolean) {
    val color: Int get() = trueColor ?: Aci.rgb(aci)
    var linetype: String = "CONTINUOUS"
    /** Frozen in the drawing: a block placed on a frozen layer hides everything inside it. */
    var frozen = false
}

/** A paper-space viewport: shows part of model space, scaled, inside a rectangle on the sheet. */
class Viewport(
    val cx: Double, val cy: Double, val w: Double, val h: Double,
    /** model-space point (world) at the centre of the viewport */
    val mx: Double, val my: Double,
    /** paper units per model unit */
    val k: Double,
    val frozen: Set<String>
)

/** A layout (paper space sheet). Its objects are drawn in paper units, without the model origin shift. */
class Layout(val name: String, val order: Int, var entities: List<Entity>, val limits: DoubleArray?) {
    /** True for the layout whose objects live in the ENTITIES section (*Paper_Space): new objects can be added. */
    var editable = false
    var prims: List<Prim>? = null
    var viewports: List<Viewport> = emptyList()
}

/** One DXF record (starts with a code-0 pair), e.g. a LINE, a VERTEX or an ATTRIB. */
class Sub(val type: String, val p: List<DxfPair>) {
    fun has(code: Int): Boolean { for (x in p) if (x.code == code) return true; return false }
    fun s(code: Int): String? { for (x in p) if (x.code == code) return x.value; return null }
    fun d(code: Int, def: Double = 0.0): Double {
        for (x in p) if (x.code == code) { if (x.isNum) return x.num; return FastNum.parse(x.value) ?: def }
        return def
    }
    fun i(code: Int, def: Int = 0): Int {
        for (x in p) if (x.code == code) { if (x.isNum) return x.num.toInt(); break }
        val v = s(code) ?: return def
        FastNum.parseInt(v)?.let { return it }
        return FastNum.parse(v)?.toInt() ?: def
    }
}

fun splitSubs(raw: List<DxfPair>): List<Sub> {
    val out = ArrayList<Sub>(2)
    var start = 0
    for (k in 1..raw.size) {
        if (k == raw.size || raw[k].code == 0) {
            out.add(Sub(raw[start].value.trim(), raw.subList(start, k)))
            start = k
        }
    }
    return out
}

/** A top-level drawing object. POLYLINE+VERTEX+SEQEND and INSERT+ATTRIB+SEQEND are kept together. */
class Entity(val raw: List<DxfPair>) {
    val subs: List<Sub> by lazy { splitSubs(raw) }
    val type: String get() = subs[0].type
    val paper: Boolean by lazy { subs[0].i(67) == 1 }
    val layerName: String by lazy { subs[0].s(8)?.trim() ?: "0" }
    var prims: List<Prim>? = null
}

class Block(val name: String, val bx: Double, val by: Double, val entities: List<Entity>)

class CadDocument(
    val pairs: List<DxfPair>,
    val version: String,
    val layers: LinkedHashMap<String, Layer>,
    val blocks: HashMap<String, Block>,
    var entities: ArrayList<Entity>,
    val entStart: Int,
    val entEnd: Int,
    val handSeedIdx: Int,
    var handSeed: Long,
    val layerEndTabIdx: Int,
    val layer0Pairs: List<DxfPair>?,
    val msOwner: String?,
    val units: Int,
    val originX: Double,
    val originY: Double
) {
    val versionNum: Int = version.removePrefix("AC").toIntOrNull() ?: 1015
    val isR12: Boolean get() = versionNum <= 1009
    val usesHandles: Boolean get() = !isR12 || handSeedIdx >= 0
    /** Layers created in the app (name -> colour) that must be added to the LAYER table on save. */
    val addedLayers = LinkedHashMap<String, Int>()
    var modified = false
    /** Handle of the *Paper_Space block record (owner of objects drawn on the active layout). */
    var psOwner: String? = null
    /** While true, new objects are created on the active layout (paper space) instead of the model. */
    var paperTarget = false
    /** XCLIP outlines in block coordinates, keyed by the block reference's extension dictionary handle. */
    val clips = HashMap<String, DoubleArray>()
    /** Layer new objects go on (Make Layer Current). */
    var currentLayer = "0"
    /** Line type name (upper case) -> dash pattern (positive dash, negative gap, 0 dot). */
    val ltypes = HashMap<String, DoubleArray>()
    var ltscale = 1.0
    /** Text style name (upper case) -> width factor. */
    val styleWidth = HashMap<String, Double>()
    val layouts = ArrayList<Layout>()
    /** The layout the drawing was saved on (when $TILEMODE is 0); viewers open it first. */
    var startLayout: Layout? = null
    /** Layer handle -> name (viewports list frozen layers by handle). */
    val layerHandles = HashMap<String, String>()
    /** True when the drawing has nothing in model space, so layout (paper space) objects are shown instead. */
    var showPaper = false
    /** Set when the drawing is shown in a way that can't be saved back safely. */
    var readOnlyReason: String? = null
    /** Short description of where the objects came from, for the status line. */
    var info = ""
    fun hidden(e: Entity) = e.paper && !showPaper

    /**
     * Call after the layer list closes. A frozen layer that was switched on is thawed, and drawings are
     * rebuilt so blocks placed on it appear. Returns true if anything was rebuilt.
     */
    fun applyLayerChanges(): Boolean {
        var thawed = false
        for (l in layers.values) if (l.frozen && l.visible) { l.frozen = false; thawed = true }
        if (thawed) {
            for (e in entities) e.prims = null
            for (l in layouts) l.prims = null
        }
        return thawed
    }
    val base: Mat2 = Mat2.t(-originX, -originY)

    fun layer(name: String): Layer = layers.getOrPut(name) { Layer(name, 7, null, true) }

    fun primsOf(e: Entity): List<Prim> = e.prims ?: PrimBuilder(this).build(e, base, false).also { e.prims = it }

    /** Builds a layout's sheet objects and finds its viewports (first use only). */
    fun layoutPrims(l: Layout): List<Prim> {
        l.prims?.let { return it }
        val out = ArrayList<Prim>()
        val vps = ArrayList<Viewport>()
        for (e in l.entities) {
            val s = e.subs[0]
            if (e.type == "VIEWPORT") {
                // id 1 is the sheet itself; status 0 means the viewport is switched off
                if (s.i(69, 2) > 1 && s.i(68, 1) != 0) {
                    val vh = s.d(45)
                    val h = s.d(41)
                    if (vh > 0 && h > 0) {
                        val frozen = HashSet<String>()
                        for (q in s.p) if (q.code == 331) layerHandles[q.value.trim()]?.let { frozen.add(it) }
                        vps.add(Viewport(s.d(10), s.d(20), s.d(40), h, s.d(17) + s.d(12), s.d(27) + s.d(22), h / vh, frozen))
                    }
                }
                continue
            }
            out.addAll(PrimBuilder(this).build(e, Mat2.I, true))
        }
        l.viewports = vps
        l.prims = out
        return out
    }

    fun newHandle(): String {
        val h = handSeed
        handSeed++
        return h.toString(16).uppercase()
    }

    fun ensureLayer(name: String, aci: Int): Layer {
        if (!layers.containsKey(name)) {
            layers[name] = Layer(name, aci, null, true)
            addedLayers[name] = aci
        }
        return layers[name]!!
    }

    val unitName: String
        get() = when (units) { 1 -> "in"; 2 -> "ft"; 4 -> "mm"; 5 -> "cm"; 6 -> "m"; else -> "" }

    val versionLabel: String
        get() = when (versionNum) {
            1009 -> "R12"; 1012 -> "R13"; 1014 -> "R14"; 1015 -> "2000"; 1018 -> "2004"
            1021 -> "2007"; 1024 -> "2010"; 1027 -> "2013"; 1032 -> "2018"; else -> version
        }
}

/** 2D affine matrix: x' = a*x + c*y + e, y' = b*x + d*y + f */
class Mat2(val a: Double, val b: Double, val c: Double, val d: Double, val e: Double, val f: Double) {
    fun x(px: Double, py: Double) = a * px + c * py + e
    fun y(px: Double, py: Double) = b * px + d * py + f
    /** this * o  = apply o first, then this */
    operator fun times(o: Mat2) = Mat2(
        a * o.a + c * o.b, b * o.a + d * o.b,
        a * o.c + c * o.d, b * o.c + d * o.d,
        a * o.e + c * o.f + e, b * o.e + d * o.f + f
    )
    val det: Double get() = a * d - b * c

    companion object {
        val I = Mat2(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
        fun t(x: Double, y: Double) = Mat2(1.0, 0.0, 0.0, 1.0, x, y)
        fun r(rad: Double): Mat2 { val c = cos(rad); val s = sin(rad); return Mat2(c, s, -s, c, 0.0, 0.0) }
        fun s(sx: Double, sy: Double) = Mat2(sx, 0.0, 0.0, sy, 0.0, 0.0)
    }
}

class FloatList(cap: Int = 64) {
    var a = FloatArray(if (cap < 4) 4 else cap)
    var n = 0
    fun add(v: Float) { if (n == a.size) a = a.copyOf(maxOf(8, n * 2)); a[n++] = v }
    fun add2(x: Float, y: Float) { add(x); add(y) }
    fun addAll(v: FloatArray) { for (x in v) add(x) }
    /** The values; shares the store when it is exactly full (no copy), which later adds never change. */
    fun toArray(): FloatArray = if (n == a.size) a else a.copyOf(n)
    /** Drops spare room once the list is complete. */
    fun trim() { if (a.size != n) a = a.copyOf(n) }
}

class DList(cap: Int = 16) {
    var a = DoubleArray(if (cap < 4) 4 else cap)
    var n = 0
    fun add(v: Double) { if (n == a.size) a = a.copyOf(n * 2); a[n++] = v }
    operator fun get(i: Int) = a[i]
    fun setLast(v: Double) { if (n > 0) a[n - 1] = v }
}

fun FloatList.pt(m: Mat2, x: Double, y: Double) {
    add(m.x(x, y).toFloat()); add(m.y(x, y).toFloat())
}

/** AutoCAD Color Index -> RGB. Colour 7 is returned as FG (white on dark, black on light). */
object Aci {
    const val FG = 0
    /** Background colour (WIPEOUT masks): dark or white depending on the view. */
    const val BG = 1
    private val table = IntArray(256)

    init {
        val base = intArrayOf(0x000000, 0xFF0000, 0xFFFF00, 0x00FF00, 0x00FFFF, 0x0000FF, 0xFF00FF, 0xFFFFFF, 0x808080, 0xC0C0C0)
        for (i in 0..9) table[i] = base[i]
        val vals = floatArrayOf(1f, 1f, 0.8f, 0.8f, 0.6f, 0.6f, 0.5f, 0.5f, 0.3f, 0.3f)
        for (i in 10..249) {
            val hue = ((i / 10) - 1) * 15f
            val k = i % 10
            val sat = if (k % 2 == 0) 1f else 0.5f
            table[i] = hsv(hue, sat, vals[k])
        }
        val grays = intArrayOf(0x333333, 0x505050, 0x696969, 0x828282, 0xBEBEBE, 0xFFFFFF)
        for (i in 250..255) table[i] = grays[i - 250]
    }

    private fun hsv(h: Float, s: Float, v: Float): Int {
        val c = v * s
        val x = c * (1 - kotlin.math.abs((h / 60f) % 2f - 1))
        val m = v - c
        val (r, g, b) = when {
            h < 60 -> Triple(c, x, 0f); h < 120 -> Triple(x, c, 0f); h < 180 -> Triple(0f, c, x)
            h < 240 -> Triple(0f, x, c); h < 300 -> Triple(x, 0f, c); else -> Triple(c, 0f, x)
        }
        return (((r + m) * 255 + 0.5f).toInt() shl 16) or (((g + m) * 255 + 0.5f).toInt() shl 8) or ((b + m) * 255 + 0.5f).toInt()
    }

    fun rgb(i: Int): Int = if (i == 7 || i == 255) FG else (0xFF000000.toInt() or table[i.coerceIn(0, 255)])

    /** Closest AutoCAD colour index for an RGB colour; black, white and near-greys of those go to 7 (black/white). */
    fun nearest(rgb: Int): Int {
        val r = (rgb shr 16) and 0xFF; val g = (rgb shr 8) and 0xFF; val b = rgb and 0xFF
        val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
        if (mx - mn < 24 && (mx < 70 || mn > 215)) return 7
        var best = 7; var bd = Int.MAX_VALUE
        for (i in 1..255) {
            if (i == 7) continue
            val t = table[i]
            val dr = ((t shr 16) and 0xFF) - r; val dg = ((t shr 8) and 0xFF) - g; val db = (t and 0xFF) - b
            val d = dr * dr * 3 + dg * dg * 4 + db * db * 2
            if (d < bd) { bd = d; best = i }
        }
        return best
    }
}

sealed class Prim(val layer: Layer, val color: Int)

/** Polyline in local (origin-shifted) coordinates: x0,y0,x1,y1,... */
class LinePrim(layer: Layer, color: Int, val pts: FloatArray, val snaps: FloatArray) : Prim(layer, color)

/** Separate segments x0,y0,x1,y1,... (dashed lines, hatch patterns). */
class SegPrim(layer: Layer, color: Int, val segs: FloatArray, val snaps: FloatArray) : Prim(layer, color)

class FillPrim(layer: Layer, color: Int, val polys: List<FloatArray>) : Prim(layer, color)

class TextPrim(
    layer: Layer, color: Int,
    val x: Float, val y: Float, val h: Float, val rot: Float, val wf: Float, val mirror: Boolean,
    val lines: List<String>, val hAlign: Int, val dy0: Float, val step: Float,
    /**
     * When > 0: the width (local units) AutoCAD gave this one-line text. The platform stretches its own
     * font to exactly this width from (x, y), so text sits where it does in AutoCAD whatever the font.
     */
    val fitW: Float = 0f
) : Prim(layer, color) {
    val maxChars: Int = lines.maxOfOrNull { it.length } ?: 0
}


/** Quick number reading for DXF values (the standard one is slow on big files). Falls back to it for odd forms. */
object FastNum {
    private val P10 = DoubleArray(23).also { var v = 1.0; for (i in 0..22) { it[i] = v; v *= 10.0 } }

    fun parseInt(s: String): Int? {
        var i = 0; val n = s.length
        while (i < n && s[i] <= ' ') i++
        var e = n
        while (e > i && s[e - 1] <= ' ') e--
        if (i >= e) return null
        var neg = false
        if (s[i] == '-' || s[i] == '+') { neg = s[i] == '-'; i++ }
        if (i >= e || e - i > 9) return null
        var v = 0
        while (i < e) { val c = s[i] - '0'; if (c < 0 || c > 9) return null; v = v * 10 + c; i++ }
        return if (neg) -v else v
    }

    fun parse(s: String): Double? {
        var i = 0; val n = s.length
        while (i < n && s[i] <= ' ') i++
        var e = n
        while (e > i && s[e - 1] <= ' ') e--
        if (i >= e) return null
        val st = i
        var neg = false
        if (s[i] == '-' || s[i] == '+') { neg = s[i] == '-'; i++ }
        var mant = 0L; var digits = 0; var scale = 0; var any = false
        while (i < e && s[i] in '0'..'9') {
            if (digits < 18) { mant = mant * 10 + (s[i] - '0'); if (mant != 0L) digits++ } else scale++
            i++; any = true
        }
        if (i < e && s[i] == '.') {
            i++
            while (i < e && s[i] in '0'..'9') {
                if (digits < 18) { mant = mant * 10 + (s[i] - '0'); if (mant != 0L) digits++; scale-- }
                i++; any = true
            }
        }
        if (!any) return s.substring(st, e).toDoubleOrNull()
        if (i < e && (s[i] == 'e' || s[i] == 'E')) {
            i++
            var en = false
            if (i < e && (s[i] == '-' || s[i] == '+')) { en = s[i] == '-'; i++ }
            var ev = 0; var ed = false
            while (i < e && s[i] in '0'..'9') { if (ev < 10000) ev = ev * 10 + (s[i] - '0'); i++; ed = true }
            if (!ed) return s.substring(st, e).toDoubleOrNull()
            scale += if (en) -ev else ev
        }
        if (i != e) return s.substring(st, e).toDoubleOrNull()
        // exact when the digits fit in 2^53 and the power of ten is exact
        if (mant < (1L shl 53) && scale >= -22 && scale <= 22) {
            val m = mant.toDouble()
            val v = if (scale >= 0) m * P10[scale] else m / P10[-scale]
            return if (neg) -v else v
        }
        return s.substring(st, e).toDoubleOrNull()
    }
}
