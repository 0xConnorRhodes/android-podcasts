package com.connor.podcasts

import com.connor.podcasts.data.Episode
import com.connor.podcasts.data.applyEpisodeSort
import org.junit.Assert.assertEquals
import org.junit.Test

/** Per-podcast episode sort (podcast screen filter menu). The parse-once
 *  contract matters as much as the ordering: see
 *  $home_repo/apps/android/learnings/new-inbox-sort-comparator-date-parsing.md. */
class EpisodeSortTest {
    private fun ep(guid: String) = Episode(
        guid = guid, title = guid, pubDate = null, durationSec = null,
        enclosureUrl = "http://x/$guid", enclosureType = null, sizeBytes = null,
        description = "", chaptersUrl = null
    )

    private val jan = ep("jan")
    private val feb = ep("feb")
    private val mar = ep("mar")
    private val feedOrder = listOf(jan, feb, mar) // document order, oldest-dated first
    private val ts = mapOf("jan" to 1704099600000L, "feb" to 1706778000000L, "mar" to 1709197200000L)

    @Test
    fun `unset order keeps feed document order`() {
        assertEquals(feedOrder, applyEpisodeSort(feedOrder, null) { ts[it] })
        assertEquals(feedOrder, applyEpisodeSort(feedOrder, "bogus") { ts[it] })
    }

    @Test
    fun `newest first reverses by date not document order`() {
        assertEquals(listOf(mar, feb, jan), applyEpisodeSort(feedOrder, "newest") { ts[it] })
    }

    @Test
    fun `oldest first sorts by date even when feed is newest-first`() {
        assertEquals(listOf(jan, feb, mar), applyEpisodeSort(listOf(mar, feb, jan), "oldest") { ts[it] })
    }

    @Test
    fun `undated episodes sink to the bottom in both directions`() {
        val undated = ep("none")
        assertEquals(listOf(mar, feb, jan, undated), applyEpisodeSort(feedOrder + undated, "newest") { ts[it] })
        assertEquals(listOf(jan, feb, mar, undated), applyEpisodeSort(feedOrder + undated, "oldest") { ts[it] })
    }

    @Test
    fun `unparsable date string counts as undated`() {
        val garbage = ep("garbage")
        val parsed = mapOf("garbage" to null as Long?)
        assertEquals(listOf(mar, feb, jan, garbage), applyEpisodeSort(feedOrder + garbage, "newest") { parsed[it] ?: ts[it] })
    }

    @Test
    fun `ties keep feed order stable sort`() {
        val ts2 = mapOf("a" to 1L, "b" to 1L, "c" to 1L)
        val list = listOf(ep("a"), ep("b"), ep("c"))
        assertEquals(list, applyEpisodeSort(list, "newest") { ts2[it] })
        assertEquals(list, applyEpisodeSort(list, "oldest") { ts2[it] })
    }
}
