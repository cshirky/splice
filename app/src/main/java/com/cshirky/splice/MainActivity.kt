package com.cshirky.splice

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var editor: EditorView
    private lateinit var txtInfo: TextView
    private lateinit var txtSize: TextView
    private lateinit var txtEmpty: TextView
    private lateinit var btnUndo: Button
    private lateinit var btnSave: Button
    private lateinit var btnShare: Button
    private lateinit var btnApply: Button
    private lateinit var btnReset: Button
    private lateinit var modeButtons: Map<EditorView.Mode, Button>

    private val undoStack = ArrayDeque<Bitmap>()
    private var sourceName = "image"
    private var sourceIsJpeg = false
    /** Saved copy of the current image, so Share doesn't save the same picture twice. */
    private var savedUri: Uri? = null

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // targetSdk 35 draws edge-to-edge; keep our bars clear of the system bars.
        val root = findViewById<View>(R.id.root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }

        editor = findViewById(R.id.editor)
        txtInfo = findViewById(R.id.txtInfo)
        txtSize = findViewById(R.id.txtSize)
        txtEmpty = findViewById(R.id.txtEmpty)
        btnUndo = findViewById(R.id.btnUndo)
        btnSave = findViewById(R.id.btnSave)
        btnShare = findViewById(R.id.btnShare)
        btnApply = findViewById(R.id.btnApply)
        btnReset = findViewById(R.id.btnReset)
        modeButtons = mapOf(
            EditorView.Mode.TRIM to findViewById(R.id.btnModeTrim),
            EditorView.Mode.CUT_ROWS to findViewById(R.id.btnModeRows),
            EditorView.Mode.CUT_COLS to findViewById(R.id.btnModeCols),
        )

        findViewById<Button>(R.id.btnOpen).setOnClickListener { pickImage() }
        btnUndo.setOnClickListener { undo() }
        btnSave.setOnClickListener { save(thenShare = false) }
        btnShare.setOnClickListener { save(thenShare = true) }
        btnApply.setOnClickListener { apply() }
        btnReset.setOnClickListener { editor.resetSelection() }
        modeButtons.forEach { (mode, b) -> b.setOnClickListener { setMode(mode) } }
        editor.onSelectionChanged = { refreshUi() }

        setMode(EditorView.Mode.TRIM)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ loading

    private fun handleIntent(intent: Intent?) {
        val uri: Uri? = when (intent?.action) {
            Intent.ACTION_SEND ->
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            Intent.ACTION_VIEW, Intent.ACTION_EDIT -> intent.data
            else -> null
        }
        if (uri != null) load(uri)
    }

    private fun pickImage() {
        val intent = if (Build.VERSION.SDK_INT >= 33) {
            Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
        } else {
            Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK)
        } catch (e: Exception) {
            @Suppress("DEPRECATION")
            startActivityForResult(
                Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"),
                REQ_PICK
            )
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK && resultCode == RESULT_OK) data?.data?.let { load(it) }
    }

    private fun load(uri: Uri) {
        txtInfo.text = "Loading…"
        io.execute {
            try {
                val name = queryName(uri)
                val mime = contentResolver.getType(uri) ?: ""
                val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { dec, info, _ ->
                    // Software bitmap so we can read pixels and draw it into new bitmaps.
                    dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    dec.isMutableRequired = false
                    // Guard against absurdly large images (e.g. > ~80 megapixels).
                    val px = info.size.width.toLong() * info.size.height
                    if (px > 80_000_000L) dec.setTargetSampleSize(2)
                }.let { if (it.config != Bitmap.Config.ARGB_8888) it.copy(Bitmap.Config.ARGB_8888, false) else it }
                main.post {
                    // The photo picker reports bare media ids ("1000036113") as names; don't reuse those.
                    sourceName = name?.substringBeforeLast('.')
                        ?.takeIf { it.isNotBlank() && !it.all(Char::isDigit) } ?: "image"
                    sourceIsJpeg = mime.contains("jpeg") || mime.contains("jpg") ||
                        (name?.lowercase()?.let { it.endsWith(".jpg") || it.endsWith(".jpeg") } == true)
                    undoStack.clear()
                    savedUri = null
                    editor.setImage(bmp)
                    editor.showSelection = true
                    refreshUi()
                }
            } catch (e: Throwable) {
                main.post {
                    toast("Couldn't open image: ${e.message ?: e.javaClass.simpleName}")
                    refreshUi()
                }
            }
        }
    }

    private fun queryName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (e: Exception) {
        null
    }

    // ------------------------------------------------------------------ editing

    private fun setMode(mode: EditorView.Mode) {
        editor.mode = mode
        refreshUi()
    }

    /** Highlight the active mode's button; none while the overlay is hidden. */
    private fun refreshModeButtons() {
        modeButtons.forEach { (m, b) ->
            val on = editor.showSelection && m == editor.mode
            val tint = when {
                !on -> Color.rgb(0x33, 0x33, 0x33)
                m == EditorView.Mode.TRIM -> Color.rgb(0x02, 0x77, 0xBD)
                else -> Color.rgb(0xC6, 0x28, 0x28)
            }
            b.backgroundTintList = ColorStateList.valueOf(tint)
            b.setTextColor(if (on) Color.WHITE else Color.rgb(0xBB, 0xBB, 0xBB))
        }
    }

    private fun apply() {
        val img = editor.image ?: return
        val result: Bitmap
        var shiftX = 0
        var shiftY = 0
        try {
            when (editor.mode) {
                EditorView.Mode.TRIM -> {
                    val r = editor.trimRect() ?: return
                    result = ImageOps.crop(img, r)
                    shiftX = r.left; shiftY = r.top
                }
                EditorView.Mode.CUT_ROWS -> {
                    val r = editor.cutRange() ?: return
                    result = ImageOps.removeRows(img, r.first, r.last + 1)
                }
                EditorView.Mode.CUT_COLS -> {
                    val r = editor.cutRange() ?: return
                    result = ImageOps.removeCols(img, r.first, r.last + 1)
                }
            }
        } catch (e: OutOfMemoryError) {
            undoStack.clear()
            toast("Not enough memory for that edit — undo history cleared, try again")
            refreshUi()
            return
        }
        pushUndo(img)
        savedUri = null
        editor.setImage(result, keepView = true, shiftX = shiftX, shiftY = shiftY)
        // Show the result clean; another edit starts only when a mode is chosen.
        editor.showSelection = false
        refreshUi()
    }

    private fun pushUndo(bmp: Bitmap) {
        undoStack.addLast(bmp)
        // Keep undo history within about a third of the heap.
        val budget = Runtime.getRuntime().maxMemory() / 3
        while (undoStack.size > 1 && undoStack.sumOf { it.allocationByteCount.toLong() } > budget) {
            undoStack.removeFirst()
        }
    }

    private fun undo() {
        val prev = undoStack.removeLastOrNull() ?: return
        savedUri = null
        editor.setImage(prev, keepView = true)
        editor.showSelection = false
        refreshUi()
    }

    private fun refreshUi() {
        val img = editor.image
        val has = img != null
        txtEmpty.visibility = if (has) View.GONE else View.VISIBLE
        txtSize.text = if (img != null) "${img.width} × ${img.height}" else ""
        txtInfo.text = editor.describe()
        btnUndo.isEnabled = undoStack.isNotEmpty()
        btnSave.isEnabled = has
        btnShare.isEnabled = has
        btnReset.isEnabled = has && editor.showSelection
        btnReset.alpha = if (btnReset.isEnabled) 1f else 0.4f
        refreshModeButtons()
        btnApply.isEnabled = when (editor.mode) {
            EditorView.Mode.TRIM -> editor.trimRect() != null
            else -> editor.cutRange() != null
        }
        btnApply.alpha = if (btnApply.isEnabled) 1f else 0.4f
        btnUndo.alpha = if (btnUndo.isEnabled) 1f else 0.4f
    }

    // ------------------------------------------------------------------ saving

    private fun save(thenShare: Boolean) {
        val img = editor.image ?: return
        savedUri?.let { if (thenShare) share(it) else toast("Already saved"); return }
        btnSave.isEnabled = false
        btnShare.isEnabled = false
        txtInfo.text = "Saving…"
        val jpeg = sourceIsJpeg
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "${sourceName}_spliced_$stamp." + if (jpeg) "jpg" else "png"
        io.execute {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, if (jpeg) "image/jpeg" else "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Splice")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            var uri: Uri? = null
            try {
                uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore refused the file")
                contentResolver.openOutputStream(uri)!!.use { out ->
                    val ok = if (jpeg) img.compress(Bitmap.CompressFormat.JPEG, 95, out)
                    else img.compress(Bitmap.CompressFormat.PNG, 100, out)
                    if (!ok) throw IllegalStateException("Encoding failed")
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                val saved = uri
                main.post {
                    if (editor.image === img) savedUri = saved
                    refreshUi()
                    if (thenShare) share(saved) else toast("Saved to Pictures/Splice/$fileName")
                }
            } catch (e: Throwable) {
                uri?.let { runCatching { contentResolver.delete(it, null, null) } }
                main.post {
                    refreshUi()
                    toast("Save failed: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun share(uri: Uri) {
        val send = Intent(Intent.ACTION_SEND)
            .setType(if (sourceIsJpeg) "image/jpeg" else "image/png")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Share image"))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_PICK = 1
    }
}
