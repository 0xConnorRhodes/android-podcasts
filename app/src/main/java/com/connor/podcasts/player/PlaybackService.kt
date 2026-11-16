package com.connor.podcasts.player

import android.content.Intent
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.connor.podcasts.MainActivity
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Shared preamp state: the effective dB gain for whatever is playing. The
 * UI writes it (global default / per-podcast override); [PlaybackService]
 * applies it to the player's audio session — DynamicsProcessing input
 * gain (true dB) on API 28+, LoudnessEnhancer fallback below that.
 * Volume is adjusted at playback time; files are never re-encoded.
 */
object Preamp {
    private val _gainDb = MutableStateFlow(0f)
    val gainDb: StateFlow<Float> = _gainDb

    fun set(gainDb: Float) {
        _gainDb.value = gainDb
    }

    /**
     * LoudnessEnhancer.setTargetGain takes millibels — true conversion.
     * FEEDS THE LE FALLBACK ONLY: per-session LoudnessEnhancer with a
     * negative target gain over-attenuates grossly on many stacks (a -5 dB
     * dial measured ~-56 dB of real attenuation — effectively mute — and
     * "barely audible past -4" was reported on-device), so negative gains
     * must go through DynamicsProcessing.setInputGainAllChannelsTo (which
     * takes true dB and attenuates exactly). Same scale as audio_preamp:
     * 1 slider unit = 1 true dB.
     */
    fun toTargetGain(db: Float): Int = (db * 1000).toInt()
}

/**
 * Per-session preamp effect. DynamicsProcessing input gain is the primary
 * path (attenuates in exact true dB); LoudnessEnhancer is the sub-API-28
 * fallback. Construction failure of the primary silently degrades to the
 * fallback, and a failed attach means "no preamp" — never a crash.
 */
private class SessionPreamp(sessionId: Int) {
    private val dp: DynamicsProcessing?
    private val le: LoudnessEnhancer?

    init {
        var d: DynamicsProcessing? = null
        if (Build.VERSION.SDK_INT >= 28) {
            d = try {
                DynamicsProcessing(sessionId).apply { enabled = true }
            } catch (_: RuntimeException) {
                null
            }
        }
        dp = d
        le = if (d == null) {
            LoudnessEnhancer(sessionId).apply { enabled = true }
        } else null
    }

    fun setGainDb(db: Float) {
        val d = dp
        if (d != null) {
            d.setInputGainAllChannelsTo(db)
            return
        }
        le?.setTargetGain(Preamp.toTargetGain(db))
    }

    fun release() {
        runCatching { dp?.release() }
        runCatching { le?.release() }
    }
}

class PlaybackService : MediaSessionService() {
    private var mediaSession: MediaSession? = null
    private var preamp: SessionPreamp? = null
    private var appliedGain = Float.NaN
    private var playbackTelemetry: PlaybackTelemetry? = null
    private var playbackFocus: PlaybackFocusController? = null
    private var focusRequest: android.media.AudioFocusRequest? = null
    private val focusChangeListener =
        android.media.AudioManager.OnAudioFocusChangeListener { change ->
            playbackFocus?.onAudioFocusChange(change)
        }

