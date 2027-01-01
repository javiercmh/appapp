package com.wynh.appapp.updates

import kotlin.math.abs

/**
 * Pure state machine for the library's pull-down-to-check-updates gesture.
 * Mirrors the 72dp threshold and downward-only filtering used in LingoMage and subapps.
 */
internal class PullToRefreshState(
    private val touchSlopPx: Float,
    private val thresholdPx: Float,
) {
    private var tracking = false
    private var startX = 0f
    private var startY = 0f
    private var distancePx = 0f

    var activePointerId: Int = INVALID_POINTER
        private set

    var isPulling: Boolean = false
        private set

    val progress: Float
        get() = if (isPulling && thresholdPx > 0f) (distancePx / thresholdPx).coerceIn(0f, 1f) else 0f

    fun start(pointerId: Int, x: Float, y: Float, canPull: Boolean) {
        reset()
        if (!canPull) return
        tracking = true
        activePointerId = pointerId
        startX = x
        startY = y
    }

    /** Returns true once the gesture has been claimed as a downward pull. */
    fun move(x: Float, y: Float, canPull: Boolean): Boolean {
        if (!tracking) return false
        if (!canPull) {
            reset()
            return false
        }
        val dx = x - startX
        val dy = y - startY
        if (dy <= 0f || abs(dx) > dy) {
            reset()
            return false
        }
        if (!isPulling && dy <= touchSlopPx) return false
        isPulling = true
        distancePx = dy
        return true
    }

    /** Ends the gesture and returns true if it crossed the trigger threshold. */
    fun release(canPull: Boolean): Boolean {
        val ready = isPulling && distancePx >= thresholdPx && canPull
        reset()
        return ready
    }

    fun reset() {
        tracking = false
        activePointerId = INVALID_POINTER
        isPulling = false
        distancePx = 0f
    }

    companion object {
        const val INVALID_POINTER = -1
    }
}
