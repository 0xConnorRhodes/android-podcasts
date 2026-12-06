package com.connor.podcasts.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The queue-row direction arbitration rule (QueuePage.kt): a row drag
 * may become a swipe only when it is clearly sideways-dominant
 * (|dx| > 1.73 * |dy|, within ~30 degrees of horizontal); anything
 * steeper belongs to the sheet / list.
 */
class QueueRowGestureTest {

    @Test
    fun pureHorizontalLocksHorizontal() {
        assertEquals(RowDragLock.HORIZONTAL, queueRowDragLock(100f, 0f))
        assertEquals(RowDragLock.HORIZONTAL, queueRowDragLock(-100f, 0f))
    }

    @Test
    fun pureVerticalLocksVertical() {
        assertEquals(RowDragLock.VERTICAL, queueRowDragLock(0f, 100f))
        assertEquals(RowDragLock.VERTICAL, queueRowDragLock(0f, -100f))
    }

    @Test
    fun downDominantDiagonalLocksVertical() {
        // Connor's failing gesture: a downward swipe with slight
        // sideways drift must never become a row swipe.
        assertEquals(RowDragLock.VERTICAL, queueRowDragLock(30f, 300f))
        assertEquals(RowDragLock.VERTICAL, queueRowDragLock(-45f, 200f))
        assertEquals(RowDragLock.VERTICAL, queueRowDragLock(100f, 100f))
    }

    @Test
    fun sidewaysDominantDiagonalLocksHorizontal() {
        assertEquals(RowDragLock.HORIZONTAL, queueRowDragLock(300f, 100f))
        assertEquals(RowDragLock.HORIZONTAL, queueRowDragLock(-300f, -100f))
        // Upward drift does not change the axis call: a mostly-sideways
        // drag is a row swipe in either vertical direction.
        assertEquals(RowDragLock.HORIZONTAL, queueRowDragLock(200f, -80f))
    }

    @Test
    fun boundaryIsStrict() {
        // |dx| == 1.73 * |dy| exactly is NOT horizontal-dominant.
        val dy = 100f
        val dx = dy * QUEUE_ROW_HORIZONTAL_DOMINANCE
        assertEquals(RowDragLock.VERTICAL, queueRowDragLock(dx, dy))
        assertEquals(
            RowDragLock.HORIZONTAL,
            queueRowDragLock(dx + 1f, dy)
        )
    }
}
