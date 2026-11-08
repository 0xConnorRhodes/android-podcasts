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
