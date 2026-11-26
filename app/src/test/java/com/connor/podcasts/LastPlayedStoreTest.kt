package com.connor.podcasts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.connor.podcasts.data.Episode
import com.connor.podcasts.data.EpisodeState
import com.connor.podcasts.data.LastPlayedStore
import com.connor.podcasts.data.RestoreDecision
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.data.decideRestore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric: the store persists through SharedPreferences + org.json,
// both of which need the Android framework.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LastPlayedStoreTest {

    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private fun fresh(): LastPlayedStore {
        ctx.getSharedPreferences("lastplayed", Context.MODE_PRIVATE).edit().clear().commit()
        return LastPlayedStore(ctx)
    }

    /** A "restarted app" is a new store instance reading the same prefs
     *  file — SharedPreferences is the only thing that carries over. */
    private fun restarted() = LastPlayedStore(ctx)

    @Test
    fun `set then get round-trips`() {
        val s = fresh()
        s.set("material", "http://relay.fm/material/592")
        assertEquals("material", s.get()?.slug)
        assertEquals("http://relay.fm/material/592", s.get()?.guid)
    }

    @Test
    fun `pointer survives a simulated app restart`() {
        fresh().set("material", "ep-592")
        // New instance = new process, days later. Must still be there.
        val again = restarted()
        assertEquals("ep-592", again.get()?.guid)
        assertEquals("material", again.get()?.slug)
    }

    @Test
    fun `pointer survives unrelated store churn`() {
        val s = fresh()
        s.set("material", "ep-592")
        // Simulate days of other writes: queue, episodes, downloads all
        // touch their own prefs files; nothing may touch this one.
        ctx.getSharedPreferences("queue", Context.MODE_PRIVATE).edit()
            .putString("queue", "[]").commit()
        ctx.getSharedPreferences("episodes", Context.MODE_PRIVATE).edit()
            .putString("states", "[]").commit()
        assertEquals("ep-592", restarted().get()?.guid)
    }

    @Test
    fun `newest play wins`() {
        val s = fresh()
        s.set("material", "ep-592")
        s.set("atp", "ep-900")
        assertEquals("ep-900", restarted().get()?.guid)
    }

    @Test
    fun `get on a never-played install is null`() {
        assertNull(fresh().get())
    }

    @Test
    fun `corrupt json reads as null instead of crashing`() {
        fresh()
        ctx.getSharedPreferences("lastplayed", Context.MODE_PRIVATE).edit()
            .putString("lastPlayed", "{not json").commit()
        assertNull(restarted().get())
    }

    @Test
    fun `decideRestore - episode gone is the one legitimate clear`() {
        val d = decideRestore(null, null, null)
        assertEquals(RestoreDecision.UNRESTORABLE_CLEAR, d)
        val sub = subscription()
        assertEquals(RestoreDecision.UNRESTORABLE_CLEAR, decideRestore(sub, null, null))
    }

    @Test
    fun `decideRestore - finished episode restores nothing`() {
        val d = decideRestore(
            subscription(),
            episode(),
            EpisodeState(slug = "material", guid = "ep-592", finished = true)
        )
        assertEquals(RestoreDecision.SKIP_FINISHED, d)
    }

    @Test
    fun `decideRestore - unfinished episode restores paused`() {
        val d = decideRestore(
            subscription(),
            episode(),
            EpisodeState(slug = "material", guid = "ep-592", positionMs = 3819282)
        )
        assertEquals(RestoreDecision.RESTORE_PAUSED, d)
    }

    @Test
    fun `decideRestore - no state yet (died seconds after play) restores paused`() {
        val d = decideRestore(subscription(), episode(), null)
        assertEquals(RestoreDecision.RESTORE_PAUSED, d)
    }

    private fun subscription() = Subscription(
        slug = "material",
        title = "Material",
        feedUrl = "http://relay.fm/material/rss"
    )

    private fun episode() = Episode(
        guid = "ep-592",
        title = "Material 592",
        enclosureUrl = "http://relay.fm/material/592.mp3"
    )
}

