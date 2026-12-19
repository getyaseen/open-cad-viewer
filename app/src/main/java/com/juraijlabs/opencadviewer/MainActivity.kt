package com.juraijlabs.opencadviewer

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.EditText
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
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.io.FileOutputStream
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

        cad.onStatus = { status.text = it }
        cad.onAskText = { title, cb -> askText(title, cb) }
        cad.onEdited = { updateTitle() }
        findViewById<View>(R.id.openBtn).setOnClickListener { pickFile() }
        buildTools(findViewById(R.id.tools))
        status.text = "Open a DWG or DXF drawing to start"

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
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
        if (i?.action == Intent.ACTION_VIEW) i.data?.let { load(it) }
    }

    private fun pickFile() = openDoc.launch(arrayOf("*/*"))

    private fun buildTools(row: LinearLayout) {
        val group = MaterialButtonToggleGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }
        val tools = listOf(
            "Pan" to CadView.Tool.PAN, "Select" to CadView.Tool.SELECT,
            "Distance" to CadView.Tool.DIST, "Area" to CadView.Tool.AREA, "X,Y" to CadView.Tool.COORD,
            "Pen" to CadView.Tool.PEN, "Note" to CadView.Tool.NOTE,
            "Line" to CadView.Tool.LINE, "Circle" to CadView.Tool.CIRCLE, "Text" to CadView.Tool.TEXT,
            "Move" to CadView.Tool.MOVE, "Copy" to CadView.Tool.COPY
        )
        val ids = HashMap<Int, CadView.Tool>()
        var firstId = 0
        for ((label, t) in tools) {
            val b = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
            b.id = View.generateViewId()
            b.text = label
            b.isAllCaps = false
            ids[b.id] = t
            if (firstId == 0) firstId = b.id
            group.addView(b)
        }
        group.addOnButtonCheckedListener { _, id, checked ->
            if (checked) ids[id]?.let { cad.tool = it }
        }
        group.check(firstId)
        row.addView(group)

        val actions = listOf<Pair<String, () -> Unit>>(
            "Delete" to { cad.deleteSelection() },
            "Undo" to { cad.undo() },
            "Fit" to { cad.fit() }
        )
        for ((label, action) in actions) {
            val b = MaterialButton(this)
            b.text = label
            b.isAllCaps = false
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.marginStart = (8 * resources.displayMetrics.density).toInt()
            b.layoutParams = lp
            b.setOnClickListener { action() }
            row.addView(b)
        }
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
                if (isDwg) runOnUiThread { convertDwg(src, File(dir, "converted.dxf")) } else parse(src, false)
            } catch (t: Throwable) {
                fail(t.message ?: "Could not open the file")
            }
        }
    }

    private fun convertDwg(src: File, out: File) {
        status.text = "Reading DWG…"
        DwgConverter(this).convert(src, out) { code, err ->
            when {
                err != null -> fail(err)
                code != 0 -> fail("This DWG could not be read (error $code). If it was saved by a very new AutoCAD, save it as DWG 2018 or DXF and try again.")
                else -> exec.execute { parse(out, true) }
            }
        }
    }

    /** Runs on the background thread. */
    private fun parse(file: File, fromDwg: Boolean) {
        try {
            val doc = DxfReader.read(file)
            for (e in doc.entities) if (!doc.hidden(e)) doc.primsOf(e)
            val count = doc.entities.count { !doc.hidden(it) }
            runOnUiThread {
                setBusy(false)
                empty.visibility = View.GONE
                cad.setDocument(doc)
                updateTitle()
                val u = if (doc.unitName.isEmpty()) "" else " • units ${doc.unitName}"
                status.text = "$count objects${doc.info} • AutoCAD ${doc.versionLabel}$u"
            }
        } catch (e: OutOfMemoryError) {
            fail("This drawing is too large to open on this phone.")
        } catch (t: Throwable) {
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
                os.use { DxfWriter.write(d, snapshot, it) }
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

    private fun sharePdf() {
        if (cad.doc == null) { toastNoDoc(); return }
        val f = File(shareDir(), baseName() + ".pdf")
        FileOutputStream(f).use { cad.exportPdf(it) }
        shareFile(f, "application/pdf")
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
            .setOnDismissListener { cad.rebuild() }
            .show()
    }

    private fun askText(title: String, cb: (String) -> Unit) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply { hint = "Type here" }
        val box = FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("Add") { _, _ -> cb(input.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAbout() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Open Cad Viewer 1.0")
            .setMessage(
                "View, measure, mark up and edit DWG and DXF drawings.\n\n" +
                    "Designed by MUHAMMED JURAIJ\nJuraij Labs\n\n" +
                    "DWG reading by GNU LibreDWG.\n" +
                    "This app is free software under the GNU GPL version 3 or later."
            )
            .setPositiveButton("OK", null)
            .show()
    }
}
