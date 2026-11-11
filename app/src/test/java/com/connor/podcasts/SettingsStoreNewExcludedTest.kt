package com.connor.podcasts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.connor.podcasts.data.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric: the exclusion set persists through SharedPreferences,
// which needs the Android framework (same reason as LastPlayedStoreTest).
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsStoreNewExcludedTest {

    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private fun fresh(): SettingsStore {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        return SettingsStore(ctx)
    }

    @Test
    fun `empty by default`() {
        val store = fresh()
        assertTrue(store.newExcluded.value.isEmpty())
        assertFalse(store.isNewExcluded("some-slug"))
    }

    @Test
    fun `exclude updates flow and persists across instances`() {
        val store = fresh()
        store.setNewExcluded("deep-dives", true)
        assertTrue(store.isNewExcluded("deep-dives"))
        assertTrue("deep-dives" in store.newExcluded.value)

        // A new instance reads the same prefs — exclusion survives restart.
        val reloaded = SettingsStore(ctx)
        assertTrue("deep-dives" in reloaded.newExcluded.value)
        assertTrue(reloaded.isNewExcluded("deep-dives"))
    }

    @Test
    fun `un-exclude removes only that slug`() {
        val store = fresh()
        store.setNewExcluded("a", true)
        store.setNewExcluded("b", true)
        assertEquals(setOf("a", "b"), store.newExcluded.value)

        store.setNewExcluded("a", false)
        assertEquals(setOf("b"), store.newExcluded.value)
        assertFalse(store.isNewExcluded("a"))
        assertTrue(store.isNewExcluded("b"))
    }

    @Test
    fun `un-excluding an unknown slug is a no-op`() {
        val store = fresh()
        store.setNewExcluded("never-excluded", false)
        assertTrue(store.newExcluded.value.isEmpty())
    }
}
