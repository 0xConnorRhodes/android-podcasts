package com.connor.podcasts

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.advanceEventTime
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.connor.podcasts.ui.PlayerOpenDrag
import com.connor.podcasts.ui.expandPlayerOnDrag
import com.connor.podcasts.ui.expandSettlesOpen
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * The mini player bar's swipe-up expand drag (the audiobook MiniPlayerBar's
 * pull): drag-linked birth past 24dp, settle open at 40dp shown or a
 * 500dp/s fling, taps untouched. Drives [expandPlayerOnDrag] on a synthetic
 * bar row (clickable + play/pause IconButton children, the NowPlayingBar
 * structure) because the real bar reads the App-bound playback state.
 *
 * Robolectric density is 1 (1dp = 1px). Birth and commit measure the RAW
 * upward travel (24dp and 40dp; the slop only gates when the drag claims
 * the stream), so a ~30px drag births and springs back, and ~23px (past
 * slop, under birth) is a no-op whose tap is cancelled by the claim.
 * Velocity is controlled with advanceEventTime (moveBy has no
 * durationMillis in this compose version): steps are ~1px per 10-20ms so
 * the settle sees sub-fling velocity and the DISTANCE rule is what is
 * under test.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = android.app.Application::class)
class MiniPlayerExpandDragTest {

    @get:Rule
    val rule = createComposeRule()

    private val opens = AtomicInteger(0)
    private val toggles = AtomicInteger(0)

    @Before
    fun resetDrag() {
        PlayerOpenDrag.fraction.value = null
    }

    @After
    fun clearDrag() {
        PlayerOpenDrag.fraction.value = null
    }

