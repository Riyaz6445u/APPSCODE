package com.example.ui.editor

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.updatePadding
import androidx.transition.AutoTransition
import androidx.transition.TransitionManager
import kotlin.math.abs
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.R
import com.example.TextPadApp
import com.example.data.StorageRepository
import com.example.databinding.ActivityEditorBinding
import com.example.databinding.DialogFontSizeBinding
import com.example.editor.EditorStateListener
import com.example.editor.FindOptions
import com.example.model.EditorLanguage
import com.example.util.FormatUtils
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch

class EditorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityEditorBinding
    private val app by lazy { application as TextPadApp }

    private val viewModel: EditorViewModel by viewModels {
        EditorViewModel.Factory(app.storageRepository, app.preferencesRepository)
    }

    private var initialLocalPath: String? = null
    private var initialContentUri: Uri? = null
    private var initialArchivePath: String? = null
    private var initialArchiveEntryPath: String? = null
    private var initialArchiveDisplayName: String? = null
    private var initialArchiveSourceUri: Uri? = null
    private var initialArchivePassword: String? = null
    private var initialSharedText: String? = null
    private var initialSharedTitle: String? = null
    private var initialSharedEditable: Boolean = false
    private var isReplaceRowExpanded = true
    private var findCaseSensitive = false
    private var findWholeWord = false
    private var findUseRegex = false
    private val findHistory = ArrayDeque<String>()
    private val replaceHistory = ArrayDeque<String>()
    private var pendingCloseAfterSave = false
    private var renderedTabsSignature: List<Triple<String, String, Boolean>> = emptyList()
    private var renderedActiveTabId: String? = null

    private val saveAsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            viewModel.saveAs(
                targetUri = uri,
                text = binding.codeEditorView.getTextString(),
                closeOnSuccess = pendingCloseAfterSave
            )
        } else {
            pendingCloseAfterSave = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyInsets()
        resolveIntentTarget(intent)
        setupToolbar()
        setupEditorListeners()
        setupFindReplacePanel()
        setupBackHandler()
        observeViewModel()

        if (savedInstanceState == null) {
            openResolvedTarget()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        resolveIntentTarget(intent)
        openResolvedTarget()
    }

    private fun openResolvedTarget() {
        when {
            initialArchivePath != null && initialArchiveEntryPath != null -> {
                viewModel.openArchiveEntry(
                    archivePath = initialArchivePath!!,
                    entryPath = initialArchiveEntryPath!!,
                    archiveDisplayName = initialArchiveDisplayName ?: "archive.zip",
                    archiveSourceUri = initialArchiveSourceUri,
                    password = initialArchivePassword
                )
            }
            initialSharedText != null -> {
                viewModel.openSharedText(initialSharedTitle, initialSharedText!!)
            }
            else -> {
                viewModel.openFile(
                    localPath = initialLocalPath,
                    contentUri = initialContentUri,
                    isSharedCopy = initialSharedEditable
                )
            }
        }
    }

    override fun onPause() {
        super.onPause()
        viewModel.autoSaveIfNeeded(binding.codeEditorView.getTextString())
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.editorRoot) { view, insets ->
            val systemAndIme = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.updatePadding(
                top = systemAndIme.top,
                bottom = systemAndIme.bottom
            )
            insets
        }
    }

    private fun resolveIntentTarget(intent: Intent?) {
        if (intent == null) return
        initialLocalPath = intent.getStringExtra(EXTRA_LOCAL_PATH)
        initialArchivePath = intent.getStringExtra(EXTRA_ARCHIVE_PATH)
        initialArchiveEntryPath = intent.getStringExtra(EXTRA_ARCHIVE_ENTRY_PATH)
        initialArchiveDisplayName = intent.getStringExtra(EXTRA_ARCHIVE_DISPLAY_NAME)
        initialArchivePassword = intent.getStringExtra(EXTRA_ARCHIVE_PASSWORD)
        initialSharedText = intent.getStringExtra(EXTRA_SHARED_TEXT)
        initialSharedTitle = intent.getStringExtra(EXTRA_SHARED_TITLE)
        initialSharedEditable = intent.getBooleanExtra(EXTRA_SHARED_EDITABLE, false)

        initialContentUri = getParcelableExtraCompat(intent, EXTRA_CONTENT_URI) ?: intent.data
        initialArchiveSourceUri = getParcelableExtraCompat(intent, EXTRA_ARCHIVE_SOURCE_URI)

        if (intent.action == Intent.ACTION_SEND && initialLocalPath == null && initialContentUri == null && initialSharedText == null) {
            val streamUri = getParcelableExtraCompat(intent, Intent.EXTRA_STREAM)
            if (streamUri != null) {
                initialContentUri = streamUri
                initialSharedEditable = true
            } else {
                val extraText = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (extraText != null) {
                    initialSharedText = extraText
                    initialSharedTitle = intent.getStringExtra(Intent.EXTRA_SUBJECT)
                }
            }
        }
    }

    private fun getParcelableExtraCompat(intent: Intent, key: String): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(key, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(key)
        }
    }

    private fun setupToolbar() {
        binding.btnEditorBack.setOnClickListener { handleExitRequest() }
        binding.btnTabHome.setOnClickListener { handleExitRequest() }

        binding.btnEditorUndo.setOnClickListener { binding.codeEditorView.undo() }
        binding.btnEditorRedo.setOnClickListener { binding.codeEditorView.redo() }
        binding.btnEditorSave.setOnClickListener { triggerSave(closeOnSuccess = false) }

        binding.btnEditorToggleReadonly.setOnClickListener {
            val state = viewModel.uiState.value
            if (state.isBinaryFile || state.isLargeViewerActive) return@setOnClickListener
            if (!state.document.isWritable && state.isReadOnly) {
                showMessage("File is write-protected. Use Save As to save a copy.")
                return@setOnClickListener
            }
            val nextReadOnly = !state.isReadOnly
            binding.codeEditorView.setReadOnly(nextReadOnly)
            viewModel.setReadOnly(nextReadOnly)
            if (!nextReadOnly) {
                binding.codeEditorView.activateKeyboardForEditing()
            }
            showMessage(
                getString(
                    if (nextReadOnly) R.string.msg_read_only_enabled else R.string.msg_edit_enabled
                )
            )
        }

        binding.btnEditorMore.setOnClickListener { anchor -> showMoreMenu(anchor) }

        binding.btnLargeFileEdit.setOnClickListener {
            val doc = viewModel.uiState.value.document
            if (doc.archivePath != null && doc.archiveEntryPath != null) {
                viewModel.openArchiveEntry(
                    archivePath = doc.archivePath,
                    entryPath = doc.archiveEntryPath,
                    archiveDisplayName = doc.locationLabel.substringBefore('/'),
                    archiveSourceUri = doc.archiveSourceUri,
                    password = doc.archivePassword,
                    forceEditable = true
                )
            } else {
                viewModel.openFile(
                    localPath = doc.localPath,
                    contentUri = doc.contentUri,
                    forceEditable = true,
                    isSharedCopy = doc.isSharedUnsavedCopy
                )
            }
        }

        binding.btnBinaryFileInfo.setOnClickListener { showFileInfoSheet() }
    }

    private fun setupEditorListeners() {
        binding.codeEditorView.setEditorStateListener(object : EditorStateListener {
            override fun onCursorChanged(line: Int, column: Int) {
                viewModel.updateCursor(line, column)
            }

            override fun onTextModified(isDirty: Boolean, canUndo: Boolean, canRedo: Boolean) {
                viewModel.updateEditorModifications(isDirty, canUndo, canRedo)
            }

            override fun onFindStateChanged(matchCount: Int, currentIndex: Int) {
                viewModel.updateFindState(matchCount, currentIndex)
            }

            override fun onFontSizeChanged(sizeSp: Float) {
                viewModel.setFontSizeSp(sizeSp)
            }
        })

        binding.largeFileViewer.setOnFontSizeChangeListener { sizeSp ->
            viewModel.setFontSizeSp(sizeSp)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFindReplacePanel() {
        binding.editFindQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                executeSearch(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.editFindQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                navigateNextMatch()
                true
            } else {
                false
            }
        }

        binding.editReplaceText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                performReplaceCurrent()
                true
            } else {
                false
            }
        }

        binding.btnFindHistory.setOnClickListener { anchor ->
            showHistoryDropdown(
                anchor = anchor,
                history = findHistory,
                targetField = binding.editFindQuery,
                onApplied = { query -> executeSearch(query) }
            )
        }

        binding.btnReplaceHistory.setOnClickListener { anchor ->
            showHistoryDropdown(
                anchor = anchor,
                history = replaceHistory,
                targetField = binding.editReplaceText,
                onApplied = { _ -> }
            )
        }

        binding.btnFindPrev.setOnClickListener { navigatePrevMatch() }
        binding.btnFindNext.setOnClickListener { navigateNextMatch() }
        binding.btnReplaceOne.setOnClickListener { performReplaceCurrent() }
        binding.btnReplaceAll.setOnClickListener { performReplaceAll() }
        binding.btnFindMore.setOnClickListener { anchor -> showFindOptionsMenu(anchor) }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val density = resources.displayMetrics.density
        val dismissThresholdPx = 56f * density
        val expandThresholdPx = 24f * density
        var dragStartRawY = 0f
        var isDraggingPanel = false

        binding.panelSlideHandle.setOnTouchListener { view, event ->
            val panel = binding.panelFindReplace
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartRawY = event.rawY
                    isDraggingPanel = false
                    panel.animate().cancel()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val deltaY = event.rawY - dragStartRawY
                    if (!isDraggingPanel && abs(deltaY) > touchSlop) {
                        isDraggingPanel = true
                    }
                    if (isDraggingPanel && deltaY > 0f) {
                        panel.translationY = deltaY
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    val deltaY = event.rawY - dragStartRawY
                    when {
                        !isDraggingPanel -> {
                            view.performClick()
                            toggleReplaceRowExpanded()
                        }
                        deltaY > dismissThresholdPx -> closeFindPanel()
                        deltaY < -expandThresholdPx -> {
                            panel.animate().translationY(0f).setDuration(140L).start()
                            setReplaceRowExpanded(expanded = true, animate = true)
                        }
                        else -> {
                            panel.animate()
                                .translationY(0f)
                                .setDuration(150L)
                                .setInterpolator(DecelerateInterpolator())
                                .start()
                        }
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    panel.animate().translationY(0f).setDuration(150L).start()
                    true
                }

                else -> false
            }
        }
    }

    private fun navigateNextMatch() {
        val query = binding.editFindQuery.text?.toString().orEmpty()
        recordHistory(findHistory, query)
        if (query.isEmpty()) return
        if (viewModel.uiState.value.isLargeViewerActive) {
            val res = binding.largeFileViewer.nextMatch()
            if (res != null) {
                viewModel.updateFindState(res.second, res.first)
            } else {
                showMessage(getString(R.string.msg_no_matches))
            }
        } else {
            val state = viewModel.uiState.value
            if (state.findMatchCount == 0) {
                executeSearch(query)
            } else {
                binding.codeEditorView.nextMatch()
            }
        }
    }

    private fun navigatePrevMatch() {
        val query = binding.editFindQuery.text?.toString().orEmpty()
        recordHistory(findHistory, query)
        if (query.isEmpty()) return
        if (viewModel.uiState.value.isLargeViewerActive) {
            val res = binding.largeFileViewer.prevMatch()
            if (res != null) {
                viewModel.updateFindState(res.second, res.first)
            } else {
                showMessage(getString(R.string.msg_no_matches))
            }
        } else {
            val state = viewModel.uiState.value
            if (state.findMatchCount == 0) {
                executeSearch(query)
            } else {
                binding.codeEditorView.prevMatch()
            }
        }
    }

    private fun performReplaceCurrent() {
        val state = viewModel.uiState.value
        if (state.isReadOnly || state.isLargeViewerActive || state.isBinaryFile) return
        val query = binding.editFindQuery.text?.toString().orEmpty()
        val replacement = binding.editReplaceText.text?.toString().orEmpty()
        recordHistory(findHistory, query)
        recordHistory(replaceHistory, replacement)
        if (query.isEmpty()) return
        if (!binding.codeEditorView.replaceCurrent(replacement)) {
            showMessage(getString(R.string.msg_no_matches))
        }
    }

    private fun performReplaceAll() {
        val state = viewModel.uiState.value
        if (state.isReadOnly || state.isLargeViewerActive || state.isBinaryFile) return
        val query = binding.editFindQuery.text?.toString().orEmpty()
        val replacement = binding.editReplaceText.text?.toString().orEmpty()
        recordHistory(findHistory, query)
        recordHistory(replaceHistory, replacement)
        if (query.isEmpty()) return
        val count = binding.codeEditorView.replaceAll(query, replacement, currentFindOptions())
        showMessage(
            if (count > 0) getString(R.string.msg_replaced_count, count)
            else getString(R.string.msg_no_matches)
        )
    }

    private fun showHistoryDropdown(
        anchor: View,
        history: ArrayDeque<String>,
        targetField: android.widget.EditText,
        onApplied: (String) -> Unit
    ) {
        val popup = PopupMenu(this, anchor)
        val menu = popup.menu
        if (history.isEmpty() && targetField.text.isNullOrEmpty()) {
            menu.add(Menu.NONE, 0, Menu.NONE, R.string.find_no_recent).apply {
                isEnabled = false
            }
        } else {
            history.forEachIndexed { index, entry ->
                menu.add(Menu.NONE, index + 1, index, entry)
            }
            if (!targetField.text.isNullOrEmpty()) {
                menu.add(Menu.NONE, -1, history.size, R.string.find_clear_field)
            }
        }
        popup.setOnMenuItemClickListener { item ->
            when {
                item.itemId == -1 -> {
                    targetField.setText("")
                    targetField.requestFocus()
                    onApplied("")
                    true
                }
                item.itemId > 0 -> {
                    val chosen = history.elementAtOrNull(item.itemId - 1) ?: return@setOnMenuItemClickListener false
                    targetField.setText(chosen)
                    targetField.setSelection(chosen.length)
                    targetField.requestFocus()
                    onApplied(chosen)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun showFindOptionsMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_find_options, popup.menu)
        popup.menu.findItem(R.id.opt_match_case)?.isChecked = findCaseSensitive
        popup.menu.findItem(R.id.opt_whole_word)?.isChecked = findWholeWord
        popup.menu.findItem(R.id.opt_regex)?.isChecked = findUseRegex

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.opt_match_case -> {
                    findCaseSensitive = !findCaseSensitive
                    executeSearch(binding.editFindQuery.text?.toString().orEmpty())
                    true
                }
                R.id.opt_whole_word -> {
                    findWholeWord = !findWholeWord
                    executeSearch(binding.editFindQuery.text?.toString().orEmpty())
                    true
                }
                R.id.opt_regex -> {
                    findUseRegex = !findUseRegex
                    executeSearch(binding.editFindQuery.text?.toString().orEmpty())
                    true
                }
                R.id.opt_close_find -> {
                    closeFindPanel()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun recordHistory(history: ArrayDeque<String>, value: String) {
        if (value.isEmpty()) return
        history.remove(value)
        history.addFirst(value)
        while (history.size > 10) {
            history.removeLast()
        }
    }

    private fun currentFindOptions(): FindOptions {
        return FindOptions(
            caseSensitive = findCaseSensitive,
            wholeWord = findWholeWord,
            useRegex = findUseRegex
        )
    }

    private fun executeSearch(query: String) {
        val options = currentFindOptions()
        if (viewModel.uiState.value.isLargeViewerActive) {
            if (query.isEmpty()) {
                binding.largeFileViewer.clearSearch()
                viewModel.updateFindState(0, -1)
            } else {
                viewModel.searchInLargeFile(query, options.caseSensitive)
            }
        } else {
            if (query.isEmpty()) {
                binding.codeEditorView.clearFind()
            } else {
                binding.codeEditorView.find(query, options)
            }
        }
    }

    private fun openFindPanel(focusReplace: Boolean) {
        val state = viewModel.uiState.value
        if (state.isBinaryFile) return
        val canReplace = !state.isReadOnly && !state.isLargeViewerActive && !state.isBinaryFile
        setReplaceRowExpanded(expanded = canReplace, animate = false)
        updateFindActionStates(state)

        val panel = binding.panelFindReplace
        val wasHidden = panel.visibility != View.VISIBLE

        if (wasHidden) {
            panel.animate().cancel()
            panel.visibility = View.VISIBLE
            panel.doOnPreDraw {
                panel.translationY = panel.height.toFloat().coerceAtLeast(200f)
                panel.animate()
                    .translationY(0f)
                    .setDuration(200L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
        }

        val targetInput = if (focusReplace && canReplace && !binding.editFindQuery.text.isNullOrEmpty()) {
            binding.editReplaceText
        } else {
            binding.editFindQuery
        }
        targetInput.requestFocus()
        showKeyboard(targetInput)

        val currentQuery = binding.editFindQuery.text?.toString().orEmpty()
        if (currentQuery.isNotEmpty()) {
            executeSearch(currentQuery)
        }
    }

    private fun toggleReplaceRowExpanded() {
        val state = viewModel.uiState.value
        val canReplace = !state.isReadOnly && !state.isLargeViewerActive && !state.isBinaryFile
        if (!canReplace) return
        setReplaceRowExpanded(!isReplaceRowExpanded, animate = true)
    }

    private fun setReplaceRowExpanded(expanded: Boolean, animate: Boolean) {
        val state = viewModel.uiState.value
        val canReplace = !state.isReadOnly && !state.isLargeViewerActive && !state.isBinaryFile
        isReplaceRowExpanded = expanded && canReplace
        if (animate && binding.panelFindReplace.visibility == View.VISIBLE) {
            TransitionManager.beginDelayedTransition(
                binding.panelFindReplace,
                AutoTransition().setDuration(150L)
            )
        }
        binding.rowReplace.visibility = if (isReplaceRowExpanded) View.VISIBLE else View.GONE
        updateFindActionStates(state)
    }

    private fun updateFindActionStates(state: EditorUiState) {
        val canReplace = !state.isReadOnly && !state.isLargeViewerActive && !state.isBinaryFile
        binding.btnReplaceOne.isEnabled = canReplace
        binding.btnReplaceOne.alpha = if (canReplace) 1f else 0.4f
        binding.btnReplaceAll.isEnabled = canReplace
        binding.btnReplaceAll.alpha = if (canReplace) 1f else 0.4f
    }

    private fun closeFindPanel() {
        val panel = binding.panelFindReplace
        if (panel.visibility != View.VISIBLE) return
        panel.animate().cancel()
        val targetOffset = panel.height.toFloat().coerceAtLeast(220f)
        panel.animate()
            .translationY(targetOffset)
            .setDuration(180L)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                panel.visibility = View.GONE
                panel.translationY = 0f
            }
            .start()
        binding.editFindQuery.clearFocus()
        binding.editReplaceText.clearFocus()
        binding.codeEditorView.hideKeyboard()
        binding.codeEditorView.clearFind()
        binding.largeFileViewer.clearSearch()
    }

    private fun showKeyboard(target: View) {
        target.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.panelFindReplace.visibility == View.VISIBLE) {
                    closeFindPanel()
                    return
                }
                handleExitRequest()
            }
        })
    }

    private fun handleExitRequest() {
        val state = viewModel.uiState.value
        if (state.settings.autoSave && state.isDirty && !state.document.isNewUntitled && !state.isReadOnly) {
            viewModel.saveCurrent(binding.codeEditorView.getTextString(), closeOnSuccess = true)
            return
        }
        if (!state.isDirty) {
            finish()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.unsaved_dialog_title)
            .setMessage(getString(R.string.unsaved_dialog_message, state.document.displayName))
            .setPositiveButton(R.string.btn_save) { _, _ ->
                triggerSave(closeOnSuccess = true)
            }
            .setNeutralButton(R.string.btn_discard) { _, _ ->
                finish()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun triggerSave(closeOnSuccess: Boolean) {
        val state = viewModel.uiState.value
        if (state.isBinaryFile || state.isLargeViewerActive) return
        if (state.document.isNewUntitled ||
            state.document.isSharedUnsavedCopy ||
            (!state.document.isWritable &&
                state.document.contentUri == null &&
                state.document.localPath == null &&
                state.document.archivePath == null)
        ) {
            pendingCloseAfterSave = closeOnSuccess
            saveAsLauncher.launch(state.document.displayName)
            return
        }
        viewModel.saveCurrent(binding.codeEditorView.getTextString(), closeOnSuccess)
    }

    private fun showLanguagePickerDialog() {
        val languages = EditorLanguage.entries
        val names = languages.map { it.displayName }.toTypedArray()
        val currentIdx = languages.indexOf(viewModel.uiState.value.document.language).coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.info_language)
            .setSingleChoiceItems(names, currentIdx) { dialog, which ->
                val chosen = languages[which]
                viewModel.setActiveLanguage(chosen)
                binding.codeEditorView.setLanguage(chosen)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showMoreMenu(anchor: View) {
        val state = viewModel.uiState.value
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_editor_more, popup.menu)

        popup.menu.findItem(R.id.menu_language)?.title = "${state.document.language.displayName} ▾"
        popup.menu.findItem(R.id.menu_indent)?.title = "Indent: ${state.settings.indentSize}"
        popup.menu.findItem(R.id.menu_word_wrap)?.isChecked = state.settings.wordWrap
        popup.menu.findItem(R.id.menu_auto_indent)?.isChecked = state.settings.autoIndent
        popup.menu.findItem(R.id.menu_line_numbers)?.isChecked = state.settings.showLineNumbers

        val editableSurface = !state.isBinaryFile && !state.isLargeViewerActive
        popup.menu.findItem(R.id.menu_find)?.isVisible = !state.isBinaryFile
        popup.menu.findItem(R.id.menu_replace)?.isVisible = editableSurface && !state.isReadOnly
        popup.menu.findItem(R.id.menu_save_as)?.isVisible = editableSurface
        popup.menu.findItem(R.id.menu_language)?.isVisible = !state.isBinaryFile
        popup.menu.findItem(R.id.menu_indent)?.isVisible = editableSurface
        popup.menu.findItem(R.id.menu_auto_indent)?.isVisible = editableSurface
        popup.menu.findItem(R.id.menu_select_all)?.isVisible = editableSurface
        popup.menu.findItem(R.id.menu_copy)?.isVisible = editableSurface
        popup.menu.findItem(R.id.menu_cut)?.isVisible = editableSurface && !state.isReadOnly
        popup.menu.findItem(R.id.menu_paste)?.isVisible = editableSurface && !state.isReadOnly
        popup.menu.findItem(R.id.menu_reload)?.isVisible = !state.document.isNewUntitled

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_find -> {
                    openFindPanel(focusReplace = false)
                    true
                }

                R.id.menu_replace -> {
                    openFindPanel(focusReplace = true)
                    true
                }

                R.id.menu_select_all -> {
                    binding.codeEditorView.selectAllText()
                    true
                }

                R.id.menu_copy -> {
                    if (binding.codeEditorView.copySelection()) {
                        showMessage(getString(R.string.msg_copied))
                    }
                    true
                }

                R.id.menu_cut -> {
                    binding.codeEditorView.cutSelection()
                    true
                }

                R.id.menu_paste -> {
                    binding.codeEditorView.pasteFromClipboard()
                    true
                }

                R.id.menu_language -> {
                    showLanguagePickerDialog()
                    true
                }

                R.id.menu_indent -> {
                    showIndentSizeDialog(state.settings.indentSize)
                    true
                }

                R.id.menu_word_wrap -> {
                    viewModel.setWordWrap(!state.settings.wordWrap)
                    true
                }

                R.id.menu_auto_indent -> {
                    viewModel.setAutoIndent(!state.settings.autoIndent)
                    true
                }

                R.id.menu_line_numbers -> {
                    viewModel.setShowLineNumbers(!state.settings.showLineNumbers)
                    true
                }

                R.id.menu_font_size -> {
                    showFontSizeDialog(state.settings.fontSizeSp)
                    true
                }

                R.id.menu_save_as -> {
                    pendingCloseAfterSave = false
                    saveAsLauncher.launch(state.document.displayName)
                    true
                }

                R.id.menu_share -> {
                    shareCurrentDocument()
                    true
                }

                R.id.menu_file_info -> {
                    showFileInfoSheet()
                    true
                }

                R.id.menu_reload -> {
                    val doc = state.document
                    if (doc.archivePath != null && doc.archiveEntryPath != null) {
                        viewModel.openArchiveEntry(
                            archivePath = doc.archivePath,
                            entryPath = doc.archiveEntryPath,
                            archiveDisplayName = doc.locationLabel.substringBefore('/'),
                            archiveSourceUri = doc.archiveSourceUri,
                            password = doc.archivePassword
                        )
                    } else {
                        viewModel.openFile(doc.localPath, doc.contentUri, isSharedCopy = doc.isSharedUnsavedCopy)
                    }
                    true
                }

                else -> false
            }
        }
        popup.show()
    }

    private fun shareCurrentDocument() {
        val state = viewModel.uiState.value
        val doc = state.document
        if (!state.isBinaryFile && !state.isLargeViewerActive) {
            val textContent = binding.codeEditorView.getTextString()
            lifecycleScope.launch {
                val tempFile = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val dir = java.io.File(cacheDir, "share_out").apply { mkdirs() }
                    val safeName = doc.displayName.replace('/', '_').ifBlank { "document.txt" }
                    val f = java.io.File(dir, safeName)
                    f.writeText(textContent)
                    f
                }
                val uri = runCatching {
                    com.example.util.ExternalAppHelper.getShareableUriForFile(this@EditorActivity, tempFile)
                }.getOrNull()
                if (uri != null) {
                    val mime = com.example.util.ExternalAppHelper.getAccurateMimeType(doc.displayName, doc.mimeType)
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, doc.displayName)
                        clipData = android.content.ClipData.newUri(contentResolver, doc.displayName, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runCatching {
                        startActivity(Intent.createChooser(shareIntent, getString(R.string.action_share)))
                    }.onFailure {
                        showMessage(it.message ?: "Unable to share file")
                    }
                }
            }
            return
        }

        val targetUri = when {
            doc.localPath != null -> {
                val f = java.io.File(doc.localPath)
                if (f.exists()) runCatching {
                    com.example.util.ExternalAppHelper.getShareableUriForFile(this, f)
                }.getOrNull() else null
            }
            doc.contentUri != null -> doc.contentUri
            else -> null
        }
        if (targetUri == null) {
            showMessage("File cannot be shared.")
            return
        }
        val mime = com.example.util.ExternalAppHelper.getAccurateMimeType(doc.displayName, doc.mimeType)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, targetUri)
            putExtra(Intent.EXTRA_SUBJECT, doc.displayName)
            clipData = android.content.ClipData.newUri(contentResolver, doc.displayName, targetUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(shareIntent, getString(R.string.action_share)))
        }.onFailure {
            showMessage(it.message ?: "Unable to share file")
        }
    }

    private fun showFontSizeDialog(currentSp: Float) {
        val dialogBinding = DialogFontSizeBinding.inflate(LayoutInflater.from(this))
        val rounded = kotlin.math.round(currentSp).coerceIn(8f, 32f)
        dialogBinding.sliderFontSize.value = rounded
        dialogBinding.textFontSizeValue.text = "${rounded.toInt()} sp"

        dialogBinding.sliderFontSize.addOnChangeListener { _, value, _ ->
            dialogBinding.textFontSizeValue.text = "${value.toInt()} sp"
            binding.codeEditorView.setFontSizeSp(value)
            binding.largeFileViewer.setFontSizeSp(value)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.editor_font_size)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.btn_ok) { _, _ ->
                viewModel.setFontSizeSp(dialogBinding.sliderFontSize.value)
            }
            .setNegativeButton(R.string.btn_cancel) { _, _ ->
                binding.codeEditorView.setFontSizeSp(currentSp)
                binding.largeFileViewer.setFontSizeSp(currentSp)
            }
            .show()
    }

    private fun showIndentSizeDialog(currentIndent: Int) {
        val options = intArrayOf(2, 4, 8)
        val labels = options.map { "$it spaces" }.toTypedArray()
        val selectedIndex = options.indexOf(currentIndent).let { if (it >= 0) it else 1 }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.editor_indent_title)
            .setSingleChoiceItems(labels, selectedIndex) { dialog, which ->
                val chosen = options[which]
                viewModel.setIndentSize(chosen)
                binding.codeEditorView.setIndentSize(chosen)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showFileInfoSheet() {
        val state = viewModel.uiState.value
        val doc = state.document
        val sheet = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_file_info, null)
        val infoText = view.findViewById<TextView>(R.id.text_file_info_body)

        val liveLines = if (!state.isBinaryFile && !state.isLargeViewerActive) {
            binding.codeEditorView.getLineCountTotal()
        } else {
            doc.lineCount
        }
        val liveChars = if (!state.isBinaryFile && !state.isLargeViewerActive) {
            binding.codeEditorView.getTextString().length
        } else {
            doc.charCount
        }

        infoText.text = buildString {
            appendLine("${getString(R.string.info_name)}: ${doc.displayName}")
            appendLine("${getString(R.string.info_size)}: ${FormatUtils.formatFileSize(doc.sizeBytes)}")
            appendLine("${getString(R.string.info_modified)}: ${FormatUtils.formatDate(doc.lastModifiedMillis)}")
            appendLine("${getString(R.string.info_encoding)}: ${doc.encoding}${if (doc.hasUtf8Bom) " (BOM)" else ""} • ${doc.lineEnding.label}")
            appendLine("${getString(R.string.info_language)}: ${doc.language.displayName}")
            appendLine("${getString(R.string.info_lines)}: $liveLines")
            if (!state.isLargeViewerActive && !state.isBinaryFile) {
                appendLine("${getString(R.string.info_characters)}: $liveChars")
            }
            appendLine("${getString(R.string.info_mime)}: ${doc.mimeType}")
            appendLine(
                "${getString(R.string.info_access)}: " + getString(
                    if (doc.isWritable) R.string.access_read_write else R.string.access_read_only
                )
            )
            append("${getString(R.string.info_location)}:\n${doc.locationLabel}")
        }
        sheet.setContentView(view)
        sheet.show()
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { renderState(it) }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is EditorEvent.ApplyEditableContent -> {
                                binding.codeEditorView.setDocumentContent(
                                    content = event.content,
                                    editorLanguage = event.language,
                                    readOnly = event.readOnly,
                                    cursorOffset = event.cursorOffset,
                                    savedDirtyOverride = event.isDirty
                                )
                            }

                            is EditorEvent.ApplyLargeIndex -> {
                                binding.largeFileViewer.bind(event.index, event.language)
                            }

                            is EditorEvent.ApplyLargeSearchResults -> {
                                binding.largeFileViewer.applySearchResults(
                                    query = event.query,
                                    caseSensitive = event.caseSensitive,
                                    lines = event.matchedLines
                                )
                            }

                            is EditorEvent.MarkEditorSaved -> {
                                binding.codeEditorView.markSaved()
                            }

                            is EditorEvent.ShowMessage -> showMessage(event.message)

                            is EditorEvent.CloseAfterSave -> finish()
                        }
                    }
                }
            }
        }
    }

    private fun renderTabs(state: EditorUiState) {
        val signature = state.tabs.map { Triple(it.id, it.document.displayName, it.isDirty) }
        if (signature == renderedTabsSignature && state.activeTabId == renderedActiveTabId) {
            return
        }
        renderedTabsSignature = signature
        renderedActiveTabId = state.activeTabId
        val container = binding.tabsContainer
        container.removeAllViews()
        val density = resources.displayMetrics.density

        for (tab in state.tabs) {
            val isActive = tab.id == state.activeTabId
            val tabView = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setBackgroundResource(if (isActive) R.drawable.bg_tab_active else R.drawable.bg_tab_inactive)
                val padH = (10 * density).toInt()
                setPadding(padH, (4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (32 * density).toInt()
                ).apply {
                    marginEnd = (6 * density).toInt()
                }
                layoutParams = lp
                setOnClickListener {
                    viewModel.switchToTab(
                        tabId = tab.id,
                        currentText = binding.codeEditorView.getTextString(),
                        currentCursor = binding.codeEditorView.getCursorOffset(),
                        currentDirty = binding.codeEditorView.hasUnsavedChanges()
                    )
                }
            }

            val title = TextView(this).apply {
                text = if (tab.isDirty) "${tab.document.displayName} *" else tab.document.displayName
                textSize = 12f
                maxLines = 1
                setTextColor(
                    ContextCompat.getColor(
                        this@EditorActivity,
                        if (isActive) R.color.md_on_primary_container else R.color.md_on_surface_variant
                    )
                )
            }

            val closeBtn = ImageButton(this).apply {
                setImageResource(R.drawable.ic_close)
                background = null
                contentDescription = getString(R.string.close_find)
                setColorFilter(
                    ContextCompat.getColor(
                        this@EditorActivity,
                        if (isActive) R.color.md_on_primary_container else R.color.md_on_surface_variant
                    )
                )
                val size = (22 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginStart = (4 * density).toInt()
                }
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                setOnClickListener {
                    if (tab.isDirty) {
                        MaterialAlertDialogBuilder(this@EditorActivity)
                            .setTitle(R.string.unsaved_dialog_title)
                            .setMessage(getString(R.string.unsaved_dialog_message, tab.document.displayName))
                            .setPositiveButton(R.string.btn_discard) { _, _ ->
                                viewModel.closeTab(tab.id)
                            }
                            .setNegativeButton(R.string.btn_cancel, null)
                            .show()
                    } else {
                        viewModel.closeTab(tab.id)
                    }
                }
            }

            tabView.addView(title)
            tabView.addView(closeBtn)
            container.addView(tabView)
        }
    }

    private fun renderState(state: EditorUiState) {
        val doc = state.document
        binding.progressEditor.visibility = if (state.isLoading) View.VISIBLE else View.GONE
        renderTabs(state)

        binding.textUnsavedIndicator.visibility = if (state.isDirty) View.VISIBLE else View.GONE
        if (state.isDirty) {
            binding.textUnsavedIndicator.text = "● ${doc.displayName} (Modified)"
        }

        val statusParts = buildList {
            if (!state.isBinaryFile && !state.isLargeViewerActive) {
                add(getString(R.string.status_cursor, state.cursorLine, state.cursorColumn))
            } else if (state.isLargeViewerActive) {
                add("${doc.lineCount} lines")
            }
            add(doc.encoding)
            if (state.isReadOnly) {
                add(getString(R.string.mode_read_only))
            }
        }
        binding.textEditorStatus.text = statusParts.joinToString("  |  ")

        // Surface visibility
        binding.codeEditorView.visibility =
            if (!state.isBinaryFile && !state.isLargeViewerActive) View.VISIBLE else View.GONE
        binding.largeFileViewer.visibility =
            if (state.isLargeViewerActive) View.VISIBLE else View.GONE
        binding.binaryFileContainer.visibility =
            if (state.isBinaryFile) View.VISIBLE else View.GONE
        if (state.isBinaryFile) {
            binding.textBinarySubtitle.text = getString(R.string.binary_file_subtitle, doc.displayName)
        }

        // Large file banner
        binding.bannerLargeFile.visibility =
            if (state.isLargeViewerActive) View.VISIBLE else View.GONE
        if (state.isLargeViewerActive) {
            binding.textLargeFileBanner.text = getString(
                R.string.large_file_banner,
                FormatUtils.formatFileSize(doc.sizeBytes)
            )
            binding.btnLargeFileEdit.visibility =
                if (doc.sizeBytes <= StorageRepository.EDITABLE_HARD_LIMIT_BYTES && doc.isWritable) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
        }

        val editableActive = !state.isBinaryFile && !state.isLargeViewerActive
        binding.btnEditorUndo.isEnabled = editableActive && state.canUndo
        binding.btnEditorUndo.alpha = if (binding.btnEditorUndo.isEnabled) 1f else 0.35f

        binding.btnEditorRedo.isEnabled = editableActive && state.canRedo
        binding.btnEditorRedo.alpha = if (binding.btnEditorRedo.isEnabled) 1f else 0.35f

        binding.btnEditorSave.isEnabled = editableActive && (state.isDirty || doc.isNewUntitled)
        binding.btnEditorSave.alpha = if (binding.btnEditorSave.isEnabled) 1f else 0.45f

        binding.btnEditorToggleReadonly.isEnabled = editableActive
        binding.btnEditorToggleReadonly.alpha = if (editableActive) 1f else 0.35f
        binding.btnEditorToggleReadonly.setImageResource(
            if (state.isReadOnly) R.drawable.ic_visibility else R.drawable.ic_edit
        )
        binding.btnEditorToggleReadonly.setColorFilter(
            ContextCompat.getColor(
                this,
                if (state.isReadOnly) R.color.md_secondary else R.color.md_on_surface
            )
        )

        val canReplace = editableActive && !state.isReadOnly
        if (!canReplace && isReplaceRowExpanded) {
            isReplaceRowExpanded = false
            binding.rowReplace.visibility = View.GONE
        }
        updateFindActionStates(state)

        binding.codeEditorView.setFontSizeSp(state.settings.fontSizeSp)
        binding.codeEditorView.setWordWrap(state.settings.wordWrap)
        binding.codeEditorView.setAutoIndent(state.settings.autoIndent)
        binding.codeEditorView.setIndentSize(state.settings.indentSize)
        binding.codeEditorView.setShowLineNumbers(state.settings.showLineNumbers)

        binding.largeFileViewer.setFontSizeSp(state.settings.fontSizeSp)
        binding.largeFileViewer.setWordWrap(state.settings.wordWrap)
        binding.largeFileViewer.setShowLineNumbers(state.settings.showLineNumbers)
    }

    private fun showMessage(msg: String) {
        if (isFinishing || isDestroyed) return
        Snackbar.make(binding.editorRoot, msg, Snackbar.LENGTH_SHORT).show()
    }

    companion object {
        private const val EXTRA_LOCAL_PATH = "extra_local_path"
        private const val EXTRA_CONTENT_URI = "extra_content_uri"
        private const val EXTRA_ARCHIVE_PATH = "extra_archive_path"
        private const val EXTRA_ARCHIVE_ENTRY_PATH = "extra_archive_entry_path"
        private const val EXTRA_ARCHIVE_DISPLAY_NAME = "extra_archive_display_name"
        private const val EXTRA_ARCHIVE_SOURCE_URI = "extra_archive_source_uri"
        private const val EXTRA_ARCHIVE_PASSWORD = "extra_archive_password"
        private const val EXTRA_SHARED_TEXT = "extra_shared_text"
        private const val EXTRA_SHARED_TITLE = "extra_shared_title"
        private const val EXTRA_SHARED_EDITABLE = "extra_shared_editable"

        fun createIntent(
            context: Context,
            localPath: String? = null,
            contentUri: Uri? = null,
            isSharedCopy: Boolean = false
        ): Intent {
            return Intent(context, EditorActivity::class.java).apply {
                if (localPath != null) putExtra(EXTRA_LOCAL_PATH, localPath)
                if (contentUri != null) putExtra(EXTRA_CONTENT_URI, contentUri)
                if (isSharedCopy) putExtra(EXTRA_SHARED_EDITABLE, true)
            }
        }

        fun createArchiveIntent(
            context: Context,
            archivePath: String,
            entryPath: String,
            archiveDisplayName: String,
            archiveSourceUri: Uri? = null,
            password: String? = null
        ): Intent {
            return Intent(context, EditorActivity::class.java).apply {
                putExtra(EXTRA_ARCHIVE_PATH, archivePath)
                putExtra(EXTRA_ARCHIVE_ENTRY_PATH, entryPath)
                putExtra(EXTRA_ARCHIVE_DISPLAY_NAME, archiveDisplayName)
                if (archiveSourceUri != null) putExtra(EXTRA_ARCHIVE_SOURCE_URI, archiveSourceUri)
                if (password != null) putExtra(EXTRA_ARCHIVE_PASSWORD, password)
            }
        }

        fun createSharedTextIntent(
            context: Context,
            text: String,
            title: String? = null
        ): Intent {
            return Intent(context, EditorActivity::class.java).apply {
                putExtra(EXTRA_SHARED_TEXT, text)
                if (title != null) putExtra(EXTRA_SHARED_TITLE, title)
            }
        }
    }
}
