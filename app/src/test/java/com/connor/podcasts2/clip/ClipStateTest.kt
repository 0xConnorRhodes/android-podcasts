package com.connor.podcasts2.clip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipStateTest {

    private fun state(
        startMs: Long = 0,
        endMs: Long? = null,
        durationMs: Long = 600_000,
        nowMs: Long? = null,
        previewing: Boolean = false,
        saving: Boolean = false
    ) = ClipViewState(
        slug = "slug",
        guid = "guid",
        durationMs = durationMs,
        startMs = startMs,
        endMs = endMs,
        nowMs = nowMs,
        previewing = previewing,
        previewSpeed = 2f,
        saving = saving
    )

    @Test
    fun `length is end minus start only when positive`() {
        assertNull(state(endMs = null).lengthMs)
        assertEquals(40_000L, state(startMs = 10_000, endMs = 50_000).lengthMs)
        assertNull(state(startMs = 50_000, endMs = 50_000).lengthMs)
        assertNull(state(startMs = 50_000, endMs = 40_000).lengthMs)
    }

    @Test
    fun `save and preview gated on a positive length`() {
        assertTrue(state(startMs = 1, endMs = 2).canSave)
        assertTrue(state(startMs = 1, endMs = 2).canPreview)
        assertFalse(state(endMs = null).canSave)
        assertFalse(state(endMs = null).canPreview)
        assertFalse(state(startMs = 1, endMs = 2, saving = true).canSave)
        assertFalse(state(startMs = 1, endMs = 2, previewing = true).canPreview)
    }

    @Test
    fun `end from current only valid when playhead is past start`() {
        assertTrue(state(startMs = 10_000).canSetEndFromCurrent)
        assertTrue(state(startMs = 10_000, nowMs = 30_000).canSetEndFromCurrent)
        assertFalse(state(startMs = 10_000, nowMs = 5_000).canSetEndFromCurrent)
        assertFalse(state(startMs = 10_000, nowMs = 10_000).canSetEndFromCurrent)
    }

    @Test
    fun `clip file time formats compactly`() {
        assertEquals("5s", formatClipFileTime(5_000))
        assertEquals("1m5s", formatClipFileTime(65_000))
        assertEquals("1h1m5s", formatClipFileTime(3_665_000))
    }

    @Test
    fun `default file name is title plus time range`() {
        assertEquals(
            "Ep 1 1m5s-2m10s",
            defaultClipFileName("Ep 1", 65_000, 130_000)
        )
        assertEquals("Ep 1 1m5s", defaultClipFileName("Ep 1", 65_000, null))
    }

    @Test
    fun `file name sanitizes hostile characters`() {
        assertEquals("a_b_c", sanitizeFileNamePart("a/b\\c"))
        assertEquals("___", sanitizeFileNamePart("///"))
        assertEquals("clip", sanitizeFileNamePart(""))
    }
}
