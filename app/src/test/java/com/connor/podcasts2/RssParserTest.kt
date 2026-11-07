package com.connor.podcasts2.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RssParserTest {

    private val feed = """
        <?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" xmlns:content="http://purl.org/rss/1.0/modules/content/" xmlns:podcast="https://podcastindex.org/namespace/1.0">
        <channel>
          <title>Test Show</title>
          <itunes:image href="https://example.com/cover.jpg"/>
          <item>
            <title>Episode One</title>
            <guid isPermaLink="false">ep-1</guid>
            <pubDate>Tue, 15 Jul 2025 10:00:00 GMT</pubDate>
            <itunes:duration>1:02:05</itunes:duration>
            <description>short teaser</description>
            <content:encoded><![CDATA[<h2>Full show notes</h2>with links]]></content:encoded>
            <podcast:chapters url="https://example.com/ep1-chapters.json" type="application/json+chapters"/>
            <enclosure url="https://example.com/ep1.mp3" type="audio/mpeg" length="12345678"/>
          </item>
          <item>
            <title>Episode Two</title>
            <guid>ep-2</guid>
            <itunes:duration>900</itunes:duration>
            <enclosure url="https://example.com/ep2.m4a" type="audio/x-m4a" length="999"/>
          </item>
          <item>
            <title>No enclosure, skipped</title>
            <guid>ep-3</guid>
          </item>
          <item>
            <title>Guid falls back to enclosure url</title>
            <enclosure url="https://example.com/ep4.mp3" type="audio/mpeg"/>
          </item>
        </channel>
        </rss>
    """.trimIndent()

    @Test
    fun parsesChannelAndItems() {
        val snapshot = RssParser.parse(feed.reader())
        assertEquals("Test Show", snapshot.title)
        assertEquals("https://example.com/cover.jpg", snapshot.coverUrl)
        assertEquals(3, snapshot.episodes.size)

        val ep1 = snapshot.episodes[0]
        assertEquals("ep-1", ep1.guid)
        assertEquals("Episode One", ep1.title)
        assertEquals(3725L, ep1.durationSec)
        assertEquals("https://example.com/ep1.mp3", ep1.enclosureUrl)
        assertEquals(12345678L, ep1.sizeBytes)
        assertEquals("audio/mpeg", ep1.enclosureType)
        assertNotNull(ep1.pubDate)
        // content:encoded wins over the teaser description
        assertEquals("<h2>Full show notes</h2>with links", ep1.description)
        // podcast:chapters sidecar URL captured; episodes without one are null
        assertEquals("https://example.com/ep1-chapters.json", ep1.chaptersUrl)
        assertNull(snapshot.episodes[1].chaptersUrl)

        val ep4 = snapshot.episodes[2]
        assertEquals("https://example.com/ep4.mp3", ep4.guid)
        assertNull(ep4.durationSec)

        // feed order preserved (newest first as served)
        assertTrue(snapshot.episodes.indexOfFirst { it.guid == "ep-1" } <
            snapshot.episodes.indexOfFirst { it.guid == "ep-2" })
    }

    @Test
    fun jsonRoundTrips() {
        val snapshot = RssParser.parse(feed.reader())
        val restored = feedFromJson(snapshot.toJson())
        assertEquals(snapshot.title, restored.title)
        assertEquals(snapshot.coverUrl, restored.coverUrl)
        assertEquals(snapshot.episodes, restored.episodes)
    }

    @Test
    fun httpCoverUrlUpgradedToHttps() {
        // Relay FM-style feeds advertise http:// artwork; the app is
        // https-only, so the parser upgrades the scheme.
        val feed = """
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
            <channel><title>Relay-ish</title>
            <itunes:image href="http://files.relay.fm/uploads/broadcast/image/19/cover.png"/>
            <item>
              <title>E</title>
              <guid>e1</guid>
              <enclosure url="https://example.com/e.mp3"/>
            </item>
            </channel>
            </rss>
        """.trimIndent()
        val snapshot = RssParser.parse(feed.reader())
        assertEquals("https://files.relay.fm/uploads/broadcast/image/19/cover.png", snapshot.coverUrl)
    }

    @Test
    fun emptyFeedGivesEmptySnapshot() {
        val snapshot = RssParser.parse("<rss><channel></channel></rss>".reader())
        assertEquals("", snapshot.title)
        assertEquals(0, snapshot.episodes.size)
    }

    @Test
    fun showNotesFallsBackToDescription() {
        val feed = """
            <rss version="2.0">
            <channel><title>S</title>
            <item>
              <title>E</title>
              <guid>e1</guid>
              <description>plain notes</description>
              <enclosure url="https://example.com/e.mp3"/>
            </item>
            </channel>
            </rss>
        """.trimIndent()
        val snapshot = RssParser.parse(feed.reader())
        assertEquals("plain notes", snapshot.episodes[0].description)
    }
}
