package com.connor.podcasts

import com.connor.podcasts.player.PlaybackPositionTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The resume-position bug (2026-11-09): saves fired during the load window
 * (the restore's own playbackParameters set) read the controller's
 * currentPosition — 0 while the timeline update was in flight, stale on
 * items that never prepared — and wrote 0 over a real stored position. The
 * tracker must substitute the intended load/seek position in exactly those
 * windows and hand through live positions once playback has started.
 */
class PlaybackPositionTrackerTest {

    @Test
    fun `pre-playback saves keep the loaded position instead of the controller's 0`() {
        val t = PlaybackPositionTracker()
        t.onLoad(3_582_765)

        // The restore's speed-set fires a save while the controller still
        // has no item (null read) and after the timeline lands (reads 0):
        assertEquals(3_582_765L, t.effectivePositionMs(null))
        assertEquals(3_582_765L, t.effectivePositionMs(0L))
        assertTrue(t.isGuarded(0L))
    }

    @Test
    fun `after playback starts the live controller position wins`() {
        val t = PlaybackPositionTracker()
        t.onLoad(3_582_765)
        t.onPlayed()

        assertEquals(3_600_000L, t.effectivePositionMs(3_600_000L))
        assertFalse(t.isGuarded(3_600_000L))
    }

    @Test
    fun `paused seeks persist the seek target`() {
        val t = PlaybackPositionTracker()
        t.onLoad(1_000)
        t.onPlayed()
        t.onSeek(30_000, isPlayingNow = false)

        // The controller counter still reads the pre-seek position until the
        // seek lands; the target is the truth, and nothing else would save a
        // paused seek at all.
        assertEquals(30_000L, t.effectivePositionMs(1_000L))
        // Playback resumes from there and live tracking takes over again.
        t.onPlayed()
        assertEquals(30_500L, t.effectivePositionMs(30_500L))
    }

    @Test
    fun `seek while playing keeps live tracking`() {
        val t = PlaybackPositionTracker()
        t.onLoad(0)
        t.onPlayed()
        t.onSeek(120_000, isPlayingNow = true)

        assertEquals(120_400L, t.effectivePositionMs(120_400L))
    }

    @Test
    fun `replay from zero is not guarded`() {
        val t = PlaybackPositionTracker()
        t.onLoad(0) // play() on a finished episode restarts at 0 by design

        assertEquals(0L, t.effectivePositionMs(0L))
        assertFalse(t.isGuarded(0L))
    }

    @Test
    fun `a new load re-arms the guard`() {
        val t = PlaybackPositionTracker()
        t.onLoad(10_000)
        t.onPlayed()
        assertEquals(15_000L, t.effectivePositionMs(15_000L))

        t.onLoad(20_000) // queue auto-advance / restore / next episode
        assertEquals(20_000L, t.effectivePositionMs(999_999L))
        assertTrue(t.isGuarded(999_999L))
    }

    @Test
    fun `matching live read is not guarded`() {
        val t = PlaybackPositionTracker()
        t.onLoad(3_582_765)
        // Prepared and sitting exactly at the loaded position: nothing to
        // substitute, no telemetry-worthy anomaly.
        assertFalse(t.isGuarded(3_582_765L))
        assertEquals(3_582_765L, t.effectivePositionMs(3_582_765L))
    }
}
