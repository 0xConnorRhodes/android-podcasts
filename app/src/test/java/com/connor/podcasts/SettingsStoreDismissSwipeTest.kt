package com.connor.podcasts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.connor.podcasts.data.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric: the commit distance persists through SharedPreferences,
// which needs the Android framework (same reason as SettingsStoreNewExcludedTest).
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsStoreDismissSwipeTest {

    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private fun fresh(): SettingsStore {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        return SettingsStore(ctx)
    }

    @Test
    fun `default is 150dp`() {
        assertEquals(150, fresh().dismissSwipeDp.value)
    }

    @Test
    fun `a chosen value persists across store instances`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        SettingsStore(ctx).setDismissSwipeDp(50)
        // A brand-new store instance (app restart) reads the persisted value.
        assertEquals(50, SettingsStore(ctx).dismissSwipeDp.value)
        assertEquals(150, SettingsStore.DEFAULT_DISMISS_SWIPE_DP)
    }
}
