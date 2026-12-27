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
    private lateinit var joiner: JoinView
    private lateinit var editPanel: View
    private lateinit var joinPanel: View
    private lateinit var btnOpen: Button
    private lateinit var btnCancel: Button
    private lateinit var btnJoinVertical: Button
    private lateinit var btnJoinHorizontal: Button
    private lateinit var btnJoinImages: List<Button>
    private lateinit var txtInfo: TextView
    private lateinit var txtSize: TextView
    private lateinit var txtEmpty: TextView
    private lateinit var btnUndo: Button
    private lateinit var btnSave: Button
    private lateinit var btnShare: Button
    private lateinit var btnApply: Button
    private lateinit var btnReset: Button
    private lateinit var modeButtons: Map<EditorView.Mode, Button>

    /**
     * What Undo goes back to. [join] is set when the edit was a join, so undoing it reopens the
     * join screen as it was; [image] is null if nothing was open in the editor before that.
     */
    private class Snapshot(val image: Bitmap?, val name: String, val isJpeg: Boolean, val join: JoinState?) {
        val bytes = (listOf(image) + join?.images.orEmpty().map { it?.bitmap })
            .sumOf { it?.allocationByteCount?.toLong() ?: 0L }
    }

    private val undoStack = ArrayDeque<Snapshot>()
    /** True while the join screen is shown in place of the editor. */
    private var joining = false
    /** True while two images are being combined in the background. */
    private var combining = false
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
        joiner = findViewById(R.id.joiner)
        editPanel = findViewById(R.id.editPanel)
        joinPanel = findViewById(R.id.joinPanel)
        btnOpen = findViewById(R.id.btnOpen)
        btnCancel = findViewById(R.id.btnCancel)
        btnJoinVertical = findViewById(R.id.btnJoinVertical)
        btnJoinHorizontal = findViewById(R.id.btnJoinHorizontal)
        btnJoinImages = listOf(findViewById(R.id.btnJoinImage1), findViewById(R.id.btnJoinImage2))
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

        btnOpen.setOnClickListener { pickImage(REQ_PICK) }
        btnUndo.setOnClickListener { undo() }
        btnSave.setOnClickListener { save(thenShare = false) }
        btnShare.setOnClickListener { save(thenShare = true) }
        btnApply.setOnClickListener { if (joining) combine() else apply() }
        btnReset.setOnClickListener { if (joining) joiner.resetPlacement() else editor.resetSelection() }
        modeButtons.forEach { (mode, b) -> b.setOnClickListener { setMode(mode) } }
        findViewById<Button>(R.id.btnModeJoin).setOnClickListener { startJoin() }
        btnCancel.setOnClickListener { endJoin() }
        btnJoinVertical.setOnClickListener { joiner.vertical = true }
        btnJoinHorizontal.setOnClickListener { joiner.vertical = false }
        btnJoinImages.forEachIndexed { i, b -> b.setOnClickListener { pickImage(REQ_JOIN + i) } }
        editor.onSelectionChanged = { refreshUi() }
        joiner.onChanged = { refreshUi() }

        setMode(EditorView.Mode.TRIM)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (joining) {
            if (!combining) endJoin()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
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

    private fun pickImage(request: Int) {
        val intent = if (Build.VERSION.SDK_INT >= 33) {
            Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
        } else {
            Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, request)
        } catch (e: Exception) {
            @Suppress("DEPRECATION")
            startActivityForResult(
                Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"),
                request
            )
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        when (requestCode) {
            REQ_PICK -> load(uri)
            REQ_JOIN, REQ_JOIN + 1 -> {
                // The app may have been restarted while the picker was open.
                if (!joining) startJoin()
                loadForJoin(uri, requestCode - REQ_JOIN)
            }
        }
    }

    /** Open an image in the editor, replacing whatever was there. */
    private fun load(uri: Uri) = decode(uri) { img ->
        joining = false
        joiner.clear()
        sourceName = img.name
        sourceIsJpeg = img.isJpeg
        undoStack.clear()
        savedUri = null
        editor.setImage(img.bitmap)
        editor.showSelection = true
        refreshUi()
    }

    /** Use an image as image 1 (index 0) or image 2 (index 1) of a join. */
    private fun loadForJoin(uri: Uri, index: Int) = decode(uri) { img ->
        if (joining) joiner.setImage(index, img)
    }

    /** Decode in the background, then call [onLoaded] on the main thread. */
    private fun decode(uri: Uri, onLoaded: (JoinImage) -> Unit) {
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
                // The photo picker reports bare media ids ("1000036113") as names; don't reuse those.
                val baseName = name?.substringBeforeLast('.')
                    ?.takeIf { it.isNotBlank() && !it.all(Char::isDigit) } ?: "image"
                val isJpeg = mime.contains("jpeg") || mime.contains("jpg") ||
                    (name?.lowercase()?.let { it.endsWith(".jpg") || it.endsWith(".jpeg") } == true)
                main.post { onLoaded(JoinImage(bmp, baseName, isJpeg)) }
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
            tint(
                b, editor.showSelection && m == editor.mode,
                if (m == EditorView.Mode.TRIM) Color.rgb(0x02, 0x77, 0xBD) else Color.rgb(0xC6, 0x28, 0x28)
            )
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
        pushUndo(Snapshot(img, sourceName, sourceIsJpeg, join = null))
        savedUri = null
        editor.setImage(result, keepView = true, shiftX = shiftX, shiftY = shiftY)
        // Show the result clean; another edit starts only when a mode is chosen.
        editor.showSelection = false
        refreshUi()
    }

    private fun pushUndo(entry: Snapshot) {
        undoStack.addLast(entry)
        // Keep undo history within about a third of the heap.
        val budget = Runtime.getRuntime().maxMemory() / 3
        while (undoStack.size > 1 && undoStack.sumOf { it.bytes } > budget) {
            undoStack.removeFirst()
        }
    }

    private fun undo() {
        val prev = undoStack.removeLastOrNull() ?: return
        savedUri = null
        sourceName = prev.name
        sourceIsJpeg = prev.isJpeg
        if (prev.image != null) editor.setImage(prev.image, keepView = prev.join == null)
        else editor.clearImage()
        editor.showSelection = false
        if (prev.join != null) {
            joining = true
            joiner.restore(prev.join)
        }
        refreshUi()
    }

    // ------------------------------------------------------------------ joining two images

    /** Show the join screen. An image already open in the editor becomes image 1. */
    private fun startJoin() {
        joining = true
        joiner.clear()
        editor.image?.let { joiner.setImage(0, JoinImage(it, sourceName, sourceIsJpeg)) }
        refreshUi()
    }

    /** Leave the join screen; the editor is as it was before. */
    private fun endJoin() {
        joining = false
        joiner.clear()
        refreshUi()
    }

    private fun combine() {
        val plan = joiner.plan() ?: return
        val state = joiner.state()
        val images = state.images.filterNotNull()
        combining = true
        refreshUi()
        io.execute {
            val result = try {
                ImageOps.join(images.map { it.bitmap }, plan)
            } catch (e: Throwable) {
                main.post {
                    combining = false
                    toast(
                        if (e is OutOfMemoryError) "Not enough memory to combine these — try making them smaller"
                        else "Couldn't combine: ${e.message ?: e.javaClass.simpleName}"
                    )
                    refreshUi()
                }
                return@execute
            }
            main.post {
                combining = false
                pushUndo(Snapshot(editor.image, sourceName, sourceIsJpeg, state))
                savedUri = null
                sourceName = images[0].name
                // JPEG only if both were: a PNG may have transparency or sharp text to preserve.
                sourceIsJpeg = images.all { it.isJpeg }
                editor.setImage(result)
                editor.showSelection = false
                endJoin()
            }
        }
    }

    private fun refreshUi() {
        val img = editor.image
        val has = img != null
        editor.visibility = if (joining) View.GONE else View.VISIBLE
        joiner.visibility = if (joining) View.VISIBLE else View.GONE
        joiner.isEnabled = !combining
        editPanel.visibility = editor.visibility
        joinPanel.visibility = joiner.visibility
        btnCancel.visibility = joiner.visibility
        btnApply.setText(if (joining) R.string.combine else R.string.apply)

        enable(btnOpen, !joining)
        enable(btnUndo, !joining && undoStack.isNotEmpty())
        enable(btnSave, !joining && has)
        enable(btnShare, !joining && has)
        if (joining) {
            refreshJoinUi()
            return
        }
        txtEmpty.setText(R.string.empty_hint)
        txtEmpty.visibility = if (has) View.GONE else View.VISIBLE
        txtSize.text = if (img != null) "${img.width} × ${img.height}" else ""
        txtInfo.text = editor.describe()
        enable(btnReset, has && editor.showSelection)
        refreshModeButtons()
        enable(btnApply, when (editor.mode) {
            EditorView.Mode.TRIM -> editor.trimRect() != null
            else -> editor.cutRange() != null
        })
    }

    private fun refreshJoinUi() {
        txtEmpty.setText(R.string.join_hint)
        txtEmpty.visibility = if (joiner.isEmpty) View.VISIBLE else View.GONE
        txtSize.text = ""
        txtInfo.text = if (combining) "Combining…" else joiner.describe()
        for ((b, on) in listOf(btnJoinVertical to joiner.vertical, btnJoinHorizontal to !joiner.vertical)) {
            tint(b, on, Color.rgb(0x7B, 0x1F, 0xA2))
            enable(b, !combining)
        }
        btnJoinImages.forEachIndexed { i, b ->
            b.text = getString(if (joiner.image(i) == null) R.string.choose_image else R.string.change_image, i + 1)
            enable(b, !combining)
        }
        enable(btnCancel, !combining)
        enable(btnReset, !combining && joiner.isReady)
        enable(btnApply, !combining && joiner.isReady)
    }

    private fun enable(b: Button, on: Boolean) {
        b.isEnabled = on
        b.alpha = if (on) 1f else 0.4f
    }

    private fun tint(b: Button, on: Boolean, color: Int) {
        b.backgroundTintList = ColorStateList.valueOf(if (on) color else Color.rgb(0x33, 0x33, 0x33))
        b.setTextColor(if (on) Color.WHITE else Color.rgb(0xBB, 0xBB, 0xBB))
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
        private const val REQ_JOIN = 10 // + image index
    }
}
