package com.connor.podcasts.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkipPolicyTest {

    // --- skip first ------------------------------------------------------

    @Test
    fun `fresh start moves to the end of the intro`() {
        assertEquals(30_000L, SkipPolicy.startPositionMs(0, 30, 0, 600_000))
    }

    @Test
    fun `resume inside the intro moves to the end of the intro`() {
        assertEquals(30_000L, SkipPolicy.startPositionMs(12_000, 30, 0, 600_000))
    }

    @Test
    fun `resume past the intro is untouched`() {
        assertEquals(120_000L, SkipPolicy.startPositionMs(120_000, 30, 0, 600_000))
    }

    @Test
    fun `skip first off leaves the resume position`() {
        assertEquals(0L, SkipPolicy.startPositionMs(0, 0, 0, 600_000))
        assertEquals(5_000L, SkipPolicy.startPositionMs(5_000, 0, 60, 600_000))
    }

    @Test
    fun `skip first applies when the duration is unknown`() {
        assertEquals(30_000L, SkipPolicy.startPositionMs(0, 30, 60, 0))
    }

    @Test
    fun `negative values are treated as off`() {
        assertEquals(0L, SkipPolicy.startPositionMs(0, -5, -5, 600_000))
        assertNull(SkipPolicy.endThresholdMs(-5, -5, 600_000))
    }

    // --- skip last -------------------------------------------------------

    @Test
    fun `threshold is duration minus skip last`() {
        assertEquals(540_000L, SkipPolicy.endThresholdMs(30, 60, 600_000))
    }

    @Test
    fun `should finish at and past the threshold only`() {
        assertFalse(SkipPolicy.shouldFinishAt(539_999, 30, 60, 600_000))
        assertTrue(SkipPolicy.shouldFinishAt(540_000, 30, 60, 600_000))
        assertTrue(SkipPolicy.shouldFinishAt(590_000, 30, 60, 600_000))
    }

    @Test
    fun `skip last off or unknown duration never finishes early`() {
        assertNull(SkipPolicy.endThresholdMs(30, 0, 600_000))
        assertNull(SkipPolicy.endThresholdMs(30, 60, 0))
        assertFalse(SkipPolicy.shouldFinishAt(599_000, 30, 60, 0))
    }

    // --- combined guard --------------------------------------------------

    @Test
    fun `skips covering the whole episode disable both skips`() {
        // 30 + 60 = 90 s of skips on a 60 s episode: no start move, no
        // early finish, so a queue of short episodes cannot burn through
        // itself with instant finishes.
        assertEquals(0L, SkipPolicy.startPositionMs(0, 30, 60, 60_000))
        assertEquals(10_000L, SkipPolicy.startPositionMs(10_000, 30, 60, 60_000))
        assertNull(SkipPolicy.endThresholdMs(30, 60, 60_000))
        assertFalse(SkipPolicy.shouldFinishAt(59_000, 30, 60, 60_000))
    }

    @Test
    fun `skips exactly covering the episode also disable both`() {
        assertEquals(0L, SkipPolicy.startPositionMs(0, 30, 30, 60_000))
        assertNull(SkipPolicy.endThresholdMs(30, 30, 60_000))
    }

    @Test
    fun `skip first alone beyond the duration is disabled when skip last makes it cover`() {
        // first alone would start past the end; with the outro it covers
        // the episode, so the guard keeps the plain resume position.
        assertEquals(0L, SkipPolicy.startPositionMs(0, 90, 10, 60_000))
    }
}
