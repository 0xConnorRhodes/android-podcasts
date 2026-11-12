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
        fun noisyPause() = setPlayWhenReady(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
    }

    private class FakeGateway : PlaybackFocusController.FocusGateway {
        var requestResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        var requestCalls = 0
        var abandonCalls = 0
        var otherActive = 0

        override fun requestGain(): Int {
            requestCalls++
            return requestResult
        }

        override fun abandon() {
            abandonCalls++
        }

        override fun otherActiveCount(): Int = otherActive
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
        events: Events
    ): PlaybackFocusController =
        PlaybackFocusController(fake.player, gateway, nowMs = { now }, onEvent = events::onEvent)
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
}
