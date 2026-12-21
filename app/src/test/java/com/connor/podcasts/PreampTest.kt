package com.connor.podcasts.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The preamp standard: LoudnessEnhancer.setTargetGain takes TRUE millibels,
 * and every audio app in the fleet passes exactly that (see
 * $home_repo/apps/android/learnings/preamp-db-standard.md). A dB value is
 * interchangeable across podcasts, audiobook_player, and audio_preamp.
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

    @Test
    fun `millibel conversion rounds like audio_preamp, never truncates`() {
        assertEquals(1, Preamp.toTargetGain(0.0005f))
        assertEquals(-500, Preamp.toTargetGain(-0.5f))
    }

    @Test
    fun `player-volume scalar applies true dB attenuation`() {
        val eps = 1e-3f
        assertEquals(1f, Preamp.toPlayerVolume(0f), eps)
        assertEquals(0.891f, Preamp.toPlayerVolume(-1f), eps)
        assertEquals(0.562f, Preamp.toPlayerVolume(-5f), eps)
        assertEquals(0.316f, Preamp.toPlayerVolume(-10f), eps)
        assertEquals(0.056f, Preamp.toPlayerVolume(-25f), 0.001f)
    }

    @Test
    fun `player-volume scalar never boosts - boosts belong to the LE`() {
        assertEquals(1f, Preamp.toPlayerVolume(0.5f), 0f)
        assertEquals(1f, Preamp.toPlayerVolume(25f), 0f)
    }
}
