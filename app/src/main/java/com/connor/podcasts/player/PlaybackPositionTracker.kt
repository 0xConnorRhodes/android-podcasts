package com.connor.podcasts.player

/**
 * Guards persisted playback positions against the controller's raw
 * position read during the window where that read is meaningless.
 *
 * Root cause of the 2026-11-09 resume bug (telemetry: sharp_notes's CouchDB
 * rev history showed pos=3,582,765 on Nov 7, then pos=0 written ~4ms after
 * each `last_played_restore` event): any [PlayerConnection] save fires when
 * playback parameters change — and every load (play AND restore) sets
 * playback parameters. Right after `setMediaItem(item, startMs)` the
 * controller's timeline update is still in flight, so `currentPosition`
 * reads 0 while the media item is loading, and reads stale values when the
 * item FAILED to prepare (offline play attempts — Connor's evenings were
 * offline, so the tap at 18:07 never produced audio and never produced a
 * real position). Writing that 0 (plus the un-finish in saveCurrent)
 * clobbered the real stored position locally, and the next app-open
 * flushOutdated pushed it to CouchDB, destroying the server copy too. The
 * next restore then correctly resumed from 0.
 *
 * Rule: until playback has actually started for a load (or resumed after a
 * paused seek), the position we INTENDED to load/seek to is the truth, not
 * whatever the controller's counter currently reports. Saves before that
 * point write the intended position; after `onPlayed` they write the live
 * controller position.
 *
 * Pure state machine, unit-tested in PlaybackPositionTrackerTest.
 */
class PlaybackPositionTracker {
    private var loadedAtMs: Long = 0L
    private var playedSinceLoad = false

    /** A media item (or restore) was loaded to start at [startMs]. */
    fun onLoad(startMs: Long) {
        loadedAtMs = startMs.coerceAtLeast(0)
        playedSinceLoad = false
    }

    /** A seek to [targetMs] landed (or is about to — it is the new truth).
     *  A seek while playing keeps live tracking (the counter advances from
     *  the target); a paused seek re-enters the pre-playback window where
     *  the target is the persisted position (paused seeks otherwise never
     *  get saved — nothing fires while paused). */
    fun onSeek(targetMs: Long, isPlayingNow: Boolean) {
        loadedAtMs = targetMs.coerceAtLeast(0)
        playedSinceLoad = isPlayingNow
    }

    /** isPlaying went true for this load: the controller counter is real. */
    fun onPlayed() {
        playedSinceLoad = true
    }

    /**
     * The position worth persisting right now. [controllerPositionMs] is
     * the raw controller read, or null when there is no current item.
     */
    fun effectivePositionMs(controllerPositionMs: Long?): Long {
        if (!playedSinceLoad) return loadedAtMs
        return controllerPositionMs?.coerceAtLeast(0) ?: loadedAtMs
    }

    /**
     * True when [effectivePositionMs] substituted the intended position for
     * a live read of [controllerPositionMs] — i.e. this save would have
     * clobbered the position with a meaningless read. Telemetry hooks this.
     */
    fun isGuarded(controllerPositionMs: Long?): Boolean =
        !playedSinceLoad && (controllerPositionMs?.coerceAtLeast(0) ?: 0L) != loadedAtMs
}
