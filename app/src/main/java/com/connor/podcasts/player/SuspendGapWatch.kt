package com.connor.podcasts.player

/**
 * Detects whole-process suspension from the position ticker's cadence. The
 * ticker ticks every 500 ms on the main thread; a gap far past that means
 * every thread of this process stopped at once — the OS cached-app freezer
 * suspending a process it had demoted to cached state (the 2026-12-30
 * stalls: media3 lost the foreground service and could not legally regain
 * it from the background, the freezer froze the playing process, audio went
 * silent while the player still reported READY and isPlaying). A frozen
 * process records nothing while frozen, so the gap only becomes visible on
 * unfreeze (app foregrounded): this watch then produces one sample carrying
 * the gap, which the export could never show otherwise — before it, the
 * only trace was silence between a READY event and app_foreground.
 *
 * A main-thread stall also stretches the cadence; the anr watcher
 * (Telemetry.installAnrWatcher) covers that case, and its events let the
 * analysis tell the two apart. Fed one sample per ticker tick. Pure,
 * injected clock, unit-tested in SuspendGapWatchTest.
 */
internal class SuspendGapWatch(
    private val gapThresholdMs: Long = 5_000L
) {
    data class Gap(
        /** The wall time between this tick and the previous one. */
        val gapMs: Long,
        /** Position observed on the tick BEFORE the gap. */
        val positionMsBefore: Long,
        /** Position observed on the tick AFTER the gap. */
        val positionMsAfter: Long
    )

    private var lastElapsedMs = Long.MIN_VALUE
    private var lastPositionMs = 0L

    fun onTick(positionMs: Long, nowElapsedMs: Long): Gap? {
        val gapMs = if (lastElapsedMs == Long.MIN_VALUE) 0L else nowElapsedMs - lastElapsedMs
        val gap = if (gapMs > gapThresholdMs) {
            Gap(gapMs, lastPositionMs, positionMs)
        } else {
            null
        }
        lastElapsedMs = nowElapsedMs
        lastPositionMs = positionMs
        return gap
    }
}
