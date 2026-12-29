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
     * FEEDS THE LE BOOST PATH ONLY: per-session LoudnessEnhancer with a
     * negative target gain over-attenuates grossly on many stacks (a -5 dB
     * dial measured ~-56 dB of real attenuation — effectively mute; the
     * 2026-12 MediaPad report heard exactly that on movie_player's
     * identical fallback), so wherever DynamicsProcessing is unavailable
     * (below API 28, or its constructor failed) negative gains go through
     * [toPlayerVolume] — the player's own volume scalar, exact true dB on
     * every stack — and the LE carries boosts only, pinned to 0 while the
     * volume path is active. Same scale as audio_preamp: 1 slider unit
     * = 1 true dB.
     */
    fun toTargetGain(db: Float): Int = Math.round(db * 1000f)

    /** Amplitude scalar (10^(dB/20)) that applies [db] as true dB through
     *  the player volume — the negative-gain path where no
     *  DynamicsProcessing exists. Positive dials return 1f: boosts belong
     *  to the LE (a >1.0 volume would clip), and the scalar must
     *  neutralize to exactly unity first so the two paths never stack. */
    fun toPlayerVolume(db: Float): Float =
        if (db <= 0f) Math.pow(10.0, (db / 20.0).toDouble()).toFloat() else 1f
}

/**
 * Per-session preamp effect. DynamicsProcessing input gain is the primary
 * path (attenuates in exact true dB); wherever it is unavailable, negative
 * dials go through the player volume scalar — exact true dB — and the
 * LoudnessEnhancer carries boosts only (its negative targets grossly
 * over-attenuate). A failed attach means "no effect" — never a crash; the
 * volume path still applies.
 */
private class SessionPreamp(
    sessionId: Int,
    private val setPlayerVolume: (Float) -> Unit,
) {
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
            setPlayerVolume(1f)   // heals a stale scalar if DP only
                                  // attached after a fallback leg
            return
        }
        // No DynamicsProcessing: per-session LE negatives grossly
        // over-attenuate, so negatives ride the player volume scalar and
        // the LE carries boosts only (neutralize the other path first).
        if (db <= 0f) {
            le?.setTargetGain(0)
            setPlayerVolume(Preamp.toPlayerVolume(db))
        } else {
            setPlayerVolume(1f)
            le?.setTargetGain(Preamp.toTargetGain(db))
        }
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
                // SPEECH is load-bearing here too: media3 only pauses
                // instead of ducking on a can-duck focus steal when the
                // content type is SPEECH; any other type fades to ~20%.
                // Focus itself is NOT media3's (handleAudioFocus = false,
                // PlaybackFocusController below): media3 abandons focus on a
                // permanent loss, so a focus grab that never plays — the
                // 2026-12-23..29 week recorded 7 such background stops, all
                // stranded until an in-app play press — could never resume
                // when the holder let go, and a background resume cannot
                // re-request focus (Android 15/16 hardening denies it). The
                // controller keeps the listener registered and resumes only
                // on the system's gain or a double-silence proof; the history
                // and the hard constraints live in PlaybackFocus.kt and
                // $home_repo/apps/android/learnings/
                // background-playback-stops-on-focus-loss.md.
                /* handleAudioFocus = */ false
            )
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(30_000)
            .setSeekForwardIncrementMs(30_000)
            .build()
        // The session timeline carries silent sentinel windows around the
        // episode (PlayerConnection.loadEpisode — they are what makes the
        // Wear card's arrows enable). This flag turns the natural end into
        // a pause AT the episode's true end instead of an auto-transition
        // into the end sentinel: the finish sequence runs off the
        // END_OF_MEDIA_ITEM play-when-ready reason (PlayerConnection), the
        // card keeps its next/previous windows, and the sentinels are never
        // actually played.
        player.setPauseAtEndOfMediaItems(true)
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
            .setCallback(sessionCallback)
            .build()

        // Attach the preamp: re-attach whenever the player's audio session
        // changes, and re-apply whenever the effective gain changes.
        val playerImpl = player
        playerImpl.addListener(object : androidx.media3.common.Player.Listener {
            var lastSessionId = 0
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                attach(audioSessionId, playerImpl)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // Every resume — UI, notification, wear — funnels through
                // the session player. Before audio continues, check the
                // server once (throttled, background, capped): another
                // device may have listened further; the app auto-jumps to
                // the further position (no prompt, Connor's call).
                if (playWhenReady) {
                    (applicationContext as? com.connor.podcasts.App)
                        ?.player?.reconcileBeforeResume()
                }
            }

            override fun onEvents(
                player: androidx.media3.common.Player,
                events: androidx.media3.common.Player.Events
            ) {
                val sid = playerImpl.audioSessionId
                if (sid != C.AUDIO_SESSION_ID_UNSET && sid != lastSessionId) {
                    lastSessionId = sid
                    attach(sid, playerImpl)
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

    private fun attach(sessionId: Int, playerImpl: androidx.media3.exoplayer.ExoPlayer) {
        try {
            preamp?.release()
            preamp = SessionPreamp(sessionId) { playerImpl.volume = it }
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

    // Playback resumption: an external play (watch controls, Bluetooth,
    // assistant) arrives while the session player is still empty on a fresh
    // process. Without this the button press was swallowed — the watch
    // showed no metadata and play/pause did nothing until the in-app
    // restore happened to land, and a press inside that window was lost
    // outright (the v210 cold-start regression). Resolve off main: the
    // resolver waits (bounded) on the async stores + feed cache.
    private val resumptionExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "resumption").apply { isDaemon = true }
    }

    // The resumption hook lives on the session's Callback (media3 1.5):
    // media3 calls it when a media button requests playback while the
    // session player is still empty (fresh process, watch/Bluetooth).
    private val sessionCallback = object : MediaSession.Callback {
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controllerInfo: MediaSession.ControllerInfo
        ): com.google.common.util.concurrent.ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val app = applicationContext as? com.connor.podcasts.App
            if (app == null) {
                return com.google.common.util.concurrent.Futures.immediateFailedFuture(
                    java.io.IOException("no app")
                )
            }
            return com.google.common.util.concurrent.Futures.submit(
                java.util.concurrent.Callable { app.player.resolveResumptionItems() },
                resumptionExecutor
            )
        }
    }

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
        playbackTelemetry?.stop()
        playbackTelemetry = null
        playbackFocus?.stop()
        playbackFocus = null
        focusRequest = null
        scope.cancel()
        resumptionExecutor.shutdown()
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
