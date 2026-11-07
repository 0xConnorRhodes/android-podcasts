package com.connor.podcasts2

import com.connor.podcasts2.data.RssParser
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** THROWAWAY debug repro: fetch the real example feed and parse it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveFeedReproTest {

    @Test
    fun parseLiveExampleExtrasFeed() {
        val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val url = "https://feeds.example.com/extras/rss"
        val body = client.newCall(Request.Builder().url(url).get().build())
            .execute().use { resp ->
                println("HTTP ${resp.code}")
                resp.body?.string()
            } ?: throw AssertionError("no body")

        println("body bytes: ${body.length}")
        val snapshot = RssParser.parse(body.reader())
        println("title='${snapshot.title}'")
        println("coverUrl=$snapshot.coverUrl episodes=${snapshot.episodes.size}")
        snapshot.episodes.take(3).forEach {
            println("  ep: guid=${it.guid.take(60)} title=${it.title.take(60)} dur=${it.durationSec}")
        }
        assert(snapshot.title.isNotBlank()) { "title came back blank" }
        assert(snapshot.episodes.isNotEmpty()) { "no episodes parsed" }
    }
}
