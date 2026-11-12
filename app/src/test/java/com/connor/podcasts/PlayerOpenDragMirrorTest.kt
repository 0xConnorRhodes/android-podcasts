package com.connor.podcasts

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.connor.podcasts.ui.PlayerOpenDrag
import com.connor.podcasts.ui.PlayerOpenDragMirror
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * The full player's side of the mini bar's swipe-up handoff (the audiobook
 * FingerFollowSheet's mirror): the collapse offset follows the bar's shared
 * fraction frame by frame; when the fraction clears, a parked offset aborts
 * (the player closes itself offscreen) and an offset at 0 stays open.
 * Drives [PlayerOpenDragMirror] standalone — PlayerScreen itself is
 * App-bound (Robolectric cannot survive the media3 graph). The abort
 * counter is a plain AtomicInteger: it is written from the mirror's
 * snapshotFlow collector and polled from the test thread, and a snapshot
 * write there is only visible after the next apply — a flaky read for an
 * assertion, fine for a callback (production writes real state that
 * recomposition reacts to on the next frame).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = android.app.Application::class)
class PlayerOpenDragMirrorTest {

    @get:Rule
    val rule = createComposeRule()

    @Before
    fun resetDrag() {
        PlayerOpenDrag.fraction.value = null
    }

    @After
    fun clearDrag() {
        PlayerOpenDrag.fraction.value = null
    }

    /** Returns the mirrored offset, the abort counter, and the screen height in px. */
    private fun setContent(): Triple<Animatable<Float, AnimationVector1D>, AtomicInteger, Float> {
        val dragY = Animatable(0f)
        val aborted = AtomicInteger(0)
        var screenH = 0f
        rule.setContent {
            // Robolectric density 1: the configuration screen height in px.
            val h = with(LocalDensity.current) {
                LocalConfiguration.current.screenHeightDp.dp.toPx()
            }
            androidx.compose.runtime.SideEffect { screenH = h }
            PlayerOpenDragMirror(dragY, onAborted = { aborted.incrementAndGet() })
        }
        rule.waitForIdle()
        return Triple(dragY, aborted, screenH)
    }

    @Test
    fun mirrorFollowsTheBarFraction() {
        val (dragY, aborted, h) = setContent()

        PlayerOpenDrag.fraction.value = 0.9f
        rule.waitForIdle()
        assertEquals(h * 0.9f, dragY.value, 0.01f)

        PlayerOpenDrag.fraction.value = 0.4f
        rule.waitForIdle()
        assertEquals(h * 0.4f, dragY.value, 0.01f)
        assertEquals(0, aborted.get())
    }

    @Test
    fun handbackAtZeroKeepsThePlayerOpen() {
        val (dragY, aborted, h) = setContent()

        PlayerOpenDrag.fraction.value = 0.3f
        rule.waitForIdle()
        PlayerOpenDrag.fraction.value = 0f
        rule.waitForIdle()
        // The bar committed: ownership handback must NOT close the player.
        PlayerOpenDrag.fraction.value = null
        rule.waitForIdle()

        assertEquals(0, aborted.get())
        assertEquals(0f, dragY.value, 0.01f)
    }

    @Test
    fun handbackParkedClosesSeamlessly() {
        val (dragY, aborted, h) = setContent()

        // The bar aborted: the settle parked the fraction at 1 (fully
        // offscreen), then cleared it — the mirror closes the player.
        PlayerOpenDrag.fraction.value = 1f
        rule.waitForIdle()
        PlayerOpenDrag.fraction.value = null
        // waitUntil only polls; it does not advance the compose frame clock,
        // and snapshotFlow's emission needs a frame. Drive frames instead.
        var frames = 0
        while (aborted.get() == 0 && frames++ < 120) {
            rule.mainClock.advanceTimeBy(16)
            rule.waitForIdle()
        }
        assertEquals(1, aborted.get())
        assertEquals(h, dragY.value, 0.01f)
    }
}
