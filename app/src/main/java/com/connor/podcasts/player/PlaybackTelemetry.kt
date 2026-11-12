package com.connor.podcasts.player

import android.content.Context
import android.media.AudioManager
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.connor.podcasts.telemetry.Telemetry

/**
 * Playback telemetry: records why playback starts and stops.
 *
 * v74 shipped a guard on top of this listener that auto-resumed playback
 * after an audio-focus loss, on the theory that other apps were stealing
 * focus without playing anything. That cause was never proven (telemetry
 * recorded no focus event, no player error, no crash), and the resume
 * itself restarted playback over dictation in other apps, so v75 removed
 * every form of it: the delayed resume, the resume when other audio
 * stops, and the focus re-request bookkeeping. When another app takes
 * audio focus and playback pauses, it stays paused until the user
 * presses play — media3's own handling, untouched.
 *
 * What survives from v74 is the telemetry, kept so background stops stay
 * diagnosable:
 *  - `play_when_ready`: every play/pause change with its reason
 *    (USER_REQUEST, AUDIO_FOCUS_LOSS, AUDIO_BECOMING_NOISY, ...).
 *  - `playback_focus`: a focus-loss pause (decision=paused_focus_loss),
 *    with the position and how many audio players are active elsewhere.
 *  - `playback_error`: decoder/source failures.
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
