package com.juraijlabs.opencadviewer

import android.content.Context
import android.content.Intent
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Build
import android.util.TypedValue
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.io.FileOutputStream
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var cad: CadView
    private lateinit var empty: View
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var toolbar: MaterialToolbar
    private val exec = Executors.newSingleThreadExecutor()
    private var fileName = "drawing"

    private val openDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) load(uri)
    }
    private val saveDoc = registerForActivityResult(ActivityResultContracts.CreateDocument("application/dxf")) { uri ->
        if (uri != null) save(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
        cad = findViewById(R.id.cad)
        empty = findViewById(R.id.empty)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)

        // Side panel for exact sizes: shown with Line, Polyline, Circle and Rectangle. Type the value, tap OK,
        // and the shape is drawn from the start point (already tapped, or the next tap). Tapping two points still works.
        val dpx = resources.displayMetrics.density
        val panel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((12 * dpx).toInt(), (10 * dpx).toInt(), (12 * dpx).toInt(), (10 * dpx).toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xEE1E1F24.toInt()); cornerRadius = 14 * dpx; setStroke((1 * dpx).toInt(), 0xFF3A3B42.toInt())
            }
            elevation = 8 * dpx
            visibility = View.GONE
        }
        (cad.parent as android.widget.FrameLayout).addView(panel, android.widget.FrameLayout.LayoutParams(
            (175 * dpx).toInt(), android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL).apply { marginEnd = (8 * dpx).toInt() })
        var panelTool = -1
        val fields = ArrayList<android.widget.EditText>()
        fun buildPanel() {
            panel.removeAllViews(); fields.clear()
            panel.addView(android.widget.TextView(this).apply {
                text = cad.core.panelTitle(); setTextColor(0xFFFFFFFF.toInt()); textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            val prefs = getPreferences(MODE_PRIVATE)
            val byValue = prefs.getBoolean("sizeByValue", false)
            val modeRow = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL; setPadding(0, (6 * dpx).toInt(), 0, 0) }
            fun modeBtn(label: String, on: Boolean) = com.google.android.material.button.MaterialButton(this,
                null, if (on) com.google.android.material.R.attr.materialButtonStyle else com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = label; isAllCaps = false; textSize = 12f; minWidth = 0; minimumWidth = 0
                setPadding((6 * dpx).toInt(), 0, (6 * dpx).toInt(), 0)
            }
            val hand = modeBtn("By hand", !byValue)
            val value = modeBtn("By value", byValue)
            hand.setOnClickListener { prefs.edit().putBoolean("sizeByValue", false).apply(); cad.core.clearPendingSize(); buildPanel() }
            value.setOnClickListener { prefs.edit().putBoolean("sizeByValue", true).apply(); buildPanel() }
            modeRow.addView(hand, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = (4 * dpx).toInt() })
            modeRow.addView(value, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            panel.addView(modeRow)
            if (!byValue) {
                panel.addView(android.widget.TextView(this).apply {
                    text = "Tap the first point, then the second point"; setTextColor(0xFF8A8D94.toInt()); textSize = 11f
                })
                return
            }
            for (label in cad.core.panelLabels()) {
                panel.addView(android.widget.TextView(this).apply {
                    text = label; setTextColor(0xFFB0B3BA.toInt()); textSize = 12f; setPadding(0, (8 * dpx).toInt(), 0, 0)
                })
                val et = android.widget.EditText(this).apply {
                    setSingleLine(); textSize = 16f; setTextColor(0xFFFFFFFF.toInt())
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                }
                fields.add(et); panel.addView(et)
            }
            val ok = com.google.android.material.button.MaterialButton(this).apply {
                text = "OK"; isAllCaps = false
                setOnClickListener {
                    cad.core.applyPanel(fields.map { it.text.toString() })
                    (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                        .hideSoftInputFromWindow(panel.windowToken, 0)
                    fields.forEach { it.clearFocus() }
                }
            }
            fields.lastOrNull()?.setOnEditorActionListener { _, _, _ -> ok.performClick(); true }
            panel.addView(ok, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = (8 * dpx).toInt() })
            panel.addView(android.widget.TextView(this).apply {
                text = "Type the size, tap OK, then tap the start point"; setTextColor(0xFF8A8D94.toInt()); textSize = 11f
            })
        }
        cad.onStatus = {
            status.text = it
            val show = cad.core.panelLabels().isNotEmpty()
            if (show && panelTool != cad.core.tool) { panelTool = cad.core.tool; buildPanel() }
            if (!show) panelTool = -1
            panel.visibility = if (show) View.VISIBLE else View.GONE
        }
        getPreferences(MODE_PRIVATE).let {
            cad.core.showUnit = it.getString("showUnit", "") ?: ""
            cad.core.decimals = it.getInt("decimals", 2)
        }
        cad.onAskText = { title, cb -> askText(title, cb) }
        cad.onEdited = { updateTitle() }
        findViewById<View>(R.id.openBtn).setOnClickListener { pickFile() }
        // "New drawing" under "Open drawing" on the start screen: an empty sheet to draw on
        findViewById<View>(R.id.openBtn).let { ob ->
            val parent = ob.parent as LinearLayout
            val nb = com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "New drawing"; isAllCaps = false
                setOnClickListener { newDrawing() }
            }
            parent.addView(nb, parent.indexOfChild(ob) + 1, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = (8 * resources.displayMetrics.density).toInt()
            })
        }
        buildBars()
        status.text = "Open a drawing, or start a new one"
        findViewById<View>(R.id.recentClear).setOnClickListener { saveRecent(emptyList()); showRecent() }
        showRecent()

        val openingFile = intent?.action == Intent.ACTION_VIEW || intent?.action == Intent.ACTION_SEND
        if (savedInstanceState == null && !openingFile) showWelcome()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (fullScreen) { setFullScreen(false); return }
                if (cad.doc?.modified == true) {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle("Unsaved changes")
                        .setMessage("Your edits and markups are not saved. Leave anyway?")
                        .setPositiveButton("Leave") { _, _ -> finish() }
                        .setNegativeButton("Stay", null)
                        .show()
                } else finish()
            }
        })

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        when (i?.action) {
            Intent.ACTION_VIEW -> i.data?.let { load(it) }
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val u = (if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                         else i.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri) ?: i.data
                u?.let { load(it) }
            }
        }
    }

    private fun pickFile() = openDoc.launch(arrayOf("*/*"))

    // ------------------------------------------------------------ FastView-style bars

    private class Cat(val label: String, val icon: Int, val tools: List<Pair<String, () -> Unit>>, val toolIds: List<Int?>)

    private lateinit var cats: List<Cat>
    private val catViews = ArrayList<View>()
    private var openCat = -1
    private var fullScreen = false

    private fun buildBars() {
        fun tool(t: Int): () -> Unit = { selectTool(t) }
        val C = CadCore
        cats = listOf(
            Cat("Annotation", R.drawable.ic_cat_annot,
                listOf("Sketch" to tool(C.PEN), "Note" to tool(C.NOTE), "Text" to tool(C.TEXT), "Arrow" to tool(C.ARROW),
                    "Revcloud" to tool(C.CLOUD), "Rectangle" to tool(C.RECT), "Colour" to { pickColor("Markup colour") { cad.core.markupColor = it } }),
                listOf(C.PEN, C.NOTE, C.TEXT, C.ARROW, C.CLOUD, C.RECT, null)),
            Cat("Draw", R.drawable.ic_cat_draw,
                listOf("Polyline" to tool(C.POLYLINE), "Line" to tool(C.LINE), "Text" to tool(C.TEXT), "Circle" to tool(C.CIRCLE),
                    "Arc" to tool(C.ARC), "Rectangle" to tool(C.RECT), "Ellipse" to tool(C.ELLIPSE), "Sketch" to tool(C.PEN),
                    "Leader" to tool(C.ARROW), "Revcloud" to tool(C.CLOUD), "Length 123" to { cad.core.enterLength() }),
                listOf(C.POLYLINE, C.LINE, C.TEXT, C.CIRCLE, C.ARC, C.RECT, C.ELLIPSE, C.PEN, C.ARROW, C.CLOUD, null)),
            Cat("Edit", R.drawable.ic_cat_edit,
                listOf("Pan" to tool(C.PAN), "Select" to tool(C.SELECT), "Move" to tool(C.MOVE), "Copy" to tool(C.COPY),
                    "Rotate" to tool(C.ROTATE), "Scale" to tool(C.SCALE), "Offset" to tool(C.OFFSET),
                    "Length 123" to { cad.core.enterLength() }, "Delete" to { cad.deleteSelection() }),
                listOf(C.PAN, C.SELECT, C.MOVE, C.COPY, C.ROTATE, C.SCALE, C.OFFSET, null, null)),
            Cat("Layer", R.drawable.ic_cat_layer,
                listOf("Layer List" to { showLayers() }, "New layer" to { newLayer() }, "Layer Off" to tool(C.LAYER_OFF),
                    "Off Other layers" to tool(C.LAYER_ISO), "Layer Previous" to { cad.core.layerPrevious() },
                    "All Layers On" to { cad.core.allLayersOn() }, "Make Current" to tool(C.LAYER_CUR)),
                listOf(null, null, C.LAYER_OFF, C.LAYER_ISO, null, null, C.LAYER_CUR)),
            Cat("Measure", R.drawable.ic_cat_measure,
                listOf("Distance" to tool(C.DIST), "Continuous" to tool(C.CONT), "Area" to tool(C.AREA), "ID Point" to tool(C.COORD),
                    "Arc Length" to tool(C.RADIUS), "Entity" to tool(C.LENGTH), "Angle" to tool(C.ANGLE),
                    "Result" to { showRecords() }, "Clear" to { cad.core.clearMarks() }, "Precision" to { showUnits() }),
                listOf(C.DIST, C.CONT, C.AREA, C.COORD, C.RADIUS, C.LENGTH, C.ANGLE, null, null, null)),
            Cat("Dimension", R.drawable.ic_cat_dim,
                listOf("Aligned" to tool(C.DIM), "Linear" to tool(C.DIM_LINEAR), "Angular" to tool(C.DIM_ANGULAR),
                    "Radius" to tool(C.DIM_RADIUS), "Diameter" to tool(C.DIM_DIAMETER)),
                listOf(C.DIM, C.DIM_LINEAR, C.DIM_ANGULAR, C.DIM_RADIUS, C.DIM_DIAMETER)),
            Cat("Color", R.drawable.ic_cat_color, emptyList(), emptyList()),
            Cat("Tool", R.drawable.ic_cat_tools,
                listOf("New drawing" to { newDrawing() }, "Find" to { findText() }, "Share image" to { shareImage() }, "Share PDF" to { sharePdf() },
                    "Background" to { cad.darkBg = !cad.darkBg }, "Recent" to { showRecentDialog() },
                    "Close drawing" to { closeDrawing() }, "About" to { showAbout() }),
                listOf(null, null, null, null, null, null, null, null)),
            Cat("Layout", R.drawable.ic_cat_layout, emptyList(), emptyList()),
        )
        val row = findViewById<LinearLayout>(R.id.catRow)
        val dpx = resources.displayMetrics.density
        for ((i, c) in cats.withIndex()) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                setPadding((4 * dpx).toInt(), (6 * dpx).toInt(), (4 * dpx).toInt(), (6 * dpx).toInt())
                minimumWidth = (64 * dpx).toInt()
                val tv = android.util.TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
                setBackgroundResource(tv.resourceId)
                setOnClickListener { onCategory(i) }
            }
            val icon = ImageView(this).apply {
                setImageResource(c.icon)
                layoutParams = LinearLayout.LayoutParams((24 * dpx).toInt(), (24 * dpx).toInt())
            }
            val label = TextView(this).apply {
                text = c.label
                textSize = 11f
                setPadding(0, (3 * dpx).toInt(), 0, 0)
            }
            item.addView(icon)
            item.addView(label)
            row.addView(item, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            catViews.add(item)
        }
        findViewById<View>(R.id.qSave).setOnClickListener { saveCurrent() }
        findViewById<View>(R.id.qUndo).setOnClickListener { cad.undo() }
        findViewById<View>(R.id.qRedo).setOnClickListener { cad.redo() }
        findViewById<View>(R.id.qFit).setOnClickListener { cad.fit() }
        findViewById<View>(R.id.qFull).setOnClickListener { setFullScreen(!fullScreen) }
        refreshBars()
    }

    private fun onCategory(i: Int) {
        if (cad.doc == null) { toastNoDoc(); return }
        when (cats[i].label) {
            "Layout" -> { showLayouts(); return }
            "Color" -> {
                pickColor(if (cad.core.selectionCount > 0) "Colour of the selected objects (and new ones)" else "Colour of new objects") {
                    cad.core.setCurrentColor(it)
                }
                return
            }
        }
        openCat = if (openCat == i) -1 else i
        refreshBars()
    }

    private fun selectTool(t: Int) {
        cad.tool = t
        refreshBars()
    }

    /** Highlights the category holding the active tool and rebuilds the open tool row. */
    private fun refreshBars() {
        // the tool tabs only once a drawing is open (not on the start screen); the status line shows progress
        findViewById<View>(R.id.catScroll).visibility = if (cad.doc != null && !fullScreen) View.VISIBLE else View.GONE
        status.visibility = if (fullScreen) View.GONE else View.VISIBLE
        if (cad.doc == null) { findViewById<View>(R.id.subScroll).visibility = View.GONE; return }
        val accent = 0xFF4FC3F7.toInt()
        val dim = 0xFFB0BEC5.toInt()
        for ((i, v) in catViews.withIndex()) {
            val active = i == openCat || cats[i].toolIds.contains(cad.tool) && cad.tool != CadCore.PAN
            val g = v as LinearLayout
            val iv = g.getChildAt(0) as ImageView
            if (cats[i].label == "Color") iv.clearColorFilter() else iv.setColorFilter(if (active) accent else 0xFFFFFFFF.toInt())
            (g.getChildAt(1) as TextView).setTextColor(if (active) accent else dim)
        }
        val sub = findViewById<View>(R.id.subScroll)
        val subRow = findViewById<LinearLayout>(R.id.subRow)
        subRow.removeAllViews()
        if (openCat < 0 || fullScreen) { sub.visibility = View.GONE; return }
        sub.visibility = View.VISIBLE
        val c = cats[openCat]
        val dpx = resources.displayMetrics.density
        for ((k, pair) in c.tools.withIndex()) {
            val tid = c.toolIds.getOrNull(k)
            val b = TextView(this).apply {
                text = pair.first
                textSize = 14f
                setPadding((16 * dpx).toInt(), (9 * dpx).toInt(), (16 * dpx).toInt(), (9 * dpx).toInt())
                setBackgroundResource(R.drawable.bg_pill)
                isSelected = tid != null && tid == cad.tool
                setTextColor(if (isSelected) 0xFF00222E.toInt() else 0xFFFFFFFF.toInt())
                setOnClickListener { pair.second() }
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = (8 * dpx).toInt()
            subRow.addView(b, lp)
        }
    }

    /** Full screen: hide the title bar, status line and bars; the floating bar stays to come back. */
    private fun setFullScreen(on: Boolean) {
        fullScreen = on
        val vis = if (on) View.GONE else View.VISIBLE
        toolbar.visibility = vis
        refreshBars()
    }

    private fun saveCurrent() {
        val d = cad.doc ?: run { toastNoDoc(); return }
        if (d.readOnlyReason != null) { status.text = d.readOnlyReason; return }
        saveDoc.launch(baseName() + ".dxf")
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.m_open -> pickFile()
            R.id.m_layers -> showLayers()
            R.id.m_fit -> cad.fit()
            R.id.m_save -> {
                val d = cad.doc
                when {
                    d == null -> toastNoDoc()
                    d.readOnlyReason != null -> status.text = d.readOnlyReason
                    else -> saveDoc.launch(baseName() + ".dxf")
                }
            }
            R.id.m_png -> shareImage()
            R.id.m_pdf -> sharePdf()
            R.id.m_bg -> cad.darkBg = !cad.darkBg
            R.id.m_recent -> showRecentDialog()
            R.id.m_layouts -> showLayouts()
            R.id.m_find -> findText()
            R.id.m_about -> showAbout()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun toastNoDoc() { status.text = "Open a drawing first" }

    private fun baseName(): String = fileName.substringBeforeLast('.').ifBlank { "drawing" }

    private fun setBusy(b: Boolean) { progress.visibility = if (b) View.VISIBLE else View.GONE }

    private fun updateTitle() {
        val d = cad.doc
        toolbar.title = if (d == null) "Open Cad Viewer" else fileName + if (d.modified) " •" else ""
    }

    private fun queryName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (ignored: Exception) {
        uri.lastPathSegment
    }

    private fun load(uri: Uri) {
        fileName = queryName(uri) ?: "drawing"
        rememberRecent(uri, fileName)
        setBusy(true)
        status.text = "Opening $fileName…"
        exec.execute {
            try {
                val dir = File(cacheDir, "open").apply { deleteRecursively(); mkdirs() }
                val src = File(dir, "source.bin")
                val input = contentResolver.openInputStream(uri) ?: throw IllegalStateException("Can't read this file")
                input.use { inp -> src.outputStream().use { inp.copyTo(it) } }
                val head = ByteArray(6)
                src.inputStream().use { it.read(head) }
                val magic = String(head, Charsets.ISO_8859_1)
                val isDwg = magic.startsWith("AC1") || magic.startsWith("AC2") || magic.startsWith("MC0")
                val isPdf = magic.startsWith("%PDF") || src.inputStream().use { s -> val b = ByteArray(1024); val n = s.read(b); n > 0 && String(b, 0, n, Charsets.ISO_8859_1).contains("%PDF-") }
                when {
                    isDwg -> runOnUiThread { convertDwg(src, dir) }
                    isPdf -> importPdf(src)
                    else -> parse(src, false)
                }
            } catch (t: Throwable) {
                fail(t.message ?: "Could not open the file")
            }
        }
    }

    /**
     * DWG: LibreDWG hands the drawing over as binary DXF (much quicker, exact numbers). If that fails on some
     * file, it is read again the older way, through text DXF.
     */
    private fun convertDwg(src: File, dir: File) {
        status.text = "Reading DWG…"
        val bin = File(dir, "converted.dxb")
        fun viaText() {
            bin.delete()
            val out = File(dir, "converted.dxf")
            DwgConverter(this).convert(src, out, false) { code, err ->
                when {
                    err != null -> fail(err)
                    code != 0 -> fail("This DWG could not be read (error $code). If it was saved by a very new AutoCAD, save it as DWG 2018 or DXF and try again.")
                    else -> exec.execute { parse(out, true) }
                }
            }
        }
        DwgConverter(this).convert(src, bin, true) { code, err ->
            if (err == null && code == 0 && bin.length() > 0) exec.execute { parse(bin, true) { runOnUiThread { viaText() } } }
            else viaText()
        }
    }

    /** PDF -> drawing (lines, fills, text in mm). Runs on the background thread. */
    private fun importPdf(src: File) {
        try {
            runOnUiThread { status.text = "Reading PDF…" }
            val r = PdfImport.toDxf(src.readBytes())
            val out = File(src.parentFile, "from-pdf.dxf")
            out.writeText(r.dxf)
            if (r.lines + r.fills + r.texts == 0) {
                fail(if (r.images > 0) "This PDF is a picture (a scan), so there are no lines in it to turn into a drawing."
                     else "No lines or text were found in this PDF.")
                return
            }
            parse(out, false)
            runOnUiThread {
                status.text = "From PDF: ${r.pages} page${if (r.pages == 1) "" else "s"}, ${r.lines} lines, ${r.fills} filled shapes, ${r.texts} texts" +
                    (if (r.images > 0) " (${r.images} pictures left out)" else "") + ". Sizes in mm as on the paper. Save makes a DXF."
            }
        } catch (e: OutOfMemoryError) {
            fail("This PDF is too large to turn into a drawing on this phone.")
        } catch (t: Throwable) {
            fail(t.message ?: "Could not read this PDF")
        }
    }

    /** Runs on the background thread. */
    private fun parse(file: File, fromDwg: Boolean, otherWay: (() -> Unit)? = null) {
        try {
            val doc = DxfReader.read(file.readBytes())
            for (e in doc.entities) if (!doc.hidden(e)) doc.primsOf(e)
            doc.startLayout?.let { doc.layoutPrims(it) }
            val count = doc.entities.count { !doc.hidden(it) }
            runOnUiThread {
                setBusy(false)
                empty.visibility = View.GONE
                findViewById<View>(R.id.topBar).visibility = View.VISIBLE
                openCat = -1
                refreshBars()
                cad.setDocument(doc)
                toolbar.subtitle = doc.startLayout?.name
                updateTitle()
                val u = if (doc.unitName.isEmpty()) "" else " • units ${doc.unitName}"
                val lay = if (doc.layouts.isEmpty()) "" else " • ${doc.layouts.size} layout${if (doc.layouts.size == 1) "" else "s"} (⋮ → Layouts)"
                val start = doc.startLayout?.let { " • showing layout \"${it.name}\" (Model is under ⋮ → Layouts)" } ?: ""
                status.text = "$count objects${doc.info} • AutoCAD ${doc.versionLabel}$u$lay$start"
            }
        } catch (e: OutOfMemoryError) {
            fail("This drawing is too large to open on this phone.")
        } catch (t: Throwable) {
            if (otherWay != null) { otherWay(); return }
            val why = t.message ?: "Could not open the drawing"
            fail(if (fromDwg) "$why\n\n(The file is a DWG; this happened after LibreDWG converted it.)" else "$why\n\n(The file was opened as DXF.)")
        }
    }

    private fun fail(msg: String) {
        runOnUiThread {
            setBusy(false)
            status.text = msg
            MaterialAlertDialogBuilder(this)
                .setTitle("Can't open the drawing")
                .setMessage(msg)
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun save(uri: Uri) {
        val d = cad.doc ?: return
        val snapshot = ArrayList(d.entities)
        setBusy(true)
        status.text = "Saving…"
        exec.execute {
            try {
                val os = try { contentResolver.openOutputStream(uri, "wt") } catch (ignored: Exception) { contentResolver.openOutputStream(uri, "w") }
                    ?: throw IllegalStateException("Can't write to that location")
                os.use { o -> DxfWriter.write(d, snapshot) { chunk -> o.write(chunk) } }
                runOnUiThread {
                    setBusy(false)
                    d.modified = false
                    updateTitle()
                    status.text = "Saved as DXF (AutoCAD ${d.versionLabel})"
                }
            } catch (t: Throwable) {
                runOnUiThread { setBusy(false); status.text = "Save failed: ${t.message}" }
            }
        }
    }

    private fun shareFile(f: File, mime: String) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Share drawing"))
    }

    private fun shareDir(): File = File(cacheDir, "share").apply { mkdirs() }

    private fun shareImage() {
        if (cad.doc == null) { toastNoDoc(); return }
        val bmp = cad.exportBitmap()
        val f = File(shareDir(), baseName() + ".png")
        exec.execute {
            FileOutputStream(f).use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
            runOnUiThread { shareFile(f, "image/png") }
        }
    }

    private val paperSizes = listOf("A4" to Pair(595, 842), "A3" to Pair(842, 1191), "A2" to Pair(1191, 1684),
        "A1" to Pair(1684, 2384), "Letter" to Pair(612, 792))
    private var pdfPaper = 0
    private var pdfOrient = 0 // 0 = auto, 1 = portrait, 2 = landscape
    private var pdfMono = false
    private var pdfWhole = true
    private var pdfPick = false
    private var pdfQuality = 0

    /** PDF settings like DWG FastView: paper size, orientation, colour, and what to print. */
    private fun sharePdf() {
        if (cad.doc == null) { toastNoDoc(); return }
        val dpx = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22 * dpx).toInt(), (8 * dpx).toInt(), (22 * dpx).toInt(), 0)
        }
        fun spinner(label: String, items: List<String>, sel: Int, set: (Int) -> Unit) {
            box.addView(TextView(this).apply { text = label; textSize = 13f; setPadding(0, (10 * dpx).toInt(), 0, 0) })
            val sp = android.widget.Spinner(this)
            sp.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
            sp.setSelection(sel)
            sp.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) = set(pos)
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
            box.addView(sp)
        }
        spinner("Paper size", paperSizes.map { it.first }, pdfPaper) { pdfPaper = it }
        spinner("Orientation", listOf("Automatic", "Portrait", "Landscape"), pdfOrient) { pdfOrient = it }
        spinner("Colour", listOf("Colour", "Black and white"), if (pdfMono) 1 else 0) { pdfMono = it == 1 }
        spinner("Print", listOf("Whole drawing / sheet", "What is on screen", "Choose an area (tap two corners)"),
            if (pdfPick) 2 else if (pdfWhole) 0 else 1) { pdfWhole = it == 0; pdfPick = it == 2 }
        spinner("Quality", listOf("High: sharp text (300 dpi, a few MB)", "Small file (200 dpi, compressed)", "Vector lines (zoomable, can be large)"), pdfQuality) { pdfQuality = it }
        MaterialAlertDialogBuilder(this)
            .setTitle("Export PDF")
            .setView(box)
            .setPositiveButton(if (pdfPick) "Choose area" else "Share") { _, _ ->
                fun export(area: Boolean) {
                    val f = File(shareDir(), baseName() + ".pdf")
                    cad.core.usePdfArea = area
                    try {
                        FileOutputStream(f).use {
                            cad.exportPdf(it, paperSizes[pdfPaper].second, when (pdfOrient) { 1 -> false; 2 -> true; else -> null }, pdfMono, pdfWhole && !area, pdfQuality)
                        }
                    } finally { cad.core.usePdfArea = false; cad.core.hidePdfArea() }
                    status.text = "PDF ready: ${f.length() / 1024} KB"
                    shareFile(f, "application/pdf")
                }
                if (pdfPick) cad.core.pickPdfArea { cad.post { export(true) } } else export(false)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** An empty drawing in mm to draw on from scratch (asks first when there are unsaved changes). */
    private fun newDrawing() {
        fun start() {
            fileName = "New drawing"
            empty.visibility = View.GONE
            findViewById<View>(R.id.topBar).visibility = View.VISIBLE
            cad.setDocument(DxfReader.blank())
            cad.core.selectTool(CadCore.LINE)
            openCat = -1
            refreshBars()
            toolbar.subtitle = null
            updateTitle()
            status.text = "New drawing (mm). Line is ready: tap two points, or use By value for an exact length. Save makes a DXF."
        }
        if (cad.doc?.modified == true) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Start a new drawing?")
                .setMessage("Your changes to this drawing are not saved.")
                .setPositiveButton("New drawing") { _, _ -> start() }
                .setNeutralButton("Save first") { _, _ -> saveCurrent() }
                .setNegativeButton("Cancel", null)
                .show()
        } else start()
    }

    /** Quit the drawing: back to the start screen (asks first when there are unsaved changes). */
    private fun closeDrawing() {
        if (cad.doc == null) return
        fun doClose() {
            cad.core.closeDocument()
            openCat = -1
            refreshBars()
            findViewById<View>(R.id.empty).visibility = View.VISIBLE
            findViewById<View>(R.id.topBar).visibility = View.GONE
            toolbar.subtitle = null
            updateTitle()
            status.text = "Open a DWG or DXF drawing"
            showRecent()
        }
        if (cad.core.modified) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Close drawing?")
                .setMessage("Your changes are not saved.")
                .setPositiveButton("Close without saving") { _, _ -> doClose() }
                .setNeutralButton("Save first") { _, _ -> saveCurrent() }
                .setNegativeButton("Cancel", null)
                .show()
        } else doClose()
    }

    private fun newLayer() {
        askText("New layer name") { name ->
            if (name.isBlank()) return@askText
            pickColor("Colour of layer \"${name.trim()}\"") { aci -> cad.core.addLayer(name, if (aci == 256) 7 else aci) }
        }
    }

    private fun pickColor(title: String, cb: (Int) -> Unit) {
        val list = CadCore.COLORS
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setItems(list.map { it.first }.toTypedArray()) { _, w -> cb(list[w].second) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Measurement results so far, with copy (DWG FastView keeps a record of results too). */
    private fun showRecords() {
        val list = cad.core.recordList()
        if (list.isEmpty()) { status.text = "No measurements yet"; return }
        val text = list.withIndex().joinToString("\n") { "${it.index + 1}. ${it.value}" }
        MaterialAlertDialogBuilder(this)
            .setTitle("Measurements (${list.size})")
            .setMessage(text)
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Measurements", text))
                status.text = "Measurements copied"
            }
            .setNeutralButton("Clear") { _, _ -> cad.core.clearRecords(); cad.core.clearMarks() }
            .setNegativeButton("Close", null)
            .show()
    }

    /** Measurement units and decimals; for drawings saved without a unit, the unit to assume. */
    private fun showUnits() {
        val core = cad.core
        val units = listOf("") + CadCore.UNIT_MM.keys
        val names = units.map { if (it.isEmpty()) "Drawing's own" else it }
        val dpx = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22 * dpx).toInt(), (8 * dpx).toInt(), (22 * dpx).toInt(), 0)
        }
        var show = units.indexOf(core.showUnit).coerceAtLeast(0)
        var assume = units.indexOf(core.assumeUnit).coerceAtLeast(0)
        var dec = core.decimals
        fun spinner(label: String, items: List<String>, sel: Int, set: (Int) -> Unit) {
            box.addView(TextView(this).apply { text = label; textSize = 13f; setPadding(0, (10 * dpx).toInt(), 0, 0) })
            val sp = android.widget.Spinner(this)
            sp.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
            sp.setSelection(sel)
            sp.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) = set(pos)
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
            box.addView(sp)
        }
        val saved = cad.doc?.unitName?.ifEmpty { null }
        spinner("Show measurements in", names, show) { show = it }
        if (saved == null) spinner("This drawing has no unit saved. Treat it as", listOf("No unit") + CadCore.UNIT_MM.keys, assume) { assume = it }
        else box.addView(TextView(this).apply { text = "Drawing unit: $saved"; textSize = 13f; setPadding(0, (10 * dpx).toInt(), 0, 0) })
        spinner("Decimal places", (0..6).map { it.toString() }, dec) { dec = it }
        MaterialAlertDialogBuilder(this)
            .setTitle("Measurement units")
            .setView(box)
            .setPositiveButton("OK") { _, _ ->
                core.assumeUnit = units[assume]
                core.decimals = dec
                core.showUnit = units[show]
                getPreferences(MODE_PRIVATE).edit().putString("showUnit", core.showUnit).putInt("decimals", dec).apply()
                status.text = "Measurements in ${core.showUnit.ifEmpty { core.drawingUnit().ifEmpty { "drawing units" } }}, $dec decimals"
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLayers() {
        val d = cad.doc ?: run { toastNoDoc(); return }
        val list = d.layers.values.sortedBy { it.name.lowercase() }
        val names = list.map { it.name }.toTypedArray()
        val checked = list.map { it.visible }.toBooleanArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Layers (${list.size})")
            .setMultiChoiceItems(names, checked) { _, which, isChecked -> list[which].visible = isChecked }
            .setPositiveButton("Done", null)
            .setNeutralButton("All on") { _, _ -> list.forEach { it.visible = true } }
            .setOnDismissListener { d.applyLayerChanges(); cad.rebuild() }
            .show()
    }

    private fun askText(title: String, cb: (String) -> Unit) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val numeric = title.startsWith("Rotate") || title.startsWith("Scale") || title.startsWith("Offset")
        val input = EditText(this).apply {
            hint = if (numeric) "Number" else "Type here"
            if (numeric) inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
        }
        val box = FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(when { title.startsWith("Find") -> "Find"; numeric || title.startsWith("Arrow") -> "OK"; else -> "Add" }) { _, _ -> cb(input.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAbout() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Open Cad Viewer 1.2")
            .setMessage(
                "View, measure, mark up and edit DWG and DXF drawings.\n\n" +
                    "Made by Juraij Labs\n\n" +
                    "DWG reading by GNU LibreDWG.\n" +
                    "This app is free software under the GNU GPL version 3 or later."
            )
            .setPositiveButton("OK", null)
            .show()
    }

    // ------------------------------------------------------------ welcome screen

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var welcomeGone = false

    /** Shown each time the app opens, then moves on by itself (tap to skip). */
    private fun showWelcome() {
        val w = findViewById<View>(R.id.welcome)
        val app = findViewById<View>(R.id.welcomeApp)
        val brand = findViewById<View>(R.id.welcomeBrand)
        val img = findViewById<ImageView>(R.id.brandAnim)
        val name = findViewById<View>(R.id.brandName)
        w.visibility = View.VISIBLE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(resources, R.raw.juraij_labs_logo))
                img.setImageDrawable(d)
                (d as? AnimatedImageDrawable)?.let { it.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE; it.start() }
            } catch (e: Exception) {
                img.setImageResource(R.drawable.brand_logo); name.visibility = View.GONE
            }
        } else {
            // Android 8: no animated WebP, so show the still logo (it has the name built in).
            img.setImageResource(R.drawable.brand_logo); name.visibility = View.GONE
        }
        app.alpha = 0f; app.scaleX = 0.6f; app.scaleY = 0.6f
        app.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(900)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.4f)).start()
        brand.alpha = 0f; brand.translationY = 40f
        brand.animate().alpha(1f).translationY(0f).setStartDelay(500).setDuration(800).start()
        w.setOnClickListener { hideWelcome() }
        main.postDelayed({ hideWelcome() }, 3000)
    }

    private fun hideWelcome() {
        if (welcomeGone) return
        welcomeGone = true
        val w = findViewById<View>(R.id.welcome)
        w.animate().alpha(0f).setDuration(380).withEndAction {
            w.visibility = View.GONE
            (findViewById<ImageView>(R.id.brandAnim).drawable as? AnimatedImageDrawable)?.stop()
            findViewById<ImageView>(R.id.brandAnim).setImageDrawable(null)
        }.start()
    }

    // ------------------------------------------------------------ recent drawings

    private class Recent(val uri: String, val name: String, val time: Long)

    private fun loadRecent(): List<Recent> {
        val raw = getSharedPreferences("app", Context.MODE_PRIVATE).getString("recent", "") ?: ""
        return raw.split('\n').mapNotNull { line ->
            val f = line.split('\t')
            if (f.size == 3) Recent(f[0], f[1], f[2].toLongOrNull() ?: 0L) else null
        }
    }

    private fun saveRecent(list: List<Recent>) {
        val raw = list.joinToString("\n") { "${it.uri}\t${it.name.replace('\t', ' ').replace('\n', ' ')}\t${it.time}" }
        getSharedPreferences("app", Context.MODE_PRIVATE).edit().putString("recent", raw).apply()
    }

    /** Only files picked with Open (or shared with a lasting permission) can be reopened later. */
    private fun rememberRecent(uri: Uri, name: String) {
        val ok = try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        } catch (e: Exception) {
            uri.scheme == "file"
        }
        if (!ok) return
        val s = uri.toString()
        val list = listOf(Recent(s, name, System.currentTimeMillis())) + loadRecent().filter { it.uri != s }
        saveRecent(list.take(10))
        showRecent()
    }

    private fun forgetRecent(uri: String) {
        saveRecent(loadRecent().filter { it.uri != uri })
        showRecent()
    }

    private fun openRecent(r: Recent) {
        val uri = Uri.parse(r.uri)
        val readable = try { contentResolver.openInputStream(uri)?.close(); true } catch (e: Exception) { false }
        if (!readable) {
            forgetRecent(r.uri)
            status.text = "\"${r.name}\" is no longer available. It may have been moved or deleted."
            return
        }
        load(uri)
    }

    private fun showRecent() {
        val box = findViewById<View>(R.id.recentBox)
        val listView = findViewById<LinearLayout>(R.id.recentList)
        val list = loadRecent()
        listView.removeAllViews()
        box.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        val tv = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        val pad = (12 * resources.displayMetrics.density).toInt()
        val fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        for (r in list) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
                setBackgroundResource(tv.resourceId)
                isClickable = true
                setOnClickListener { openRecent(r) }
                setOnLongClickListener {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle(r.name)
                        .setItems(arrayOf("Remove from recent")) { _, _ -> forgetRecent(r.uri) }
                        .show()
                    true
                }
            }
            row.addView(TextView(this).apply {
                text = r.name; setTextColor(0xFFFFFFFF.toInt()); textSize = 16f; maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            })
            row.addView(TextView(this).apply {
                text = fmt.format(Date(r.time)); setTextColor(0xFF90A4AE.toInt()); textSize = 12f
            })
            listView.addView(row)
        }
    }

    private fun showRecentDialog() {
        val list = loadRecent()
        if (list.isEmpty()) { status.text = "No recent drawings yet"; return }
        MaterialAlertDialogBuilder(this)
            .setTitle("Recent drawings")
            .setItems(list.map { it.name }.toTypedArray()) { _, which -> openRecent(list[which]) }
            .setNegativeButton("Close", null)
            .show()
    }
    // ------------------------------------------------------------ layouts & find

    private fun showLayouts() {
        val d = cad.doc ?: run { toastNoDoc(); return }
        if (d.layouts.isEmpty()) { status.text = "This drawing has no layouts, only model space"; return }
        val names = (listOf("Model") + d.layouts.map { it.name }).toTypedArray()
        val cur = cad.layout?.let { d.layouts.indexOf(it) + 1 } ?: 0
        MaterialAlertDialogBuilder(this)
            .setTitle("Layouts")
            .setSingleChoiceItems(names, cur) { dlg, which ->
                dlg.dismiss()
                setBusy(true)
                val target = if (which == 0) null else d.layouts[which - 1]
                // Building a big layout can take a moment; keep the screen responsive.
                exec.execute {
                    target?.let { d.layoutPrims(it) }
                    runOnUiThread {
                        setBusy(false)
                        cad.showLayout(target)
                        toolbar.subtitle = target?.name
                    }
                }
            }
            .show()
    }

    private fun findText() {
        if (cad.doc == null) { toastNoDoc(); return }
        askText("Find text") { q ->
            val query = q.trim()
            if (query.isEmpty()) return@askText
            val found = cad.findText(query)
            when (found.size) {
                0 -> { status.text = "No text found for \"$query\"" }
                1 -> cad.showFound(found[0])
                else -> MaterialAlertDialogBuilder(this)
                    .setTitle("${found.size}${if (found.size >= 200) "+" else ""} matches")
                    .setItems(found.map { it.label }.toTypedArray()) { _, w ->
                        cad.showFound(found[w])
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }
    }
}
