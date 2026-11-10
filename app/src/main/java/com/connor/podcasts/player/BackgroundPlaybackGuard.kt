package com.connor.podcasts.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.connor.podcasts.telemetry.Telemetry
import java.util.concurrent.Executor

/**
 * Keeps a spoken episode going while the user is in another app.
 *
 * media3 pauses on focus loss (SPEECH content type — see PlaybackService)
 * and does not resume after a permanent loss. Other apps request that
 * permanent gain just by coming to the foreground. [FocusResumeController]
 * starts the episode again once the interruption is over and nobody else
 * is actually playing. Headphone disconnect and an explicit pause stay
 * paused.
 */
class BackgroundPlaybackGuard(
    context: Context,
    private val player: Player
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { command -> handler.post(command) }
    private var ignoring = false
    private var pending: (() -> Unit)? = null
    private val delayed = Runnable { pending?.invoke() }

    private val controller = FocusResumeController(
        schedule = { delay, block ->
            pending = block
            handler.removeCallbacks(delayed)
            handler.postDelayed(delayed, delay)
        },
        cancel = {
            pending = null
            handler.removeCallbacks(delayed)
        },
        inCall = ::inCall,
        anotherAppPlaying = { anotherAppIsPlaying(activePlayers()) },
        canPlay = ::canPlay,
        needsRestart = ::needsRestart,
        resume = ::resumePlayback,
        onDecision = { decision ->
            Telemetry.event(
                "playback_focus",
                mapOf(
                    "decision" to decision,
                    "positionMs" to player.currentPosition,
                    "otherActive" to activePlayers().size
                )
            )
        }
    )

    private val playerListener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (ignoring) return
            Telemetry.event(
                "play_when_ready",
                mapOf(
                    "playWhenReady" to playWhenReady,
                    "reason" to playWhenReadyReason(reason),
                    "positionMs" to player.currentPosition
                )
            )
            dispatchPlayWhenReady(playWhenReady, reason)
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            if (ignoring) return
            if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                controller.onInterrupted(Interrupt.Focus)
            } else if (player.playWhenReady) {
                controller.onPlaying()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Telemetry.event(
                "playback_error",
                mapOf(
                    "code" to error.errorCodeName,
                    "message" to (error.message ?: ""),
                    "positionMs" to player.currentPosition
                )
            )
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            controller.onEnvironmentChanged()
        }
    }

    // Separate class so API 26 devices never load OnModeChangedListener (API 31).
    @RequiresApi(31)
    private class CallModeHook(
        private val audioManager: AudioManager,
        private val onChange: () -> Unit
    ) {
        private val listener = AudioManager.OnModeChangedListener { onChange() }
        fun register(executor: Executor) {
            audioManager.addOnModeChangedListener(executor, listener)
        }
        fun unregister() {
            audioManager.removeOnModeChangedListener(listener)
        }
    }

    private var callModeHook: CallModeHook? = null

    fun start() {
        player.addListener(playerListener)
        audioManager.registerAudioPlaybackCallback(playbackCallback, handler)
        if (Build.VERSION.SDK_INT >= 31) {
            callModeHook = CallModeHook(audioManager) { controller.onEnvironmentChanged() }
                .also { it.register(mainExecutor) }
        }
    }

    fun stop() {
        player.removeListener(playerListener)
        audioManager.unregisterAudioPlaybackCallback(playbackCallback)
        if (Build.VERSION.SDK_INT >= 31) {
            callModeHook?.unregister()
        }
        callModeHook = null
        pending = null
        handler.removeCallbacks(delayed)
    }

    private fun dispatchPlayWhenReady(playWhenReady: Boolean, reason: Int) {
        if (playWhenReady && !isSuppressed()) {
            controller.onPlaying()
            return
        }
        if (!playWhenReady) {
            val kind = if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
                Interrupt.Focus
            } else {
                Interrupt.User
            }
            controller.onInterrupted(kind)
        }
    }

    private fun resumePlayback() {
        ignoring = true
        try {
            if (player.playWhenReady && isSuppressed()) {
                // playWhenReady is already true, so play() would not
                // re-request focus. Toggle it to ask again.
                player.pause()
                player.play()
            } else if (!player.playWhenReady) {
                player.play()
            }
        } finally {
            ignoring = false
        }
        if (player.playWhenReady && !isSuppressed()) {
            controller.onPlaying()
        } else {
            // Focus was refused, or the player is still suppressed.
            // Count it and wait again.
            controller.onInterrupted(Interrupt.Focus)
        }
    }

    private fun canPlay(): Boolean {
        if (player.mediaItemCount == 0) return false
        val state = player.playbackState
        return state != Player.STATE_IDLE && state != Player.STATE_ENDED
    }

    private fun needsRestart(): Boolean = !player.playWhenReady || isSuppressed()

    private fun isSuppressed(): Boolean =
        player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE

    private fun inCall(): Boolean {
        val mode = audioManager.mode
        return mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_RINGTONE ||
            (Build.VERSION.SDK_INT >= 30 && mode == AudioManager.MODE_CALL_SCREENING)
    }

    private fun activePlayers(): List<ActivePlayer> =
        audioManager.activePlaybackConfigurations.map { config ->
            val attr: AudioAttributes = config.audioAttributes
            ActivePlayer(attr.usage, attr.contentType)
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
