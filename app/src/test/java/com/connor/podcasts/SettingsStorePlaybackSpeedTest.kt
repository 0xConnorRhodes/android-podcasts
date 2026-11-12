package com.connor.podcasts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.connor.podcasts.data.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric: the global playback speed persists through
// SharedPreferences, which needs the Android framework (same reason as
// SettingsStoreDismissSwipeTest). This is the store every item load
// initializes its playback parameters from, so a speed chosen on one
// episode must survive into the next episode and across restarts.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsStorePlaybackSpeedTest {

    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private fun fresh(): SettingsStore {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        return SettingsStore(ctx)
    }

    @Test
    fun `default speed is 1x`() {
        assertEquals(1f, fresh().playbackSpeed.value, 0.0f)
    }

    @Test
    fun `a chosen speed persists across store instances`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        SettingsStore(ctx).setPlaybackSpeed(1.75f)
        // A brand-new store instance (app restart, or the next queue
        // item's load in a fresh process) reads the persisted value.
        assertEquals(1.75f, SettingsStore(ctx).playbackSpeed.value, 0.0f)
    }

    @Test
    fun `non positive speeds are ignored`() {
        val store = fresh()
        store.setPlaybackSpeed(0f)
        store.setPlaybackSpeed(-1f)
        assertEquals(1f, store.playbackSpeed.value, 0.0f)
    }
}
