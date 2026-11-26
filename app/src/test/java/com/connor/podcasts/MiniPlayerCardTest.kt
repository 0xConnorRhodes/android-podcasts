package com.connor.podcasts

import com.connor.podcasts.data.LastPlayed
import com.connor.podcasts.player.miniPlayerCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cold-start mini player (v303): which persisted pointers render a bar
 *  ahead of the live player, and with what state. */
class MiniPlayerCardTest {

    private val complete = LastPlayed(
        slug = "material", guid = "ep-592", savedAtMs = 1764000000000,
        title = "Material 592", podcast = "Material",
        coverUrl = "http://relay.fm/material/cover.jpg",
        positionMs = 3819282L, durationMs = 5400000L
    )

    @Test
    fun `complete card becomes the paused now-playing value`() {
        val np = miniPlayerCard(complete)!!
        assertEquals("material", np.slug)
        assertEquals("ep-592", np.guid)
        assertEquals("Material 592", np.title)
        assertEquals("Material", np.podcast)
        assertEquals("http://relay.fm/material/cover.jpg", np.coverUrl)
        assertEquals(5400000L, np.durationMs)
        assertFalse(np.isPlaying)      // never surprise audio on open
        assertTrue(np.restoring)
    }

    @Test
    fun `no pointer, no card`() {
        assertNull(miniPlayerCard(null))
    }

    @Test
    fun `bare pointer (older build, or never loaded here) renders nothing`() {
        assertNull(miniPlayerCard(LastPlayed("material", "ep-592", 1L)))
        assertNull(miniPlayerCard(complete.copy(title = null)))
        assertNull(miniPlayerCard(complete.copy(podcast = "")))
    }

    @Test
    fun `finished episode renders nothing`() {
        // decideRestore skips it; a bar that vanished when the restore
        // landed would be worse than today's behavior.
        assertNull(miniPlayerCard(complete.copy(finished = true)))
    }

    @Test
    fun `card without cover still renders (placeholder tile fills in)`() {
        val np = miniPlayerCard(complete.copy(coverUrl = null))!!
        assertNull(np.coverUrl)
        assertEquals("Material 592", np.title)
    }
}
