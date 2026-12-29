package com.connor.podcasts.clip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A clip preview ends at the clip end, on an episode switch, or when the
 *  listener pauses. It does NOT end because isPlaying dropped: a transient
 *  audio-focus loss and a buffering stall clear isPlaying while
 *  playWhenReady stays set, and the old rule's unconditional pause() turned
 *  that auto-resuming interruption into a permanent stop. */
class ClipPreviewStopTest {
    @Test
    fun `keeps going while the listener still intends to play`() {
        assertNull(clipPreviewStopReason(switchedEpisode = false, playWhenReady = true, endReached = false, focusPaused = false))
    }

    @Test
    fun `ends at the clip end`() {
        assertEquals("end", clipPreviewStopReason(false, true, endReached = true, focusPaused = false))
    }

    @Test
    fun `ends when the player moved to another episode`() {
        assertEquals("episode", clipPreviewStopReason(switchedEpisode = true, playWhenReady = true, endReached = false, focusPaused = false))
    }

    @Test
    fun `ends when the listener paused`() {
        assertEquals("paused", clipPreviewStopReason(false, playWhenReady = false, endReached = false, focusPaused = false))
    }

    @Test
    fun `a focus pause pending resume is not the listener's pause`() {
        // The focus policy (PlaybackFocusController) pauses via playWhenReady;
        // a claim it intends to resume must not end the preview — the same
        // rule media3's suppression reason covered when playWhenReady stayed
        // set through a transient loss.
        assertNull(clipPreviewStopReason(false, playWhenReady = false, endReached = false, focusPaused = true))
    }

    @Test
    fun `the pre-preview position is restored only on the previewed episode`() {
        val previewed = "show" to "ep-1"
        // A pause mid-preview: the same episode is still loaded.
        assertEquals(true, previewRestoreApplies(previewed, "show" to "ep-1"))
        // The preview ran into the episode end and the queue advanced: the
        // seek back would land on the next episode.
        assertEquals(false, previewRestoreApplies(previewed, "show" to "ep-2"))
        assertEquals(false, previewRestoreApplies(previewed, null))
    }
}