    /** The stall watchdog's clock (see PlaybackFocusController.StallAlarm
     *  and onStallCheck). One pending check at a time; the main looper —
     *  the service is alive for as long as the session is. */
    private val stallHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val stallCheck = Runnable { playbackFocus?.onStallCheck() }
    private val stallAlarm = object : PlaybackFocusController.StallAlarm {
        override fun schedule(delayMs: Long) {
            stallHandler.removeCallbacks(stallCheck)
            stallHandler.postDelayed(stallCheck, delayMs)
        }

        override fun cancel() {
            stallHandler.removeCallbacks(stallCheck)
        }
    }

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
                // Focus is handled by PlaybackFocusController below, NOT
                // by media3: media3 abandons focus on a permanent loss, so
                // a silent focus grab (another app that takes focus
                // without playing anything) stopped playback for good
                // with no way to resume when the grabber let go
                // (2026-11-11, see PlaybackFocus.kt). The controller
                // keeps the listener registered and resumes only on the
                // system's own AUDIOFOCUS_GAIN callback.
                /* handleAudioFocus = */ false
            )
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(30_000)
            .setSeekForwardIncrementMs(30_000)
            .build()
        // Telemetry (see PlaybackTelemetry): passive recording of why
        // playback starts and stops, including isPlaying / state /
        // suppression changes — the events whose absence hid one of the
        // 2026-11-11 background stops entirely.
        playbackTelemetry = PlaybackTelemetry(this, player).also { it.start() }

        // Audio focus (see PlaybackFocusController): our own request,
        // kept registered across a focus-loss pause so the system's
        // AUDIOFOCUS_GAIN can resume playback when a silent focus holder
        // lets go. willPauseWhenDucked(true) matches the SPEECH content
        // type: a can-duck steal pauses instead of fading speech to 20%.
        val audioManager =
            getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        val focusAttrs = android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        focusRequest = android.media.AudioFocusRequest
            .Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(focusAttrs)
            .setWillPauseWhenDucked(true)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
        val gateway = object : PlaybackFocusController.FocusGateway {
            override fun requestGain(): Int =
                focusRequest?.let { audioManager.requestAudioFocus(it) }
                    ?: android.media.AudioManager.AUDIOFOCUS_REQUEST_FAILED

            override fun abandon() {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            }

            override fun otherActiveCount(): Int =
                audioManager.activePlaybackConfigurations.size

            override fun micActiveCount(): Int =
                audioManager.activeRecordingConfigurations.size
        }
        playbackFocus = PlaybackFocusController(player, gateway, stallAlarm).also { it.start() }

        val sessionActivity = Intent(this, MainActivity::class.java)
            .apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP }
        val pendingIntent = android.app.PendingIntent.getActivity(
            this, 0, sessionActivity,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )

        // Wear OS media controls dispatch skip-to-next/previous; a single-
        // item timeline advertises neither action, so the forward/back arrows
        // were dead. WearSkipPlayer advertises both and maps them to the
        // app's existing ±30 s skip (PlayerConnection.skip — position
        // tracking + persistence included). Episode navigation stays
        // app-side: the in-app Next-episode button and the end-of-episode
        // auto-advance go through PlayerConnection directly.
        mediaSession = MediaSession.Builder(
            this,
            WearSkipPlayer(player) { deltaSec ->
                com.connor.podcasts.telemetry.Telemetry.event(
                    "session_skip",
                    mapOf("deltaSec" to deltaSec)
                )
                (applicationContext as? com.connor.podcasts.App)
                    ?.player?.skip(deltaSec)
            }
        )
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
        player.skipSilenceEnabled = com.connor.podcasts.App.get().settings.skipSilence.value
        scope.launch {
            com.connor.podcasts.App.get().settings.skipSilence.collect {
                player.skipSilenceEnabled = it
            }
        }
        // Service lifecycle is telemetry too: on 2026-11-11 the process
        // died sometime after a focus-loss pause and the only evidence
        // was a new session restoring the episode 15 minutes later.
        com.connor.podcasts.telemetry.Telemetry.event(
            "service_lifecycle",
            mapOf("event" to "create")
        )
    }

    private fun attach(sessionId: Int) {
        try {
            preamp?.release()
            preamp = SessionPreamp(sessionId)
            appliedGain = Float.NaN
            applyGain()
        } catch (_: RuntimeException) {
            preamp = null
        }
    }

    private fun applyGain() {
        val target = Preamp.gainDb.value
        val e = preamp ?: return
        if (target == appliedGain) return
        try {
            e.setGainDb(target)
            appliedGain = target
        } catch (_: RuntimeException) {
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        com.connor.podcasts.telemetry.Telemetry.event(
            "service_lifecycle",
            mapOf(
                "event" to "task_removed",
                "playWhenReady" to (player?.playWhenReady ?: false),
                "mediaItemCount" to (player?.mediaItemCount ?: 0)
            )
        )
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onDestroy() {
        val sessionPlayer = mediaSession?.player
        com.connor.podcasts.telemetry.Telemetry.event(
            "service_lifecycle",
            mapOf(
                "event" to "destroy",
                "playWhenReady" to (sessionPlayer?.playWhenReady ?: false),
                "mediaItemCount" to (sessionPlayer?.mediaItemCount ?: 0)
            )
        )
        playbackFocus?.stop()
        playbackFocus = null
        focusRequest = null
        playbackTelemetry?.stop()
        playbackTelemetry = null
        scope.cancel()
        preamp?.release()
        preamp = null
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }
}
