package com.connor.podcasts.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** matchesContentFilter + its sub-doc JSON round-trip. Robolectric: the JSON
 *  codecs use org.json, which is stubbed out on the plain unit-test path. */
@RunWith(RobolectricTestRunner::class)
class ContentFilterTest {

    private fun sub(
        text: String = "",
        mode: String = "show",
        field: String = "title"
    ) = Subscription(
        slug = "issues_etc_sample",
        title = "Issues, Etc. – Sample Host",
        feedUrl = "https://issuesetc.org/feed/podcast/",
        filterText = text,
        filterMode = mode,
        filterField = field
    )

    private fun ep(title: String, notes: String? = null) = Episode(
        guid = "g",
        title = title,
        enclosureUrl = "https://example.com/a.mp3",
        description = notes
    )

    @Test
    fun `blank text or null sub passes everything`() {
        assertTrue(ep("Anything").matchesContentFilter(sub(text = "")))
        assertTrue(ep("Anything").matchesContentFilter(null))
        assertTrue(ep("Anything").matchesContentFilter(sub(text = "   ")))
    }

    @Test
    fun `show mode keeps title matches case-insensitively`() {
        val s = sub(text = "sample host")
        assertTrue(ep("Sample Host on the Creeds").matchesContentFilter(s))
        assertFalse(ep("Liturgy Annual").matchesContentFilter(s))
    }

    @Test
    fun `hide mode drops matches and keeps the rest`() {
        val s = sub(text = "encore", mode = "hide")
        assertFalse(ep("Encore: Old Episode").matchesContentFilter(s))
        assertTrue(ep("Fresh Episode").matchesContentFilter(s))
    }

    @Test
    fun `notes field matches show notes only`() {
        val s = sub(text = "sample host", field = "notes")
        assertTrue(ep("Plain Title", notes = "Guest: Sample Host").matchesContentFilter(s))
        assertFalse(ep("Sample host in title", notes = "no guest").matchesContentFilter(s))
    }

    @Test
    fun `either field matches title or notes`() {
        val s = sub(text = "sample host", field = "either")
        assertTrue(ep("Sample Host Title").matchesContentFilter(s))
        assertTrue(ep("Boring Title", notes = "with Sample Host").matchesContentFilter(s))
        assertFalse(ep("Boring Title", notes = "nope").matchesContentFilter(s))
    }

    @Test
    fun `missing notes never matches and does not throw`() {
        val s = sub(text = "x", field = "notes")
        assertFalse(ep("Title").matchesContentFilter(s))
    }

    @Test
    fun `filter fields round-trip through sub doc json`() {
        val s = sub(text = "Sample Host", mode = "show", field = "either")
        val back = subFromJson(s.toJson())
        assertEquals(s, back)
    }

    @Test
    fun `unfiltered sub json omits filter keys and reads back defaults`() {
        val doc = sub().toJson()
        assertFalse(doc.has("filterText"))
        val back = subFromJson(doc)
        assertEquals("", back.filterText)
        assertEquals("show", back.filterMode)
        assertEquals("title", back.filterField)
    }
}
