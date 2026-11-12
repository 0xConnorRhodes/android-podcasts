@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.connor.podcasts.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Finger-following handoff between the mini player bar and the full player
 * (the audiobook player's PlaybackOpenDrag protocol, Podcasts edition).
 * While the bar owns an expand drag — the swipe-up pull: the player tracks
 * the finger from its first pixels — it writes the player's offset here as
 * a FRACTION of screen height (0 = fully open, 1 = parked below the
 * screen) and the player scene mirrors it into its own collapse offset.
 *
 * Protocol: the bar navigates as soon as the drag shows intent (past its
 * birth distance), keeps writing [fraction] until the finger lifts, then
 * settles it itself (animate to 0 on commit, to 1 on abort) and clears it.
 * A null fraction hands ownership back to the player scene: after a
 * bar-driven birth, null with the offset still parked (>= ~1) means the
 * drag aborted, so the scene closes itself (it is already fully offscreen,
 * so the close is seamless); null at 0 means the drag committed and the
 * player's own swipe-down collapse takes over.
 */
object PlayerOpenDrag {
    val fraction = mutableStateOf<Float?>(null)
}

/** Upward drag distance (dp) at which the full player is birthed to follow the finger. */
private val BirthDragDistance = 24.dp

/** Shown-player distance (dp) at which a released expand drag settles open. */
private val ExpandSwipeDistance = 40.dp

/** Upward fling velocity (dp/s) that settles a released expand drag open regardless of distance. */
private val ExpandFlingVelocity = 500.dp

/**
 * The release rule for a bar-driven expand drag, exactly the audiobook
 * mini player's: commit to fully open at [ExpandSwipeDistance] of shown
 * drag distance, or on an upward fling at [ExpandFlingVelocity] or
 * faster; anything less springs back down into the bar. Extracted so the
 * thresholds and their boundaries are pinned by plain unit tests.
 */
internal fun expandSettlesOpen(shownPx: Float, velocityY: Float, commitPx: Float, flingPx: Float): Boolean =
    shownPx >= commitPx || velocityY <= -flingPx

/**
 * The mini player bar's swipe-up expand, as a modifier (the audiobook
 * MiniPlayerBar's drag, extracted so the pure gesture is unit-testable
 * apart from NowPlayingBar's App-bound state).
 *
 * The bar row keeps its own tap (clickable) — this detector claims the
 * pointer stream only after touch slop, and only on the Initial pass, so
 * taps reach the row and its buttons unchanged: a tap on play/pause never
 * expands, and a tap anywhere else expands exactly once (via the
 * clickable, not this drag). The bar is docked outside the scroll
 * containers, so the gesture never competes with list scrolling.
 *
 * Past [BirthDragDistance] of upward travel the player is birthed at the
 * finger's position and tracks it frame by frame (mid-drag reversals
 * included); on release it settles open or back down into the bar by drag
 * distance and fling velocity (see [PlayerOpenDrag]).
 */
fun Modifier.expandPlayerOnDrag(onOpenPlayer: () -> Unit): Modifier = composed {
    val density = LocalDensity.current
    val screenH = with(density) { LocalConfiguration.current.screenHeightDp.dp.toPx() }
    val commitPx = with(density) { ExpandSwipeDistance.toPx() }
    val birthPx = with(density) { BirthDragDistance.toPx() }
    val flingPx = with(density) { ExpandFlingVelocity.toPx() }
    val scope = rememberCoroutineScope()
    val open = rememberUpdatedState(onOpenPlayer)
    val tracker = remember { VelocityTracker() }
    pointerInput(Unit) {
        awaitEachGesture {
            // Initial pass: see every event before the row's children and
            // its own clickable can react to it.
            val down = awaitPointerEvent(PointerEventPass.Initial).changes
                .firstOrNull { it.pressed } ?: return@awaitEachGesture
            var total = 0f
            var claimed = false
            var driving = false
            tracker.resetTracking()
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                total += change.positionChange().y
                if (claimed) {
                    // Coalesced moves carry the intermediate events; without
                    // them the velocity tracker sees one sample and reports 0.
                    change.historical.forEach { h ->
                        tracker.addPosition(h.uptimeMillis, h.position)
                    }
                    tracker.addPosition(change.uptimeMillis, change.position)
                }
                if (!claimed && abs(total) > viewConfiguration.touchSlop) {
                    claimed = true
                }
                if (claimed) {
                    event.changes.forEach { it.consume() }
                    // Birth the full player once the drag shows real upward
                    // intent; from then on the player tracks the finger
                    // through the shared fraction (the player scene mirrors
                    // it into its collapse offset).
                    if (!driving && -total >= birthPx) {
                        driving = true
                        PlayerOpenDrag.fraction.value = (1f + total / screenH).coerceIn(0f, 1f)
                        open.value()
                    } else if (driving) {
                        PlayerOpenDrag.fraction.value = (1f + total / screenH).coerceIn(0f, 1f)
                    }
                }
                if (!change.pressed) {
                    if (driving) {
                        // Settle by drag distance and fling velocity (the
                        // audiobook bar's rule): past the commit distance
                        // (or a fast upward fling) the player rides the rest
                        // of the way open; otherwise it slides back down
                        // into the bar (spring) and the player scene closes
                        // itself offscreen.
                        settleExpandDrag(scope, tracker, screenH, commitPx, flingPx)
                    }
                    break
                }
            }
        }
    }
}

