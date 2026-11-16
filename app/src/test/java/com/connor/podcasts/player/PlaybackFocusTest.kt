package com.connor.podcasts.player

import android.media.AudioManager
import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * The focus policy that replaced media3's built-in handling after the
 * 2026-11-11 background stops (see PlaybackFocus.kt for the telemetry):
 *
 *  - a focus loss pauses playback and arms a resume;
 *  - the ONLY thing that can fire that resume is the system's
 *    AUDIOFOCUS_GAIN callback, gated on no other player being active and
 *    the loss being at most 30 minutes old;
 *  - no timers, no focus re-requests: nothing here can press play while
 *    another app still holds focus (the v74 guard's dictation bug —
 *    it resumed on a 1.5 s timer because dictation is not a playback
 *    configuration — is impossible by construction, and the
 *    "no resume without gain" test pins that).
 *
 * The fake player is stateful and dispatches listener events
 * synchronously, like ExoPlayer does for playWhenReady changes, so the
 * controller's internal-action marker is exercised for real.
 */
class PlaybackFocusTest {

    private class FakePlayer {
        var playWhenReady = false
        var playCalls = 0
        var pauseCalls = 0
        val listeners = mutableListOf<Player.Listener>()

        val player: Player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java)
        ) { _, method, args ->
            when (method.name) {
                "addListener" -> { listeners += args?.get(0) as Player.Listener; null }
                "removeListener" -> { listeners -= args?.get(0) as Player.Listener; null }
                "play" -> { playCalls++; setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST); null }
                "pause" -> { pauseCalls++; setPlayWhenReady(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST); null }
                "getPlayWhenReady" -> playWhenReady
                "getCurrentPosition" -> 42_000L
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as Player

        fun setPlayWhenReady(value: Boolean, reason: Int) {
            if (playWhenReady == value) return
            playWhenReady = value
            for (l in listeners.toList()) l.onPlayWhenReadyChanged(value, reason)
        }

        /** A play/pause press that did not come from the controller. */
        fun userPlay() = setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        fun userPause() = setPlayWhenReady(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)

        /** Unplug-class event: media3 dispatches a playWhenReady change
         *  when the REASON changes even if the value stays false (focus-
         *  paused, then AUDIO_BECOMING_NOISY lands). */
        fun noisyPause() {
            playWhenReady = false
            for (l in listeners.toList()) {
                l.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
            }
        }
    }

    private class FakeGateway : PlaybackFocusController.FocusGateway {
        var requestResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        var requestCalls = 0
        var abandonCalls = 0
        var otherActive = 0
        var micActive = 0

        override fun requestGain(): Int {
            requestCalls++
            return requestResult
        }

        override fun abandon() {
            abandonCalls++
        }

        override fun otherActiveCount(): Int = otherActive

        override fun micActiveCount(): Int = micActive
    }

    /** Records the watchdog schedule/cancel calls; [fire] runs the
     *  check the service's Handler would run. */
    private class FakeAlarm : PlaybackFocusController.StallAlarm {
        val scheduleLog = mutableListOf<Long>()
        var cancelCount = 0

        override fun schedule(delayMs: Long) {
            scheduleLog += delayMs
        }

        override fun cancel() {
            cancelCount++
        }
    }

    private class Events {
        val recorded = mutableListOf<Pair<String, Map<String, Any?>>>()
        fun onEvent(type: String, payload: Map<String, Any?>) {
            recorded += type to payload
        }
        fun decisions() = recorded.filter { it.first == "playback_focus" }
            .map { it.second["decision"] }
    }

    private var now = 1_000_000L

    private fun controller(
        fake: FakePlayer,
        gateway: FakeGateway,
        events: Events,
        alarm: PlaybackFocusController.StallAlarm = object : PlaybackFocusController.StallAlarm {
            override fun schedule(delayMs: Long) = Unit
            override fun cancel() = Unit
        }
    ): PlaybackFocusController =
        PlaybackFocusController(fake.player, gateway, alarm, { now }, events::onEvent)
            .also { it.start() }

    /** Player playing with focus held (the normal listening state). */
    private fun playing(fake: FakePlayer) {
        fake.userPlay()
        assertTrue(fake.playWhenReady)
    }

    @Test
    fun `transient loss pauses and gain resumes`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val c = controller(fake, gateway, events)
        playing(fake)

        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(fake.playWhenReady)
        assertEquals(listOf("paused_transient_loss"), events.decisions())

        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(fake.playWhenReady)
        assertEquals(listOf("paused_transient_loss", "resumed_focus_gain"), events.decisions())
    }

    @Test
    fun `can-duck loss pauses speech and gain resumes`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val c = controller(fake, gateway, events)
        playing(fake)

        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertFalse(fake.playWhenReady)
        assertEquals(listOf("paused_transient_loss"), events.decisions())

        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(fake.playWhenReady)
    }

    @Test
    fun `permanent silent loss pauses and gain resumes`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val c = controller(fake, gateway, events)
        playing(fake)
        gateway.otherActive = 1 // just our own config, as recorded on the phone

        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertFalse(fake.playWhenReady)
        val loss = events.decisions()
        assertEquals(listOf("paused_focus_loss"), loss)

        // The silent holder lets go 10 minutes later. Our own player's
        // configuration is STILL in the raw count at gain time (it never
        // leaves the list while paused — the exact case the first
        // on-device run got wrong, vetoing the gain with otherActive=1).
        // Baseline was 1, gain count is 1: not grown, so resume.
        now += 10 * 60 * 1000
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(fake.playWhenReady)
        assertEquals(listOf("paused_focus_loss", "resumed_focus_gain"), events.decisions())
    }

    @Test
    fun `no resume without a gain callback, however long passes`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val c = controller(fake, gateway, events)
        playing(fake)
        val playsBefore = fake.playCalls

        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        now += 29 * 60 * 1000 // time alone must never press play (the v74 bug)
        assertFalse(fake.playWhenReady)
        assertEquals(playsBefore, fake.playCalls)
    }

    @Test
    fun `gain does not resume while another player is active`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val c = controller(fake, gateway, events)
        playing(fake)
        gateway.otherActive = 1 // just our own configuration at loss time

        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        gateway.otherActive = 2 // another player appeared during the pause
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(fake.playWhenReady)
        assertEquals(listOf("paused_focus_loss", "held_focus_gain"), events.decisions())
    }

    @Test
    fun `gain does not resume after the resume window`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val c = controller(fake, gateway, events)
        playing(fake)

        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        now += PlaybackFocusController.RESUME_WINDOW_MS + 1
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(fake.playWhenReady)
        assertEquals(listOf("paused_focus_loss", "held_focus_gain"), events.decisions())
    }

    @Test
    fun `user play after a loss takes over and later gain does nothing`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val c = controller(fake, gateway, events)
        playing(fake)

        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertFalse(fake.playWhenReady)

        fake.userPlay() // user presses play themselves: focus re-requested
        assertTrue(fake.playWhenReady)
        assertEquals(2, gateway.requestCalls) // initial play + this one

        fake.userPause()
        assertEquals(1, gateway.abandonCalls)

        val plays = fake.playCalls
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(plays, fake.playCalls)
        assertFalse(fake.playWhenReady)
    }

    @Test
    fun `headphone unplug abandons focus and never resumes`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val c = controller(fake, gateway, events)
        playing(fake)

        fake.noisyPause()
        assertEquals(1, gateway.abandonCalls)

        // A loss arriving after the unplug must not arm anything either.
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        val plays = fake.playCalls
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(plays, fake.playCalls)
        assertTrue(events.decisions().isEmpty())
    }

    @Test
    fun `loss while user-paused arms nothing`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val c = controller(fake, gateway, events)
        playing(fake)
        fake.userPause()

        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        val plays = fake.playCalls
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(plays, fake.playCalls)
        assertTrue(events.decisions().isEmpty())
    }

    @Test
    fun `delayed focus on user play waits paused, then gain starts playback`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        gateway.requestResult = AudioManager.AUDIOFOCUS_REQUEST_DELAYED
        val c = controller(fake, gateway, events)

        fake.userPlay()
        // The press must not leave the player playing over the current
        // focus holder; it waits for the gain callback instead.
        assertFalse(fake.playWhenReady)
        assertEquals(listOf("play_delayed_waiting_gain"), events.decisions())

        gateway.otherActive = 0
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(fake.playWhenReady)
        assertEquals(
            listOf("play_delayed_waiting_gain", "resumed_focus_gain"),
            events.decisions()
        )
    }

    @Test
    fun `failed focus on user play stays paused and gain does not start it`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        gateway.requestResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED
        val c = controller(fake, gateway, events)

        fake.userPlay()
        assertFalse(fake.playWhenReady)
        assertEquals(listOf("play_request_failed"), events.decisions())

        val plays = fake.playCalls
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(plays, fake.playCalls)
    }

    @Test
    fun `stop abandons focus and disarms`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val c = controller(fake, gateway, events)
        playing(fake)
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)

        c.stop()
        assertEquals(1, gateway.abandonCalls)
        val plays = fake.playCalls
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(plays, fake.playCalls)
    }

    // --- the 2026-11-16 stall watchdog -----------------------------------
    // A silent focus holder that never abandons (the 07:52:41 stop: 76.7 s
    // dead with otherActive=1) must be recoverable without the gain
    // callback — while audible holders and mic holders stay protected.

    /** Playing then paused by a transient loss with the watchdog armed:
     *  the state every stall test starts from. */
    private fun stalledBySilentHold(
        fake: FakePlayer,
        gateway: FakeGateway,
        events: Events,
        alarm: FakeAlarm
    ): PlaybackFocusController {
        val c = controller(fake, gateway, events, alarm)
        playing(fake)
        gateway.otherActive = 1 // just our own config, as on the phone
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        return c
    }

    @Test
    fun `stall watchdog re-requests after a silent hold and resumes`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val alarm = FakeAlarm()
        val c = stalledBySilentHold(fake, gateway, events, alarm)

        // Arming the loss schedules the first check at the threshold.
        assertEquals(listOf(PlaybackFocusController.STALL_RESUME_MS), alarm.scheduleLog)

        // Check 1 (60 s): hold still silent, nobody audible, no mic —
        // quiet; only a re-check is armed, no focus request yet.
        now += PlaybackFocusController.STALL_RESUME_MS
        c.onStallCheck()
        assertFalse(fake.playWhenReady)
        assertEquals(1, gateway.requestCalls)
        assertEquals(listOf(PlaybackFocusController.STALL_RECHECK_MS), alarm.scheduleLog.drop(1))

        // Check 2 (80 s): still quiet — take the focus back and play.
        now += PlaybackFocusController.STALL_RECHECK_MS
        c.onStallCheck()
        assertTrue(fake.playWhenReady)
        assertEquals(2, gateway.requestCalls)
        // The regain abandoned the still-active v82 request first —
        // re-requesting an active AudioFocusRequest returns FAILED
        // (the first AVD run of the watchdog failed exactly this way).
        assertEquals(1, gateway.abandonCalls)
        assertEquals(
            listOf("paused_transient_loss", "resumed_focus_stall"),
            events.decisions()
        )
        val resume = events.recorded.last().second
        assertEquals("transient", resume["lossType"])
        assertEquals(80_000L, resume["lossAgeMs"])
        assertEquals(1, resume["baselineCount"])
    }

    @Test
    fun `stall watchdog vetoed while another player is audible`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val alarm = FakeAlarm()
        val c = stalledBySilentHold(fake, gateway, events, alarm)

        gateway.otherActive = 2 // a ringing call / player appeared
        now += PlaybackFocusController.STALL_RESUME_MS
        c.onStallCheck()
        assertFalse(fake.playWhenReady)
        assertEquals(1, gateway.requestCalls)
        // Watchdog done — the gain path owns the pause now.
        assertEquals(2, alarm.cancelCount) // initial play + watchdog veto
        assertEquals(
            listOf("paused_transient_loss", "held_focus_stall_blocked"),
            events.decisions()
        )
        assertEquals("active", events.recorded.last().second["reason"])
    }

    @Test
    fun `stall watchdog vetoed while a mic is up, resumes after it drops`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val alarm = FakeAlarm()
        val c = stalledBySilentHold(fake, gateway, events, alarm)

        // Dictation replica: mic recording, focus held, nothing audible.
        gateway.micActive = 1
        now += PlaybackFocusController.STALL_RESUME_MS
        c.onStallCheck()
        assertFalse(fake.playWhenReady)
        assertEquals(1, gateway.requestCalls)
        assertEquals("mic", events.recorded.last().second["reason"])

        // Dictation still up 20 s later: blocked again, no event spam.
        now += PlaybackFocusController.STALL_RECHECK_MS
        c.onStallCheck()
        assertFalse(fake.playWhenReady)
        assertEquals(1, gateway.requestCalls)
        assertEquals(1, events.recorded.count { it.second["decision"] == "held_focus_stall_blocked" })

        // Dictation ends (mic off), holder still leaked: two quiet
        // checks, then take the focus back.
        gateway.micActive = 0
        now += PlaybackFocusController.STALL_RECHECK_MS
        c.onStallCheck()
        assertEquals(1, gateway.requestCalls)
        now += PlaybackFocusController.STALL_RECHECK_MS
        c.onStallCheck()
        assertTrue(fake.playWhenReady)
        assertEquals(2, gateway.requestCalls)
        assertEquals("resumed_focus_stall", events.decisions().last())
    }

    @Test
    fun `stall recheck vetoed means no request even when both checks differ`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val alarm = FakeAlarm()
        val c = stalledBySilentHold(fake, gateway, events, alarm)

        // Check 1 quiet…
        now += PlaybackFocusController.STALL_RESUME_MS
        c.onStallCheck()
        // …but audible by check 2: the quiet window caught a between-rings
        // dip. No request, watchdog cancelled.
        gateway.otherActive = 3
        now += PlaybackFocusController.STALL_RECHECK_MS
        c.onStallCheck()
        assertFalse(fake.playWhenReady)
        assertEquals(1, gateway.requestCalls)
        assertEquals(2, alarm.cancelCount) // initial play + watchdog veto
    }

    @Test
    fun `stall request delayed waits for the holder and resumes on its gain`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val alarm = FakeAlarm()
        val c = stalledBySilentHold(fake, gateway, events, alarm)

        now += PlaybackFocusController.STALL_RESUME_MS
        c.onStallCheck()
        now += PlaybackFocusController.STALL_RECHECK_MS
        gateway.requestResult = AudioManager.AUDIOFOCUS_REQUEST_DELAYED
        c.onStallCheck()
        assertFalse(fake.playWhenReady)
        assertEquals(2, gateway.requestCalls)
        assertEquals("stall_play_delayed", events.decisions().last())

        // Watchdog done: a stray check must not re-request (the delayed
        // request is already queued; a second regain would abandon it).
        now += PlaybackFocusController.STALL_RESUME_MS
        c.onStallCheck()
        assertEquals(2, gateway.requestCalls)
        assertEquals(1, gateway.abandonCalls) // the one regain abandon

        // The permanent holder abandons: gain resumes as usual.
        gateway.requestResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(fake.playWhenReady)
        assertEquals("resumed_focus_gain", events.decisions().last())
    }

    @Test
    fun `stall request failed stays paused`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val alarm = FakeAlarm()
        val c = stalledBySilentHold(fake, gateway, events, alarm)

        now += PlaybackFocusController.STALL_RESUME_MS
        c.onStallCheck()
        now += PlaybackFocusController.STALL_RECHECK_MS
        gateway.requestResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED
        c.onStallCheck()
        assertFalse(fake.playWhenReady)
        assertEquals("held_focus_stall_failed", events.decisions().last())
        val plays = fake.playCalls
        c.onStallCheck() // watchdog is done; a late stray check does nothing
        assertEquals(plays, fake.playCalls)
    }

    @Test
    fun `user stop while a stall is armed cancels the watchdog`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val alarm = FakeAlarm()
        val c = stalledBySilentHold(fake, gateway, events, alarm)

        // Already focus-paused (playWhenReady false): a redundant pause
        // press fires NO event (same value, same reason — media3 does not
        // dispatch it), so the watchdog stays armed. The reachable user
        // stop is a REASON change: an unplug-class AUDIO_BECOMING_NOISY.
        fake.noisyPause()
        assertEquals(2, alarm.cancelCount) // initial play + explicit stop
        assertEquals(1, gateway.abandonCalls) // focus given up on stop
        now += PlaybackFocusController.STALL_RESUME_MS
        c.onStallCheck() // stale alarm firing: must be inert
        assertFalse(fake.playWhenReady)
        assertEquals(1, gateway.requestCalls)
        val plays = fake.playCalls
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(plays, fake.playCalls) // abandoned: no gain path
    }

    @Test
    fun `user play cancels the watchdog`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val alarm = FakeAlarm()
        val c = stalledBySilentHold(fake, gateway, events, alarm)

        fake.userPlay()
        assertTrue(fake.playWhenReady)
        assertTrue(alarm.cancelCount >= 1) // the initial arm already cancelled
        val requests = gateway.requestCalls
        now += PlaybackFocusController.STALL_RESUME_MS
        c.onStallCheck() // stale alarm firing: must be inert
        assertTrue(fake.playWhenReady)
        assertEquals(requests, gateway.requestCalls)
    }

    @Test
    fun `gain arriving before the stall check cancels the watchdog`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val alarm = FakeAlarm()
        val c = stalledBySilentHold(fake, gateway, events, alarm)

        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(fake.playWhenReady)
        // gain cancels the alarm; the stale check cancels again (no-op)
        assertEquals(2, alarm.cancelCount)
        now += PlaybackFocusController.STALL_RESUME_MS
        val plays = fake.playCalls
        c.onStallCheck()
        assertEquals(plays, fake.playCalls)
    }

    @Test
    fun `stall watchdog does not fire early`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val alarm = FakeAlarm()
        val c = stalledBySilentHold(fake, gateway, events, alarm)

        now += 30_000
        c.onStallCheck()
        assertFalse(fake.playWhenReady)
        assertEquals(1, gateway.requestCalls)
        // Rescheduled for the remainder, not a fresh full window.
        assertEquals(30_000L, alarm.scheduleLog.last())
    }

    @Test
    fun `stall watchdog honors the 30 minute window`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val alarm = FakeAlarm()
        val c = stalledBySilentHold(fake, gateway, events, alarm)

        now += PlaybackFocusController.RESUME_WINDOW_MS + 1
        c.onStallCheck()
        assertFalse(fake.playWhenReady)
        assertEquals(1, gateway.requestCalls)
        assertEquals(2, alarm.cancelCount) // initial play + watchdog veto
    }

    @Test
    fun `loss type is recorded on pause and gain events`() {
        val fake = FakePlayer(); val gateway = FakeGateway(); val events = Events()
        val c = controller(fake, gateway, events)
        playing(fake)

        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertEquals("can_duck", events.recorded.last().second["lossType"])
        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals("can_duck", events.recorded.last().second["lossType"])

        c.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals("permanent", events.recorded.last().second["lossType"])
    }
}
