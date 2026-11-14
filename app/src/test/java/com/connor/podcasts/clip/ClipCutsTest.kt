package com.connor.podcasts.clip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cut snapping, sample selection and timestamp rebasing ([ClipCuts]). */
class ClipCutsTest {

    // MPEG-1 Layer III at 44.1 kHz: 1152-sample frames, 26122 us apart.
    private val fd = 1152L * 1_000_000L / 44100L

    private fun timeline(n: Int) = (0 until n).map { it * fd }

    @Test
    fun `snapStart with no previous sample starts at the first`() {
        val cuts = ClipCuts(1_000_000, 2_000_000)
        assertEquals(500_000L, cuts.snapStart(null, 500_000L))
    }

    @Test
    fun `snapStart picks the nearer boundary`() {
        // 10us after prev, 40us before cur -> prev wins
        assertEquals(990_000L, ClipCuts(1_000_000, 2_000_000).snapStart(990_000L, 1_040_000L))
        // 40us after prev, 10us before cur -> cur wins
        assertEquals(1_040_000L, ClipCuts(1_030_000, 2_000_000).snapStart(990_000L, 1_040_000L))
    }

    @Test
    fun `snapStart ties go to the earlier boundary`() {
        assertEquals(990_000L, ClipCuts(1_000_000, 2_000_000).snapStart(990_000L, 1_010_000L))
    }

    @Test
    fun `last frame drops when little of it is inside the window`() {
        val cuts = ClipCuts(0, 2 * fd + fd / 4) // end a quarter into frame 2
        assertFalse(cuts.keepLastFrame(2 * fd, 3 * fd))
    }

    @Test
    fun `last frame stays when most of it is inside the window`() {
        val cuts = ClipCuts(0, 2 * fd + 3 * fd / 4)
        assertTrue(cuts.keepLastFrame(2 * fd, 3 * fd))
    }

    @Test
    fun `end cut on an exact frame boundary keeps the frame ending there`() {
        val cuts = ClipCuts(0, 2 * fd)
        // frame at fd ends exactly at endUs: zero overshoot
        assertTrue(cuts.keepLastFrame(fd, 2 * fd))
    }

    @Test
    fun `last frame ties at the frame centre keep`() {
        val cuts = ClipCuts(0, 2 * fd + fd / 2)
        assertTrue(cuts.keepLastFrame(2 * fd, 3 * fd))
    }

    @Test
    fun `select rebases to zero and is monotonic`() {
        val kept = ClipCuts(10 * fd, 30 * fd).select(timeline(100))
        assertEquals(0L, kept.first())
        assertTrue(kept.zipWithNext().all { (a, b) -> b > a })
        assertEquals(20, kept.size) // frames 10..29
        assertEquals(19 * fd, kept.last())
    }

    @Test
    fun `select start snaps back when the previous boundary is nearer`() {
        val start = 10 * fd + fd / 4
        val kept = ClipCuts(start, 20 * fd).select(timeline(100))
        assertEquals(0L, kept.first()) // base = frame 10, rebased to 0
        assertEquals(10, kept.size) // frames 10..19
        assertEquals(9 * fd, kept.last())
    }

    @Test
    fun `select keeps a mostly-inside straddling frame at the end`() {
        val kept = ClipCuts(10 * fd, 30 * fd + 3 * fd / 4).select(timeline(100))
        assertEquals(0L, kept.first()) // exact start at frame 10
        assertEquals(21, kept.size) // frames 10..30
        assertEquals(20 * fd, kept.last())
    }

    @Test
    fun `select past the end of the stream is empty`() {
        assertEquals(emptyList<Long>(), ClipCuts(1000 * fd, 2000 * fd).select(timeline(100)))
    }

    @Test
    fun `select covering everything keeps every frame`() {
        val kept = ClipCuts(0, 100 * fd).select(timeline(50))
        assertEquals(50, kept.size)
        assertEquals(0L, kept.first())
        assertEquals(49 * fd, kept.last())
    }

    @Test
    fun `select with end past the stream keeps to the last frame`() {
        val kept = ClipCuts(10 * fd, 1000 * fd).select(timeline(100))
        assertEquals(90, kept.size) // frames 10..99
        assertEquals(0L, kept.first())
    }

    @Test
    fun `select window much narrower than one frame yields nothing`() {
        // both cut points land inside frame 5: keeping frame 5 would overshoot
        // the end by a whole frame, so the nearest cut is empty
        assertEquals(emptyList<Long>(), ClipCuts(5 * fd + 100, 5 * fd + 200).select(timeline(100)))
    }
}
