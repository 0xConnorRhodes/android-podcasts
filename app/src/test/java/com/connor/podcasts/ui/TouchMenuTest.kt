package com.connor.podcasts.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The episode long-press menu mechanism, mirrored from Movie Player's
 * TouchMenu (same clamp math, same capture): at the press point unless it
 * would run off screen, and a long press opens the menu AT the finger
 * while a normal tap still clicks.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class TouchMenuTest {

    @get:Rule
    val rule = createComposeRule()

    // --- clampMenuPosition: at the press point unless it would run off ---

    @Test
    fun clamp_keepsPressPointWhenMenuFits() {
        assertEquals(
            IntOffset(100, 200),
            clampMenuPosition(IntOffset(100, 200), IntSize(1080, 2400), IntSize(500, 300)),
        )
    }

    @Test
    fun clamp_shiftsLeftOnlyAsMuchAsNeededAtRightEdge() {
        assertEquals(
            IntOffset(580, 200),
            clampMenuPosition(IntOffset(1000, 200), IntSize(1080, 2400), IntSize(500, 300)),
        )
    }

    @Test
    fun clamp_shiftsUpOnlyAsMuchAsNeededAtBottomEdge() {
        assertEquals(
            IntOffset(100, 2100),
            clampMenuPosition(IntOffset(100, 2300), IntSize(1080, 2400), IntSize(500, 300)),
        )
    }

    @Test
    fun clamp_menuLargerThanWindowPinsToOrigin() {
        assertEquals(
            IntOffset(0, 0),
            clampMenuPosition(IntOffset(100, 200), IntSize(400, 400), IntSize(500, 500)),
        )
    }

    // --- capture: a long press records its offset and opens the menu at it ---

    @Test
    fun longPress_capturesPressOffsetAndOpensStarMenuAtIt() {
        var state: LongPressMenuState? = null
        var opens by mutableStateOf(0)
        rule.setContent {
            val s = rememberLongPressMenuState()
            state = s
            Box(Modifier.size(300.dp).testTag("row").longPressMenu(s, onClick = { opens++ })) {
                EpisodeStarMenu(
                    expanded = s.expanded,
                    pressOffset = s.pressOffset,
                    starred = false,
                    onDismiss = { s.dismiss() },
                    onToggleStar = {},
                )
            }
        }
        rule.onNodeWithTag("row").performTouchInput { longClick(Offset(37f, 53f)) }
        rule.waitForIdle()
        assertTrue(state!!.expanded)
        assertEquals(37f, state!!.pressOffset.x, 1f)
        assertEquals(53f, state!!.pressOffset.y, 1f)
        assertEquals(0, opens)
        // Unstarred: the star item, no select item on the New inbox rows.
        rule.onNodeWithText("Star episode").assertExists()
    }

    @Test
    fun menu_readsUnstarWhenAlreadyStarred_andSelectItemIsOptional() {
        var toggles by mutableStateOf(0)
        var selected by mutableStateOf(0)
        rule.setContent {
            EpisodeStarMenu(
                expanded = true,
                pressOffset = Offset.Zero,
                starred = true,
                onDismiss = {},
                onToggleStar = { toggles++ },
                onSelect = { selected++ },
            )
        }
        rule.onNodeWithText("Unstar episode").assertExists()
        rule.onNodeWithText("Select").performClick()
        assertEquals(1, selected)
        assertEquals(0, toggles)
    }

    @Test
    fun tap_doesNotOpenTheMenu() {
        var state: LongPressMenuState? = null
        var clicks by mutableStateOf(0)
        rule.setContent {
            val s = rememberLongPressMenuState()
            state = s
            Box(Modifier.size(300.dp).testTag("row").longPressMenu(s, onClick = { clicks++ })) {
                EpisodeStarMenu(
                    expanded = s.expanded,
                    pressOffset = s.pressOffset,
                    starred = false,
                    onDismiss = { s.dismiss() },
                    onToggleStar = {},
                )
            }
        }
        rule.onNodeWithTag("row").performTouchInput { down(Offset(10f, 10f)); up() }
        rule.waitForIdle()
        assertFalse(state!!.expanded)
        assertEquals(1, clicks)
    }
}
