package com.juraijlabs.opencadviewer

import android.graphics.Color
import java.nio.charset.Charset
import kotlin.math.cos
import kotlin.math.sin

/** One DXF group: a group code and its value line. */
class DxfPair(val code: Int, val value: String)

class Layer(val name: String, var aci: Int, var trueColor: Int?, var visible: Boolean) {
    val color: Int get() = trueColor ?: Aci.rgb(aci)
}

/** One DXF record (starts with a code-0 pair), e.g. a LINE, a VERTEX or an ATTRIB. */
class Sub(val type: String, val p: List<DxfPair>) {
    fun has(code: Int): Boolean { for (x in p) if (x.code == code) return true; return false }
    fun s(code: Int): String? { for (x in p) if (x.code == code) return x.value; return null }
    fun d(code: Int, def: Double = 0.0): Double = s(code)?.trim()?.toDoubleOrNull() ?: def
    fun i(code: Int, def: Int = 0): Int {
        val v = s(code)?.trim() ?: return def
        return v.toIntOrNull() ?: v.toDoubleOrNull()?.toInt() ?: def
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
    @Volatile var prims: List<Prim>? = null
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
    val originY: Double,
    val sourceCharset: Charset
) {
    val versionNum: Int = version.removePrefix("AC").toIntOrNull() ?: 1015
    val isR12: Boolean get() = versionNum <= 1009
    val usesHandles: Boolean get() = !isR12 || handSeedIdx >= 0
    /** Layers created in the app (name -> colour) that must be added to the LAYER table on save. */
    val addedLayers = LinkedHashMap<String, Int>()
    var modified = false
    /** True when the drawing has nothing in model space, so layout (paper space) objects are shown instead. */
    var showPaper = false
    /** Set when the drawing is shown in a way that can't be saved back safely. */
    var readOnlyReason: String? = null
    /** Short description of where the objects came from, for the status line. */
    var info = ""
    fun hidden(e: Entity) = e.paper && !showPaper
    val base: Mat2 = Mat2.t(-originX, -originY)
    private val builder = PrimBuilder(this)

    fun layer(name: String): Layer = layers.getOrPut(name) { Layer(name, 7, null, true) }

    fun primsOf(e: Entity): List<Prim> = e.prims ?: builder.build(e).also { e.prims = it }

    fun newHandle(): String {
        val h = handSeed
        handSeed++
        return java.lang.Long.toHexString(h).uppercase()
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
    fun add(v: Float) { if (n == a.size) a = a.copyOf(n * 2); a[n++] = v }
    fun add2(x: Float, y: Float) { add(x); add(y) }
    fun addAll(v: FloatArray) { for (x in v) add(x) }
    fun toArray(): FloatArray = a.copyOf(n)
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
    private val table = IntArray(256)

    init {
        val base = intArrayOf(0x000000, 0xFF0000, 0xFFFF00, 0x00FF00, 0x00FFFF, 0x0000FF, 0xFF00FF, 0xFFFFFF, 0x808080, 0xC0C0C0)
        for (i in 0..9) table[i] = base[i]
        val vals = floatArrayOf(1f, 1f, 0.8f, 0.8f, 0.6f, 0.6f, 0.5f, 0.5f, 0.3f, 0.3f)
        for (i in 10..249) {
            val hue = ((i / 10) - 1) * 15f
            val k = i % 10
            val sat = if (k % 2 == 0) 1f else 0.5f
            table[i] = Color.HSVToColor(floatArrayOf(hue, sat, vals[k])) and 0xFFFFFF
        }
        val grays = intArrayOf(0x333333, 0x505050, 0x696969, 0x828282, 0xBEBEBE, 0xFFFFFF)
        for (i in 250..255) table[i] = grays[i - 250]
    }

    fun rgb(i: Int): Int = if (i == 7 || i == 255) FG else (0xFF000000.toInt() or table[i.coerceIn(0, 255)])
}

sealed class Prim(val layer: Layer, val color: Int)

/** Polyline in local (origin-shifted) coordinates: x0,y0,x1,y1,... */
class LinePrim(layer: Layer, color: Int, val pts: FloatArray, val snaps: FloatArray) : Prim(layer, color)

class FillPrim(layer: Layer, color: Int, val polys: List<FloatArray>) : Prim(layer, color)

class TextPrim(
    layer: Layer, color: Int,
    val x: Float, val y: Float, val h: Float, val rot: Float, val wf: Float, val mirror: Boolean,
    val lines: List<String>, val hAlign: Int, val dy0: Float, val step: Float
) : Prim(layer, color) {
    val maxChars: Int = lines.maxOfOrNull { it.length } ?: 0
}
