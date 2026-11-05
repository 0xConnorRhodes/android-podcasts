package com.connor.podcasts2

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteraction
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.connor.podcasts2.ui.ShowNotes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** ShowNotes.annotated: HTML notes -> styled AnnotatedString (Robolectric:
 *  Html.fromHtml is an android.* class). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ShowNotesTest {

    private val linkColor = Color(0xFF1573D9)

    @Test
    fun `strips tags and decodes entities`() {
        val s = ShowNotes.annotated("<p>Hello &amp; welcome</p>", linkColor)
        assertEquals("Hello & welcome", s.toString().trim())
    }

    @Test
    fun `bold span gets bold style over the right range`() {
        val s = ShowNotes.annotated("a <b>fat</b> cat", linkColor)
        assertEquals("a fat cat", s.toString())
        val range = s.spanStyles.first { it.item.fontWeight == FontWeight.Bold }
        assertEquals(2, range.start)
        assertEquals(5, range.end)
    }

    @Test
    fun `italic span gets italic style`() {
        val s = ShowNotes.annotated("so <i>meta</i>", linkColor)
        assertEquals("so meta", s.toString())
        assertTrue(s.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
    }

    @Test
    fun `link span becomes a link annotation`() {
        val s = ShowNotes.annotated("see <a href='https://x.example/p'>this</a>", linkColor)
        assertEquals("see this", s.toString())
        val links = s.getLinkAnnotations(0, s.length)
        assertTrue(links.isNotEmpty())
    }

    @Test
    fun `strikethrough and plain text passthrough`() {
        assertEquals("gone", ShowNotes.annotated("<s>gone</s>", linkColor).toString())
        val plain = ShowNotes.annotated("just text", linkColor)
        assertEquals("just text", plain.toString())
        assertTrue(plain.spanStyles.isEmpty())
    }

    @Test
    fun `plain-text notes keep newlines collapsed to one blank line`() {
        // The Sidetrack's itunes:summary: HTML-stripped, 4-newline runs between
        // list items. fromHtml alone flattens these to spaces (regression).
        val notes = "Timecodes\n\n\n\n00:00:00 - Intro\n\n\n\n00:03:40 - The state of the market"
        val s = ShowNotes.annotated(notes, linkColor)
        assertEquals(
            "Timecodes\n\n00:00:00 - Intro\n\n00:03:40 - The state of the market",
            s.toString()
        )
    }

    @Test
    fun `timestamps become clickable links carrying parsed ms`() {
        var tapped = -1L
        val notes = "00:00:00 - Intro\n\n00:03:40 - The state of the market\n\n1:02:33 - Wrap-up"
        val s = ShowNotes.annotated(notes, linkColor) { tapped = it }
        val clickable = s.getLinkAnnotations(0, s.length)
            .map { it.item as LinkAnnotation.Clickable }
        // h:mm:ss, h:mm:ss, mm:ss -> 0ms / 220s / 62min33s
        assertEquals(
            listOf("seek:0", "seek:220000", "seek:3753000"),
            clickable.map { it.tag }
        )
        // the 00:03:40 link actually fires its listener with 220000
        clickable[1].linkInteractionListener?.invoke(LinkInteraction.Invoked)
        assertEquals(220000L, tapped)
    }

    @Test
    fun `timestamp inside a hyperlink is not double-linkified`() {
        val notes = "see <a href='https://x.example/p'>at 1:23 now</a> then 4:56"
        val s = ShowNotes.annotated(notes, linkColor) { }
        val links = s.getLinkAnnotations(0, s.length)
        assertEquals(2, links.size)
        val kinds = links.map { it.item }.map { it.javaClass.simpleName }.sorted()
        assertEquals(listOf("Clickable", "Url"), kinds)
    }

    @Test
    fun `timestamps are not linkified without a callback`() {
        val s = ShowNotes.annotated("00:03:40 - Intro", linkColor)
        assertTrue(s.getLinkAnnotations(0, s.length).isEmpty())
    }
}
