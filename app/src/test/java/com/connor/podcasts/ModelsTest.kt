package com.connor.podcasts.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelsTest {

    @Test
    fun `slug from public feed uses host and first segment`() {
        assertEquals(
            "feeds_jupiterbroadcasting_com-lup",
            slugFromFeedUrl("https://feeds.jupiterbroadcasting.com/lup")
        )
    }

    @Test
    fun `slug from feeds feed uses channel slug`() {
        assertEquals(
            "the_distributist",
            slugFromFeedUrl("https://api.example.com/feeds/the_distributist.xml")
        )
    }

    @Test
    fun `slug sanitizes hostile characters and strips query strings`() {
        assertEquals(
            "example_com-feed",
            slugFromFeedUrl("https://example.com/FEED?x=1&y=2")
        )
    }

    @Test
    fun `http enclosures upgrade to https except loopback`() {
        assertEquals(
            "https://dts.podtrac.com/redirect.mp3/9to5google.com/a.mp3",
            enclosureTransportUrl("http://dts.podtrac.com/redirect.mp3/9to5google.com/a.mp3")
        )
        assertEquals(
            "http://127.0.0.1:8123/feed.xml",
            enclosureTransportUrl("http://127.0.0.1:8123/feed.xml")
        )
        assertEquals(
            "https://example.com/a.mp3",
            enclosureTransportUrl("https://example.com/a.mp3")
        )
    }

    @Test
    fun `skip settings default to off`() {
        // The JSON round trip lives in SubscriptionSkipJsonTest:
        // org.json needs Robolectric, which this plain class avoids.
        val sub = Subscription(slug = "s", title = "t", feedUrl = "f")
        assertEquals(0, sub.skipFirstSec)
        assertEquals(0, sub.skipLastSec)
    }

    @Test
    fun `effective gain prefers per-podcast override`() {
        val sub = Subscription(slug = "s", title = "t", feedUrl = "f", gainDb = -12f)
        assertEquals(-12f, effectiveGainDb(sub, -6f))
        assertEquals(-6f, effectiveGainDb(sub.copy(gainDb = null), -6f))
        assertEquals(-6f, effectiveGainDb(null, -6f))
    }

    @Test
    fun `duration parses seconds and clock formats`() {
        assertEquals(3725L, RssParser.parseDuration("3725"))
        assertEquals(3725L, RssParser.parseDuration("1:02:05"))
        assertEquals(125L, RssParser.parseDuration("2:05"))
        assertNull(RssParser.parseDuration(""))
        assertNull(RssParser.parseDuration("about an hour"))
    }

    @Test
    fun `iso date parses`() {
        assertEquals(
            1749992800000L,
            parseDateMs("2025-06-15T13:06:40Z")
        )
    }

    @Test
    fun `rfc1123 date parses`() {
        val ms = parseDateMs("Sat, 14 Jun 2025 10:00:00 GMT")
        assertEquals(1749895200000L, ms)
    }

    private fun sub(slug: String, deleted: Boolean = false) = Subscription(
        slug = slug, title = slug, feedUrl = "https://example.com/$slug.xml",
        source = "rss", addedAt = "", updatedAt = "", deleted = deleted
    )

    @Test
    fun `new-exclusion drops excluded and deleted, keeps the rest`() {
        val subs = listOf(
            sub("a"),
            sub("b", deleted = true),
            sub("c")
        )
        val kept = applyNewExclusion(subs, excluded = setOf("a", "gone-forever"))
        assertEquals(listOf("c"), kept.map { it.slug })
    }

    @Test
    fun `new-exclusion with empty set keeps all live subs`() {
        val subs = listOf(sub("a"), sub("b", deleted = true))
        assertEquals(listOf("a"), applyNewExclusion(subs, emptySet()).map { it.slug })
    }

    private fun archived(slug: String, archivedAt: String? = null, hidden: Set<String> = emptySet()) =
        Subscription(
            slug = slug, title = slug, feedUrl = "https://example.com/$slug.xml",
            addedAt = "", updatedAt = "", archived = true, archivedAt = archivedAt,
            newHiddenGuids = hidden
        )

    @Test
    fun `new-exclusion drops archived podcasts too`() {
        val subs = listOf(sub("a"), archived("b"), sub("c", deleted = true))
        assertEquals(listOf("a"), applyNewExclusion(subs, emptySet()).map { it.slug })
    }

    private fun ep(guid: String, pubDate: String?) = Episode(
        guid = guid, title = guid, pubDate = pubDate,
        enclosureUrl = "https://example.com/$guid.mp3"
    )

    @Test
    fun `archive-hidden guids cover episodes published during the window`() {
        // Window opened Nov 10; feed knows episodes from Nov 5, Nov 12 and
        // one published after the window with a guid already recorded.
        val sub = archived(
            "a", archivedAt = "2026-11-10T00:00:00Z",
            hidden = setOf("already-recorded")
        )
        val snapshot = FeedSnapshot(
            title = "a",
            episodes = listOf(
                ep("before", "2026-11-05T00:00:00Z"),
                ep("during", "2026-11-12T00:00:00Z"),
                ep("already-recorded", "2026-11-13T00:00:00Z"),
                ep("dateless", null)
            )
        )
        assertEquals(listOf("during"), archiveHiddenGuids(sub, snapshot))
    }

    @Test
    fun `archive-hidden guids need an open window`() {
        val sub = sub("a") // never archived: no archivedAt
        val snapshot = FeedSnapshot(title = "a", episodes = listOf(ep("x", "2026-11-12T00:00:00Z")))
        assertEquals(emptyList<String>(), archiveHiddenGuids(sub, snapshot))
    }

    @Test
    fun `is-new-hidden matches recorded guids only`() {
        val sub = archived("a", hidden = setOf("g1"))
        assertEquals(true, isNewHiddenFor(sub, "g1"))
        assertEquals(false, isNewHiddenFor(sub, "g2"))
        assertEquals(false, isNewHiddenFor(sub("a"), "g1"))
        assertEquals(false, isNewHiddenFor(null, "g1"))
    }
}
