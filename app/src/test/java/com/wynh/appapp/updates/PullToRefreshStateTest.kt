package com.wynh.appapp.updates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PullToRefreshStateTest {

    @Test
    fun downwardPullPastThresholdTriggersRefresh() {
        val state = PullToRefreshState(touchSlopPx = 8f, thresholdPx = 72f)
        state.start(pointerId = 1, x = 100f, y = 100f, canPull = true)

        assertFalse(state.move(100f, 104f, canPull = true))
        assertFalse(state.isPulling)

        assertTrue(state.move(100f, 136f, canPull = true))
        assertTrue(state.isPulling)
        assertEquals(0.5f, state.progress, 0.001f)

        assertTrue(state.move(100f, 190f, canPull = true))
        assertEquals(1f, state.progress, 0.001f)

        assertTrue(state.release(canPull = true))
        assertFalse(state.isPulling)
        assertEquals(0f, state.progress, 0.001f)
    }

    @Test
    fun shortHorizontalUpwardOrCancelledPullsDoNotTrigger() {
        val state = PullToRefreshState(touchSlopPx = 8f, thresholdPx = 72f)

        // Short pull below threshold
        state.start(1, 100f, 100f, canPull = true)
        assertTrue(state.move(100f, 150f, canPull = true))
        assertFalse(state.release(canPull = true))

        // Horizontal swipe is ignored
        state.start(1, 100f, 100f, canPull = true)
        assertFalse(state.move(160f, 120f, canPull = true))
        assertFalse(state.release(canPull = true))

        // Upward scroll is ignored
        state.start(1, 100f, 100f, canPull = true)
        assertFalse(state.move(100f, 50f, canPull = true))
        assertFalse(state.release(canPull = true))

        // Cancelled pull does not trigger
        state.start(1, 100f, 100f, canPull = true)
        assertTrue(state.move(100f, 190f, canPull = true))
        state.reset()
        assertFalse(state.release(canPull = true))

        // Pulling down then sliding back up cancels the pull
        state.start(1, 100f, 100f, canPull = true)
        assertTrue(state.move(100f, 190f, canPull = true))
        assertFalse(state.move(100f, 95f, canPull = true))
        assertFalse(state.release(canPull = true))
    }

    @Test
    fun disabledOrScrolledListBlocksPull() {
        val state = PullToRefreshState(touchSlopPx = 8f, thresholdPx = 72f)

        state.start(1, 100f, 100f, canPull = false)
        assertFalse(state.move(100f, 200f, canPull = true))
        assertFalse(state.release(canPull = true))

        state.start(1, 100f, 100f, canPull = true)
        assertTrue(state.move(100f, 190f, canPull = true))
        assertFalse(state.release(canPull = false))
    }
}
