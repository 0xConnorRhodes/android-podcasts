package com.connor.podcasts.player

import com.connor.podcasts.player.StallWatch.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A READY + isPlaying player whose playhead crawls is a stalled audio
 *  sink; the 2026-12-03 session ran 16 s of media in 54 s of wall time and
 *  nothing recorded it. */
class StallWatchTest {
    private val watch = StallWatch(windowMs = 15_000L)

    /** Feed 500 ms ticks for [seconds], the playhead following [mediaAt]. */
    private fun run(seconds: Int, speed: Float = 1f, mediaAt: (wallMs: Long) -> Long): List<Event> =
        (0..seconds * 2).mapNotNull { i ->
            val wallMs = i * 500L
            watch.onTick(mediaAt(wallMs), playing = true, speed = speed, nowElapsedMs = wallMs)?.event
        }

    @Test
    fun `healthy playback never reports`() {
        val events = run(45) { it }
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun `a playhead at a third of real time reports one stall, then one recovery`() {
        // 15 s wall (first window): 5 s of media -> stalled. Second window
        // still slow: no second report. Then full speed: recovered. Then
        // quiet.
        val events = run(60) { wallMs -> if (wallMs <= 30_000) wallMs / 3 else 10_000 + (wallMs - 30_000) }
        assertEquals(listOf(Event.STALLED, Event.RECOVERED), events)
    }

    @Test
    fun `speed scales the expectation`() {
        // At 2x, 15 s of wall time should advance 30 s of media: 20 s is
        // fine, 10 s is a stall.
        assertNull(watch.onTick(0, true, 2f, 0))
        assertNull(watch.onTick(20_000L, true, 2f, 15_000))
        val slow = StallWatch(windowMs = 15_000L)
        assertNull(slow.onTick(0, true, 2f, 0))
        assertEquals(Event.STALLED, slow.onTick(10_000L, true, 2f, 15_000)?.event)
    }

    @Test
    fun `a suppressed or buffering player closes the window and reports nothing`() {
        assertNull(watch.onTick(100_000L, true, 1f, 0))
        // Transient focus loss: playWhenReady still set, position frozen.
        assertNull(watch.onTick(100_000L, false, 1f, 5_000))
        assertNull(watch.onTick(100_000L, false, 1f, 60_000))
        // Resumed: the window starts over, so the frozen minute never reads
        // as a stall.
        assertNull(watch.onTick(100_000L, true, 1f, 60_000))
        assertNull(watch.onTick(107_500L, true, 1f, 67_500))
        assertNull(watch.onTick(115_000L, true, 1f, 75_000))
    }

    @Test
    fun `a seek re-anchors silently`() {
        assertNull(watch.onTick(100_000L, true, 1f, 0))
        // Back 30 s ten seconds in: not a stall, not a recovery.
        assertNull(watch.onTick(70_000L, true, 1f, 10_000))
        assertNull(watch.onTick(75_000L, true, 1f, 15_000))
        assertNull(watch.onTick(85_000L, true, 1f, 25_000))
    }

    @Test
    fun `a skip after a stall is not itself a recovery report`() {
        // Window 1 stalls (a quarter speed). The listener then skips 10
        // minutes: that window re-anchors on the discontinuity instead of
        // reading the jump as 600 s of media delivered in 10 s.
        val skipping = StallWatch(windowMs = 15_000L)
        var wallMs = 0L
        while (wallMs <= 15_000) {
            val event = skipping.onTick(wallMs / 4, true, 1f, wallMs)
            assertEquals(if (wallMs == 15_000L) Event.STALLED else null, event?.event)
            wallMs += 500
        }
        // Skip at 20 s, window would otherwise close at 30 s.
        assertNull(skipping.onTick(600_000L, true, 1f, 20_000))
        assertNull(skipping.onTick(602_500L, true, 1f, 25_000))
        assertNull(skipping.onTick(605_000L, true, 1f, 30_000))
        // The next full window is healthy: that is the recovery.
        assertEquals(Event.RECOVERED, skipping.onTick(620_000L, true, 1f, 35_000)?.event)
    }
}
