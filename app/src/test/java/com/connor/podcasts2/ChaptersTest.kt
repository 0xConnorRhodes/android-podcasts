package com.connor.podcasts2

import com.connor.podcasts2.data.Chapter
import com.connor.podcasts2.data.Id3Chapters
import com.connor.podcasts2.data.chapterBackTarget
import com.connor.podcasts2.data.chapterForwardTarget
import com.connor.podcasts2.data.findChapterIndex
import com.connor.podcasts2.data.parseChaptersJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

// Robolectric: parseChaptersJson uses org.json, which is a stub in plain JVM
// unit tests (returnDefaultValues=true makes every parse yield emptyList).
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChaptersTest {

    // --- parseChaptersJson ------------------------------------------------

    @Test
    fun `parses podcasting 1_1 sidecar`() {
        val json = """
            {"version":"1.1.0","chapters":[
              {"startTime":0,"title":"Intro"},
              {"startTime":6.5,"endTime":30,"title":"News"},
              {"startTime":61.5,"title":"Deep dive"}
            ]}
        """.trimIndent()
        val chapters = parseChaptersJson(json)
        assertEquals(3, chapters.size)
        assertEquals("Intro", chapters[0].title)
        assertEquals(0L, chapters[0].startMs)
        // Intro has no endTime: filled from the next chapter's start
        assertEquals(6500L, chapters[0].endMs)
        // News has an explicit endTime: preserved
        assertEquals(30000L, chapters[1].endMs)
        assertEquals(null, chapters[2].endMs)
    }

    @Test
    fun `parses v1_2 with unsorted entries and blanks`() {
        val json = """
            {"version":"1.2.0","chapters":[
              {"startTime":120,"title":""},
              {"startTime":0,"endTime":60,"title":"First"},
              {"startTime":30.2,"endTime":120}
            ]}
        """.trimIndent()
        val chapters = parseChaptersJson(json)
        assertEquals(listOf(0L, 30200L, 120000L), chapters.map { it.startMs })
        assertEquals("First", chapters[0].title)
        assertEquals("Chapter 2", chapters[1].title) // blank title gets a fallback
        assertEquals(120000L, chapters[1].endMs)     // filled from next start
        assertEquals("Chapter 3", chapters[2].title)
    }

    @Test
    fun `garbage input yields empty list`() {
        assertTrue(parseChaptersJson("not json").isEmpty())
        assertTrue(parseChaptersJson("{}").isEmpty())
        assertTrue(parseChaptersJson("""{"chapters":[{"startTime":"x","title":"y"}]}""").isEmpty())
    }

    // --- findChapterIndex -------------------------------------------------

    private val chapters = listOf(
        Chapter("Intro", 0, 390_000),
        Chapter("News", 390_000, 1_265_000),
        Chapter("Roundup", 1_265_000, null)
    )

    @Test
    fun `finds chapter by position`() {
        assertEquals(0, findChapterIndex(chapters, 0))
        assertEquals(0, findChapterIndex(chapters, 389_999))
        assertEquals(1, findChapterIndex(chapters, 390_000))
        assertEquals(2, findChapterIndex(chapters, 5_430_000))
        assertEquals(-1, findChapterIndex(emptyList(), 5_430_000))
    }

    // --- skip targets -------------------------------------------------------

    @Test
    fun `back restarts chapter when deep into it`() {
        assertEquals(1_265_000L, chapterBackTarget(chapters, 1_500_000))
    }

    @Test
    fun `back goes to previous chapter when near its start`() {
        assertEquals(390_000L, chapterBackTarget(chapters, 1_265_500))
    }

    @Test
    fun `back at first chapter clamps to zero`() {
        assertEquals(0L, chapterBackTarget(chapters, 1_000))
    }

    @Test
    fun `forward goes to next chapter start`() {
        assertEquals(1_265_000L, chapterForwardTarget(chapters, 500_000))
        // last chapter: no forward target
        assertEquals(null, chapterForwardTarget(chapters, 2_000_000))
    }

    // --- Id3Chapters --------------------------------------------------------

    /** Build a minimal but structurally real ID3v2.3 tag: TIT2 + two CHAP
     *  frames with TIT2 sub-frames, matching how podcast encoders write them. */
    private fun id3v23Tag(): ByteArray {
        val out = ByteArrayOutputStream()

        fun textFrame(id: String, text: String): ByteArray {
            // encoding 0x00 = ISO-8859-1, then NUL-terminated text
            val body = ByteArray(1 + text.length + 1)
            body[0] = 0
            text.toByteArray(Charsets.ISO_8859_1).copyInto(body, 1)
            return id.toByteArray() + byteArrayOf(0, 0, 0, body.size.toByte(), 0, 0) + body
        }

        fun chapFrame(id: String, startMs: Long, endMs: Long, title: String): ByteArray {
            val body = ByteArrayOutputStream()
            body.write(id.toByteArray())
            body.write(0)
            fun u32(v: Long) = byteArrayOf(
                ((v shr 24) and 0xff).toByte(), ((v shr 16) and 0xff).toByte(),
                ((v shr 8) and 0xff).toByte(), (v and 0xff).toByte()
            )
            body.write(u32(startMs)); body.write(u32(endMs))   // start, end
            body.write(u32(0xFFFFFFFFL)); body.write(u32(0xFFFFFFFFL)) // offsets: none
            body.write(textFrame("TIT2", title))
            val b = body.toByteArray()
            return "CHAP".toByteArray() + byteArrayOf(
                0, 0, 0, b.size.toByte(), 0, 0
            ) + b
        }

        out.write(textFrame("TIT2", "v54 - Hot Sleeper"))
        out.write(chapFrame("chp1", 0, 390_000, "Intro"))
        out.write(chapFrame("chp2", 390_000, 1_265_000, "News & whiskey"))
        val body = out.toByteArray()

        val tag = ByteArrayOutputStream()
        tag.write(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0))
        fun syncsafe(v: Int) = byteArrayOf(
            (((v shr 21) and 0x7f)).toByte(), (((v shr 14) and 0x7f)).toByte(),
            (((v shr 7) and 0x7f)).toByte(), ((v and 0x7f)).toByte()
        )
        tag.write(syncsafe(body.size))
        tag.write(body)
        // trailing audio "bytes" that must not confuse the parser
        tag.write(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00))
        return tag.toByteArray()
    }

    @Test
    fun `parses ID3v2_3 CHAP frames`() {
        val chapters = Id3Chapters.parse(id3v23Tag())
        assertEquals(2, chapters.size)
        assertEquals("Intro", chapters[0].title)
        assertEquals(0L, chapters[0].startMs)
        assertEquals(390_000L, chapters[0].endMs)
        assertEquals("News & whiskey", chapters[1].title)
        assertEquals(390_000L, chapters[1].startMs)
    }

    @Test
    fun `non-id3 bytes yield no chapters`() {
        assertTrue(Id3Chapters.parse(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00)).isEmpty())
        assertTrue(Id3Chapters.parse(ByteArray(0)).isEmpty())
    }

    @Test
    fun `truncated tag yields no crash and no chapters`() {
        val full = id3v23Tag()
        assertTrue(Id3Chapters.parse(full.copyOfRange(0, 14)).isEmpty())
    }
}
