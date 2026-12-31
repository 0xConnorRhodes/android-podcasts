package com.connor.podcasts.player

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.LoudnessEnhancer
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.os.Build
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.connor.podcasts.MainActivity
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import android.os.Bundle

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
            // dp is only built on API 28+ (see init); the explicit SDK check
            // is that same fact stated where lint can see it.
            if (Build.VERSION.SDK_INT >= 28) d.setInputGainAllChannelsTo(db)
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

/**
 * Process-wide service-foreground flag (the FocusPause pattern): true exactly
 * while the playback service holds the foreground state. Nothing else can
 * observe a service's foreground state, and the 2026-12-30 stalls turned out
 * to be exactly this flag silently false while the player claimed isPlaying —
 * the process was demoted to cached and the cached-app freezer suspended it
 * mid-audio. The stall/suspension telemetry carries it as evidence.
 */
object PlaybackForeground {
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active

    fun set(value: Boolean) {
        _active.value = value
    }
}

/**
 * Notification action factory mirroring media3's DefaultActionFactory: media
 * actions are ACTION_MEDIA_BUTTON KeyEvents delivered to the service, where
 * MediaSessionService.onStartCommand's own pipeline dispatches them into the
 * session (no dispatch code of ours). That is the same media-button path a
 * watch or headset uses, so a notification press carries the same background
 * FGS-start exemption that lets those devices resume playback.
 */
