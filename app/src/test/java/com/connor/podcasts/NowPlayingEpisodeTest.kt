package com.connor.podcasts

import com.connor.podcasts.player.NowPlaying
import com.connor.podcasts.ui.isNowPlayingEpisode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The podcast episode list's now-playing highlight (option B): exactly
 *  the loaded episode (slug + guid, playing or paused) is current. */
class NowPlayingEpisodeTest {
    private fun np(slug: String, guid: String, playing: Boolean = true) = NowPlaying(
        slug = slug, guid = guid, title = "t", podcast = "p",
        isPlaying = playing, durationMs = 60_000L
    )

    @Test
    fun `loaded episode of this podcast is current`() {
        assertTrue(isNowPlayingEpisode(np("screen_time", "ep-5"), "screen_time", "ep-5"))
    }

    @Test
    fun `paused loaded episode is still current`() {
        assertTrue(isNowPlayingEpisode(np("screen_time", "ep-5", playing = false), "screen_time", "ep-5"))
    }

    @Test
    fun `another episode of the same podcast is not current`() {
        assertFalse(isNowPlayingEpisode(np("screen_time", "ep-5"), "screen_time", "ep-4"))
    }

    @Test
    fun `same guid in another podcast is not current`() {
        assertFalse(isNowPlayingEpisode(np("other", "ep-5"), "screen_time", "ep-5"))
    }

    @Test
    fun `nothing loaded means nothing is current`() {
        assertFalse(isNowPlayingEpisode(null, "screen_time", "ep-5"))
    }
}
