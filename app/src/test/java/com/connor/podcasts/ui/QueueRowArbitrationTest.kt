package com.connor.podcasts.ui

import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * [ArbitratedRowSwipe] under real pointer input, on a row built like the
 * queue's: the arbitration container around a content row that carries
 * the long-press reorder detector, both riding on a container that
 * follows the vertical component of the drag (the sheet), under an
 * ancestor with a vertical drag detector standing in for the list.
 *
 * Robolectric numbers here (density 1, so 1dp = 1px): decision
 * distance 48px, touch slop 16px, long-press timeout 500ms, the row is
 * 320px wide (the dismiss distance is a quarter of it, 80px). Touches
 * are injected on the static outer container, so every position in this
 * file is a window position; injected on the row they would be relative
 * to wherever the row (and the sheet) have moved to.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = android.app.Application::class)
class QueueRowArbitrationTest {

    @get:Rule
    val rule = createComposeRule()

    // Touch points, in the row's own coordinates: the row's left edge is x = 0.
    private val origin = Offset(20f, 34f)
    private fun at(dx: Float, dy: Float) = origin + Offset(dx, dy)

    private val claims = AtomicInteger(0)
    private val removals = AtomicInteger(0)
    private val reorderStarts = AtomicInteger(0)
    // QueueRows disables the swipe for the reorder-dragged row; same here.
    private val enabled = mutableStateOf(true)
    // What the ancestor's vertical drag detector received.
    private var vertical = 0f
    // How far the row's container has followed it downward, like the sheet.
    private val sheet = mutableStateOf(0f)

    @Before
    fun reset() {
        claims.set(0)
        removals.set(0)
        reorderStarts.set(0)
        enabled.value = true
        vertical = 0f
        sheet.value = 0f
    }

