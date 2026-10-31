package com.connor.podcasts2.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FeedFetcherTest {

    @Test
    fun `apple id from path-style url`() {
        assertEquals(
            "430333725",
            FeedFetcher.extractApplePodcastId(
                "https://podcasts.apple.com/us/podcast/the-vergecast/id430333725"
            )
        )
    }

    @Test
    fun `apple id from url with episode param`() {
        assertEquals(
            "430333725",
            FeedFetcher.extractApplePodcastId(
                "https://podcasts.apple.com/us/podcast/the-vergecast/id430333725?i=1000609398006"
            )
        )
    }

    @Test
    fun `apple id from query-style url`() {
        assertEquals(
            "430333725",
            FeedFetcher.extractApplePodcastId("https://podcasts.apple.com/show?name=vergecast&id=430333725")
        )
    }

    @Test
    fun `no apple id in plain rss url`() {
        assertNull(FeedFetcher.extractApplePodcastId("https://feeds.megaphone.fm/vergecast"))
    }
}
