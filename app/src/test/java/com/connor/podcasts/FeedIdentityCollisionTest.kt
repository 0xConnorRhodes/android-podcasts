package com.connor.podcasts.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.StringReader

/**
 * Regression for the Shell Game / Power On identity clash (2026-12): both
 * feeds are Bloomberg Omny playlists under omnycontent.com/d/playlist/…, so
 * host + first path segment gave one slug and the second subscription
 * overwrote the first. The fixtures below are trimmed from the two live
 * feeds: same host, same path shape, completely different shows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FeedIdentityCollisionTest {

    private val shellGameUrl =
        "https://www.omnycontent.com/d/playlist/e73c998e-6e60-432f-8610-ae210140c5b1/" +
            "d3d3abca-191a-4010-8160-b3530112d393/c639b22c-ee8c-43dd-86c1-b3530112d3a3/podcast.rss"

    private val powerOnUrl =
        "https://www.omnycontent.com/d/playlist/e73c998e-6e60-432f-8610-ae210140c5b1/" +
            "e31d322b-24f8-40df-a703-b4c60101b0de/5069e705-0bf3-40d7-8b9f-b4c60101b50f/podcast.rss"

    private val shellGameRss = """
        <?xml version="1.0" encoding="utf-8"?>
        <rss xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" version="2.0">
        <channel>
          <title>Shell Game</title>
          <link>https://www.k-scope.com/shellgame</link>
          <itunes:image href="https://www.omnycontent.com/d/playlist/e73c998e-6e60-432f-8610-ae210140c5b1/d3d3abca-191a-4010-8160-b3530112d393/cover.jpg"/>
          <item>
            <title>Episode 3: The Friends We Made Along the Way</title>
            <guid isPermaLink="false">3123549f-4232-4ec9-888f-b4f7015ea738</guid>
            <pubDate>Wed, 04 Nov 2026 10:00:00 +0000</pubDate>
            <itunes:duration>2532</itunes:duration>
            <enclosure url="https://traffic.omny.fm/d/clips/e73c998e/shellgame/3123549f/audio.mp3" type="audio/mpeg" length="1000"/>
          </item>
          <item>
            <title>Presenting Heavyweight | La Fortitudo</title>
            <guid isPermaLink="false">e623cd12-c4ee-4e0c-aeae-b51b002e3141</guid>
            <pubDate>Wed, 09 Dec 2026 11:00:00 +0000</pubDate>
            <itunes:duration>2865</itunes:duration>
            <enclosure url="https://traffic.omny.fm/d/clips/e73c998e/shellgame/e623cd12/audio.mp3" type="audio/mpeg" length="1000"/>
          </item>
        </channel>
        </rss>
    """.trimIndent()

    private val powerOnRss = """
        <?xml version="1.0" encoding="utf-8"?>
        <rss xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" version="2.0">
        <channel>
          <title>Power On with Mark Gurman</title>
          <link>https://www.iheart.com/podcast/1119-power-on-with-mark-gurman-346556732</link>
          <itunes:image href="https://www.omnycontent.com/d/programs/e73c998e-6e60-432f-8610-ae210140c5b1/e31d322b-24f8-40df-a703-b4c60101b0de/image.jpg"/>
          <item>
            <title>Previewing Apple's Big 2027 + Recapping The Biggest Tech Stories of 2026</title>
            <guid isPermaLink="false">3954b343-1ba3-4d21-a057-b5230154699b</guid>
            <pubDate>Wed, 23 Dec 2026 10:00:00 +0000</pubDate>
            <itunes:duration>2532</itunes:duration>
            <enclosure url="https://traffic.omny.fm/d/clips/e73c998e/poweron/3954b343/audio.mp3" type="audio/mpeg" length="1000"/>
          </item>
          <item>
            <title>The End of the Road for Apple Vision Pro? + Apple Watch Features</title>
            <guid isPermaLink="false">87030cdb-4978-40e7-9c2e-b52201468453</guid>
            <pubDate>Thu, 17 Dec 2026 11:00:00 +0000</pubDate>
            <itunes:duration>2579</itunes:duration>
            <enclosure url="https://traffic.omny.fm/d/clips/e73c998e/poweron/87030cdb/audio.mp3" type="audio/mpeg" length="1000"/>
          </item>
        </channel>
        </rss>
    """.trimIndent()

    @Test
    fun `fixtures parse as two distinct shows`() {
        val shellGame = RssParser.parse(StringReader(shellGameRss))
        val powerOn = RssParser.parse(StringReader(powerOnRss))
        assertEquals("Shell Game", shellGame.title)
        assertEquals("Power On with Mark Gurman", powerOn.title)
        assertTrue(shellGame.coverUrl != powerOn.coverUrl)
        assertTrue(shellGame.episodes.none { it.guid == powerOn.episodes.first().guid })
    }

    @Test
    fun `two distinct omny shows map to distinct subscription identities`() {
        // Failed before the fix: both URLs produced www_omnycontent_com-d, so
        // the second addSubscription upsert over the shared slug replaced the
        // first show's title and feed URL and both cached feeds under one key.
        val shellGameSlug = slugFromFeedUrl(shellGameUrl)
        val powerOnSlug = slugFromFeedUrl(powerOnUrl)
        assertTrue(shellGameSlug != powerOnSlug)
        // Same feed URL re-added still maps to the same identity (dedup works,
        // including through tracking params)…
        assertEquals(shellGameSlug, slugFromFeedUrl("$shellGameUrl?utm=share"))
        // …and the add-path dedup treats both spellings as the same feed
        // while never treating the two shows as each other.
        assertTrue(sameFeedUrl(shellGameUrl, "$shellGameUrl?utm=share"))
        assertTrue(!sameFeedUrl(shellGameUrl, powerOnUrl))
    }

    @Test
    fun `episode state docs of the two shows never share a doc id`() {
        // epDocId(slug, guid) keyed both shows' episodes under one slug; the
        // slug split keeps play states, stars and finished flags per show.
        val shellGameGuid = "3123549f-4232-4ec9-888f-b4f7015ea738"
        val powerOnGuid = "3954b343-1ba3-4d21-a057-b5230154699b"
        val ids = listOf(
            slugFromFeedUrl(shellGameUrl) to shellGameGuid,
            slugFromFeedUrl(shellGameUrl) to shellGameGuid, // same feed twice
            slugFromFeedUrl(powerOnUrl) to powerOnGuid
        ).map { (slug, guid) -> "$slug\u0009$guid" }
        assertTrue(ids[0] == ids[1])
        assertTrue(ids[0] != ids[2])
    }
}
