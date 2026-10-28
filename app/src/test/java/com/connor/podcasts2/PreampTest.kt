package com.connor.podcasts2.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The preamp standard: LoudnessEnhancer.setTargetGain takes TRUE millibels,
 * and every audio app in the fleet passes exactly that (see
 * $home_repo/apps/android/learnings/preamp-db-standard.md). A dB value is
 * interchangeable across podcasts2, audiobook_player, and audio_preamp.
 */
class PreampTest {
    @Test
    fun `target gain is true millibels`() {
        assertEquals(0, Preamp.toTargetGain(0f))
        assertEquals(3500, Preamp.toTargetGain(3.5f))
        assertEquals(-4000, Preamp.toTargetGain(-4f))
        assertEquals(-25000, Preamp.toTargetGain(-25f)) // slider min = true -25 dB
        assertEquals(25000, Preamp.toTargetGain(25f))
    }
}
