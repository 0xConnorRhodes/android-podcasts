package com.connor.podcasts.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.connor.podcasts.player.Preamp

class ModelsTest {

    @Test
    fun `slug from public feed uses host and first segment plus url hash`() {
        assertEquals(
            "feeds_jupiterbroadcasting_com-lup-79216bab",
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
            "example_com-feed-08e53840",
            slugFromFeedUrl("https://example.com/FEED?x=1&y=2")
        )
    }

    @Test
    fun `two distinct shows on one host never share a slug`() {
        // Regression: Shell Game and Power On with Mark Gurman are both
        // Bloomberg Omny feeds (omnycontent.com/d/playlist/<uuid>/...), so
        // host + first path segment gave both www_omnycontent_com-d and the
        // second add overwrote the first subscription (2026-12). The URLs are
        // the real live feed URLs.
        val shellGame = slugFromFeedUrl(
            "https://www.omnycontent.com/d/playlist/e73c998e-6e60-432f-8610-ae210140c5b1/" +
                "d3d3abca-191a-4010-8160-b3530112d393/c639b22c-ee8c-43dd-86c1-b3530112d3a3/podcast.rss"
        )
        val powerOn = slugFromFeedUrl(
            "https://www.omnycontent.com/d/playlist/e73c998e-6e60-432f-8610-ae210140c5b1/" +
                "e31d322b-24f8-40df-a703-b4c60101b0de/5069e705-0bf3-40d7-8b9f-b4c60101b50f/podcast.rss"
        )
        assertTrue(shellGame.startsWith("www_omnycontent_com-d-"))
        assertTrue(powerOn.startsWith("www_omnycontent_com-d-"))
        assertTrue(shellGame != powerOn)
    }

    @Test
    fun `slug is stable across calls and ignores tracking params`() {
        val url = "https://www.omnycontent.com/d/playlist/e73c998e-6e60-432f-8610-ae210140c5b1/" +
            "d3d3abca-191a-4010-8160-b3530112d393/c639b22c-ee8c-43dd-86c1-b3530112d3a3/podcast.rss"
        assertEquals(slugFromFeedUrl(url), slugFromFeedUrl(url))
        assertEquals(
            slugFromFeedUrl(url),
            slugFromFeedUrl("$url?utm_source=share")
        )
    }

