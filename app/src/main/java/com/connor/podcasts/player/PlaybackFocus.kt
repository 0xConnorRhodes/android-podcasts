package com.connor.podcasts.player

import android.media.AudioManager
import androidx.media3.common.Player
import com.connor.podcasts.telemetry.Telemetry

/**
 * The app's own audio-focus policy, replacing media3's built-in handling
 * (the player is built with handleAudioFocus = false; see PlaybackService).
 *
 * Why this exists (2026-11-11, telemetry-driven):
 *
 * Tonight's telemetry (podcasts-telemetry, Pixel 9 Pro Fold)
 * recorded playback stopping twice in the background. Stop 1 at 20:50:50
 * CST: play_when_ready went false with reason AUDIO_FOCUS_LOSS and
 * playback_focus{otherActive=1} — a PERMANENT focus loss from a requester
 * that was not playing any audio (one active playback configuration, our
 * own; a second app actually playing would have added one). No error, no
 * crash. Under media3's handling a permanent loss is final: it sets
 * playWhenReady false AND abandons focus, so the app can never learn when
 * the silent holder later gives focus up, and playback stayed stopped
 * until the app was reopened 15 minutes later (new process, restore at
 * the loss position +14 ms). Movie Player telemetry shows that app in
 * use on the phone from 20:53 to 21:06, consistent with a media app
 * grabbing focus on open/prepare minutes before it played anything
 * audible — from the listener's seat, nothing else was playing.
 *
 * Stop 2 (~21:19:20 CST) left no event at all: sync pushes (fired every
 * 5 s while isPlaying) dropped from ~10 expected to 2 in the last minute
 * before the user's pause press, while playWhenReady stayed true — the
 * player sat in isPlaying=false with no play_when_ready, focus, error,
 * noisy, or state event, because the old telemetry never recorded
 * isPlaying, playback state, or suppression. A transient-focus
 * suppression (media3's pausedForAudioFocusLoss) is exactly that shape.
 *
 * The policy here is deliberately NOT the v74 guard. v74 re-requested
 * focus on a 1.5 s timer whenever getActivePlaybackConfigurations showed
 * nobody playing — and dictation is not a playback configuration, so it
 * pressed play again mid-dictation and talked over it; Connor had it
 * removed in v75, correctly. This controller:
 *
 *  - never re-requests focus and never uses a timer. The ONLY resume
 *    trigger is the system's own AUDIOFOCUS_GAIN callback, which Android
 *    delivers to a still-registered listener when the focus holder
 *    abandons focus. While any other app still holds focus, no gain
 *    arrives and nothing resumes — talking over dictation or another
 *    player is impossible by construction.
 *  - keeps the focus listener registered after a permanent loss (media3
 *    abandons; we do not) so that gain can arrive at all.
 *  - resumes after a focus pause only when, at gain time, the number
 *    of active playback configurations has not grown past what it was
 *    when the loss hit, and the loss is at most [RESUME_WINDOW_MS]
 *    old. (The raw count includes our own player's configuration —
 *    it stays in the list while paused — and the public API offers no
 *    way to tell ours apart: AudioPlaybackConfiguration exposes no
 *    client uid/pid. AVD verification of the first version, which
 *    required a raw count of 0, proved the point: the gain after a
 *    phone call was vetoed by our own configuration, otherActive=1,
 *    and playback never resumed. Comparing against the loss-time
 *    baseline asks the question that actually matters: is anybody
 *    playing now who was not already there when we were stopped?)
 *    A user pause, a headphone unplug, or the end of the episode
 *    cancels any pending resume and abandons focus.
 *  - treats transient losses (and can-duck losses — content type is
 *    SPEECH, which pauses when ducked) the way media3 did: pause, then
 *    resume on gain. Dictation holds transient focus for its whole
 *    session, so its gain arrives only when dictation ends.
 *
 * Every transition is emitted as telemetry (`playback_focus`), and
 * PlaybackTelemetry now also records isPlaying / playback state /
 * suppression changes, so the next background stop names itself.
 */
