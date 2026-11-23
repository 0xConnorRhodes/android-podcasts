package com.connor.podcasts

import com.connor.podcasts.data.Subscription
import com.connor.podcasts.data.subFromJson
import com.connor.podcasts.data.toJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric: org.json is part of the mockable android jar (same reason
// as SubscriptionSkipJsonTest). The archive fields ride the sub doc so
// the web player reads the same flag — this pins the wire format.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SubscriptionArchiveJsonTest {

    @Test
    fun `archive fields round trip through sub json`() {
        val sub = Subscription(
            slug = "s", title = "t", feedUrl = "f",
            archived = true,
            archivedAt = "2026-11-10T00:00:00Z",
            newHiddenGuids = setOf("g2", "g1")
        )
        val back = subFromJson(sub.toJson())
        assertTrue(back.archived)
        assertEquals("2026-11-10T00:00:00Z", back.archivedAt)
        assertEquals(setOf("g1", "g2"), back.newHiddenGuids)
    }

    @Test
    fun `archive fields stay out of the json when unset`() {
        val json = Subscription(slug = "s", title = "t", feedUrl = "f").toJson()
        assertFalse(json.has("archived"))
        assertFalse(json.has("archivedAt"))
        assertFalse(json.has("newHiddenGuids"))
        val back = subFromJson(json)
        assertFalse(back.archived)
        assertNull(back.archivedAt)
        assertEquals(emptySet<String>(), back.newHiddenGuids)
    }

    @Test
    fun `unarchived sub drops the archived flag but keeps the hidden guids`() {
        // Unarchive clears `archived` but the archive window (archivedAt)
        // stays open until the first refresh closes it, and the recorded
        // guids persist so parked-period episodes never reach New.
        val sub = Subscription(
            slug = "s", title = "t", feedUrl = "f",
            archivedAt = "2026-11-10T00:00:00Z",
            newHiddenGuids = setOf("g1")
        )
        val json = sub.toJson()
        assertFalse(json.has("archived"))
        val back = subFromJson(json)
        assertFalse(back.archived)
        assertEquals("2026-11-10T00:00:00Z", back.archivedAt)
        assertEquals(setOf("g1"), back.newHiddenGuids)
    }
}