    private fun setContent() {
        rule.setContent {
            MaterialTheme {
                Box(
                    Modifier
                        .fillMaxSize()
                        .testTag("container")
                        .pointerInput(Unit) {
                            detectVerticalDragGestures(
                                onVerticalDrag = { _, amount ->
                                    vertical += amount
                                    sheet.value += amount
                                }
                            )
                        }
                ) {
                    Box(Modifier.offset { IntOffset(0, sheet.value.roundToInt()) }) {
                        ArbitratedRowSwipe(
                        enabled = enabled.value,
                        onClaimHorizontal = { claims.incrementAndGet() },
                        onRemove = { removals.incrementAndGet() },
                        background = { Box(Modifier.fillMaxWidth().height(68.dp)) }
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(68.dp)
                                .testTag("row")
                                .pointerInput(Unit) {
                                    detectReorderDragAfterLongPress(
                                        onDragStart = {
                                            reorderStarts.incrementAndGet()
                                            enabled.value = false
                                        },
                                        onDragEnd = { enabled.value = true },
                                        onDragCancel = { enabled.value = true },
                                        onDrag = { _, _ -> }
                                    )
                                }
                        ) {
                            Text("Row", Modifier.align(Alignment.CenterVertically))
                        }
                    }
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun rowX(): Float = rule.onNodeWithTag("row").fetchSemanticsNode().positionInRoot.x

    private fun assertRowX(expected: Float, tolerance: Float = 1f) {
        val x = rowX()
        assertEquals("row offset x (expected ~$expected)", expected, x, tolerance)
    }


    @Test
    fun diagonalInsideTheWindowMovesTheRowAndTheAncestorUnconsumed() {
        setContent()

        // (12, 30): 32px of travel, inside the 48px window and past slop.
        rule.onNodeWithTag("container").performTouchInput { down(origin) }
        rule.onNodeWithTag("container").performTouchInput { moveTo(at(12f, 30f)) }
        rule.waitForIdle()

        assertRowX(12f)
        // The vertical component reached the ancestor, past its slop.
        assertEquals(30f - 16f, vertical, 0.5f)
        assertEquals(0, claims.get())

        rule.onNodeWithTag("container").performTouchInput { moveTo(at(20f, 90f)); up() }
        rule.waitForIdle()
    }

    @Test
    fun downDominantLockSpringsTheRowBackAndLeavesTheTouchToTheAncestor() {
        setContent()

        rule.onNodeWithTag("container").performTouchInput { down(origin) }
        rule.onNodeWithTag("container").performTouchInput { moveTo(at(12f, 30f)) }
        rule.waitForIdle()
        assertRowX(12f)

        // Past the window, still down-dominant: (20, 90).
        rule.onNodeWithTag("container").performTouchInput { moveTo(at(20f, 90f)) }
        rule.waitForIdle()

        // The loser springs back while the ancestor keeps the whole drag.
        assertRowX(0f)
        assertEquals(90f - 16f, vertical, 0.5f)

        // The lock is sticky: sideways travel from here stays the sheet's.
        rule.onNodeWithTag("container").performTouchInput {
            moveTo(at(150f, 190f))
            advanceEventTime(600)
            up()
        }
        rule.waitForIdle()

        assertRowX(0f)
        assertEquals(190f - 16f, vertical, 0.5f)
        assertEquals(0, claims.get())
        assertEquals(0, removals.get())
        assertEquals(0, reorderStarts.get())
    }

    @Test
    fun sidewaysDominantLockClaimsOnceTracksOneToOneAndDismissesPastTheDistance() {
        setContent()

        rule.onNodeWithTag("container").performTouchInput { down(origin) }
        rule.onNodeWithTag("container").performTouchInput { moveTo(at(40f, 4f)) }
        rule.waitForIdle()
        assertEquals(0, claims.get())
        assertRowX(40f)

        // (70, 8): past the window, sideways-dominant.
        rule.onNodeWithTag("container").performTouchInput { moveTo(at(70f, 8f)) }
        rule.waitForIdle()
        assertEquals(1, claims.get())
        assertRowX(70f)

        // Tracks 1:1 in either direction.
        rule.onNodeWithTag("container").performTouchInput { moveTo(at(-30f, 28f)) }
        rule.waitForIdle()
        assertRowX(-30f)
        assertEquals(1, claims.get())

        // Slow, so the distance rule decides: 200px is past the 80px
        // dismiss distance. The ancestor saw nothing once the row claimed.
        rule.onNodeWithTag("container").performTouchInput {
            repeat(10) {
                advanceEventTime(40)
                moveTo(at(-30f + 23f * (it + 1), 28f))
            }
            advanceEventTime(600)
            up()
        }
        rule.waitForIdle()

        assertEquals(1, claims.get())
        assertEquals(1, removals.get())
        assertEquals(0f, vertical, 0.01f)
        assertEquals(0, reorderStarts.get())
    }

    @Test
    fun sidewaysDragReleasedShortOfTheDistanceSpringsBack() {
        setContent()

        rule.onNodeWithTag("container").performTouchInput {
            down(origin)
            moveTo(at(60f, 0f))
            advanceEventTime(600)
            up()
        }
        rule.waitForIdle()

        assertEquals(1, claims.get())
        assertEquals(0, removals.get())
        assertRowX(0f)
    }

    @Test
    fun shortSidewaysFlickInsideTheWindowIsDecidedByItsFinalDisplacement() {
        setContent()

        // 20px in 8ms, released inside the window: the final displacement
        // (past slop, sideways) decides a horizontal claim. Whether the
        // fling then commits is left to the e2e scenario: Robolectric's
        // VelocityTracker answers ~0px/s for an injected flick.
        rule.onNodeWithTag("container").performTouchInput {
            down(origin)
            advanceEventTime(8)
            moveTo(at(20f, 0f), delayMillis = 0)
            up()
        }
        rule.waitForIdle()

        assertEquals(1, claims.get())
    }

    @Test
    fun shortDownFlickInsideTheWindowIsNotAClaim() {
        setContent()

        rule.onNodeWithTag("container").performTouchInput {
            down(origin)
            advanceEventTime(8)
            moveTo(at(3f, 20f), delayMillis = 0)
            up()
        }
        rule.waitForIdle()

        assertEquals(0, claims.get())
        assertEquals(0, removals.get())
        assertRowX(0f)
    }

    @Test
    fun theSheetMovingUnderTheDragDoesNotHideTheTravel() {
        setContent()

        // The row's node rides on the sheet and, inside the window, on its
        // own translation, so "position now minus position at the down" read
        // in that node's space comes up short by however far the row has
        // moved meanwhile. Step by step the shortfall grows and no drag ever
        // reaches the decision distance (the phone pool AVD measured a 73px
        // drag as 41px, 2026-12-06). The running sum of per-event deltas
        // sees the whole travel.
        rule.onNodeWithTag("container").performTouchInput { down(origin) }
        rule.onNodeWithTag("container").performTouchInput { moveTo(at(12f, 30f)) }
        rule.waitForIdle()
        assertEquals(14f, sheet.value, 0.01f)
        assertRowX(12f)

        // 54px of real travel so far, past the decision distance. In the
        // row's space this event reads as (8, 36): the row has drifted 12px
        // right and ridden 14px down with the sheet, and 37px is still
        // inside the window.
        rule.onNodeWithTag("container").performTouchInput { moveTo(at(20f, 50f)) }
        rule.waitForIdle()
        assertEquals(34f, sheet.value, 0.01f)

        assertRowX(0f)
        assertEquals(0, claims.get())

        // The sheet keeps the rest of the drag.
        rule.onNodeWithTag("container").performTouchInput { moveTo(at(20f, 90f)); up() }
        rule.waitForIdle()
        assertEquals(74f, vertical, 0.01f)
        assertEquals(0, removals.get())
    }

    @Test
    fun tapDoesNothing() {
        setContent()

        rule.onNodeWithTag("container").performTouchInput { click(origin) }
        rule.waitForIdle()

        assertEquals(0, claims.get())
        assertEquals(0, removals.get())
        assertEquals(0, reorderStarts.get())
        assertRowX(0f)
    }

    @Test
    fun aNewTouchDuringTheDismissalDoesNotStrandTheRow() {
        setContent()

        // Hold the clock so the 180ms fly-out is still running when the next
        // touch lands on the row.
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("container").performTouchInput {
            down(origin)
            moveTo(at(200f, 0f))
            advanceEventTime(600)
            up()
        }
        rule.mainClock.advanceTimeBy(32)
        rule.onNodeWithTag("container").performTouchInput { down(origin); up() }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()

        assertEquals(1, removals.get())
        assertEquals(1, claims.get())
    }

    @Test
    fun reorderArmedMidWindowOwnsTheRestOfTheTouch() {
        setContent()

        // Sub-slop drift, then a hold past the long-press timeout: the row
        // tracks the drift inside the window, then the reorder arms.
        rule.onNodeWithTag("container").performTouchInput { down(origin) }
        rule.onNodeWithTag("container").performTouchInput { moveTo(at(4f, 3f)) }
        rule.waitForIdle()
        assertRowX(4f)
        rule.mainClock.advanceTimeBy(700)
        rule.waitForIdle()
        assertEquals(1, reorderStarts.get())

        // The reorder drag travels far and sideways-dominant, far enough
        // that a detector still arbitrating would lock horizontal, claim
        // and dismiss on release. The arbitration must not follow, lock,
        // claim or dismiss: it dropped its offset and sat out the moment
        // the content took the touch.
        rule.onNodeWithTag("container").performTouchInput {
            moveTo(at(120f, 30f))
            moveTo(at(240f, 60f))
            advanceEventTime(600)
            up()
        }
        rule.waitForIdle()

        assertRowX(0f)
        assertEquals(1, reorderStarts.get())
        assertEquals(0, claims.get())
        assertEquals(0, removals.get())
        assertEquals(0f, vertical, 0.01f)
    }

    @Test
    fun dragMovedPastSlopBeforeTheTimeoutIsNotAReorder() {
        setContent()

        // (30, 0): past slop, inside the window, and nothing consumes it
        // (no vertical component for the ancestor to claim), so the
        // long-press wait is still armed. Held well past the timeout: the
        // touch moved before the timeout, so the reorder must not start.
        rule.onNodeWithTag("container").performTouchInput { down(origin) }
        rule.onNodeWithTag("container").performTouchInput { moveTo(at(30f, 0f)) }
        rule.waitForIdle()
        assertRowX(30f)
        rule.mainClock.advanceTimeBy(700)
        rule.onNodeWithTag("container").performTouchInput { moveTo(at(34f, 0f)) }
        rule.waitForIdle()
        assertEquals(0, reorderStarts.get())
        assertRowX(34f)

        // Sideways past the window: a slow swipe is still a swipe.
        rule.onNodeWithTag("container").performTouchInput {
            moveTo(at(90f, 0f))
            advanceEventTime(600)
            up()
        }
        rule.waitForIdle()

        assertEquals(0, reorderStarts.get())
        assertEquals(1, claims.get())
        // 90px is past the 80px dismiss distance.
        assertEquals(1, removals.get())
    }
}
