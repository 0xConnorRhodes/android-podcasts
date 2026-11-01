package com.connor.podcasts2

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.connor.podcasts2.ui.SegmentedTabs
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Episode sheet's Show notes | Chapters segmented pills: render + tap wiring.
 *  application override: the manifest App wires media3 playback on onCreate,
 *  and Robolectric's shadowed bindService NPEs inside media3 when the compose
 *  idling loop drains the main looper — this test needs no app state. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = android.app.Application::class)
class SegmentedTabsTest {

    @get:Rule val rule = createComposeRule()

    @Test
    fun `both pills render with the chapter count badge`() {
        rule.setContent {
            MaterialTheme { SegmentedTabs(chapterCount = 6, selected = 0, onSelect = {}) }
        }
        rule.onNodeWithText("Show notes").assertIsDisplayed()
        rule.onNodeWithText("Chapters").assertIsDisplayed()
        rule.onNodeWithText("6").assertIsDisplayed()
    }

    @Test
    fun `tapping a pill reports the selection`() {
        var picked = -1
        rule.setContent {
            MaterialTheme {
                SegmentedTabs(chapterCount = 6, selected = 0, onSelect = { picked = it })
            }
        }
        rule.onNodeWithText("Chapters").performClick()
        rule.runOnIdle { assertEquals(1, picked) }
        rule.onNodeWithText("Show notes").performClick()
        rule.runOnIdle { assertEquals(0, picked) }
    }
}