class PlaybackFocusController(
    private val player: Player,
    private val gateway: FocusGateway,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onEvent: (String, Map<String, Any?>) -> Unit = Telemetry::event
) {
    /** Platform focus operations, seamed for unit tests. */
    interface FocusGateway {
        /** AudioManager.AUDIOFOCUS_REQUEST_* for a gain request. */
        fun requestGain(): Int

        fun abandon()

        /**
         * AudioManager.getActivePlaybackConfigurations().size right
         * now. This is the RAW count: it includes this app's own
         * player (a paused player's configuration stays in the list),
         * and the public API cannot tell configurations apart by
         * owner. Callers must compare counts, never expect 0 to mean
         * "nobody else is playing".
         */
        fun otherActiveCount(): Int
    }

    private var resumeOnGain = false
    private var lossAtMs = 0L

    /** Raw active-configuration count captured when the current
     *  resume was armed; the gain-time count must not exceed it. */
    private var baselineActiveCount = -1

    /**
     * The playWhenReady value our own last internal play()/pause() will
     * produce, so the player listener below does not mistake it for a
     * user action. Consumed by the matching change event (or expired).
     */
    private var internalPending: Boolean? = null
    private var internalPendingAtMs = 0L

    val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val pending = internalPending
            if (pending != null && pending == playWhenReady &&
                nowMs() - internalPendingAtMs <= INTERNAL_MARKER_TTL_MS
            ) {
                internalPending = null
                return // our own focus action, already handled
            }
            internalPending = null
            when {
                playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ->
                    onUserPlay()
                !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ->
                    onUserStop()
                !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY ->
                    onUserStop()
                !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM ->
                    onUserStop()
            }
        }
    }

    fun start() {
        player.addListener(listener)
    }

    fun stop() {
        player.removeListener(listener)
        resumeOnGain = false
        baselineActiveCount = -1
        gateway.abandon()
    }

    /** Forwarded from the platform OnAudioFocusChangeListener. */
    fun onAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> onFocusLoss(transient = false)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> onFocusLoss(transient = true)
            AudioManager.AUDIOFOCUS_GAIN -> onFocusGain()
            else -> Unit
        }
    }

    private fun onUserPlay() {
        // A deliberate play press always wins over a pending resume.
        resumeOnGain = false
        baselineActiveCount = -1
        when (gateway.requestGain()) {
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                // Someone else holds focus right now; Android will deliver
                // AUDIOFOCUS_GAIN when they abandon. Wait paused instead
                // of playing over them.
                resumeOnGain = true
                lossAtMs = nowMs()
                baselineActiveCount = gateway.otherActiveCount()
                internalPause()
                onEvent(
                    "playback_focus",
                    mapOf(
                        "decision" to "play_delayed_waiting_gain",
                        "positionMs" to player.currentPosition,
                        "otherActive" to gateway.otherActiveCount()
                    )
                )
            }
            AudioManager.AUDIOFOCUS_REQUEST_FAILED -> {
                internalPause()
                onEvent(
                    "playback_focus",
                    mapOf(
                        "decision" to "play_request_failed",
                        "positionMs" to player.currentPosition,
                        "otherActive" to gateway.otherActiveCount()
                    )
                )
            }
            else -> Unit // GRANTED: playback proceeds, nothing to record
        }
    }

    private fun onUserStop() {
        resumeOnGain = false
        baselineActiveCount = -1
        gateway.abandon()
    }

    private fun onFocusLoss(transient: Boolean) {
        if (!player.playWhenReady) {
            // Already paused (by the user, or by an earlier loss). A loss
            // arriving now must not arm a resume the user didn't ask for.
            return
        }
        resumeOnGain = true
        lossAtMs = nowMs()
        val otherActive = gateway.otherActiveCount()
        baselineActiveCount = otherActive
        internalPause()
        onEvent(
            "playback_focus",
            mapOf(
                "decision" to if (transient) "paused_transient_loss" else "paused_focus_loss",
                "positionMs" to player.currentPosition,
                "otherActive" to otherActive
            )
        )
    }

    private fun onFocusGain() {
        if (!resumeOnGain) return
        resumeOnGain = false
        val baseline = baselineActiveCount
        baselineActiveCount = -1
        val ageMs = nowMs() - lossAtMs
        val otherActive = gateway.otherActiveCount()
        // The raw count includes our own player's configuration, so
        // "nobody else is playing" cannot be count == 0. It is: the
        // count has not grown past what it was when the loss hit
        // (see the class doc; AVD-verified 2026-11-11).
        if (ageMs <= RESUME_WINDOW_MS && baseline >= 0 && otherActive <= baseline) {
            internalPlay()
            onEvent(
                "playback_focus",
                mapOf(
                    "decision" to "resumed_focus_gain",
                    "positionMs" to player.currentPosition,
                    "otherActive" to otherActive,
                    "baselineCount" to baseline,
                    "lossAgeMs" to ageMs
                )
            )
        } else {
            onEvent(
                "playback_focus",
                mapOf(
                    "decision" to "held_focus_gain",
                    "positionMs" to player.currentPosition,
                    "otherActive" to otherActive,
                    "baselineCount" to baseline,
                    "lossAgeMs" to ageMs
                )
            )
        }
    }

    private fun internalPause() {
        internalPending = false
        internalPendingAtMs = nowMs()
        player.pause()
    }

    private fun internalPlay() {
        internalPending = true
        internalPendingAtMs = nowMs()
        player.play()
    }

    companion object {
        /** A focus pause older than this is treated as a deliberate
         *  interruption: playback stays paused until the user presses
         *  play, so a podcast never starts up unprompted hours later. */
        const val RESUME_WINDOW_MS = 30 * 60 * 1000L
        private const val INTERNAL_MARKER_TTL_MS = 5_000L
    }
}
