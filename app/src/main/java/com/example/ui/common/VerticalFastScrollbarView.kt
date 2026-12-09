package com.example.ui.common

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Lightweight, draggable vertical scrollbar for moving smoothly up and down
 * in code/text editors and file lists.
 */
class VerticalFastScrollbarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private interface ScrollTarget {
        fun computeVerticalMetrics(): VerticalMetrics
        fun scrollToFraction(fraction: Float)
    }

    private data class VerticalMetrics(
        val offset: Int,
        val extent: Int,
        val range: Int
    ) {
        val maxOffset: Int get() = (range - extent).coerceAtLeast(0)
        val isScrollable: Boolean get() = maxOffset > 0 && extent > 0
    }

    private val density = resources.displayMetrics.density
    private val thumbIdleWidthPx = 4f * density
    private val thumbActiveWidthPx = 6.5f * density
    private val rightMarginPx = 3.5f * density
    private val minThumbHeightPx = 38f * density
    private val maxThumbHeightPx = 112f * density
    private val verticalEdgeMarginPx = 4f * density

    private val idleColor = ContextCompat.getColor(context, R.color.scrollbar_thumb_idle)
    private val activeColor = ContextCompat.getColor(context, R.color.scrollbar_thumb_active)
    private val trackColor = ContextCompat.getColor(context, R.color.scrollbar_track_active)

    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = idleColor
    }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = trackColor
    }

    private val trackRect = RectF()
    private val thumbRect = RectF()

    private var target: ScrollTarget? = null
    private var currentMetrics = VerticalMetrics(0, 0, 0)
    private var currentFraction = 0f
    private var isDragging = false
    private var isActivelyScrolling = false
    private var dragTouchOffset = 0f

    private val resetHighlightRunnable = Runnable {
        if (!isDragging) {
            isActivelyScrolling = false
            invalidate()
        }
    }

    fun attachToEditText(editText: EditText) {
        editText.isVerticalScrollBarEnabled = false
        target = object : ScrollTarget {
            override fun computeVerticalMetrics(): VerticalMetrics {
                val extent = (editText.height - editText.totalPaddingTop - editText.totalPaddingBottom)
                    .coerceAtLeast(editText.height)
                val layoutHeight = editText.layout?.height ?: 0
                val totalRange = layoutHeight + editText.totalPaddingTop + editText.totalPaddingBottom
                val maxScroll = (totalRange - editText.height).coerceAtLeast(0)
                return VerticalMetrics(
                    offset = editText.scrollY.coerceIn(0, maxScroll),
                    extent = editText.height.coerceAtLeast(extent),
                    range = totalRange
                )
            }

            override fun scrollToFraction(fraction: Float) {
                val layoutHeight = editText.layout?.height ?: return
                val totalRange = layoutHeight + editText.totalPaddingTop + editText.totalPaddingBottom
                val maxScroll = (totalRange - editText.height).coerceAtLeast(0)
                val targetY = (fraction * maxScroll).roundToInt().coerceIn(0, maxScroll)
                editText.scrollTo(editText.scrollX, targetY)
            }
        }
        editText.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            notifyContentChanged()
        }
        notifyContentChanged()
    }

    fun attachToRecyclerView(recyclerView: RecyclerView) {
        recyclerView.isVerticalScrollBarEnabled = false
        target = object : ScrollTarget {
            override fun computeVerticalMetrics(): VerticalMetrics {
                return runCatching {
                    VerticalMetrics(
                        offset = recyclerView.computeVerticalScrollOffset(),
                        extent = recyclerView.computeVerticalScrollExtent(),
                        range = recyclerView.computeVerticalScrollRange()
                    )
                }.getOrDefault(VerticalMetrics(0, 0, 0))
            }

            override fun scrollToFraction(fraction: Float) {
                runCatching {
                    if (!recyclerView.isAttachedToWindow || recyclerView.isLayoutSuppressed) return
                    val itemCount = recyclerView.adapter?.itemCount ?: 0
                    if (itemCount <= 0) return
                    val range = recyclerView.computeVerticalScrollRange()
                    val extent = recyclerView.computeVerticalScrollExtent()
                    val maxOffset = (range - extent).coerceAtLeast(0)
                    if (maxOffset <= 0) return

                    val clamped = fraction.coerceIn(0f, 1f)
                    val targetScroll = (clamped * maxOffset).roundToInt()
                    val lm = recyclerView.layoutManager as? LinearLayoutManager
                    if (lm != null && range > 0) {
                        val avgRowHeight = (range.toFloat() / itemCount.toFloat()).coerceAtLeast(1f)
                        val targetPos = (targetScroll / avgRowHeight).toInt().coerceIn(0, itemCount - 1)
                        val offsetPx = -(targetScroll - targetPos * avgRowHeight).roundToInt()
                        lm.scrollToPositionWithOffset(targetPos, offsetPx)
                    } else {
                        val current = recyclerView.computeVerticalScrollOffset()
                        recyclerView.scrollBy(0, targetScroll - current)
                    }
                }
            }
        }

        recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (!isDragging) {
                    notifyScrollChanged()
                }
            }
        })
        recyclerView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            notifyContentChanged()
        }
        notifyContentChanged()
    }

    fun notifyScrollChanged() {
        val scrollTarget = target ?: return
        currentMetrics = scrollTarget.computeVerticalMetrics()
        if (!isDragging && currentMetrics.maxOffset > 0) {
            currentFraction = (currentMetrics.offset.toFloat() / currentMetrics.maxOffset.toFloat())
                .coerceIn(0f, 1f)
        }
        isActivelyScrolling = true
        removeCallbacks(resetHighlightRunnable)
        postDelayed(resetHighlightRunnable, 1100L)
        invalidate()
    }

    fun notifyContentChanged() {
        post {
            val scrollTarget = target ?: return@post
            currentMetrics = scrollTarget.computeVerticalMetrics()
            currentFraction = if (currentMetrics.maxOffset > 0) {
                (currentMetrics.offset.toFloat() / currentMetrics.maxOffset.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val metrics = target?.computeVerticalMetrics() ?: return
        currentMetrics = metrics
        if (!metrics.isScrollable) return

        val trackTop = paddingTop + verticalEdgeMarginPx
        val trackBottom = (height - paddingBottom - verticalEdgeMarginPx).coerceAtLeast(trackTop + 1f)
        val trackHeight = (trackBottom - trackTop).coerceAtLeast(1f)

        val ratio = (metrics.extent.toFloat() / metrics.range.toFloat()).coerceIn(0.03f, 1f)
        val desiredHeight = (trackHeight * ratio)
            .coerceIn(minThumbHeightPx, maxThumbHeightPx.coerceAtMost(trackHeight * 0.65f))
        val availableTravel = (trackHeight - desiredHeight).coerceAtLeast(1f)

        val drawFraction = if (isDragging) {
            currentFraction
        } else {
            (metrics.offset.toFloat() / metrics.maxOffset.toFloat()).coerceIn(0f, 1f)
        }
        val thumbTop = trackTop + drawFraction * availableTravel
        val thumbBottom = thumbTop + desiredHeight

        val barWidth = if (isDragging) thumbActiveWidthPx else thumbIdleWidthPx
        val right = width - rightMarginPx
        val left = right - barWidth
        val radius = barWidth / 2f

        if (isDragging) {
            trackRect.set(left, trackTop, right, trackBottom)
            canvas.drawRoundRect(trackRect, radius, radius, trackPaint)
        }

        thumbPaint.color = if (isDragging || isActivelyScrolling) activeColor else idleColor
        thumbPaint.alpha = when {
            isDragging -> 255
            isActivelyScrolling -> 225
            else -> 140
        }
        thumbRect.set(left, thumbTop, right, thumbBottom)
        canvas.drawRoundRect(thumbRect, radius, radius, thumbPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val scrollTarget = target ?: return false
        val metrics = scrollTarget.computeVerticalMetrics()
        currentMetrics = metrics
        if (!metrics.isScrollable) return false

        val trackTop = paddingTop + verticalEdgeMarginPx
        val trackBottom = (height - paddingBottom - verticalEdgeMarginPx).coerceAtLeast(trackTop + 1f)
        val trackHeight = (trackBottom - trackTop).coerceAtLeast(1f)
        val ratio = (metrics.extent.toFloat() / metrics.range.toFloat()).coerceIn(0.03f, 1f)
        val thumbHeight = (trackHeight * ratio)
            .coerceIn(minThumbHeightPx, maxThumbHeightPx.coerceAtMost(trackHeight * 0.65f))
        val availableTravel = max(1f, trackHeight - thumbHeight)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                removeCallbacks(resetHighlightRunnable)
                isDragging = true
                isActivelyScrolling = true

                val currentThumbTop = trackTop + currentFraction * availableTravel
                val currentThumbBottom = currentThumbTop + thumbHeight
                val hitSlop = 16f * density
                if (event.y in (currentThumbTop - hitSlop)..(currentThumbBottom + hitSlop)) {
                    dragTouchOffset = event.y - currentThumbTop
                } else {
                    dragTouchOffset = thumbHeight / 2f
                    applyDragAt(event.y, trackTop, availableTravel, scrollTarget)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDragging) return false
                applyDragAt(event.y, trackTop, availableTravel, scrollTarget)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!isDragging) return false
                isDragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                removeCallbacks(resetHighlightRunnable)
                postDelayed(resetHighlightRunnable, 1100L)
                invalidate()
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    performClick()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun applyDragAt(
        touchY: Float,
        trackTop: Float,
        availableTravel: Float,
        scrollTarget: ScrollTarget
    ) {
        val newThumbTop = (touchY - dragTouchOffset).coerceIn(trackTop, trackTop + availableTravel)
        val fraction = ((newThumbTop - trackTop) / availableTravel).coerceIn(0f, 1f)
        currentFraction = fraction
        scrollTarget.scrollToFraction(fraction)
        invalidate()
    }
}
