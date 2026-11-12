package com.connor.podcasts.player

/**
 * Per-podcast intro/outro skip rules (Subscription.skipFirstSec /
 * skipLastSec), as pure functions so the edge cases are unit-testable
 * without a player.
 *
 * Guard that keeps every other rule safe: when the duration is known and
 * skipFirst + skipLast would cover the whole episode, BOTH skips are off
 * for that episode. Without it a short episode would load already past
 * its own end threshold and finish instantly, and a queue of such
 * episodes would burn through itself in a loop of instant finishes.
 *
 * Duration unknown (0 or negative, e.g. a stream that has not reported
 * one yet): skip-first still applies (it cannot be judged against the
 * end), and skip-last stays off until a real duration is known. The
 * playback ticker re-checks skip-last against the live duration, so it
 * arms itself as soon as the player reports one.
 */
object SkipPolicy {

    /** The position playback should start from, given the saved resume
     *  position [resumeMs]. A resume already past the intro is untouched;
     *  a resume inside the intro (including a fresh start at 0) moves to
     *  the end of the intro. */
    fun startPositionMs(
        resumeMs: Long,
        skipFirstSec: Int,
        skipLastSec: Int,
        durationMs: Long
    ): Long {
        val firstMs = skipFirstSec.coerceAtLeast(0) * 1000L
        if (firstMs <= 0) return resumeMs.coerceAtLeast(0)
        if (durationMs > 0 && !skipsFit(firstMs, skipLastSec, durationMs)) {
            return resumeMs.coerceAtLeast(0)
        }
        return maxOf(resumeMs.coerceAtLeast(0), firstMs)
    }

    /** The position at or past which playback counts as finished under
     *  skip-last, or null when skip-last is off for this episode (unset,
     *  unknown duration, or the combined skips would cover the episode). */
    fun endThresholdMs(
        skipFirstSec: Int,
        skipLastSec: Int,
        durationMs: Long
    ): Long? {
        val lastMs = skipLastSec.coerceAtLeast(0) * 1000L
        if (lastMs <= 0 || durationMs <= 0) return null
        val firstMs = skipFirstSec.coerceAtLeast(0) * 1000L
        if (!skipsFit(firstMs, skipLastSec, durationMs)) return null
        return durationMs - lastMs
    }

    /** True when [positionMs] has reached the skip-last threshold. */
    fun shouldFinishAt(
        positionMs: Long,
        skipFirstSec: Int,
        skipLastSec: Int,
        durationMs: Long
    ): Boolean {
        val threshold = endThresholdMs(skipFirstSec, skipLastSec, durationMs) ?: return false
        return positionMs >= threshold
    }

    /** Combined skips must leave something to play. */
    private fun skipsFit(firstMs: Long, skipLastSec: Int, durationMs: Long): Boolean =
        firstMs + skipLastSec.coerceAtLeast(0) * 1000L < durationMs
}
