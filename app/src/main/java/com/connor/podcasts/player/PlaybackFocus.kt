package com.connor.podcasts.player

import android.media.AudioManager
import androidx.media3.common.Player
import com.connor.podcasts.telemetry.Telemetry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Process-wide focus-pause flag (the Preamp pattern: a small object the
 * service writes and UI-side readers poll). True exactly while playback is
 * paused by a focus loss the controller intends to resume. Under media3's
 * own handling this role was played by playbackSuppressionReason (the
 * playWhenReady value stayed true through a transient claim); the
 * controller pauses via playWhenReady, so readers who must tell "the
 * listener paused" from "focus paused, resume pending" read this.
 * ClipSession is that reader: a clip preview must not end because a
 * focus claim paused the player (the listener expects it back on its
 * own — the rule the ClipPreviewStopTest pins).
 */
object FocusPause {
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active

    fun set(value: Boolean) {
        _active.value = value
    }
}

/**
 * The app's own audio-focus policy, replacing media3's built-in handling
 * (the player is built with handleAudioFocus = false; see PlaybackService).
 *
 * Why this is BACK (2026-12-29, telemetry-driven; v89 removed it on the
 * explicit condition that it return if the stops proved recurrent — they
 * did): the 2026-12-23..29 phone export records 7 PERMANENT focus-loss
 * stops in one week (playWhenReady true->false, reason AUDIO_FOCUS_LOSS,
 * otherActive 0..2, all within ~40 s of backgrounding), every one stranded
 * until an in-app play press. That is media3's permanent-loss path working
 * as designed: it abandons focus, so the app can never learn when the
 * holder lets go, and a genuine transient loss that outlives a silent
 * holder waits for the foreground too. The v89 experiment is over; the
 * policy below is the v82/v88 controller unchanged, hard-won constraints
 * intact (see the 2026-11 updates in $home_repo/apps/android/learnings/
 * background-playback-stops-on-focus-loss.md).
 *
 * First arrival (2026-11-11, telemetry-driven):
 *
 * Tonight's telemetry (podcasts-telemetry, the foldable)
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
 *  - resumes on the system's own AUDIOFOCUS_GAIN callback, delivered to
 *    a still-registered listener when the focus holder abandons focus.
 *    While any other app still holds focus, no gain arrives and nothing
 *    resumes. This is the primary trigger, and it carried every short
 *    claim on 2026-11-16 (135 ms to 119 s, all self-resumed).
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
 *  - 2026-11-16 addition, telemetry-driven: ALSO recover from focus
 *    claims that hold focus silently and never abandon it. That morning
 *    Connor's phone recorded a stop shaped exactly like the others
 *    (paused_transient_loss, otherActive=1 — nobody else audible) that
 *    then sat silent for 76.7 s — no gain callback, no noisy event, no
 *    state change — until he foregrounded the app and pressed play. The
 *    gain-only design has no answer to a holder that never lets go.
 *    After a 60 s hold with a second quiet re-check 20 s later, the
 *    controller resumes — and the resume deliberately does NOT request
 *    focus: Android 16's audio-focus hardening (AS.HardeningEnforcer)
 *    denies requestAudioFocus from background processes outright (found
 *    on the AVD: the regain failed with procState:10), and the two
 *    quiet checks have already proven nobody is audible — no active
 *    playback beyond our own baseline — and nobody is listening (no
 *    active microphone recording; the gate the v74 guard lacked —
 *    dictation holds transient focus, is not a playback configuration,
 *    and would have been talked over). An audible holder (ringing
 *    call, another player) blocks the watchdog outright. Playing
 *    without owning focus is unavoidable here (the resume cannot wait
 *    on a request the hardening may deny), but ownership is then
 *    reclaimed best-effort — losses are only delivered to the current
 *    owner, so an unowned resumed player would never be evicted by a
 *    later claimant (found on-device 2026-12-29); a denied reclaim
 *    changes nothing and playback continues either way.
 *
 * Every transition is emitted as telemetry (`playback_focus`, including
 * which loss type arrived: transient / can_duck / permanent), and
 * PlaybackTelemetry also records isPlaying / playback state /
 * suppression changes, so the next background stop names itself.
 */
