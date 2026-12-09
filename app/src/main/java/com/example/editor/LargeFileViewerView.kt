package com.example.editor

import android.content.Context
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.LargeFileLineIndex
import com.example.model.EditorLanguage
import com.example.ui.common.SmoothFlingHelper
import com.example.ui.common.VerticalFastScrollbarView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Virtualized RecyclerView-based viewer for large text files (>512 KB).
 * Renders only visible lines on screen with O(1) offset lookup, syntax highlighting,
 * line numbers, selectable text, and non-blocking search navigation.
 */
class LargeFileViewerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val recyclerView = RecyclerView(context)
    private val layoutManager = LinearLayoutManager(context)
    private val adapter = LineAdapter(context)
    private val verticalScrollbar = VerticalFastScrollbarView(context)
    private val flingHelper = SmoothFlingHelper(recyclerView)

    private var lineIndex: LargeFileLineIndex? = null
    private var matchedLines: List<Int> = emptyList()
    private var currentMatchPos: Int = -1
    private var currentFontSizeSp: Float = 14f
    private var isPinchZooming: Boolean = false
    private var onFontSizeChanged: ((Float) -> Unit)? = null
    private var cancelledSingleTouchForPinch = false

    private val scaleGestureDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var workingSize = 14f

            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                workingSize = currentFontSizeSp
                isPinchZooming = true
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val nextSize = (workingSize * detector.scaleFactor).coerceIn(8f, 32f)
                workingSize = nextSize
                setFontSizeSp(nextSize, fromPinch = true)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isPinchZooming = false
                val rounded = workingSize.roundToInt().toFloat().coerceIn(8f, 32f)
                setFontSizeSp(rounded, fromPinch = true)
                onFontSizeChanged?.invoke(rounded)
            }
        }
    )

    init {
        setBackgroundColor(ContextCompat.getColor(context, R.color.editor_bg))
        recyclerView.layoutManager = layoutManager
        recyclerView.adapter = adapter
        recyclerView.setHasFixedSize(false)
        recyclerView.setItemViewCacheSize(24)
        recyclerView.itemAnimator = null
        flingHelper.attach()
        addView(
            recyclerView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        val scrollbarWidth = (24 * resources.displayMetrics.density).toInt()
        addView(
            verticalScrollbar,
            LayoutParams(scrollbarWidth, LayoutParams.MATCH_PARENT, Gravity.END)
        )
        verticalScrollbar.attachToRecyclerView(recyclerView)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        scaleGestureDetector.onTouchEvent(ev)
        if (ev.pointerCount >= 2 || scaleGestureDetector.isInProgress) {
            if (!cancelledSingleTouchForPinch) {
                cancelledSingleTouchForPinch = true
                val cancel = MotionEvent.obtain(ev).apply {
                    action = MotionEvent.ACTION_CANCEL
                }
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
            }
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            cancelledSingleTouchForPinch = false
        }
        return super.dispatchTouchEvent(ev)
    }

    fun setOnFontSizeChangeListener(listener: ((Float) -> Unit)?) {
        onFontSizeChanged = listener
    }

    fun bind(index: LargeFileLineIndex, language: EditorLanguage) {
        lineIndex = index
        matchedLines = emptyList()
        currentMatchPos = -1
        adapter.setSource(index, language)
        verticalScrollbar.notifyContentChanged()
    }

    fun setFontSizeSp(sizeSp: Float, fromPinch: Boolean = false) {
        if (!fromPinch && isPinchZooming) return
        val clamped = sizeSp.coerceIn(8f, 32f)
        if (abs(currentFontSizeSp - clamped) < 0.05f) return
        currentFontSizeSp = clamped
        adapter.setFontSizeSp(clamped)
        verticalScrollbar.notifyContentChanged()
    }

    fun setShowLineNumbers(show: Boolean) {
        adapter.setShowLineNumbers(show)
    }

    fun setWordWrap(wrap: Boolean) {
        if (adapter.setWordWrap(wrap)) {
            verticalScrollbar.notifyContentChanged()
        }
    }

    fun applySearchResults(query: String, caseSensitive: Boolean, lines: List<Int>) {
        matchedLines = lines
        currentMatchPos = if (lines.isNotEmpty()) 0 else -1
        adapter.setSearchHighlight(query, !caseSensitive)
        if (currentMatchPos >= 0) {
            scrollToLine(matchedLines[currentMatchPos])
        }
    }

    fun nextMatch(): Pair<Int, Int>? {
        if (matchedLines.isEmpty()) return null
        currentMatchPos = (currentMatchPos + 1) % matchedLines.size
        scrollToLine(matchedLines[currentMatchPos])
        return currentMatchPos to matchedLines.size
    }

    fun prevMatch(): Pair<Int, Int>? {
        if (matchedLines.isEmpty()) return null
        currentMatchPos = if (currentMatchPos <= 0) matchedLines.lastIndex else currentMatchPos - 1
        scrollToLine(matchedLines[currentMatchPos])
        return currentMatchPos to matchedLines.size
    }

    fun clearSearch() {
        matchedLines = emptyList()
        currentMatchPos = -1
        adapter.setSearchHighlight("", true)
    }

    fun scrollToLine(zeroBasedLine: Int) {
        layoutManager.scrollToPositionWithOffset(zeroBasedLine.coerceAtLeast(0), 120)
        verticalScrollbar.notifyScrollChanged()
    }

    fun currentTopLineOneBased(): Int {
        return (layoutManager.findFirstVisibleItemPosition() + 1).coerceAtLeast(1)
    }

    private class LineAdapter(private val context: Context) : RecyclerView.Adapter<LineViewHolder>() {

        private var index: LargeFileLineIndex? = null
        private var language: EditorLanguage = EditorLanguage.PLAIN_TEXT
        private var fontSizeSp: Float = 14f
        private var showLineNumbers: Boolean = true
        private var wordWrap: Boolean = true
        private var searchQuery: String = ""
        private var ignoreCase: Boolean = true
        private var gutterWidthPx: Int = 96

        private val highlighter = SyntaxHighlighter(SyntaxPalette.fromContext(context))

        fun setSource(lineIndex: LargeFileLineIndex, lang: EditorLanguage) {
            if (index === lineIndex && language == lang) return
            index = lineIndex
            language = lang
            recomputeGutterWidth()
            notifyDataSetChanged()
        }

        fun setFontSizeSp(sizeSp: Float) {
            val clamped = sizeSp.coerceIn(8f, 32f)
            if (abs(fontSizeSp - clamped) < 0.05f) return
            fontSizeSp = clamped
            recomputeGutterWidth()
            notifyDataSetChanged()
        }

        fun setShowLineNumbers(show: Boolean) {
            if (showLineNumbers == show) return
            showLineNumbers = show
            notifyDataSetChanged()
        }

        fun setWordWrap(wrap: Boolean): Boolean {
            if (wordWrap == wrap) return false
            wordWrap = wrap
            notifyDataSetChanged()
            return true
        }

        fun setSearchHighlight(query: String, ignore: Boolean) {
            if (searchQuery == query && ignoreCase == ignore) return
            searchQuery = query
            ignoreCase = ignore
            notifyDataSetChanged()
        }

        private fun recomputeGutterWidth() {
            val count = index?.lineCount ?: 1
            val digits = count.toString().length.coerceAtLeast(4)
            val paint = android.graphics.Paint().apply {
                typeface = Typeface.MONOSPACE
                textSize = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP,
                    fontSizeSp * 0.88f,
                    context.resources.displayMetrics
                )
            }
            val pad = (16 * context.resources.displayMetrics.density).toInt()
            gutterWidthPx = (paint.measureText("9".repeat(digits)) + pad).toInt()
        }

        override fun getItemCount(): Int = index?.lineCount ?: 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LineViewHolder {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                )
            }
            val lineNumView = TextView(context).apply {
                typeface = Typeface.MONOSPACE
                gravity = Gravity.END or Gravity.TOP
                setBackgroundColor(ContextCompat.getColor(context, R.color.editor_gutter_bg))
                setTextColor(ContextCompat.getColor(context, R.color.editor_line_number))
                val padH = (8 * context.resources.displayMetrics.density).toInt()
                val padV = (2 * context.resources.displayMetrics.density).toInt()
                setPadding(padH, padV, padH, padV)
            }
            val contentView = TextView(context).apply {
                typeface = Typeface.MONOSPACE
                setTextColor(ContextCompat.getColor(context, R.color.editor_text))
                setTextIsSelectable(true)
                val padH = (10 * context.resources.displayMetrics.density).toInt()
                val padV = (2 * context.resources.displayMetrics.density).toInt()
                setPadding(padH, padV, padH, padV)
            }
            row.addView(lineNumView)
            row.addView(
                contentView,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            return LineViewHolder(row, lineNumView, contentView)
        }

        override fun onBindViewHolder(holder: LineViewHolder, position: Int) {
            val lineText = index?.getLine(position).orEmpty()
            if (holder.lastShowLineNumbers != showLineNumbers) {
                holder.lastShowLineNumbers = showLineNumbers
                holder.lineNumberView.visibility = if (showLineNumbers) View.VISIBLE else View.GONE
            }
            if (holder.lastGutterWidth != gutterWidthPx) {
                holder.lastGutterWidth = gutterWidthPx
                holder.lineNumberView.layoutParams = holder.lineNumberView.layoutParams.apply {
                    width = gutterWidthPx
                }
            }
            if (abs(holder.lastFontSizeSp - fontSizeSp) >= 0.05f) {
                holder.lastFontSizeSp = fontSizeSp
                holder.lineNumberView.setTextSize(TypedValue.COMPLEX_UNIT_SP, (fontSizeSp * 0.88f).coerceAtLeast(9f))
                holder.contentView.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp)
            }
            if (holder.lastWordWrap != wordWrap) {
                holder.lastWordWrap = wordWrap
                holder.contentView.setSingleLine(!wordWrap)
            }
            holder.lineNumberView.text = (position + 1).toString()
            holder.contentView.text = highlighter.highlightSingleLine(
                line = lineText,
                language = language,
                searchQuery = searchQuery,
                ignoreCase = ignoreCase
            )
        }
    }

    private class LineViewHolder(
        itemView: View,
        val lineNumberView: TextView,
        val contentView: TextView
    ) : RecyclerView.ViewHolder(itemView) {
        var lastGutterWidth: Int = -1
        var lastFontSizeSp: Float = -1f
        var lastShowLineNumbers: Boolean? = null
        var lastWordWrap: Boolean? = null
    }
}
