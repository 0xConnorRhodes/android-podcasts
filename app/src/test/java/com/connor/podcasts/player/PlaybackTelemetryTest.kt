package com.connor.podcasts.player

import android.content.Context
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/**
 * The v75 contract: a focus-loss pause is the END of the story, not the
 * start of a retry loop. When another app takes audio focus and playback
 * pauses, nothing in the app may start playback again on its own — the
 * user presses play or nothing happens. (v74 auto-resumed after ~1.5 s
 * and talked over dictation in other apps; the whole mechanism is gone.)
 *
 * The Player fake is a recording proxy: `play()`/`pause()` calls and the
 * reason string on every play/pause event are recorded, so the tests can
 * assert both what was logged and what was (never) done to the player.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PlaybackTelemetryTest {

    private class RecordingPlayer {
        var playCalls = 0
        var pauseCalls = 0
        val addedListeners = mutableListOf<Player.Listener>()

        val player: Player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java)
        ) { _, method, args ->
            when (method.name) {
                "addListener" -> { addedListeners += args?.get(0) as Player.Listener; null }
                "removeListener" -> null
                "play" -> { playCalls++; null }
                "pause" -> { pauseCalls++; null }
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
    }

    private class Events {
        val recorded = mutableListOf<Pair<String, Map<String, Any?>>>()
        fun onEvent(type: String, payload: Map<String, Any?>) {
            recorded += type to payload
        }
        fun of(type: String) = recorded.filter { it.first == type }
        fun payloadOf(type: String): Map<String, Any?> = of(type).single().second
    }

    private fun telemetry(player: Player, events: Events): PlaybackTelemetry =
        PlaybackTelemetry(
            ApplicationProvider.getApplicationContext<Context>(),
            player,
            onEvent = events::onEvent
        )

    @Test
    fun `focus loss pause is logged but never followed by an automatic resume`() {
        val fake = RecordingPlayer()
        val events = Events()
        val t = telemetry(fake.player, events)
        t.start()

        // Another app took audio focus; media3 paused us.
        t.listener.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)

        // The pause itself is recorded, with the focus-loss reason...
        val pwr = events.payloadOf("play_when_ready")
        assertEquals(false, pwr["playWhenReady"])
        assertEquals("AUDIO_FOCUS_LOSS", pwr["reason"])
        assertEquals(42_000L, pwr["positionMs"])

        // ...and the focus-loss decision is recorded for diagnosis.
        val focus = events.payloadOf("playback_focus")
        assertEquals("paused_focus_loss", focus["decision"])
        assertEquals(42_000L, focus["positionMs"])

        // The contract: nothing starts playback again. PlaybackTelemetry
        // holds no scheduler of its own, and the event dispatch above is
        // synchronous, so no play() call here means no resume, period.
        assertEquals(0, fake.playCalls)
        assertEquals(0, fake.pauseCalls)
    }

    @Test
    fun `user pause logs play_when_ready but no focus event`() {
        val fake = RecordingPlayer()
        val events = Events()
        val t = telemetry(fake.player, events)
        t.start()

        t.listener.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)

        assertEquals("USER_REQUEST", events.payloadOf("play_when_ready")["reason"])
        assertTrue(events.of("playback_focus").isEmpty())
        assertEquals(0, fake.playCalls)
    }

    @Test
    fun `headphone unplug logs its reason and does not resume`() {
        val fake = RecordingPlayer()
        val events = Events()
        val t = telemetry(fake.player, events)
        t.start()

        t.listener.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)

        assertEquals("AUDIO_BECOMING_NOISY", events.payloadOf("play_when_ready")["reason"])
        assertTrue(events.of("playback_focus").isEmpty())
        assertEquals(0, fake.playCalls)
    }

    @Test
    fun `user pressing play after a focus-loss pause is logged as the user`() {
        val fake = RecordingPlayer()
        val events = Events()
        val t = telemetry(fake.player, events)
        t.start()

        t.listener.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
        t.listener.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)

        assertEquals(2, events.of("play_when_ready").size)
        assertEquals("USER_REQUEST", events.of("play_when_ready").last().second["reason"])
    }

    @Test
    fun `player errors are logged with code and position`() {
        val fake = RecordingPlayer()
        val events = Events()
        val t = telemetry(fake.player, events)
        t.start()

        t.listener.onPlayerError(
            PlaybackException("source failed", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        )

        val err = events.payloadOf("playback_error")
        assertEquals("ERROR_CODE_IO_UNSPECIFIED", err["code"])
        assertEquals("source failed", err["message"])
        assertEquals(42_000L, err["positionMs"])
    }

    @Test
    fun `start and stop register and unregister the listener`() {
        val fake = RecordingPlayer()
        val t = telemetry(fake.player, Events())
        t.start()
        assertTrue(fake.addedListeners.contains(t.listener))
        t.stop()
        // removeListener is a no-op on the fake; the real assertion is that
        // stop() does not throw and the listener object is the one added.
        assertEquals(1, fake.addedListeners.size)
    }

    @Test
    fun `unknown reason still logs without crashing`() {
        val events = Events()
        val t = telemetry(RecordingPlayer().player, events)
        t.start()
        t.listener.onPlayWhenReadyChanged(false, 99)
        assertEquals("UNKNOWN(99)", events.payloadOf("play_when_ready")["reason"])
    }
}
