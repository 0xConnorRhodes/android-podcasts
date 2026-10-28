package com.connor.podcasts2.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The preamp must match the audiobook player's loudness scale exactly:
 * Decibel.milliBel passes value*100 into LoudnessEnhancer.setTargetGain,
 * so "-10 dB" there is a true -1 dB. Same math here, or a value that felt
 * fine on books feels near-silent on podcasts (the bug this pins down).
 */
class PreampTest {
    @Test
    fun `matches the audiobook player's target gain`() {
        // voice.core.playback.misc.Decibel.milliBel
        fun voiceMilliBel(value: Float) = (value * 100).toInt()

        for (db in listOf(-25f, -10f, -4f, -1f, 0f, 6f, 25f, -4.37f)) {
            assertEquals("db=$db", voiceMilliBel(db), Preamp.toTargetGain(db))
        }
    }

    @Test
    fun `slider extremes are one quarter of true millibels`() {
        assertEquals(-2500, Preamp.toTargetGain(-25f)) // true -2.5 dB, like the books app
        assertEquals(2500, Preamp.toTargetGain(25f))
    }
}
