package com.connor.podcasts.clip

/**
 * Cut-window math for audio clips: which stream samples (frames) fall inside
 * [startUs, endUs), with each cut snapped to the nearest sample boundary and
 * timestamps rebased so the clip starts at 0.
 *
 * A requested cut time usually lands inside a frame, so the cut snaps to
 * whichever neighbouring frame boundary is nearer — at most half a frame of
 * error, tens of milliseconds for podcast audio (26 ms for MPEG-1 Layer III
 * at 44.1 kHz, 23 ms for AAC at 44.1 kHz).
 *
 * Pure math, no Android types: shared by the MP3 frame copier and the
 * extractor/muxer sample copier, and unit-tested directly. The copiers hold
 * one unemitted sample while streaming, because the end decision needs the
 * sample that crosses [endUs] to weigh the last one against.
 */
class ClipCuts(val startUs: Long, val endUs: Long) {

    /**
     * First frame of the clip: the nearer of the last sample before
     * [startUs] ([prevPts], null when the clip starts at or before the
     * first sample) and the first sample at/after it ([curPts]). Ties go
     * to the earlier boundary.
     */
    fun snapStart(prevPts: Long?, curPts: Long): Long {
        if (prevPts == null) return curPts
        return if (startUs - prevPts <= curPts - startUs) prevPts else curPts
    }

    /**
     * Whether the last in-window sample ([lastKeptPts]) stays in the clip,
     * weighed against the sample that crosses the end ([nextPts], the first
     * at/after [endUs]). Keeping it extends the clip to nextPts (overshoot
     * nextPts - endUs); dropping it truncates back to its start (undershoot
     * endUs - lastKeptPts). Keep whichever error is smaller; ties keep, so
     * an end cut on an exact frame boundary is exact.
     */
    fun keepLastFrame(lastKeptPts: Long, nextPts: Long): Boolean =
        nextPts - endUs <= endUs - lastKeptPts

    /**
     * Reference selection over a whole ordered sample-time list: returns the
     * kept times rebased so the first is 0. Empty when no sample falls in
     * the window (e.g. the cut range starts past the end of the stream).
     * The streaming copiers implement the same rules one sample at a time;
     * tests pin the two together.
     */
    fun select(samplePtsUs: List<Long>): List<Long> {
        val startIdx = samplePtsUs.indexOfFirst { it >= startUs }
        if (startIdx < 0) return emptyList()
        val firstAtOrAfter = samplePtsUs[startIdx]
        val base = snapStart(samplePtsUs.getOrNull(startIdx - 1), firstAtOrAfter)
        val kept = ArrayList<Long>()
        var held = -1L // last in-window sample, emitted once the next is known
        var i = if (base == firstAtOrAfter) startIdx else startIdx - 1
        while (i < samplePtsUs.size) {
            val pts = samplePtsUs[i]
            if (pts >= endUs) {
                if (held >= 0 && keepLastFrame(held, pts)) kept.add(held - base)
                return kept
            }
            if (held >= 0) kept.add(held - base)
            held = pts
            i++
        }
        if (held >= 0) kept.add(held - base) // end past the stream: keep to the last
        return kept
    }
}
