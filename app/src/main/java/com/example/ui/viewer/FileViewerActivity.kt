package com.example.ui.viewer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.databinding.ActivityFileViewerBinding
import com.example.ui.common.SmoothFlingHelper
import com.example.ui.editor.EditorActivity
import com.example.util.ExternalAppHelper
import com.example.util.ExternalOpenResult
import com.example.util.FileCategory
import com.example.util.FormatUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Hex / Binary preview viewer for miscellaneous non-text binary files.
 * PDF, Music, Photo, and Video files are always routed to external installed apps.
 */
class FileViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFileViewerBinding

    private var filePath: String = ""
    private var displayName: String = ""
    private var mimeType: String = "*/*"
    private var category: FileCategory = FileCategory.OTHER_BINARY

    private var hexFlingHelper: SmoothFlingHelper? = null

    private val saveCopyLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { targetUri ->
        if (targetUri != null) {
            lifecycleScope.launch {
                val file = File(filePath)
                if (!file.exists()) {
                    showMessage(getString(R.string.viewer_load_error))
                    return@launch
                }
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        contentResolver.openOutputStream(targetUri)?.use { out ->
                            file.inputStream().use { input ->
                                input.copyTo(out)
                            }
                        } ?: error("Unable to open output stream")
                    }
                }
                result.onSuccess {
                    showMessage(getString(R.string.shared_saved_message, displayName))
                }.onFailure { err ->
                    showMessage(err.message ?: "Save failed")
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityFileViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyInsets()
        setupToolbar()

        resolveAndOpenIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        resolveAndOpenIntent(intent)
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.viewerRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right,
                bottom = bars.bottom
            )
            insets
        }
    }

    private fun setupToolbar() {
        binding.btnViewerBack.setOnClickListener { finish() }
        binding.btnViewerSave.setOnClickListener { saveCopyLauncher.launch(displayName.ifBlank { "file" }) }
        binding.btnViewerShare.setOnClickListener { shareViewedFile() }
        binding.btnViewerMore.setOnClickListener { anchor -> showMoreMenu(anchor) }
    }

    private fun showMoreMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, R.string.viewer_open_in_editor)
        popup.menu.add(0, 2, 1, R.string.viewer_save_to_folder)
        popup.menu.add(0, 3, 2, R.string.viewer_open_with)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    startActivity(
                        EditorActivity.createIntent(
                            context = this,
                            localPath = filePath,
                            contentUri = null,
                            isSharedCopy = true
                        )
                    )
                    true
                }
                2 -> {
                    saveCopyLauncher.launch(displayName.ifBlank { "file" })
                    true
                }
                3 -> {
                    val file = File(filePath)
                    if (file.exists()) {
                        val shareUri = ExternalAppHelper.getShareableUriForFile(this, file)
                        when (val res = ExternalAppHelper.openWithSystemChooser(
                            this,
                            shareUri,
                            mimeType,
                            getString(R.string.open_with_title)
                        )) {
                            is ExternalOpenResult.Launched -> Unit
                            is ExternalOpenResult.NoCompatibleApp -> showMessage(res.message)
                            is ExternalOpenResult.Error -> showMessage(res.message)
                        }
                    }
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun shareViewedFile() {
        val file = File(filePath)
        if (!file.exists()) {
            showMessage(getString(R.string.viewer_load_error))
            return
        }
        val uri = runCatching { ExternalAppHelper.getShareableUriForFile(this, file) }.getOrNull()
        if (uri == null) {
            showMessage(getString(R.string.viewer_load_error))
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, displayName)
            clipData = android.content.ClipData.newUri(contentResolver, displayName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(intent, getString(R.string.action_share)))
        }.onFailure {
            showMessage(it.message ?: "Unable to share file")
        }
    }

    private fun resolveAndOpenIntent(intent: Intent?) {
        val rawPath = intent?.getStringExtra(EXTRA_FILE_PATH).orEmpty()
        filePath = rawPath
        displayName = intent?.getStringExtra(EXTRA_DISPLAY_NAME).orEmpty()
            .ifBlank { File(rawPath).name }
        mimeType = ExternalAppHelper.getAccurateMimeType(
            fileName = displayName,
            fallbackMime = intent?.getStringExtra(EXTRA_MIME_TYPE)
        )

        val rawCategory = intent?.getStringExtra(EXTRA_CATEGORY)
        category = runCatching {
            if (!rawCategory.isNullOrBlank()) FileCategory.valueOf(rawCategory)
            else FileCategory.OTHER_BINARY
        }.getOrDefault(FileCategory.OTHER_BINARY)

        val file = File(filePath)
        binding.textViewerTitle.text = displayName.ifBlank { getString(R.string.viewer_title) }
        binding.textViewerSubtitle.text = buildString {
            if (file.exists()) {
                append(FormatUtils.formatFileSize(file.length()))
                append("  •  ")
            }
            append(mimeType)
        }

        if (!file.exists() || !file.canRead()) {
            showMessage(getString(R.string.viewer_load_error))
            showBinaryFallback(file)
            return
        }

        binding.containerBinaryPreview.visibility = View.GONE

        if (category == FileCategory.PDF ||
            category == FileCategory.IMAGE ||
            category == FileCategory.VIDEO ||
            category == FileCategory.AUDIO
        ) {
            when (val res = ExternalAppHelper.openFileWithDefaultSystemFlow(
                this,
                file,
                displayName.ifBlank { file.name },
                mimeType
            )) {
                is ExternalOpenResult.Launched -> finish()
                is ExternalOpenResult.NoCompatibleApp -> {
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.open_with_title)
                        .setMessage(res.message)
                        .setPositiveButton(R.string.btn_ok) { _, _ -> finish() }
                        .setNeutralButton(R.string.open_with_try_any) { _, _ ->
                            val uri = runCatching {
                                ExternalAppHelper.getShareableUriForFile(this, file)
                            }.getOrNull()
                            if (uri != null) {
                                ExternalAppHelper.openWithSystemChooser(
                                    this,
                                    uri,
                                    "*/*",
                                    getString(R.string.open_with_title)
                                )
                            }
                            finish()
                        }
                        .setOnCancelListener { finish() }
                        .show()
                }
                is ExternalOpenResult.Error -> {
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.open_with_title)
                        .setMessage(res.message)
                        .setPositiveButton(R.string.btn_ok) { _, _ -> finish() }
                        .setOnCancelListener { finish() }
                        .show()
                }
            }
            return
        }

        showBinaryFallback(file)
    }

    private fun showBinaryFallback(file: File) {
        binding.containerBinaryPreview.visibility = View.VISIBLE
        binding.textBinaryInfo.text = buildString {
            appendLine("File: $displayName")
            if (file.exists()) {
                appendLine("Size: ${FormatUtils.formatFileSize(file.length())}")
            }
            append("MIME: $mimeType")
        }
        binding.btnBinaryOpenEditor.setOnClickListener {
            startActivity(
                EditorActivity.createIntent(
                    context = this,
                    localPath = file.absolutePath,
                    contentUri = null,
                    isSharedCopy = true
                )
            )
        }
        binding.btnBinarySaveFolder.setOnClickListener {
            saveCopyLauncher.launch(displayName.ifBlank { "file" })
        }

        val lm = LinearLayoutManager(this)
        binding.recyclerHexPreview.layoutManager = lm
        hexFlingHelper = SmoothFlingHelper(binding.recyclerHexPreview).attach()

        lifecycleScope.launch {
            val lines = withContext(Dispatchers.IO) {
                buildHexPreviewLines(file, maxBytes = 16 * 1024)
            }
            binding.recyclerHexPreview.adapter = HexLineAdapter(lines)
        }
    }

    private fun showMessage(msg: String) {
        if (isFinishing || isDestroyed) return
        Snackbar.make(binding.viewerRoot, msg, Snackbar.LENGTH_SHORT).show()
    }

    private fun buildHexPreviewLines(file: File, maxBytes: Int): List<String> {
        if (!file.exists()) return listOf("File does not exist.")
        val bytes = ByteArray(minOf(maxBytes, file.length().toInt().coerceAtLeast(0)))
        file.inputStream().use { input ->
            var readTotal = 0
            while (readTotal < bytes.size) {
                val n = input.read(bytes, readTotal, bytes.size - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            if (readTotal == 0) return listOf("(Empty file)")
            val out = ArrayList<String>((readTotal + 15) / 16)
            var offset = 0
            while (offset < readTotal) {
                val end = minOf(offset + 16, readTotal)
                val hexPart = StringBuilder()
                val asciiPart = StringBuilder()
                for (i in offset until offset + 16) {
                    if (i < end) {
                        val b = bytes[i].toInt() and 0xFF
                        hexPart.append(String.format(Locale.US, "%02X ", b))
                        asciiPart.append(if (b in 32..126) b.toChar() else '.')
                    } else {
                        hexPart.append("   ")
                    }
                }
                out.add(String.format(Locale.US, "%06X: %s %s", offset, hexPart.toString(), asciiPart.toString()))
                offset += 16
            }
            if (file.length() > maxBytes) {
                out.add("… (${FormatUtils.formatFileSize(file.length())} total)")
            }
            return out
        }
    }

    private class HexLineAdapter(private val lines: List<String>) : RecyclerView.Adapter<HexViewHolder>() {
        override fun getItemCount(): Int = lines.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HexViewHolder {
            val tv = TextView(parent.context).apply {
                typeface = android.graphics.Typeface.MONOSPACE
                textSize = 11f
                setPadding(4, 2, 4, 2)
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                )
            }
            return HexViewHolder(tv)
        }

        override fun onBindViewHolder(holder: HexViewHolder, position: Int) {
            holder.textView.text = lines[position]
        }
    }

    private class HexViewHolder(val textView: TextView) : RecyclerView.ViewHolder(textView)

    companion object {
        private const val EXTRA_FILE_PATH = "extra_viewer_file_path"
        private const val EXTRA_DISPLAY_NAME = "extra_viewer_display_name"
        private const val EXTRA_MIME_TYPE = "extra_viewer_mime_type"
        private const val EXTRA_CATEGORY = "extra_viewer_category"
        private const val EXTRA_SOURCE_URI = "extra_viewer_source_uri"

        fun createIntent(
            context: Context,
            filePath: String,
            displayName: String,
            mimeType: String?,
            category: FileCategory,
            sourceUri: Uri? = null
        ): Intent {
            return Intent(context, FileViewerActivity::class.java).apply {
                putExtra(EXTRA_FILE_PATH, filePath)
                putExtra(EXTRA_DISPLAY_NAME, displayName)
                if (mimeType != null) putExtra(EXTRA_MIME_TYPE, mimeType)
                putExtra(EXTRA_CATEGORY, category.name)
                if (sourceUri != null) putExtra(EXTRA_SOURCE_URI, sourceUri)
            }
        }
    }
}
