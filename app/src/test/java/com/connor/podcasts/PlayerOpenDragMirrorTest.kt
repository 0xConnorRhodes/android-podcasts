package com.connor.podcasts

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.connor.podcasts.ui.PlayerOpenDrag
import com.connor.podcasts.ui.PlayerOpenDragMirror
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/**
 * The full player's side of the mini bar's swipe-up handoff (the audiobook
 * FingerFollowSheet's mirror): the collapse offset follows the bar's shared
 * fraction frame by frame; when the fraction clears, a parked offset aborts
 * (the player closes itself offscreen) and an offset at 0 stays open.
 * Drives [PlayerOpenDragMirror] standalone — PlayerScreen itself is
 * App-bound (Robolectric cannot survive the media3 graph).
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

    /** Returns the mirrored offset and the abort counter. */
    private fun setContent(): Pair<Animatable<Float, AnimationVector1D>, androidx.compose.runtime.MutableIntState> {
        val dragY = Animatable(0f)
        val aborted = mutableIntStateOf(0)
        rule.setContent {
            PlayerOpenDragMirror(dragY, onAborted = { aborted.intValue++ })
        }
        rule.waitForIdle()
        return dragY to aborted
    }

    // Robolectric density 1: the configuration screen height in px.
    private fun screenH(): Float {
        var h = 0f
        rule.runOnIdle {
            h = with(LocalDensity.current) {
                LocalConfiguration.current.screenHeightDp.dp.toPx()
            }
        }
        return h
    }

    @Test
    fun mirrorFollowsTheBarFraction() {
        val (dragY, _) = setContent()
        val h = screenH()

        PlayerOpenDrag.fraction.value = 0.9f
        rule.waitForIdle()
        assertEquals(h * 0.9f, dragY.value, "offset at fraction 0.9")

        PlayerOpenDrag.fraction.value = 0.4f
        rule.waitForIdle()
        assertEquals(h * 0.4f, dragY.value, "offset at fraction 0.4 (mid-drag)")
    }

    @Test
    fun handbackAtZeroKeepsThePlayerOpen() {
        val (dragY, aborted) = setContent()
        val h = screenH()

        PlayerOpenDrag.fraction.value = 0.3f
        rule.waitForIdle()
        PlayerOpenDrag.fraction.value = 0f
        rule.waitForIdle()
        // The bar committed: ownership handback must NOT close the player.
        PlayerOpenDrag.fraction.value = null
        rule.waitForIdle()

        assertEquals(0, aborted.value)
        assertEquals(0f, dragY.value, "offset parks at open")
    }

    @Test
    fun handbackParkedClosesSeamlessly() {
        val (dragY, aborted) = setContent()
        val h = screenH()

        // The bar aborted: the settle parked the fraction at 1 (fully
        // offscreen) and cleared it — the mirror closes the player.
        PlayerOpenDrag.fraction.value = 1f
        rule.waitForIdle()
        rule.waitUntil(5_000) { aborted.value == 1 }
        assertEquals(h, dragY.value)
    }
}
