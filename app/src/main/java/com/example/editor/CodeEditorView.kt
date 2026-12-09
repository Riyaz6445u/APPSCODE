package com.example.editor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.Spanned
import android.text.TextWatcher
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.OverScroller
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.content.ContextCompat
import com.example.R
import com.example.model.EditorLanguage
import com.example.ui.common.VerticalFastScrollbarView
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

interface EditorStateListener {
    fun onCursorChanged(line: Int, column: Int)
    fun onTextModified(isDirty: Boolean, canUndo: Boolean, canRedo: Boolean)
    fun onFindStateChanged(matchCount: Int, currentIndex: Int)
    fun onFontSizeChanged(sizeSp: Float) {}
}

class CodeEditorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val gutterView: LineNumberGutterView
    private val codeEditText: InnerCodeEditText
    private val verticalScrollbar: VerticalFastScrollbarView
    private val undoRedoManager = UndoRedoManager()
    private val findReplaceEngine = FindReplaceEngine()
    private val highlighter = SyntaxHighlighter(SyntaxPalette.fromContext(context))

    private var listener: EditorStateListener? = null
    private var language: EditorLanguage = EditorLanguage.PLAIN_TEXT
    private var isProgrammaticChange = false
    private var isReadOnlyMode = false
    private var isAutoIndentEnabled = true
    private var indentSize = 4
    private var isWordWrapEnabled = true
    private var isLineNumbersVisible = true
    private var currentFontSizeSp = 14f
    private var isPinchZooming = false
    private var savedTextHash: Int = 0

    private var lineStartOffsets: IntArray = intArrayOf(0)
    private var findQuery: String = ""
    private var findOptions: FindOptions = FindOptions()
    private var wordWrapInitialized = false
    private var lineNumbersInitialized = false
    private var highlightedStart = -1
    private var highlightedEnd = -1
    private var highlightDirty = true

    private val highlightRunnable = Runnable { applyViewportHighlight() }

    init {
        orientation = HORIZONTAL
        setBackgroundColor(ContextCompat.getColor(context, R.color.editor_bg))

        gutterView = LineNumberGutterView(context).apply {
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT)
        }
        val editorContainer = FrameLayout(context).apply {
            layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
        }
        codeEditText = InnerCodeEditText(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val scrollbarWidth = (24 * resources.displayMetrics.density).toInt()
        verticalScrollbar = VerticalFastScrollbarView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                scrollbarWidth,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.END
            )
        }

        editorContainer.addView(codeEditText)
        editorContainer.addView(verticalScrollbar)

        addView(gutterView)
        addView(editorContainer)

        gutterView.attachEditor(codeEditText) { lineStartOffsets }
        verticalScrollbar.attachToEditText(codeEditText)

        codeEditText.setOnScrollChangeListener { _, _, _, _, _ ->
            gutterView.invalidate()
            verticalScrollbar.notifyScrollChanged()
            if (needsViewportHighlight()) {
                scheduleHighlight(SCROLL_HIGHLIGHT_DEBOUNCE_MS)
            }
        }

        codeEditText.onSelectionListener = { selStart ->
            updateCursorPosition(selStart)
            gutterView.invalidate()
        }

        codeEditText.attachPinchZoom(
            getFontSize = { currentFontSizeSp },
            onZoomStart = { isPinchZooming = true },
            onZoomStep = { liveSize -> setFontSizeSp(liveSize, fromPinch = true) },
            onZoomFinished = { finalSize ->
                isPinchZooming = false
                val rounded = finalSize.roundToInt().toFloat().coerceIn(8f, 32f)
                setFontSizeSp(rounded, fromPinch = true)
                listener?.onFontSizeChanged(rounded)
            }
        )

        codeEditText.onTapToEditListener = {
            if (!isReadOnlyMode) {
                activateKeyboardForEditing()
            }
        }

        setupTextWatcherAndFilters()
        setFontSizeSp(14f)
        setWordWrap(true)
    }

    fun setEditorStateListener(stateListener: EditorStateListener?) {
        listener = stateListener
    }

    fun setDocumentContent(
        content: String,
        editorLanguage: EditorLanguage,
        readOnly: Boolean,
        cursorOffset: Int = 0,
        savedDirtyOverride: Boolean? = null
    ) {
        language = editorLanguage
        isProgrammaticChange = true
        undoRedoManager.clear()
        findReplaceEngine.findAll("", "", FindOptions())
        findQuery = ""

        codeEditText.setText(content)
        savedTextHash = if (savedDirtyOverride == true) {
            content.hashCode() xor 0x1337
        } else {
            content.hashCode()
        }
        rebuildLineOffsets(content)
        setReadOnly(readOnly)
        // Always keep soft keyboard hidden when initially opening a file;
        // keyboard only opens when the user actively taps/enters edit mode.
        hideKeyboard()
        val safeCursor = cursorOffset.coerceIn(0, content.length)
        codeEditText.setSelection(safeCursor)
        isProgrammaticChange = false

        gutterView.updateGutterWidth(lineStartOffsets.size)
        gutterView.invalidate()
        verticalScrollbar.notifyContentChanged()
        invalidateHighlighting()
        applyViewportHighlight()
        updateCursorPosition(safeCursor)
        notifyModified()
    }

    fun getCursorOffset(): Int = codeEditText.selectionStart.coerceAtLeast(0)

    fun markSaved() {
        savedTextHash = getTextString().hashCode()
        notifyModified()
    }

    fun hasUnsavedChanges(): Boolean = getTextString().hashCode() != savedTextHash

    fun getTextString(): String = codeEditText.text?.toString() ?: ""

    fun getLineCountTotal(): Int = lineStartOffsets.size

    fun setLanguage(editorLanguage: EditorLanguage) {
        if (language == editorLanguage) return
        language = editorLanguage
        invalidateHighlighting()
        applyViewportHighlight()
    }

    fun setReadOnly(readOnly: Boolean) {
        isReadOnlyMode = readOnly
        codeEditText.isCursorVisible = !readOnly
        if (readOnly) {
            hideKeyboard()
        }
    }

    fun activateKeyboardForEditing() {
        if (isReadOnlyMode) return
        codeEditText.showSoftInputOnFocus = true
        codeEditText.requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(codeEditText, InputMethodManager.SHOW_IMPLICIT)
    }

    fun hideKeyboard() {
        codeEditText.showSoftInputOnFocus = false
        codeEditText.clearFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }

    fun isReadOnly(): Boolean = isReadOnlyMode

    fun setIndentSize(size: Int) {
        indentSize = size.coerceIn(2, 8)
    }

    fun setWordWrap(enabled: Boolean) {
        if (wordWrapInitialized && isWordWrapEnabled == enabled) return
        wordWrapInitialized = true
        isWordWrapEnabled = enabled
        codeEditText.isHorizontalScrollEnabled = !enabled
        codeEditText.setHorizontallyScrolling(!enabled)
        if (enabled) {
            codeEditText.scrollTo(0, codeEditText.scrollY)
        }
        codeEditText.requestLayout()
        gutterView.post {
            gutterView.invalidate()
            verticalScrollbar.notifyContentChanged()
            invalidateHighlighting()
            applyViewportHighlight()
        }
    }

    fun setFontSizeSp(sizeSp: Float, fromPinch: Boolean = false) {
        if (!fromPinch && isPinchZooming) return
        val clamped = sizeSp.coerceIn(8f, 32f)
        if (abs(currentFontSizeSp - clamped) < 0.05f && codeEditText.textSize > 0f) {
            return
        }
        currentFontSizeSp = clamped
        codeEditText.setTextSize(TypedValue.COMPLEX_UNIT_SP, clamped)
        gutterView.setFontSizeSp(clamped)
        gutterView.updateGutterWidth(lineStartOffsets.size)
        gutterView.invalidate()
        verticalScrollbar.notifyContentChanged()
        invalidateHighlighting()
        scheduleHighlight(EDIT_HIGHLIGHT_DEBOUNCE_MS)
    }

    fun setShowLineNumbers(show: Boolean) {
        if (lineNumbersInitialized && isLineNumbersVisible == show) return
        lineNumbersInitialized = true
        isLineNumbersVisible = show
        gutterView.visibility = if (show) View.VISIBLE else View.GONE
    }

    fun setAutoIndent(enabled: Boolean) {
        isAutoIndentEnabled = enabled
    }

    fun canUndo(): Boolean = !isReadOnlyMode && undoRedoManager.canUndo
    fun canRedo(): Boolean = !isReadOnlyMode && undoRedoManager.canRedo

    fun undo() {
        if (isReadOnlyMode) return
        val editable = codeEditText.text ?: return
        isProgrammaticChange = true
        val newCursor = undoRedoManager.undo(editable)
        isProgrammaticChange = false
        if (newCursor != null) {
            codeEditText.setSelection(newCursor)
            onContentStructureChanged(editable)
        }
    }

    fun redo() {
        if (isReadOnlyMode) return
        val editable = codeEditText.text ?: return
        isProgrammaticChange = true
        val newCursor = undoRedoManager.redo(editable)
        isProgrammaticChange = false
        if (newCursor != null) {
            codeEditText.setSelection(newCursor)
            onContentStructureChanged(editable)
        }
    }

    fun selectAllText() {
        codeEditText.requestFocus()
        codeEditText.selectAll()
    }

    fun copySelection(): Boolean {
        val text = codeEditText.text ?: return false
        val start = codeEditText.selectionStart.coerceAtLeast(0)
        val end = codeEditText.selectionEnd.coerceAtLeast(0)
        val selected = if (start != end) {
            text.subSequence(minOf(start, end), maxOf(start, end)).toString()
        } else {
            text.toString()
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("TextPad", selected))
        return true
    }

    fun cutSelection(): Boolean {
        if (isReadOnlyMode) return false
        val editable = codeEditText.text ?: return false
        val start = minOf(codeEditText.selectionStart, codeEditText.selectionEnd).coerceAtLeast(0)
        val end = maxOf(codeEditText.selectionStart, codeEditText.selectionEnd).coerceAtLeast(0)
        if (start == end) return false
        copySelection()
        editable.delete(start, end)
        return true
    }

    fun pasteFromClipboard(): Boolean {
        if (isReadOnlyMode) return false
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip ?: return false
        if (clip.itemCount == 0) return false
        val pasteText = clip.getItemAt(0).coerceToText(context)?.toString() ?: return false
        val editable = codeEditText.text ?: return false
        val start = minOf(codeEditText.selectionStart, codeEditText.selectionEnd).coerceAtLeast(0)
        val end = maxOf(codeEditText.selectionStart, codeEditText.selectionEnd).coerceAtLeast(0)
        editable.replace(start, end, pasteText)
        return true
    }

    fun find(query: String, options: FindOptions) {
        findQuery = query
        findOptions = options
        val matches = findReplaceEngine.findAll(getTextString(), query, options)
        if (matches.isNotEmpty()) {
            val match = findReplaceEngine.jumpToNearestFromCursor(codeEditText.selectionStart.coerceAtLeast(0))
            if (match != null) {
                revealRange(match)
            }
        }
        invalidateHighlighting()
        applyViewportHighlight()
        listener?.onFindStateChanged(matches.size, findReplaceEngine.currentIndex)
    }

    fun nextMatch() {
        val match = findReplaceEngine.nextMatch() ?: return
        revealRange(match)
        invalidateHighlighting()
        applyViewportHighlight()
        listener?.onFindStateChanged(findReplaceEngine.matches.size, findReplaceEngine.currentIndex)
    }

    fun prevMatch() {
        val match = findReplaceEngine.prevMatch() ?: return
        revealRange(match)
        invalidateHighlighting()
        applyViewportHighlight()
        listener?.onFindStateChanged(findReplaceEngine.matches.size, findReplaceEngine.currentIndex)
    }

    fun clearFind() {
        findQuery = ""
        findReplaceEngine.findAll("", "", FindOptions())
        invalidateHighlighting()
        applyViewportHighlight()
        listener?.onFindStateChanged(0, -1)
    }

    fun replaceCurrent(replacement: String): Boolean {
        if (isReadOnlyMode) return false
        val editable = codeEditText.text ?: return false
        val match = findReplaceEngine.currentMatch() ?: return false
        val start = match.first.coerceIn(0, editable.length)
        val end = (match.last + 1).coerceIn(start, editable.length)
        editable.replace(start, end, replacement)
        codeEditText.setSelection((start + replacement.length).coerceIn(0, editable.length))
        find(findQuery, findOptions)
        return true
    }

    fun replaceAll(query: String, replacement: String, options: FindOptions): Int {
        if (isReadOnlyMode || query.isEmpty()) return 0
        val editable = codeEditText.text ?: return 0
        val matches = findReplaceEngine.findAll(editable, query, options)
        if (matches.isEmpty()) return 0

        val builder = StringBuilder(editable.length)
        var lastEnd = 0
        for (range in matches) {
            builder.append(editable, lastEnd, range.first)
            builder.append(replacement)
            lastEnd = range.last + 1
        }
        builder.append(editable, lastEnd, editable.length)

        val previousText = editable.toString()
        val replacedText = builder.toString()
        isProgrammaticChange = true
        undoRedoManager.recordEdit(0, previousText, replacedText)
        editable.replace(0, editable.length, replacedText)
        isProgrammaticChange = false

        onContentStructureChanged(editable)
        find(query, options)
        return matches.size
    }

    private fun revealRange(range: IntRange) {
        val len = codeEditText.text?.length ?: 0
        val start = range.first.coerceIn(0, len)
        val end = (range.last + 1).coerceIn(start, len)
        codeEditText.setSelection(start, end)
        val layout = codeEditText.layout ?: return
        val line = layout.getLineForOffset(start)
        val y = layout.getLineTop(line) - codeEditText.height / 3
        codeEditText.scrollTo(codeEditText.scrollX, max(0, y))
        codeEditText.invalidate()
    }

    private fun setupTextWatcherAndFilters() {
        // Block edits when Read-Only without breaking text selection
        val readOnlyFilter = InputFilter { _, _, _, dest, dstart, dend ->
            if (isReadOnlyMode && !isProgrammaticChange) {
                dest.subSequence(dstart, dend)
            } else {
                null
            }
        }
        codeEditText.filters = arrayOf(readOnlyFilter)

        var deletedBeforeChange = ""
        var changeStartOffset = 0
        var pendingAutoIndentPos = -1
        var pendingAutoIndentText = ""

        codeEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                if (isProgrammaticChange || undoRedoManager.isApplyingHistory || s == null) return
                changeStartOffset = start
                deletedBeforeChange = if (count > 0) {
                    s.subSequence(start, (start + count).coerceAtMost(s.length)).toString()
                } else {
                    ""
                }
            }

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (isProgrammaticChange || undoRedoManager.isApplyingHistory || s == null) return
                val inserted = if (count > 0) {
                    s.subSequence(start, (start + count).coerceAtMost(s.length)).toString()
                } else {
                    ""
                }
                undoRedoManager.recordEdit(changeStartOffset, deletedBeforeChange, inserted)

                if (isAutoIndentEnabled && inserted == "\n") {
                    val indent = computeAutoIndent(s, start)
                    if (indent.isNotEmpty()) {
                        pendingAutoIndentPos = start + 1
                        pendingAutoIndentText = indent
                    }
                }
            }

            override fun afterTextChanged(s: Editable?) {
                if (s == null) return
                if (pendingAutoIndentPos >= 0 && pendingAutoIndentText.isNotEmpty()) {
                    val pos = pendingAutoIndentPos.coerceIn(0, s.length)
                    val indent = pendingAutoIndentText
                    pendingAutoIndentPos = -1
                    pendingAutoIndentText = ""
                    isProgrammaticChange = true
                    undoRedoManager.recordEdit(pos, "", indent)
                    s.insert(pos, indent)
                    isProgrammaticChange = false
                }
                if (!isProgrammaticChange && !undoRedoManager.isApplyingHistory) {
                    onContentStructureChanged(s)
                }
            }
        })
    }

    private fun computeAutoIndent(text: CharSequence, newlineIndex: Int): String {
        val lineStart = text.lastIndexOf('\n', (newlineIndex - 1).coerceAtLeast(0))
            .let { if (it < 0) 0 else it + 1 }
        if (newlineIndex <= lineStart) return ""
        val prevLine = text.subSequence(lineStart, newlineIndex).toString()
        val leading = buildString {
            for (ch in prevLine) {
                if (ch == ' ' || ch == '\t') append(ch) else break
            }
        }
        val trimmed = prevLine.trimEnd()
        val needsExtra = trimmed.endsWith("{") || trimmed.endsWith(":") ||
            trimmed.endsWith("[") || trimmed.endsWith("(")
        return if (needsExtra) "$leading${" ".repeat(indentSize)}" else leading
    }

    private fun onContentStructureChanged(editable: Editable) {
        rebuildLineOffsets(editable)
        gutterView.updateGutterWidth(lineStartOffsets.size)
        gutterView.invalidate()
        verticalScrollbar.notifyContentChanged()
        updateCursorPosition(codeEditText.selectionStart.coerceAtLeast(0))
        notifyModified()
        invalidateHighlighting()
        scheduleHighlight(EDIT_HIGHLIGHT_DEBOUNCE_MS)
        if (findQuery.isNotEmpty()) {
            findReplaceEngine.findAll(editable, findQuery, findOptions)
            listener?.onFindStateChanged(findReplaceEngine.matches.size, findReplaceEngine.currentIndex)
        }
    }

    private fun notifyModified() {
        listener?.onTextModified(
            isDirty = hasUnsavedChanges(),
            canUndo = canUndo(),
            canRedo = canRedo()
        )
    }

    private fun rebuildLineOffsets(text: CharSequence) {
        var capacity = max(64, lineStartOffsets.size)
        var offsets = IntArray(capacity)
        var count = 0
        offsets[count++] = 0
        for (i in 0 until text.length) {
            if (text[i] == '\n') {
                if (count == capacity) {
                    capacity *= 2
                    offsets = offsets.copyOf(capacity)
                }
                offsets[count++] = i + 1
            }
        }
        lineStartOffsets = offsets.copyOf(count)
    }

    private fun updateCursorPosition(offset: Int) {
        val safeOffset = offset.coerceIn(0, codeEditText.text?.length ?: 0)
        val lineIdx = findLineIndexForOffset(safeOffset)
        val lineStart = lineStartOffsets[lineIdx]
        val col = (safeOffset - lineStart) + 1
        listener?.onCursorChanged(lineIdx + 1, col)
    }

    private fun findLineIndexForOffset(offset: Int): Int {
        var low = 0
        var high = lineStartOffsets.lastIndex
        while (low <= high) {
            val mid = (low + high) ushr 1
            val start = lineStartOffsets[mid]
            if (start <= offset) {
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return high.coerceAtLeast(0)
    }

    private fun invalidateHighlighting() {
        highlightDirty = true
        highlightedStart = -1
        highlightedEnd = -1
    }

    private fun scheduleHighlight(delayMs: Long = EDIT_HIGHLIGHT_DEBOUNCE_MS) {
        removeCallbacks(highlightRunnable)
        postDelayed(highlightRunnable, delayMs)
    }

    private fun getViewportOffsetWindow(editableLength: Int): Pair<Int, Int> {
        val layout = codeEditText.layout
        return if (layout != null && codeEditText.height > 0) {
            val scrollY = codeEditText.scrollY
            val firstVisLine = layout.getLineForVertical(max(0, scrollY - 200))
            val lastVisLine = layout.getLineForVertical(scrollY + codeEditText.height + 200)
            layout.getLineStart(firstVisLine) to layout.getLineEnd(lastVisLine)
        } else {
            0 to editableLength.coerceAtMost(4000)
        }
    }

    private fun needsViewportHighlight(): Boolean {
        val editable = codeEditText.text ?: return false
        if (highlightDirty || highlightedStart < 0) return true
        if (editable.length <= FULL_HIGHLIGHT_CHAR_LIMIT) return false
        val (visStart, visEnd) = getViewportOffsetWindow(editable.length)
        val minSafe = (highlightedStart + HIGHLIGHT_RETRIGGER_MARGIN).coerceAtLeast(0)
        val maxSafe = (highlightedEnd - HIGHLIGHT_RETRIGGER_MARGIN).coerceAtMost(editable.length)
        return (visStart > 0 && visStart < minSafe) || (visEnd < editable.length && visEnd > maxSafe)
    }

    private fun applyViewportHighlight() {
        val editable = codeEditText.text ?: return
        if (editable.length <= FULL_HIGHLIGHT_CHAR_LIMIT) {
            if (!highlightDirty && highlightedStart == 0 && highlightedEnd == editable.length) return
            highlighter.highlightEditableRange(
                editable = editable,
                language = language,
                startOffset = 0,
                endOffset = editable.length,
                findMatches = findReplaceEngine.matches,
                currentMatchIndex = findReplaceEngine.currentIndex
            )
            highlightedStart = 0
            highlightedEnd = editable.length
            highlightDirty = false
            return
        }

        val (visStart, visEnd) = getViewportOffsetWindow(editable.length)
        if (!highlightDirty && highlightedStart >= 0 &&
            visStart >= highlightedStart && visEnd <= highlightedEnd
        ) {
            return
        }

        val startOffset = (visStart - HIGHLIGHT_VIEWPORT_BUFFER).coerceAtLeast(0)
        val endOffset = (visEnd + HIGHLIGHT_VIEWPORT_BUFFER).coerceAtMost(editable.length)

        // Expand slightly to whole lines so tokens aren't split mid-line
        val lineAlignedStart = editable.lastIndexOf('\n', (startOffset - 1).coerceAtLeast(0))
            .let { if (it < 0) 0 else it + 1 }
        val lineAlignedEnd = editable.indexOf('\n', endOffset)
            .let { if (it < 0) editable.length else it }

        highlighter.highlightEditableRange(
            editable = editable,
            language = language,
            startOffset = lineAlignedStart,
            endOffset = lineAlignedEnd,
            findMatches = findReplaceEngine.matches,
            currentMatchIndex = findReplaceEngine.currentIndex
        )
        highlightedStart = lineAlignedStart
        highlightedEnd = lineAlignedEnd
        highlightDirty = false
    }

    private class InnerCodeEditText(context: Context) : AppCompatEditText(context) {

        var onSelectionListener: ((Int) -> Unit)? = null
        var onTapToEditListener: (() -> Unit)? = null
        var isHorizontalScrollEnabled: Boolean = false

        private var scaleGestureDetector: ScaleGestureDetector? = null
        private var cancelledSingleTouchForPinch = false

        private val overScroller = OverScroller(context)
        private val baseFriction = ViewConfiguration.getScrollFriction()
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private val minFlingVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity
        private val maxFlingVelocity = ViewConfiguration.get(context).scaledMaximumFlingVelocity
        private var velocityTracker: VelocityTracker? = null
        private var downX = 0f
        private var downY = 0f
        private var isDraggingScroll = false

        private val flingRunnable = object : Runnable {
            override fun run() {
                if (overScroller.computeScrollOffset()) {
                    scrollTo(overScroller.currX, overScroller.currY)
                    awakenScrollBars()
                    postOnAnimation(this)
                }
            }
        }

        private val activeLinePaint = Paint().apply {
            color = ContextCompat.getColor(context, R.color.editor_active_line)
            style = Paint.Style.FILL
        }

        init {
            background = null
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            showSoftInputOnFocus = false
            setTextColor(ContextCompat.getColor(context, R.color.editor_text))
            highlightColor = ContextCompat.getColor(context, R.color.editor_selection)
            val padH = (12 * resources.displayMetrics.density).toInt()
            val padEnd = (18 * resources.displayMetrics.density).toInt()
            val padV = (10 * resources.displayMetrics.density).toInt()
            setPadding(padH, padV, padEnd, padV * 3)
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
            }
        }

        fun attachPinchZoom(
            getFontSize: () -> Float,
            onZoomStart: () -> Unit,
            onZoomStep: (Float) -> Unit,
            onZoomFinished: (Float) -> Unit
        ) {
            var workingSize = getFontSize()
            scaleGestureDetector = ScaleGestureDetector(
                context,
                object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                        workingSize = getFontSize()
                        onZoomStart()
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }

                    override fun onScale(detector: ScaleGestureDetector): Boolean {
                        val nextSize = (workingSize * detector.scaleFactor).coerceIn(8f, 32f)
                        workingSize = nextSize
                        onZoomStep(nextSize)
                        return true
                    }

                    override fun onScaleEnd(detector: ScaleGestureDetector) {
                        parent?.requestDisallowInterceptTouchEvent(false)
                        onZoomFinished(workingSize)
                    }
                }
            )
        }

        @Suppress("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val detector = scaleGestureDetector
            detector?.onTouchEvent(event)
            if (event.pointerCount >= 2 || detector?.isInProgress == true) {
                abortFling()
                if (!cancelledSingleTouchForPinch) {
                    cancelledSingleTouchForPinch = true
                    val cancel = MotionEvent.obtain(event).apply {
                        action = MotionEvent.ACTION_CANCEL
                    }
                    super.onTouchEvent(cancel)
                    cancel.recycle()
                }
                return true
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    abortFling()
                    downX = event.x
                    downY = event.y
                    isDraggingScroll = false
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain()?.apply { addMovement(event) }
                }

                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    if (!isDraggingScroll && hypot(event.x - downX, event.y - downY) > touchSlop) {
                        isDraggingScroll = true
                    }
                }

                MotionEvent.ACTION_UP -> {
                    velocityTracker?.addMovement(event)
                    velocityTracker?.computeCurrentVelocity(1000, maxFlingVelocity.toFloat())
                    val vx = velocityTracker?.xVelocity ?: 0f
                    val vy = velocityTracker?.yVelocity ?: 0f
                    velocityTracker?.recycle()
                    velocityTracker = null

                    val wasCancelledForPinch = cancelledSingleTouchForPinch
                    cancelledSingleTouchForPinch = false

                    if (isDraggingScroll && !hasSelection() &&
                        (abs(vx) > minFlingVelocity || abs(vy) > minFlingVelocity)
                    ) {
                        val cancel = MotionEvent.obtain(event).apply {
                            action = MotionEvent.ACTION_CANCEL
                        }
                        super.onTouchEvent(cancel)
                        cancel.recycle()
                        startSmoothFling(vx, vy)
                        isDraggingScroll = false
                        return true
                    }

                    val handled = super.onTouchEvent(event)
                    if (!isDraggingScroll && !wasCancelledForPinch) {
                        onTapToEditListener?.invoke()
                    }
                    isDraggingScroll = false
                    return handled
                }

                MotionEvent.ACTION_CANCEL -> {
                    velocityTracker?.recycle()
                    velocityTracker = null
                    cancelledSingleTouchForPinch = false
                    isDraggingScroll = false
                }
            }
            return super.onTouchEvent(event)
        }

        private fun abortFling() {
            removeCallbacks(flingRunnable)
            if (!overScroller.isFinished) {
                overScroller.abortAnimation()
            }
        }

        private fun startSmoothFling(velocityX: Float, velocityY: Float) {
            val l = layout ?: return
            val contentHeight = l.height + totalPaddingTop + totalPaddingBottom
            val maxY = max(0, contentHeight - height)
            val maxX = if (isHorizontalScrollEnabled) computeMaxScrollX(l) else 0
            val initVx = if (maxX > 0 && abs(velocityX) > minFlingVelocity) {
                (-velocityX).roundToInt()
            } else {
                0
            }
            val initVy = if (maxY > 0 && abs(velocityY) > minFlingVelocity) {
                (-velocityY).roundToInt()
            } else {
                0
            }
            if (initVx == 0 && initVy == 0) return

            overScroller.setFriction(baseFriction)
            overScroller.fling(scrollX, scrollY, initVx, initVy, 0, maxX, 0, maxY)
            postOnAnimation(flingRunnable)
        }

        private fun computeMaxScrollX(textLayout: android.text.Layout): Int {
            val lineCount = textLayout.lineCount
            if (lineCount <= 0) return 0
            val firstVis = textLayout.getLineForVertical(max(0, scrollY - totalPaddingTop))
            val lastVis = textLayout.getLineForVertical(max(0, scrollY + height - totalPaddingTop))
            val startLine = max(0, firstVis - 20)
            val endLine = minOf(lineCount - 1, lastVis + 20)
            var widest = 0f
            for (line in startLine..endLine) {
                val r = textLayout.getLineRight(line)
                if (r > widest) widest = r
            }
            val available = (width - totalPaddingLeft - totalPaddingRight).coerceAtLeast(1)
            return max(0, (widest - available).roundToInt())
        }

        override fun onDetachedFromWindow() {
            abortFling()
            velocityTracker?.recycle()
            velocityTracker = null
            super.onDetachedFromWindow()
        }

        override fun onSelectionChanged(selStart: Int, selEnd: Int) {
            super.onSelectionChanged(selStart, selEnd)
            onSelectionListener?.invoke(selStart)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val layout = layout
            if (layout != null && selectionStart >= 0) {
                val activeVisualLine = layout.getLineForOffset(selectionStart.coerceAtMost(length()))
                val top = layout.getLineTop(activeVisualLine) + totalPaddingTop.toFloat()
                val bottom = layout.getLineBottom(activeVisualLine) + totalPaddingTop.toFloat()
                val left = scrollX.toFloat()
                val right = (scrollX + width).toFloat()
                canvas.drawRect(left, top, right, bottom, activeLinePaint)
            }
            super.onDraw(canvas)
        }
    }

    private class LineNumberGutterView(context: Context) : View(context) {

        private var editor: InnerCodeEditText? = null
        private var lineOffsetsProvider: () -> IntArray = { intArrayOf(0) }
        private var digitCount: Int = 3

        private val bgPaint = Paint().apply {
            color = ContextCompat.getColor(context, R.color.editor_gutter_bg)
            style = Paint.Style.FILL
        }

        private val dividerPaint = Paint().apply {
            color = ContextCompat.getColor(context, R.color.editor_gutter_divider)
            strokeWidth = resources.displayMetrics.density
        }

        private val activeBgPaint = Paint().apply {
            color = ContextCompat.getColor(context, R.color.editor_active_line)
            style = Paint.Style.FILL
        }

        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(context, R.color.editor_line_number)
            typeface = Typeface.MONOSPACE
            textAlign = Paint.Align.RIGHT
        }

        private val activeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(context, R.color.editor_line_number_active)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.RIGHT
        }

        fun attachEditor(editText: InnerCodeEditText, provider: () -> IntArray) {
            editor = editText
            lineOffsetsProvider = provider
        }

        fun setFontSizeSp(sizeSp: Float) {
            val px = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                (sizeSp * 0.88f).coerceAtLeast(9f),
                resources.displayMetrics
            )
            textPaint.textSize = px
            activeTextPaint.textSize = px
        }

        fun updateGutterWidth(totalLines: Int) {
            val newDigits = totalLines.toString().length.coerceAtLeast(3)
            if (newDigits != digitCount || layoutParams.width == ViewGroup.LayoutParams.WRAP_CONTENT) {
                digitCount = newDigits
                val sample = "9".repeat(digitCount)
                val pad = (16 * resources.displayMetrics.density).toInt()
                val desiredWidth = (textPaint.measureText(sample) + pad).toInt()
                layoutParams = layoutParams.apply { width = desiredWidth }
                requestLayout()
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val sample = "9".repeat(digitCount)
            val pad = (16 * resources.displayMetrics.density).toInt()
            val desiredWidth = (textPaint.measureText(sample) + pad).toInt()
            val height = MeasureSpec.getSize(heightMeasureSpec)
            setMeasuredDimension(desiredWidth, height)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

            val editText = editor ?: return
            val layout = editText.layout ?: return
            val text = editText.text ?: return
            val scrollY = editText.scrollY
            val padTop = editText.totalPaddingTop
            val lineOffsets = lineOffsetsProvider()

            val firstVis = layout.getLineForVertical(max(0, scrollY - padTop))
            val lastVis = layout.getLineForVertical(max(0, scrollY + height - padTop))
            val cursorPos = editText.selectionStart.coerceIn(0, text.length)
            val activeLogicalLine = binarySearchLine(lineOffsets, cursorPos)
            val rightX = width - (8 * resources.displayMetrics.density)

            var logicalLine = if (firstVis <= lastVis) {
                binarySearchLine(lineOffsets, layout.getLineStart(firstVis))
            } else {
                0
            }

            for (visLine in firstVis..lastVis) {
                val lineStart = layout.getLineStart(visLine)
                val isLogicalStart = visLine == 0 || (lineStart > 0 && text[lineStart - 1] == '\n')
                if (visLine > firstVis && isLogicalStart) {
                    logicalLine++
                }
                val top = (layout.getLineTop(visLine) + padTop - scrollY).toFloat()
                val bottom = (layout.getLineBottom(visLine) + padTop - scrollY).toFloat()
                val baseline = (layout.getLineBaseline(visLine) + padTop - scrollY).toFloat()

                val isActive = logicalLine == activeLogicalLine
                if (isActive) {
                    canvas.drawRect(0f, top, width.toFloat(), bottom, activeBgPaint)
                }

                if (isLogicalStart) {
                    val paint = if (isActive) activeTextPaint else textPaint
                    canvas.drawText((logicalLine + 1).toString(), rightX, baseline, paint)
                }
            }

            canvas.drawLine(
                width - dividerPaint.strokeWidth / 2f,
                0f,
                width - dividerPaint.strokeWidth / 2f,
                height.toFloat(),
                dividerPaint
            )
        }

        private fun binarySearchLine(offsets: IntArray, charOffset: Int): Int {
            var low = 0
            var high = offsets.lastIndex
            while (low <= high) {
                val mid = (low + high) ushr 1
                if (offsets[mid] <= charOffset) {
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            return high.coerceAtLeast(0)
        }
    }

    companion object {
        private const val FULL_HIGHLIGHT_CHAR_LIMIT = 24_000
        private const val HIGHLIGHT_VIEWPORT_BUFFER = 4_000
        private const val HIGHLIGHT_RETRIGGER_MARGIN = 400
        private const val SCROLL_HIGHLIGHT_DEBOUNCE_MS = 120L
        private const val EDIT_HIGHLIGHT_DEBOUNCE_MS = 32L
    }
}