/**
 * Release settle of a bar-driven expand drag: the bar owns the settling
 * animation and keeps mirroring it into [PlayerOpenDrag.fraction] so the
 * player scene follows the settle frame by frame, then clears the fraction
 * to hand ownership back (see the object's protocol).
 */
private fun settleExpandDrag(
    scope: CoroutineScope,
    tracker: VelocityTracker,
    screenH: Float,
    commitPx: Float,
    flingPx: Float,
) {
    val velocity = tracker.calculateVelocity().y
    val start = PlayerOpenDrag.fraction.value ?: 1f
    scope.launch {
        val anim = Animatable(start)
        val mirror = launch {
            snapshotFlow { anim.value }.collect { PlayerOpenDrag.fraction.value = it }
        }
        // start is a fraction of screen height; the commit distance is
        // pixels — compare shown pixels to pixels.
        val shownPx = (1f - start) * screenH
        if (expandSettlesOpen(shownPx, velocity, commitPx, flingPx)) {
            anim.animateTo(0f, tween(300, easing = FastOutSlowInEasing), initialVelocity = velocity)
        } else {
            anim.animateTo(1f, spring(stiffness = Spring.StiffnessMediumLow), initialVelocity = velocity)
        }
        mirror.cancel()
        PlayerOpenDrag.fraction.value = null
    }
}

/**
 * The full player's side of the bar-driven birth (the audiobook
 * FingerFollowSheet's mirror): while the bar owns the drag
 * ([PlayerOpenDrag.fraction] != null) the player's collapse offset follows
 * it frame by frame; when the bar's settle finishes and clears the
 * fraction, a parked offset means the drag aborted (close seamlessly — the
 * player is fully offscreen) and an offset at 0 means the drag committed
 * (stay open; the player's own swipe-down collapse takes over).
 *
 * [PlayerScreen] must be born AT the drag position (no slide-in): it
 * initializes its offset from the fraction before composing anything.
 */
@Composable
fun PlayerOpenDragMirror(dragY: Animatable<Float, androidx.compose.animation.core.AnimationVector1D>, onAborted: () -> Unit) {
    val density = LocalDensity.current
    // Same conversion frame as the bar (configuration screen height), so
    // the mirrored offsets line up with what the bar is dragging.
    val screenH = with(density) { LocalConfiguration.current.screenHeightDp.dp.toPx() }
    val abort = rememberUpdatedState(onAborted)
    LaunchedEffect(Unit) {
        snapshotFlow { PlayerOpenDrag.fraction.value }.collect { f ->
            if (f == null) {
                if (dragY.value >= screenH * 0.999f) abort.value()
            } else {
                dragY.snapTo((f * screenH).roundToInt().toFloat())
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose { PlayerOpenDrag.fraction.value = null }
    }
}
