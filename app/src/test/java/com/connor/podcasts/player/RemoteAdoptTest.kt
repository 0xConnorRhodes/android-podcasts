package com.connor.podcasts.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A pulled player:state's `current` may replace the loaded episode only
 * while nothing is loaded or the listener has paused. The intent to play is
 * playWhenReady — not isPlaying, which a transient focus loss or a
 * buffering stall clears while the listener still expects the episode back.
 */
class RemoteAdoptTest {
    private val loaded = "show" to "ep-2"

    @Test
    fun `nothing loaded adopts the remote current`() {
        assertEquals(
            RemoteAdoptDecision.ADOPT,
            remoteAdoptDecision("show", "ep-5", currentKey = null, playWhenReady = false)
        )
    }

    @Test
    fun `paused listener adopts another device's current`() {
        assertEquals(
            RemoteAdoptDecision.ADOPT,
            remoteAdoptDecision("show", "ep-5", loaded, playWhenReady = false)
        )
    }

    @Test
    fun `the loaded episode is left alone whatever playWhenReady is`() {
        assertEquals(
            RemoteAdoptDecision.SAME_EPISODE,
            remoteAdoptDecision("show", "ep-2", loaded, playWhenReady = true)
        )
        assertEquals(
            RemoteAdoptDecision.SAME_EPISODE,
            remoteAdoptDecision("show", "ep-2", loaded, playWhenReady = false)
        )
    }

    @Test
    fun `playWhenReady set means playback is intended even when nothing is audible`() {
        // isPlaying is false here in production: a transient audio-focus
        // loss (playWhenReady untouched) or a buffering stall.
        assertEquals(
            RemoteAdoptDecision.PLAYBACK_INTENDED,
            remoteAdoptDecision("show", "ep-5", loaded, playWhenReady = true)
        )
    }

    @Test
    fun `no remote current pointer is a no-op`() {
        assertEquals(
            RemoteAdoptDecision.NO_REMOTE_CURRENT,
            remoteAdoptDecision(null, null, loaded, playWhenReady = false)
        )
        assertEquals(
            RemoteAdoptDecision.NO_REMOTE_CURRENT,
            remoteAdoptDecision("show", null, loaded, playWhenReady = false)
        )
    }
}
