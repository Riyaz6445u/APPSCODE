package com.example.ui.common

import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.OverScroller
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Velocity-based smooth fling physics for RecyclerView with natural deceleration using OverScroller.
 */
class SmoothFlingHelper(private val recyclerView: RecyclerView) {

    private val scroller = OverScroller(recyclerView.context)
    private val minVelocity = ViewConfiguration.get(recyclerView.context).scaledMinimumFlingVelocity
    private val baseFriction = ViewConfiguration.getScrollFriction()

    private var lastX = 0
    private var lastY = 0
    private var attached = false

    private val flingRunnable = object : Runnable {
        override fun run() {
            if (!scroller.computeScrollOffset()) {
                return
            }
            val dx = scroller.currX - lastX
            val dy = scroller.currY - lastY
            lastX = scroller.currX
            lastY = scroller.currY

            val moveX = if (dx != 0 && recyclerView.canScrollHorizontally(dx)) dx else 0
            val moveY = if (dy != 0 && recyclerView.canScrollVertically(dy)) dy else 0

            if (moveX != 0 || moveY != 0) {
                recyclerView.scrollBy(moveX, moveY)
                recyclerView.postOnAnimation(this)
            } else if (dx == 0 && dy == 0 && !scroller.isFinished) {
                recyclerView.postOnAnimation(this)
            } else {
                scroller.abortAnimation()
            }
        }
    }

    private val touchInterceptor = object : RecyclerView.SimpleOnItemTouchListener() {
        override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN ||
                e.actionMasked == MotionEvent.ACTION_POINTER_DOWN
            ) {
                stopFling()
            }
            return false
        }
    }

    fun attach(): SmoothFlingHelper {
        if (attached) return this
        attached = true
        recyclerView.addOnItemTouchListener(touchInterceptor)
        recyclerView.onFlingListener = object : RecyclerView.OnFlingListener() {
            override fun onFling(velocityX: Int, velocityY: Int): Boolean {
                val canH = recyclerView.layoutManager?.canScrollHorizontally() == true
                val canV = recyclerView.layoutManager?.canScrollVertically() == true
                if (!canH && !canV) return false

                val vx = if (canH && abs(velocityX) >= minVelocity) velocityX else 0
                val vy = if (canV && abs(velocityY) >= minVelocity) velocityY else 0
                if (vx == 0 && vy == 0) return false

                stopFling()
                scroller.setFriction(baseFriction)
                lastX = 0
                lastY = 0
                scroller.fling(
                    0, 0,
                    vx, vy,
                    Int.MIN_VALUE, Int.MAX_VALUE,
                    Int.MIN_VALUE, Int.MAX_VALUE
                )
                recyclerView.postOnAnimation(flingRunnable)
                return true
            }
        }
        return this
    }

    fun stopFling() {
        recyclerView.removeCallbacks(flingRunnable)
        if (!scroller.isFinished) {
            scroller.abortAnimation()
        }
    }
}
