package com.connor.podcasts.player

import com.connor.podcasts.player.PlaybackCommands.Cmd
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Attribution of playWhenReady changes (the 2026-12-03 background stop left
 * `play_when_ready false USER_REQUEST` and no way to name its source): the
 * app's own command, recorded before dispatch, claims the session-player
 * command that follows; anything else that reaches the session player is an
 * external controller; ExoPlayer-internal changes are labelled by reason.
 */
class PlaybackCommandsTest {
    private val events = mutableListOf<Pair<String, Map<String, Any?>>>()

    init {
        PlaybackCommands.eventSink = { type, payload -> events += type to payload }
    }

    @After
    fun tearDown() {
        PlaybackCommands.reset()
    }

    @Test
    fun `app command recorded first claims the session pause that follows`() {
        PlaybackCommands.record(Cmd.PAUSE, "player_button", nowElapsedMs = 1_000)
        val origin = PlaybackCommands.onSessionPlayerCommand(Cmd.PAUSE, nowElapsedMs = 1_015)
        assertEquals("app:player_button", origin)
        assertEquals(1, events.size)
        assertEquals("player_command", events[0].first)
        assertEquals("pause", events[0].second["cmd"])
        assertEquals("via" to "session", events[0].second["via"])
    }

    @Test
    fun `session pause with nothing recorded is an external controller`() {
        val origin = PlaybackCommands.onSessionPlayerCommand(Cmd.PAUSE, nowElapsedMs = 5_000)
        assertEquals(PlaybackCommands.EXTERNAL, origin)
    }

    @Test
    fun `a record only matches the same command`() {
        // The app pressed play; something else paused before the binder
        // command landed. That pause is NOT the app's play.
        PlaybackCommands.record(Cmd.PLAY, "player_button", nowElapsedMs = 1_000)
        assertEquals(PlaybackCommands.EXTERNAL, PlaybackCommands.onSessionPlayerCommand(Cmd.PAUSE, 1_010))
    }

    @Test
    fun `a record outside the match window does not claim a later command`() {
        PlaybackCommands.record(Cmd.PAUSE, "player_button", nowElapsedMs = 1_000)
        assertEquals(
            PlaybackCommands.EXTERNAL,
            PlaybackCommands.onSessionPlayerCommand(Cmd.PAUSE, nowElapsedMs = 1_000 + 3_001)
        )
    }

    @Test
    fun `a record is consumed once`() {
        PlaybackCommands.record(Cmd.PAUSE, "mini_bar", nowElapsedMs = 1_000)
        assertEquals("app:mini_bar", PlaybackCommands.onSessionPlayerCommand(Cmd.PAUSE, 1_010))
        assertEquals(PlaybackCommands.EXTERNAL, PlaybackCommands.onSessionPlayerCommand(Cmd.PAUSE, 1_020))
    }

    @Test
    fun `telemetry reads the origin of the session command just executed`() {
        // PlaybackTelemetry's listener runs inside the player's pause(),
        // i.e. synchronously after the wrapper attributed the command.
        PlaybackCommands.record(Cmd.PAUSE, "clip_preview_stop", nowElapsedMs = 2_000)
        PlaybackCommands.onSessionPlayerCommand(Cmd.PAUSE, nowElapsedMs = 2_000)
        assertEquals("app:clip_preview_stop", PlaybackCommands.sessionOriginFor(Cmd.PAUSE, 2_010))
        // Direction must match, and the attribution goes stale.
        assertNull(PlaybackCommands.sessionOriginFor(Cmd.PLAY, 2_010))
        assertNull(PlaybackCommands.sessionOriginFor(Cmd.PAUSE, 2_000 + 501))
    }
}
