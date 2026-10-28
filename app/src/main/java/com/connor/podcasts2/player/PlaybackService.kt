package com.connor.podcasts2.player

import android.content.Intent
import android.media.audiofx.LoudnessEnhancer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.connor.podcasts2.MainActivity
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Shared preamp state: the effective dB gain for whatever is playing. The
 * UI writes it (global default / per-podcast override); [PlaybackService]
 * applies it to the player's audio session through a [LoudnessEnhancer] —
 * the same mechanism the audiobook player uses, so volume is adjusted at
 * playback time and files are never re-encoded.
 */
object Preamp {
    private val _gainDb = MutableStateFlow(0f)
    val gainDb: StateFlow<Float> = _gainDb

    fun set(gainDb: Float) {
        _gainDb.value = gainDb
    }

    /**
     * LoudnessEnhancer.setTargetGain takes millibels, but the audiobook
     * player (voice.core.playback.misc.Decibel.milliBel — the user's
     * loudness reference) passes value*100, so its "-10 dB" is a true
     * -1 dB. Match it exactly so a given dB value sounds identical in both
     * apps; a "technically correct" *1000 made -4 dB feel near-silent next
     * to the books app. (audio_preamp is a third dialect: value*10.)
     */
    fun toTargetGain(db: Float): Int = (db * 100).toInt()
}

class PlaybackService : MediaSessionService() {
    private var mediaSession: MediaSession? = null
    private var enhancer: LoudnessEnhancer? = null
    private var appliedGain = Float.NaN
    private val scope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate
    )

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    // SPEECH is load-bearing: media3 only opts out of ducking
                    // when the content type is SPEECH; any other type fades
                    // the volume to ~20% on a can-duck focus steal and the
                    // listener misses audio. SPEECH pauses instantly instead
                    // (same rationale as podcast_player v1).
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                /* handleAudioFocus = */ true
            )
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(30_000)
            .setSeekForwardIncrementMs(30_000)
            .build()

        val sessionActivity = Intent(this, MainActivity::class.java)
            .apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP }
        val pendingIntent = android.app.PendingIntent.getActivity(
            this, 0, sessionActivity,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(pendingIntent)
            .build()

        // Attach the preamp: re-attach whenever the player's audio session
        // changes, and re-apply whenever the effective gain changes.
        val playerImpl = player
        playerImpl.addListener(object : androidx.media3.common.Player.Listener {
            var lastSessionId = 0
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                attach(audioSessionId)
            }

            override fun onEvents(
                player: androidx.media3.common.Player,
                events: androidx.media3.common.Player.Events
            ) {
                val sid = playerImpl.audioSessionId
                if (sid != C.AUDIO_SESSION_ID_UNSET && sid != lastSessionId) {
                    lastSessionId = sid
                    attach(sid)
                }
                applyGain()
            }
        })
        scope.launch {
            Preamp.gainDb.collect { applyGain() }
        }
        // Silence skipping: ExoPlayer's built-in processor, toggled live.
        player.skipSilenceEnabled = com.connor.podcasts2.App.get().settings.skipSilence.value
        scope.launch {
            com.connor.podcasts2.App.get().settings.skipSilence.collect {
                player.skipSilenceEnabled = it
            }
        }
    }

    private fun attach(sessionId: Int) {
        try {
            enhancer?.release()
            enhancer = LoudnessEnhancer(sessionId).apply { enabled = true }
            appliedGain = Float.NaN
            applyGain()
        } catch (_: RuntimeException) {
            enhancer = null
        }
    }

    private fun applyGain() {
        val target = Preamp.gainDb.value
        val e = enhancer ?: return
        if (target == appliedGain) return
        try {
            e.setTargetGain(Preamp.toTargetGain(target))
            appliedGain = target
        } catch (_: RuntimeException) {
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onDestroy() {
        scope.cancel()
        enhancer?.release()
        enhancer = null
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }
}