// --- v303: the same blob is the cold-start mini-player card ---------------

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LastPlayedCardTest {

    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private fun fresh(): LastPlayedStore {
        ctx.getSharedPreferences("lastplayed", Context.MODE_PRIVATE).edit().clear().commit()
        return LastPlayedStore(ctx)
    }

    private fun restarted() = LastPlayedStore(ctx)

    /** The pointer, then the card a load of that episode writes. */
    private fun card(s: LastPlayedStore) {
        s.set("material", "ep-592")
        s.setCard(
            "material", "ep-592", "Material 592: The card", "Material",
            "http://relay.fm/material/cover.jpg", 3819282L, 5400000L
        )
    }

    @Test
    fun `card round-trips and survives a simulated restart`() {
        val s = fresh()
        card(s)
        val again = restarted().get()!!
        assertEquals("material", again.slug)
        assertEquals("ep-592", again.guid)
        assertEquals("Material 592: The card", again.title)
        assertEquals("Material", again.podcast)
        assertEquals("http://relay.fm/material/cover.jpg", again.coverUrl)
        assertEquals(3819282L, again.positionMs)
        assertEquals(5400000L, again.durationMs)
        assertEquals(false, again.finished)
        assertEquals(true, again.hasCard)
    }

    @Test
    fun `a pointer this version never loaded has no card`() {
        // v213-era blob: slug/guid/savedAtMs only (what an older build wrote,
        // and what a bare set() writes for a NEW pointer).
        fresh()
        ctx.getSharedPreferences("lastplayed", Context.MODE_PRIVATE).edit()
            .putString("lastPlayed", """{"slug":"material","guid":"ep-592","savedAtMs":1764000000000}""")
            .commit()
        val again = restarted().get()!!
        assertEquals("ep-592", again.guid)
        assertEquals(false, again.hasCard)
        assertNull(again.title)
    }

    @Test
    fun `re-setting the same pointer keeps its card, a new pointer starts bare`() {
        val s = fresh()
        card(s)
        s.set("material", "ep-592")            // e.g. a remote player:state adopt
        assertEquals("Material 592: The card", restarted().get()?.title)
        assertEquals(3819282L, restarted().get()?.positionMs)
        s.set("material", "ep-593")           // a different episode, same podcast
        assertEquals("ep-593", restarted().get()?.guid)
        assertEquals(false, restarted().get()!!.hasCard)   // ... starts bare
        s.set("atp", "ep-900")                 // a different current episode
        assertEquals("ep-900", restarted().get()?.guid)
        assertEquals(false, restarted().get()!!.hasCard)
    }

    @Test
    fun `saveProgress refreshes only the pointed-at episode`() {
        val s = fresh()
        card(s)
        s.saveProgress("material", "ep-592", 4000000L, 5400001L, finished = false)
        s.saveProgress("atp", "ep-900", 10L, 20L, finished = false) // no-op: not the pointer
        val again = restarted().get()!!
        assertEquals(4000000L, again.positionMs)
        assertEquals(5400001L, again.durationMs)
        assertEquals(false, again.finished)
    }

    @Test
    fun `a finished episode has no card - it restores nothing`() {
        val s = fresh()
        card(s)
        s.saveProgress("material", "ep-592", 5400000L, 5400000L, finished = true)
        assertEquals(false, restarted().get()!!.hasCard)
    }

    @Test
    fun `setCard without a cover keeps the podcast's known cover`() {
        // play() from a still-cold feed cache peeks (never reads) the cover:
        // a new episode of the same podcast inherits it, another podcast
        // starts without one.
        val s = fresh()
        card(s)
        s.set("material", "ep-593")
        s.setCard("material", "ep-593", "Material 593", "Material", null, 0L, 0L)
        assertEquals("http://relay.fm/material/cover.jpg", restarted().get()?.coverUrl)
        s.set("atp", "ep-900")
        s.setCard("atp", "ep-900", "ATP 900", "Accidental Desk Podcast", null, 0L, 0L)
        assertNull(s.get()?.coverUrl)
        assertNull(restarted().get()?.coverUrl)
    }

    @Test
    fun `setCard never moves the pointer`() {
        // A remote player:state adopt can re-point while the cold-start
        // restore is still resolving the OLD episode; the old episode's load
        // must not write its card over the new pointer.
        val s = fresh()
        s.set("atp", "ep-900")                       // the adopt's new pointer
        s.setCard("material", "ep-592", "Material 592", "Material", null, 0L, 0L)
        assertEquals("ep-900", restarted().get()?.guid)
        assertEquals(false, restarted().get()!!.hasCard)
    }

    @Test
    fun `corrupt card json reads as null instead of crashing`() {
        fresh()
        ctx.getSharedPreferences("lastplayed", Context.MODE_PRIVATE).edit()
            .putString("lastPlayed", """{"slug":"material","guid":"ep-592","title":""")
            .commit()
        assertNull(restarted().get())
    }
}
