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
    fun `skip settings round trip through sub json`() {
        val sub = Subscription(
            slug = "s", title = "t", feedUrl = "f",
            skipFirstSec = 30, skipLastSec = 60
        )
        val back = subFromJson(sub.toJson())
        assertEquals(30, back.skipFirstSec)
        assertEquals(60, back.skipLastSec)
    }

    @Test
    fun `skip settings default to off and stay out of the json`() {
        val sub = Subscription(slug = "s", title = "t", feedUrl = "f")
        assertEquals(0, sub.skipFirstSec)
        assertEquals(0, sub.skipLastSec)
        val json = sub.toJson()
        assertEquals(false, json.has("skipFirstSec"))
        assertEquals(false, json.has("skipLastSec"))
        val back = subFromJson(json)
        assertEquals(0, back.skipFirstSec)
        assertEquals(0, back.skipLastSec)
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
}