    private fun setContent() {
        opens.set(0)
        toggles.set(0)
        rule.setContent {
            MaterialTheme {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(76.dp)
                        .testTag("mini_row")
                        .clickable { opens.incrementAndGet() }
                        .expandPlayerOnDrag { opens.incrementAndGet() },
                ) {
                    Text("Episode title", Modifier.weight(1f, fill = false))
                    IconButton(onClick = { toggles.incrementAndGet() }) {
                        Icon(Icons.Filled.Pause, contentDescription = "Pause")
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun slowDragPastCommitExpandsOpen() {
        setContent()

        // 120px raw travel (past the 40dp commit) over ~320ms (~375px/s,
        // under the 500dp/s fling) — the distance rule commits.
        rule.onNodeWithTag("mini_row").performTouchInput {
            down(center)
            repeat(20) {
                advanceEventTime(16)
                moveBy(Offset(0f, -6f))
            }
            up()
        }

        assertEquals(1, opens.get())
        rule.waitUntil(5_000) { PlayerOpenDrag.fraction.value == null }
    }

    @Test
    fun shortDragPastBirthSpringsBackIntoTheBar() {
        setContent()

        // 30px: past the 24dp birth (the player is birthed and the row
        // navigates), short of the 40dp commit and slow (~100px/s) — the
        // settle springs the fraction back down into the bar and clears it.
        rule.onNodeWithTag("mini_row").performTouchInput {
            down(center)
            repeat(15) {
                advanceEventTime(20)
                moveBy(Offset(0f, -2f))
            }
            up()
        }

        assertEquals(1, opens.get())
        rule.waitUntil(5_000) { PlayerOpenDrag.fraction.value == null }
    }

    @Test
    fun dragBelowBirthDistanceDoesNothing() {
        setContent()

        // 23px: past slop (so the claim cancels the row's tap) but under
        // the 24dp birth — no navigation, no fraction.
        rule.onNodeWithTag("mini_row").performTouchInput {
            down(center)
            repeat(11) {
                advanceEventTime(18)
                moveBy(Offset(0f, -2f))
            }
            up()
        }
        rule.waitForIdle()

        assertEquals(0, opens.get())
        assertEquals(null, PlayerOpenDrag.fraction.value)
    }

    @Test
    fun midDragReversalBirthsOnceAndSpringsBack() {
        setContent()

        // Up past birth (births once, navigates), back down below the
        // commit distance (the fraction retraces), release slow and short:
        // spring back. The reversal must not birth a second time.
        rule.onNodeWithTag("mini_row").performTouchInput {
            down(center)
            repeat(10) {
                advanceEventTime(16)
                moveBy(Offset(0f, -3f))
            }
            repeat(7) {
                advanceEventTime(16)
                moveBy(Offset(0f, 2f))
            }
            up()
        }

        assertEquals(1, opens.get())
        rule.waitUntil(5_000) { PlayerOpenDrag.fraction.value == null }
    }

    @Test
    fun flingSettlesOpenBelowTheCommitDistance() {
        setContent()

        // 33px total (under the 40dp commit) released at ~700px/s — the
        // fling rule commits where the distance rule would spring back.
        // Uniform 8px steps 8ms apart: the velocity tracker sees a fast
        // tail whether the slop crossed it early or late.
        rule.onNodeWithTag("mini_row").performTouchInput {
            down(center)
            repeat(4) {
                advanceEventTime(8)
                moveBy(Offset(0f, -8f))
            }
            moveBy(Offset(0f, -1f))
            up()
        }

        assertEquals(1, opens.get())
        rule.waitUntil(5_000) { PlayerOpenDrag.fraction.value == null }
    }

    @Test
    fun swipeDownDoesNotExpand() {
        setContent()

        rule.onNodeWithTag("mini_row").performTouchInput {
            down(center)
            repeat(12) {
                advanceEventTime(16)
                moveBy(Offset(0f, 8f))
            }
            up()
        }
        rule.waitForIdle()

        assertEquals(0, opens.get())
        assertEquals(null, PlayerOpenDrag.fraction.value)
    }

    @Test
    fun tapExpandsWithoutTouchingTheDragFraction() {
        setContent()

        rule.onNodeWithTag("mini_row").performClick()

        assertEquals(1, opens.get())
        assertEquals(null, PlayerOpenDrag.fraction.value)
    }

    @Test
    fun playPauseTapTogglesOnly() {
        setContent()

        rule.onNodeWithContentDescription("Pause").performClick()
        rule.waitForIdle()

        assertEquals(0, opens.get())
        assertEquals(1, toggles.get())
        assertEquals(null, PlayerOpenDrag.fraction.value)
    }

    @Test
    fun swipeStartingOnPlayPauseExpands() {
        setContent()

        // The drag claims the stream after slop, so the button's tap never
        // fires even though the gesture starts on it.
        rule.onNodeWithContentDescription("Pause").performTouchInput {
            down(center)
            repeat(12) {
                advanceEventTime(12)
                moveBy(Offset(0f, -12f))
            }
            up()
        }

        assertEquals(1, opens.get())
        assertEquals(0, toggles.get())
        rule.waitUntil(5_000) { PlayerOpenDrag.fraction.value == null }
    }

    @Test
    fun distanceBoundaryIsInclusive() {
        // Exactly 40dp shown settles open; a hair under springs back.
        assertTrue(expandSettlesOpen(shownPx = 40f, velocityY = 0f, commitPx = 40f, flingPx = 500f))
        assertFalse(expandSettlesOpen(shownPx = 39.9f, velocityY = 0f, commitPx = 40f, flingPx = 500f))
    }

    @Test
    fun flingBoundaryIsInclusive() {
        // 500dp/s or faster commits regardless of distance; slower springs back.
        assertTrue(expandSettlesOpen(shownPx = 5f, velocityY = -500f, commitPx = 40f, flingPx = 500f))
        assertFalse(expandSettlesOpen(shownPx = 5f, velocityY = -499.9f, commitPx = 40f, flingPx = 500f))
        // Downward (positive) velocity never commits by velocity.
        assertFalse(expandSettlesOpen(shownPx = 5f, velocityY = 300f, commitPx = 40f, flingPx = 500f))
    }
}
