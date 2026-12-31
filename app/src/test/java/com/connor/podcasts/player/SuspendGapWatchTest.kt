package com.connor.podcasts.player

import android.view.KeyEvent
import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The ticker-suspension detector (SuspendGapWatch): a 500 ms cadence with a
 * far larger gap between two ticks is a whole-process suspension — the OS
 * cached-app freezer suspending a demoted process (the 2026-12-30 stalls,
 * where the frozen process recorded nothing and only unfreezing on
 * app_foreground let any evidence land).
 */
class SuspendGapWatchTest {
    private class Clock {
        var nowMs = 1_000_000L

        fun tick(deltaMs: Long): Long {
            nowMs += deltaMs
            return nowMs
        }
    }

    @Test
    fun `regular cadence produces no gap`() {
        val clock = Clock()
        val watch = SuspendGapWatch()
        var position = 0L
        repeat(40) {
            position += 500 // playback advancing one tick's worth
            assertNull(watch.onTick(position, clock.tick(500)))
        }
    }

    @Test
    fun `first tick never reports a gap`() {
        val watch = SuspendGapWatch()
        assertNull(watch.onTick(0L, 1_000L))
    }

    @Test
    fun `a gap past the threshold reports the suspension once`() {
        val clock = Clock()
        val watch = SuspendGapWatch()
        assertNull(watch.onTick(1_000L, clock.tick(500)))
        // Frozen for 41 s (the 2026-12-30 stop 2 shape: playhead stuck at the
        // same position on both sides of the gap).
        val gap = watch.onTick(1_000L, clock.tick(41_000))
        assertEquals(41_000L, gap!!.gapMs)
        assertEquals(1_000L, gap.positionMsBefore)
        assertEquals(1_000L, gap.positionMsAfter)
        // Back to normal cadence: no repeat.
        assertNull(watch.onTick(1_500L, clock.tick(500)))
    }

    @Test
    fun `gap reports position progress across the freeze`() {
        val clock = Clock()
        val watch = SuspendGapWatch()
        assertNull(watch.onTick(60_000L, clock.tick(500)))
        // Frozen for 40 s, then the unfrozen tick reads 62 s in: 2 s advanced
        // while 40 s of wall time passed (the sink had buffered that much).
        val gap = watch.onTick(62_000L, clock.tick(40_000))
        assertEquals(40_000L, gap!!.gapMs)
        assertEquals(60_000L, gap.positionMsBefore)
        assertEquals(62_000L, gap.positionMsAfter)
    }
}

/**
 * The notification action factory's command→keycode mirror must agree with
 * media3's DefaultActionFactory table: the playback notification's buttons
 * are media-button KeyEvents dispatched by MediaSessionService's own
 * pipeline, so a wrong keycode would silently map a button to the wrong
 * command (or to KEYCODE_UNKNOWN's ignored dispatch).
 */
class NotificationActionKeyCodeTest {
    @Test
    fun `commands map to the media button keycodes media3 uses`() {
        assertEquals(
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            NotificationActionFactory.mediaButtonKeyCode(Player.COMMAND_PLAY_PAUSE.toLong())
        )
        assertEquals(
            KeyEvent.KEYCODE_MEDIA_NEXT,
            NotificationActionFactory.mediaButtonKeyCode(Player.COMMAND_SEEK_TO_NEXT.toLong())
        )
        assertEquals(
            KeyEvent.KEYCODE_MEDIA_NEXT,
            NotificationActionFactory.mediaButtonKeyCode(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM.toLong())
        )
        assertEquals(
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            NotificationActionFactory.mediaButtonKeyCode(Player.COMMAND_SEEK_TO_PREVIOUS.toLong())
        )
        assertEquals(
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            NotificationActionFactory.mediaButtonKeyCode(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM.toLong())
        )
        assertEquals(
            KeyEvent.KEYCODE_MEDIA_STOP,
            NotificationActionFactory.mediaButtonKeyCode(Player.COMMAND_STOP.toLong())
        )
        assertEquals(
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            NotificationActionFactory.mediaButtonKeyCode(Player.COMMAND_SEEK_FORWARD.toLong())
        )
        assertEquals(
            KeyEvent.KEYCODE_MEDIA_REWIND,
            NotificationActionFactory.mediaButtonKeyCode(Player.COMMAND_SEEK_BACK.toLong())
        )
    }
}
