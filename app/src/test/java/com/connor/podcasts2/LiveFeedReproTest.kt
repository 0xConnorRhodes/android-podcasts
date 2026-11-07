package com.connor.podcasts2

import com.connor.podcasts2.data.RssParser
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** THROWAWAY debug repro: parse the real example feed bytes as a fixture. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveFeedReproTest {

    @Test
    fun parseLiveExampleExtrasFeed() {
        val body = javaClass.classLoader!!
            .getResourceAsStream("example_extras.rss")!!
            .bufferedReader(Charsets.UTF_8).readText()
        println("body bytes: ${body.length}")
        val snapshot = RssParser.parse(body.reader())
        println("title='${snapshot.title}'")
        println("coverUrl=${snapshot.coverUrl} episodes=${snapshot.episodes.size}")
        snapshot.episodes.take(3).forEach {
            println("  ep: guid=${it.guid.take(60)} title=${it.title.take(60)} dur=${it.durationSec}")
        }
        assert(snapshot.title.isNotBlank()) { "title came back blank" }
        assert(snapshot.episodes.isNotEmpty()) { "no episodes parsed" }
    }
}
