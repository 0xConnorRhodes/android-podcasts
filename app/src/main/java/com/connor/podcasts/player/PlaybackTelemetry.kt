package com.connor.podcasts.player

import android.content.Context
import android.media.AudioManager
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.connor.podcasts.telemetry.Telemetry

/**
 * Playback telemetry: records why playback starts and stops.
 *
 * History: v74 shipped a guard on top of this listener that auto-resumed
 * playback 1.5 s after an audio-focus loss, on the unproven theory that
 * other apps were stealing focus without playing anything; the resume
 * restarted playback over dictation in other apps, so v75 removed it and
 * kept only this telemetry. On 2026-11-11 telemetry finally recorded the
 * proof for one stop (a permanent AUDIO_FOCUS_LOSS from a requester that
 * was not playing anything) and, by its silence, indicted itself for a
 * second stop that left no event at all. v82 answered with a custom
 * focus controller (gain-only resume) and v88 added a stall watchdog to
 * it; on 2026-11-16 Connor directed removing both as a deliberate
 * simplification, and v89 restored media3's own focus handling
 * (handleAudioFocus = true), matching Music Player, Audiobook Player,
 * and Movie Player — see
 * $home_repo/apps/android/learnings/background-playback-stops-on-focus-loss.md.
 * This class stays passive: it never calls play or pause.
 *
 * Events:
 *  - `play_when_ready`: every play/pause change with its reason
 *    (USER_REQUEST, AUDIO_FOCUS_LOSS, AUDIO_BECOMING_NOISY, ...).
 *  - `playback_focus`: a focus-loss pause (decision=paused_focus_loss),
 *    with the position and how many audio players are active elsewhere.
 *    Covers the playWhenReady-level AUDIO_FOCUS_LOSS reason — with the
 *    v82/v88 controller gone, this is the only playback_focus emitter,
 *    kept for continuity with the v74–v88 records.
 *  - `playback_error`: decoder/source failures.
 *  - `playback_activity`: every isPlaying change, with playWhenReady,
 *    playback state, and suppression reason. This is the event whose
 *    absence hid the 2026-11-11 second stop: a player can sit at
 *    isPlaying=false with playWhenReady=true (transient-focus
 *    suppression, buffering) without any play_when_ready event.
 *  - `playback_state`: every playback-state change (IDLE / BUFFERING /
 *    READY / ENDED), so a buffering stall is distinguishable from a
 *    suppression (READY + suppression reason) next time.
 *  - `playback_suppression`: every suppression-reason change.
 */
class PlaybackTelemetry(
    context: Context,
    private val player: Player,
    // Test seam: production logs through Telemetry; tests pass a recorder.
    private val onEvent: (String, Map<String, Any?>) -> Unit = Telemetry::event
) {
    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            onEvent(
                "play_when_ready",
                mapOf(
                    "playWhenReady" to playWhenReady,
                    "reason" to playWhenReadyReason(reason),
                    "positionMs" to player.currentPosition
                )
            )
            if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
                onEvent(
                    "playback_focus",
                    mapOf(
                        "decision" to "paused_focus_loss",
                        "positionMs" to player.currentPosition,
                        "otherActive" to audioManager.activePlaybackConfigurations.size
                    )
                )
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            onEvent(
                "playback_activity",
                mapOf(
                    "isPlaying" to isPlaying,
                    "playWhenReady" to player.playWhenReady,
                    "state" to playbackStateName(player.playbackState),
                    "suppression" to suppressionReasonName(player.playbackSuppressionReason),
                    "positionMs" to player.currentPosition
                )
            )
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            onEvent(
                "playback_state",
                mapOf(
                    "state" to playbackStateName(playbackState),
                    "playWhenReady" to player.playWhenReady,
                    "isPlaying" to player.isPlaying,
                    "positionMs" to player.currentPosition
                )
            )
        }

        override fun onPlaybackSuppressionReasonChanged(reason: Int) {
            onEvent(
                "playback_suppression",
                mapOf(
                    "suppression" to suppressionReasonName(reason),
                    "playWhenReady" to player.playWhenReady,
                    "isPlaying" to player.isPlaying,
                    "positionMs" to player.currentPosition
                )
            )
        }

        override fun onPlayerError(error: PlaybackException) {
            onEvent(
                "playback_error",
                mapOf(
                    "code" to error.errorCodeName,
                    "message" to (error.message ?: ""),
                    "positionMs" to player.currentPosition
                )
            )
        }
    }

    fun start() {
        player.addListener(listener)
    }

    fun stop() {
        player.removeListener(listener)
    }

    private fun playbackStateName(state: Int): String = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "UNKNOWN($state)"
    }

    private fun suppressionReasonName(reason: Int): String = when (reason) {
        Player.PLAYBACK_SUPPRESSION_REASON_NONE -> "NONE"
        Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS ->
            "TRANSIENT_AUDIO_FOCUS_LOSS"
        Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_OUTPUT ->
            "UNSUITABLE_AUDIO_OUTPUT"
        Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_ROUTE ->
            "UNSUITABLE_AUDIO_ROUTE"
        else -> "UNKNOWN($reason)"
    }

    private fun playWhenReadyReason(reason: Int): String = when (reason) {
        Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "USER_REQUEST"
        Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "AUDIO_FOCUS_LOSS"
        Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "AUDIO_BECOMING_NOISY"
        Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "REMOTE"
        Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "END_OF_MEDIA_ITEM"
        Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> "SUPPRESSED_TOO_LONG"
        else -> "UNKNOWN($reason)"
    }
}