internal class NotificationActionFactory(private val service: PlaybackService) :
    MediaNotification.ActionFactory {

    override fun createMediaAction(
        session: MediaSession,
        icon: IconCompat,
        title: CharSequence,
        command: Int
    ): NotificationCompat.Action =
        NotificationCompat.Action(icon, title, createMediaActionPendingIntent(session, command.toLong()))

    override fun createMediaActionPendingIntent(session: MediaSession, command: Long): PendingIntent {
        val keyCode = mediaButtonKeyCode(command)
        val intent = Intent(Intent.ACTION_MEDIA_BUTTON)
            .setComponent(ComponentName(service, service.javaClass))
            .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        // Same split media3 makes: the play button must start the service as a
        // FOREGROUND service, because a user tap on a notification is exempt
        // from the background FGS-start restriction and a plain start is not.
        return if (
            Build.VERSION.SDK_INT >= 26 &&
            command == Player.COMMAND_PLAY_PAUSE.toLong() &&
            !session.player.playWhenReady
        ) {
            PendingIntent.getForegroundService(service, keyCode, intent, PendingIntent.FLAG_IMMUTABLE)
        } else {
            PendingIntent.getService(service, keyCode, intent, PendingIntent.FLAG_IMMUTABLE)
        }
    }

    // This app defines no custom notification actions (no media button
    // preferences), so these two are shaped but never exercised; they mirror
    // DefaultActionFactory's custom-action contract for completeness.
    override fun createCustomAction(
        session: MediaSession,
        icon: IconCompat,
        title: CharSequence,
        customAction: String,
        extras: Bundle
    ): NotificationCompat.Action =
        NotificationCompat.Action(icon, title, customActionPendingIntent(session, customAction, extras))

    override fun createCustomActionFromCustomCommandButton(
        session: MediaSession,
        customCommandButton: CommandButton
    ): NotificationCompat.Action {
        val sessionCommand = customCommandButton.sessionCommand
            ?: throw IllegalArgumentException("custom command button without a session command")
        return NotificationCompat.Action(
            IconCompat.createWithResource(service, customCommandButton.iconResId),
            customCommandButton.displayName,
            customActionPendingIntent(session, sessionCommand.customAction, sessionCommand.customExtras)
        )
    }

    private fun customActionPendingIntent(session: MediaSession, action: String, extras: Bundle): PendingIntent {
        val intent = Intent(ACTION_CUSTOM)
            .setComponent(ComponentName(service, service.javaClass))
            .putExtra(EXTRAS_KEY_ACTION_CUSTOM, action)
            .putExtra(EXTRAS_KEY_ACTION_CUSTOM_EXTRAS, extras)
        return PendingIntent.getService(service, action.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE)
    }

    companion object {
        /** Mirror of media3's DefaultActionFactory.toKeyCode — the command to
         *  media-button keycode table the notification buttons ride on. */
        internal fun mediaButtonKeyCode(command: Long): Int =
            when (command) {
                Player.COMMAND_SEEK_TO_NEXT.toLong(),
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM.toLong() -> KeyEvent.KEYCODE_MEDIA_NEXT
                Player.COMMAND_SEEK_TO_PREVIOUS.toLong(),
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM.toLong() -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                Player.COMMAND_STOP.toLong() -> KeyEvent.KEYCODE_MEDIA_STOP
                Player.COMMAND_SEEK_FORWARD.toLong() -> KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                Player.COMMAND_SEEK_BACK.toLong() -> KeyEvent.KEYCODE_MEDIA_REWIND
                Player.COMMAND_PLAY_PAUSE.toLong() -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                else -> KeyEvent.KEYCODE_UNKNOWN
            }

        private const val ACTION_CUSTOM = "androidx.media3.session.CUSTOM_NOTIFICATION_ACTION"
        private const val EXTRAS_KEY_ACTION_CUSTOM =
            "androidx.media3.session.EXTRAS_KEY_CUSTOM_NOTIFICATION_ACTION"
        private const val EXTRAS_KEY_ACTION_CUSTOM_EXTRAS =
            "androidx.media3.session.EXTRAS_KEY_CUSTOM_NOTIFICATION_ACTION_EXTRAS"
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

    // --- the playback notification (app-owned, bypassing media3's manager) ---
    //
    // media3 1.5.1's MediaNotificationManager re-arms the foreground state with
    // ContextCompat.startForegroundService every time playback (playWhenReady +
    // READY/BUFFERING) follows a pause. From the background that is a
    // background FGS start, which Android denies:
    // ForegroundServiceStartNotAllowedException. Media3 swallows it in
    // MediaSessionService.onUpdateNotificationInternal (listener no-op — the
    // service silently never regains the foreground) and crashes on it in its
    // async artwork path (the 2026-12-28 crash record). With the service out of
    // the foreground, the UI backgrounded and the player still claiming
    // isPlaying, the process sits in the CACHED state and the OS cached-app
    // freezer suspends every thread of it — audio dies mid-playback with the
    // player still READY (both 2026-12-30 stops; resumes through the watch's
    // media buttons survived, because a media button press is an exempt FGS
    // start, while the queue-advance and focus-gain resumes played on cached
    // and froze).
    //
    // v356's premise — "the service is already RUNNING, so
    // Service.startForeground() is legal from the background — it is a new
    // foreground STATE for a started service, not a new service start" — is
    // FALSE. Since Android 12, promoting an already-started service to the
    // foreground from the background is restricted the same way as starting
    // one: Service.startForeground() itself throws
    // ForegroundServiceStartNotAllowedException unless an exemption applies
    // (only a service already holding the foreground state may re-call it
    // freely). The 2026-12-31 telemetry recorded the refusal —
    // playback_foreground_refused, six times that day — with the cached-app
    // freezer suspending the playing process behind it, and Connor had to
    // foreground the app to thaw playback. The v356 fix did not hold on this
    // path because every pause (postPlaybackNotification) deliberately left
    // the foreground state, so every background resume had to re-enter it and
    // the re-entry was the refused call.
    //
    // The fix is therefore to never need a background promotion:
    //  - a focus pause does not leave the foreground state (see
    //    postPlaybackNotification): the focus-gain resume — and the
    //    silent-hold watchdog resume — re-enter an EXISTING foreground
    //    service, a notification update, never a background promotion;
    //  - every other background resume rides a live exemption: a tapped
    //    notification's PendingIntent.getForegroundService (user
    //    interaction) or a media-button press (watch/headset).
    // This override still owns the notification entirely: media3 still
    // computes when the foreground is required (shouldRunInForeground:
    // playWhenReady + READY/BUFFERING) and still triggers every update, but
    // the notify and startForeground calls go through Service.startForeground
    // only where the state above makes that legal. Its own provider builds
    // the notification (same id and channel as media3's default), and its
    // media-button actions ride the same dispatch path media3's own buttons
    // use.
    private val notificationProvider by lazy {
        DefaultMediaNotificationProvider(applicationContext)
    }
    private val notificationActionFactory by lazy { NotificationActionFactory(this) }
    private val notificationManager by lazy {
        getSystemService(NOTIFICATION_SERVICE) as NotificationManager
    }

    /** Supersedes pending artwork callbacks: the provider reports bitmap loads
     *  late, and a notification posted for a superseded update would resurrect
     *  a removed one (media3 guards the same way, by sequence count). */
    private var notificationEpoch = 0

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        val player = session.player
        if (!isSessionAdded(session) || player.currentTimeline.isEmpty ||
            player.playbackState == Player.STATE_IDLE
        ) {
            hidePlaybackNotification()
            return
        }
        val epoch = ++notificationEpoch
        val notification = notificationProvider.createNotification(
            session,
            session.mediaButtonPreferences,
            notificationActionFactory,
            MediaNotification.Provider.Callback { candidate ->
                // Artwork landed late (main thread). Re-post; startForeground
                // if the player intends to play — never startForegroundService,
                // the denied call that crashed the app on 2026-12-28.
                if (epoch != notificationEpoch) return@Callback
                rePostPlaybackNotification(candidate)
            }
        )
        if (startInForegroundRequired) {
            startPlaybackForeground(notification.notificationId, notification.notification)
        } else {
            postPlaybackNotification(notification.notificationId, notification.notification)
        }
    }

    /** Enter/hold the foreground state for a playing player. Only legal where
     *  the caller guarantees it — already holding the foreground state (no
     *  transition), or an exempt trigger (notification tap, media button):
     *  Android 12+ refuses the background promotion (see the notification
     *  comment above). */
    internal fun startPlaybackForeground(notificationId: Int, notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(notificationId, notification)
            }
        } catch (e: RuntimeException) {
            // A refused foreground must never kill playback; record and play
            // on — with the flag telling the truth: after the refusal the
            // process is unprotected, and the 2026-12-31 freeze read
            // serviceForeground true exactly while it was exposed here.
            PlaybackForeground.set(false)
            com.connor.podcasts.telemetry.Telemetry.event(
                "playback_foreground_refused",
                mapOf("error" to (e.message ?: e.javaClass.name))
            )
            return
        }
        PlaybackForeground.set(true)
    }

    /** The paused shape, mirroring media3's manager: post the notification
     *  and detach (keep it visible) while leaving the foreground state —
     *  EXCEPT a focus pause, which holds the foreground state: its resume
     *  fires from the background (the system's gain callback, the
     *  silent-hold watchdog), and Android 12+ refuses the promotion back
     *  (the 2026-12-31 freezes). The hold costs only foreground-service
     *  priority for the length of the focus hold — usually seconds, at
     *  most the controller's 30-minute resume window; the notification is
     *  unchanged. A user pause still detaches (every resume from it is a
     *  notification tap or media button, which are exempt). */
    internal fun postPlaybackNotification(notificationId: Int, notification: Notification) {
        if (FocusPause.active.value) {
            notificationManager.notify(notificationId, notification)
            return
        }
        PlaybackForeground.set(false)
        notificationManager.notify(notificationId, notification)
        stopForeground(STOP_FOREGROUND_DETACH)
    }

    /** End/no-timeline shape: remove the notification and the foreground state. */
    internal fun hidePlaybackNotification() {
        notificationEpoch++
        PlaybackForeground.set(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        notificationManager.cancel(DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID)
    }

    private fun rePostPlaybackNotification(notification: MediaNotification) {
        val player = mediaSession?.player ?: return
        val required = player.playWhenReady && (
            player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING
            )
        if (required) {
            startPlaybackForeground(notification.notificationId, notification.notification)
        } else {
            postPlaybackNotification(notification.notificationId, notification.notification)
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
        // AudioFocusRequest is API 26+; below it the legacy
        // requestAudioFocus form is the only path — no delayed-gain support,
        // so a DELAYED case lands as a plain pause (never a crash or a
        // fight), and can-duck steals duck instead of pausing. The 26+ path
        // is unchanged.
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest = android.media.AudioFocusRequest
                .Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(focusAttrs)
                .setWillPauseWhenDucked(true)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()
        }
        val gateway = object : PlaybackFocusController.FocusGateway {
            override fun requestGain(): Int = if (Build.VERSION.SDK_INT >= 26) {
                focusRequest?.let { audioManager.requestAudioFocus(it) }
                    ?: android.media.AudioManager.AUDIOFOCUS_REQUEST_FAILED
            } else {
                audioManager.requestAudioFocus(
                    focusChangeListener,
                    android.media.AudioManager.STREAM_MUSIC,
                    android.media.AudioManager.AUDIOFOCUS_GAIN
                )
            }

            override fun abandon() {
                if (Build.VERSION.SDK_INT >= 26) {
                    focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                } else {
                    audioManager.abandonAudioFocus(focusChangeListener)
                }
            }

            override fun otherActiveCount(): Int =
                if (Build.VERSION.SDK_INT >= 26) {
                    audioManager.activePlaybackConfigurations.size
                } else {
                    // Pre-26 has no active-config list; isMusicActive is the
                    // coarse proxy (any live audio) the stall/gain guards only
                    // need a count for. shortcut: no per-app attribution,
                    // upgrade if a pre-26 device ever needs it exact.
                    if (audioManager.isMusicActive) 1 else 0
                }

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
        // The service is gone; a stale true would outlive the state it names.
        PlaybackForeground.set(false)
        super.onDestroy()
    }
}
