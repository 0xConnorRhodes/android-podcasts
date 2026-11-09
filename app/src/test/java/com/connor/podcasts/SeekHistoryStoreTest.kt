package com.connor.podcasts

import android.content.Context
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import com.connor.podcasts.data.SeekHistoryEntry
import com.connor.podcasts.data.SeekHistoryStore
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric: persists through SharedPreferences + org.json, both of which
// need the Android framework (same as LastPlayedStoreTest).
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SeekHistoryStoreTest {

    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private fun fresh(): SeekHistoryStore {
        ctx.getSharedPreferences("seek_history", Context.MODE_PRIVATE).edit().clear().commit()
        return SeekHistoryStore(ctx)
    }

    /** A "restarted app" is a new store instance reading the same prefs. */
    private fun restarted() = SeekHistoryStore(ctx)

    @Test
    fun `add then entries newest first with dedup cap and positive filter`() {
        val s = fresh()
        assertEquals(emptyList<SeekHistoryEntry>(), s.entries("material", "ep1"))

        s.add("material", "ep1", SeekHistoryEntry(60_000))
        s.add("material", "ep1", SeekHistoryEntry(120_000))
        assertEquals(
            listOf(120_000L, 60_000L),
            s.entries("material", "ep1").map { it.positionMs }
        )

        // Near-duplicate (within 1s) replaces instead of duplicating.
        s.add("material", "ep1", SeekHistoryEntry(120_500))
        assertEquals(2, s.entries("material", "ep1").size)

        // Non-positive positions are skipped (never a 0:00 entry).
        s.add("material", "ep1", SeekHistoryEntry(0))
        assertEquals(2, s.entries("material", "ep1").size)

        // Capped at 20, newest survive.
        repeat(30) { s.add("material", "ep1", SeekHistoryEntry(it * 10_000L)) }
        assertEquals(20, s.entries("material", "ep1").size)
        assertEquals(290_000L, s.entries("material", "ep1").first().positionMs)
    }

    @Test
    fun `entries are per episode`() {
        val s = fresh()
        s.add("material", "ep1", SeekHistoryEntry(1_000))
        assertEquals(1, s.entries("material", "ep1").size)
        assertEquals(0, s.entries("material", "ep2").size)
        assertEquals(0, s.entries("sharp_notes", "ep1").size)
    }

    @Test
    fun `history survives an app restart`() {
        fresh().add("sharp_notes", "anthropic-ep", SeekHistoryEntry(3_582_765))
        assertEquals(
            listOf(3_582_765L),
            restarted().entries("sharp_notes", "anthropic-ep").map { it.positionMs }
        )
    }

    @Test
    fun `corrupt json reads as empty instead of crashing`() {
        fresh()
        ctx.getSharedPreferences("seek_history", Context.MODE_PRIVATE).edit {
            putString("material\tep1", "not json at all")
        }
        assertEquals(emptyList<SeekHistoryEntry>(), restarted().entries("material", "ep1"))
    }
}