class PlaybackFocusController(
    private val player: Player,
    private val gateway: FocusGateway,
    private val alarm: StallAlarm = object : StallAlarm {
        override fun schedule(delayMs: Long) = Unit
        override fun cancel() = Unit
    },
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

        /**
         * AudioManager.getActiveRecordingConfigurations().size right
         * now — anyone's mic, anonymized. The stall watchdog refuses
         * to re-request focus while any recording is up: dictation
         * holds AUDIOFOCUS_GAIN_TRANSIENT, is not a playback
         * configuration, and the v74 guard talked over it precisely
         * because it had no mic signal to check.
         */
        fun micActiveCount(): Int
    }

    /** The stall watchdog's clock, implemented by PlaybackService with a
     *  Handler; tests queue checks manually. Only one check is ever
     *  pending: schedule() replaces, cancel() clears. */
    interface StallAlarm {
        fun schedule(delayMs: Long)

        fun cancel()
    }

    private var resumeOnGain = false
    private var lossAtMs = 0L

    /** What kind of loss armed the current resume — telemetry only
     *  ("transient" / "can_duck" / "permanent"). The 2026-11-16 stop
     *  could not say which claim type held it; record it from now on. */
    private var lossType: String? = null

    /** Raw active-configuration count captured when the current
     *  resume was armed; the gain-time count must not exceed it. */
    private var baselineActiveCount = -1

    /** Stall watchdog: 0 = first check pending, 1 = quiet first check
     *  done, re-check pending. -1 = watchdog idle (no checks armed). */
    private var stallChecks = -1

    /** One blocked-watchdog event per arm, not per re-check. */
    private var stallBlockedEmitted = false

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
        stallChecks = -1
        FocusPause.set(false)
        alarm.cancel()
        gateway.abandon()
    }

    /** Forwarded from the platform OnAudioFocusChangeListener. */
    fun onAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> onFocusLoss(LOSS_PERMANENT)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> onFocusLoss(LOSS_TRANSIENT)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> onFocusLoss(LOSS_CAN_DUCK)
            AudioManager.AUDIOFOCUS_GAIN -> onFocusGain()
            else -> Unit
        }
    }

    /** Called by the stall alarm (see [StallArm]); the service owns the
     *  clock, this owns the policy. */
    fun onStallCheck() {
        if (!resumeOnGain) {
            stallChecks = -1
            alarm.cancel()
            return // user play/pause took over after the alarm was set
        }
        if (stallChecks < 0) return // no watchdog running (stale fire)
        val ageMs = nowMs() - lossAtMs
        if (ageMs < STALL_RESUME_MS) {
            // Misfire before the hold is even old: reschedule the
            // remainder instead of shortening the silence proof.
            alarm.schedule(STALL_RESUME_MS - ageMs)
            return
        }
        if (ageMs > RESUME_WINDOW_MS) {
            // Past the deliberate-interruption window: the same cap the
            // gain path applies. Stay paused, stop probing.
            stallChecks = -1
            alarm.cancel()
            return
        }
        val mic = gateway.micActiveCount()
        val other = gateway.otherActiveCount()
        // While PAUSED our own player's configuration is NOT in the
        // active list on this platform (AVD + phone, 2026-11-16: check
        // time counts were 0 with our player paused), so any active
        // configuration now is SOMEONE ELSE making sound.
        if (mic > 0 || other > 0) {
            if (mic > 0) {
                // A mic is up (dictation, a call). It may legitimately
                // end and deliver the gain itself; re-check later.
                stallChecks = 0
                alarm.schedule(STALL_RECHECK_MS)
                if (!stallBlockedEmitted) {
                    stallBlockedEmitted = true
                    onEvent(
                        "playback_focus",
                        mapOf(
                            "decision" to "held_focus_stall_blocked",
                            "reason" to "mic",
                            "positionMs" to player.currentPosition,
                            "otherActive" to other,
                            "lossType" to lossType,
                            "lossAgeMs" to ageMs
                        )
                    )
                }
            } else {
                // An audible player appeared since the loss: the gain
                // path owns this pause (their abandon delivers the
                // gain). Watchdog done — never fight actual audio.
                stallChecks = -1
                alarm.cancel()
                if (!stallBlockedEmitted) {
                    stallBlockedEmitted = true
                    onEvent(
                        "playback_focus",
                        mapOf(
                            "decision" to "held_focus_stall_blocked",
                            "reason" to "active",
                            "positionMs" to player.currentPosition,
                            "otherActive" to other,
                            "lossType" to lossType,
                            "lossAgeMs" to ageMs
                        )
                    )
                }
            }
            return
        }
        if (stallChecks == 0) {
            // First quiet check: the hold could be a ringtone's between-
            // rings silence (a couple of seconds at a time). A second
            // quiet check STALL_RECHECK_MS later cannot land inside one;
            // a continuous silent hold passes both.
            stallChecks = 1
            alarm.schedule(STALL_RECHECK_MS)
            return
        }
        // Two consecutive quiet checks on a hold older than
        // [STALL_RESUME_MS]: silent, mic-free — nobody is making sound
        // and nobody is listening for it. Resume WITHOUT WAITING on a
        // focus request: Android 16's focus hardening denies requests
        // from background processes (AS.HardeningEnforcer, procState:10
        // on the AVD — regain returned FAILED even after abandoning our
        // own still-active request), so the resume itself is player.play().
        // Ownership, though, is NOT moot (found on-device 2026-12-29, the
        // return verification): focus losses are delivered to the CURRENT
        // owner, and a resumed-but-unowned player is never evicted — a
        // later claimant just plays over it. So after resuming, reclaim
        // ownership best-effort: abandon first (re-requesting an
        // active request fails outright, even in the foreground), then
        // request; hardening may deny it from the background, and a
        // denial changes nothing — playback continues either way and is
        // never paused on a failed reclaim.
        resumeOnGain = false
        baselineActiveCount = -1
        stallChecks = -1
        FocusPause.set(false)
        alarm.cancel()
        internalPlay()
        gateway.abandon()
        val reclaimed = gateway.requestGain() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        onEvent(
            "playback_focus",
            mapOf(
                "decision" to "resumed_focus_stall",
                "positionMs" to player.currentPosition,
                "otherActive" to gateway.otherActiveCount(),
                "lossType" to lossType,
                "lossAgeMs" to ageMs,
                "reclaim" to if (reclaimed) "granted" else "denied"
            )
        )
    }

    private fun onUserPlay() {
        // A deliberate play press always wins over a pending resume.
        resumeOnGain = false
        baselineActiveCount = -1
        stallChecks = -1
        alarm.cancel()
        FocusPause.set(false)
        when (gateway.requestGain()) {
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                // Someone else holds focus right now; Android will deliver
                // AUDIOFOCUS_GAIN when they abandon. Wait paused instead
                // of playing over them.
                resumeOnGain = true
                lossAtMs = nowMs()
                baselineActiveCount = gateway.otherActiveCount()
                FocusPause.set(true)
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
        stallChecks = -1
        FocusPause.set(false)
        alarm.cancel()
        gateway.abandon()
    }

    private fun onFocusLoss(type: String) {
        if (!player.playWhenReady) {
            // Already paused (by the user, or by an earlier loss). A loss
            // arriving now must not arm a resume the user didn't ask for.
            return
        }
        resumeOnGain = true
        lossType = type
        lossAtMs = nowMs()
        val otherActive = gateway.otherActiveCount()
        baselineActiveCount = otherActive
        FocusPause.set(true)
        internalPause()
        // Arm the stall watchdog (see onStallCheck): if this holder never
        // abandons, silence + a mic-free check at [STALL_RESUME_MS] lets
        // us take the focus back instead of sitting dead until Connor
        // foregrounds the app (the 2026-11-16 07:52:41 stop).
        stallChecks = 0
        stallBlockedEmitted = false
        alarm.schedule(STALL_RESUME_MS)
        onEvent(
            "playback_focus",
            mapOf(
                "decision" to if (type == LOSS_PERMANENT) "paused_focus_loss" else "paused_transient_loss",
                "positionMs" to player.currentPosition,
                "otherActive" to otherActive,
                "lossType" to type
            )
        )
    }

    private fun onFocusGain() {
        if (!resumeOnGain) return
        resumeOnGain = false
        stallChecks = -1
        alarm.cancel()
        FocusPause.set(false)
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
                    "lossType" to lossType,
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
                    "lossType" to lossType,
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

        /** Silence a focus hold this long before the watchdog considers
         *  taking the focus back. Connor's stuck stop was 76.7 s; a
         *  60 s hold that is silent and mic-free is dead focus, and the
         *  double-check below rules out ringtone off-cycles. */
        const val STALL_RESUME_MS = 60_000L

        /** Between the two quiet stall checks (see onStallCheck); longer
         *  than any ringtone's between-rings gap. */
        const val STALL_RECHECK_MS = 20_000L

        const val LOSS_PERMANENT = "permanent"
        const val LOSS_TRANSIENT = "transient"
        const val LOSS_CAN_DUCK = "can_duck"

        private const val INTERNAL_MARKER_TTL_MS = 5_000L
    }
}