    @Test
    fun `same feed url dedup matches query-stripped and rejects other shows`() {
        val shellGame = "https://www.omnycontent.com/d/playlist/o/s/c/podcast.rss"
        val powerOn = "https://www.omnycontent.com/d/playlist/o/p/p/podcast.rss"
        assertTrue(sameFeedUrl(shellGame, "$shellGame?utm_source=x"))
        assertTrue(sameFeedUrl(shellGame, shellGame))
        assertTrue(!sameFeedUrl(shellGame, powerOn))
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
    fun `use default write lands the same session gain as slider-to-default`() {
        // The Use Default regression (v135): the write path cleared the
        // override but never re-pushed the session gain, so the playing
        // volume stayed at the stored offset. Both write shapes must
        // derive the identical effective offset AND applied gain —
        // divergence between them is the bug.
        val stored = Subscription(slug = "s", title = "t", feedUrl = "f", gainDb = -5f)
        val defaultGain = 0f
        val afterUseDefault = sessionGainAfterSubWrite(
            stored.copy(gainDb = null), defaultGain, loadedSlug = "s"
        )
        val afterSliderToDefault = sessionGainAfterSubWrite(
            stored.copy(gainDb = 0f), defaultGain, loadedSlug = "s"
        )
        assertEquals(defaultGain, afterUseDefault!!)
        assertEquals(afterUseDefault, afterSliderToDefault)
        // Applied gain (millibels on the LoudnessEnhancer fallback path)
        // matches too, so both paths are identical on every audio stack.
        assertEquals(
            Preamp.toTargetGain(afterSliderToDefault!!),
            Preamp.toTargetGain(afterUseDefault)
        )
    }

    @Test
    fun `gain write to another podcast pushes nothing`() {
        val sub = Subscription(slug = "other", title = "t", feedUrl = "f", gainDb = 3f)
        assertNull(
            sessionGainAfterSubWrite(sub.copy(gainDb = null), 0f, loadedSlug = "s")
        )
        // And a loaded podcast always pushes something, whatever the field
        // being written (the push is idempotent when the gain is unchanged).
        assertEquals(
            3f,
            sessionGainAfterSubWrite(sub, 0f, loadedSlug = "other")!!
        )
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

    @Test
    fun `date order heuristic keeps every accepted format`() {
        // RFC 1123 first when the weekday-comma prefix says so (no exception
        // per RSS date), ISO first otherwise; offsets and +0000 still parse.
        assertEquals(1749895200000L, parseDateMs("  Sat, 14 Jun 2025 10:00:00 GMT "))
        assertEquals(1749895200000L, parseDateMs("Sat, 14 Jun 2025 10:00:00 +0000"))
        assertEquals(1749895200000L, parseDateMs("Sat, 14 Jun 2025 12:00:00 +0200"))
        assertEquals(1749992800000L, parseDateMs("2025-06-15T15:06:40+02:00"))
        assertEquals(1749895200000L, parseDateMs("2025-06-14T10:00:00Z"))
        assertNull(parseDateMs("Sat, 14 Jun 2025"))
        assertNull(parseDateMs("not a date"))
        assertNull(parseDateMs("   "))
        assertNull(parseDateMs(null))
        // Truncated / malformed shapes must fall back cleanly, never throw.
        assertNull(parseDateMs("Mon, 02 Jan 2006 15:04:0"))
        assertNull(parseDateMs("Mon, 02 Jan 2006 15:04:05 "))
        assertNull(parseDateMs("Mon, 02 Xyz 2006 15:04:05 GMT"))
        assertNull(parseDateMs("Mon, 02 Jan 2006 15:04:05 +0"))
        assertNull(parseDateMs("Mon, 32 Jan 2006 15:04:05 GMT"))
        assertNull(parseDateMs("Mon, 02 Jan 2006 25:04:05 GMT"))
    }

    @Test
    fun `fast rfc1123 path agrees with the formatter`() {
        // Every day of three years at a few times, in GMT and numeric zones:
        // the formatter-free parser must return exactly what java.time does.
        // ("UT"/"UTC"/"Z" are accepted by the fast path only: java.time's
        // RFC_1123_DATE_TIME does not know them — checked separately below.)
        val zones = listOf("GMT" to 0, "+0000" to 0, "-0800" to -8 * 3600, "+0530" to 5 * 3600 + 30 * 60)
        val formatter = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.withLocale(java.util.Locale.US)
        var day = java.time.LocalDate.of(2024, 1, 1)
        var checked = 0
        repeat(366 * 3) {
            for (h in intArrayOf(0, 7, 23)) for (m in intArrayOf(0, 30)) for ((zone, offsetSec) in zones) {
                val time = java.time.LocalTime.of(h, m, 0)
                val text = "${day.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.US)}, " +
                    "${"%02d".format(day.dayOfMonth)} ${day.month.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.US)} " +
                    "${day.year} ${"%02d:%02d:%02d".format(h, m, 0)} $zone"
                val want = java.time.LocalDateTime.of(day, time)
                    .toInstant(java.time.ZoneOffset.ofTotalSeconds(offsetSec)).toEpochMilli()
                assertEquals(text, want, parseDateMs(text))
                assertEquals(text, want, java.time.OffsetDateTime.parse(text, formatter).toInstant().toEpochMilli())
                checked++
            }
            day = day.plusDays(1)
        }
        assertTrue(checked > 20000)
        for (z in listOf("UT", "UTC", "Z")) {
            assertEquals(1704067200000L, parseDateMs("Mon, 01 Jan 2024 00:00:00 $z"))
        }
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
