package com.connor.podcasts

import com.connor.podcasts.ui.isTwoFingerTap
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TwoFingerTapTest {
    @Test fun twoFingerTapQualifies() {
        assertTrue(isTwoFingerTap(2, movedBeyondSlop = false, durationMs = 80, allInBand = true))
        assertTrue(isTwoFingerTap(3, movedBeyondSlop = false, durationMs = 500, allInBand = true))
    }
    @Test fun singleFingerDoesNotQualify() {
        assertFalse(isTwoFingerTap(1, movedBeyondSlop = false, durationMs = 80, allInBand = true))
    }
    @Test fun swipeDoesNotQualify() {
        assertFalse(isTwoFingerTap(2, movedBeyondSlop = true, durationMs = 80, allInBand = true))
    }
    @Test fun holdDoesNotQualify() {
        assertFalse(isTwoFingerTap(2, movedBeyondSlop = false, durationMs = 501, allInBand = true))
    }
    @Test fun outsideBandDoesNotQualify() {
        assertFalse(isTwoFingerTap(2, movedBeyondSlop = false, durationMs = 80, allInBand = false))
    }
}
