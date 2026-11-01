package com.connor.podcasts2

import androidx.compose.ui.graphics.Color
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
        val range = s.spanStyles.first { it.style.fontWeight == FontWeight.Bold }
        assertEquals(2, range.start)
        assertEquals(5, range.end)
    }

    @Test
    fun `italic span gets italic style`() {
        val s = ShowNotes.annotated("so <i>meta</i>", linkColor)
        assertEquals("so meta", s.toString())
        assertTrue(s.spanStyles.any { it.style.fontStyle == FontStyle.Italic })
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
}
