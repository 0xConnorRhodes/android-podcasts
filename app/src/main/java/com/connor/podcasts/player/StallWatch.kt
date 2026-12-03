package com.connor.podcasts.player

/**
 * Detects a stalled audio sink from the position ticker: the player says
 * READY and isPlaying, the listener hears nothing useful, and the playhead
 * crawls. In the 2026-12-03 session the playhead moved 16 s in 54 s of
 * wall time while the state stayed READY (a sink stall raises no BUFFERING
 * event) — invisible in telemetry until now.
 *
 * Fed one sample per ticker tick. A window opens on the first playing
 * sample; once it spans [windowMs] it compares the media time that should
 * have elapsed (wall x speed) with what the position advanced. Below
 * [stallRatio] the window reports STALLED, once per stall; the first
 * window at or above [recoverRatio] after that reports RECOVERED. Seeks
 * (backwards, or a jump well past what playback could have covered — a
 * skip, skip-silence) re-anchor silently so they never read as a stall or
 * a recovery. Not-playing samples (pause, focus suppression, buffering)
 * close the window: only an isPlaying player can be stalled. Pure, injected
 * clock, unit-tested in StallWatchTest.
 */
internal class StallWatch(
    private val windowMs: Long = 15_000L,
    private val stallRatio: Double = 0.5,
    private val recoverRatio: Double = 0.9
) {
    enum class Event { STALLED, RECOVERED }

    data class Sample(
        val event: Event,
        val windowMs: Long,
        val expectedMs: Long,
        val advancedMs: Long
    )

    private var startElapsedMs = 0L
    private var startPositionMs = 0L
    private var windowOpen = false
    private var stalled = false

    fun onTick(positionMs: Long, playing: Boolean, speed: Float, nowElapsedMs: Long): Sample? {
        if (!playing) {
            windowOpen = false
            return null
        }
        if (!windowOpen) {
            anchor(positionMs, nowElapsedMs)
            return null
        }
        val wallMs = nowElapsedMs - startElapsedMs
        val advancedMs = positionMs - startPositionMs
        val expectedMs = (wallMs * speed).toLong()
        if (advancedMs < 0 || advancedMs > expectedMs + SEEK_SLACK_MS) {
            anchor(positionMs, nowElapsedMs)
            return null
        }
        if (wallMs < windowMs) return null
        val ratio = if (expectedMs <= 0) 1.0 else advancedMs.toDouble() / expectedMs
        val wasStalled = stalled
        val event = when {
            ratio < stallRatio -> Event.STALLED
            wasStalled && ratio >= recoverRatio -> Event.RECOVERED
            else -> null
        }
        stalled = ratio < stallRatio
        anchor(positionMs, nowElapsedMs)
        return when (event) {
            Event.STALLED -> if (wasStalled) null else Sample(event, wallMs, expectedMs, advancedMs)
            Event.RECOVERED -> Sample(event, wallMs, expectedMs, advancedMs)
            null -> null
        }
    }

    private fun anchor(positionMs: Long, nowElapsedMs: Long) {
        windowOpen = true
        startElapsedMs = nowElapsedMs
        startPositionMs = positionMs
    }

    private companion object {
        const val SEEK_SLACK_MS = 5_000L
    }
}
