package com.connor.podcasts.player

import android.os.SystemClock
import com.connor.podcasts.telemetry.Telemetry

/**
 * Who asked for that play/pause: a ledger that lets the telemetry stream
 * attribute every `play_when_ready` change to the code that caused it.
 *
 * Why this exists (2026-12-03, Pixel 9 Pro Fold, session bae1375f): a
 * background stop left `play_when_ready false USER_REQUEST` and nothing
 * else, and a week of reading code could not say what issued it. media3
 * reports USER_REQUEST for ANY `setPlayWhenReady`: an app controller
 * command, a notification / headset / watch / assistant controller command,
 * and — media3 1.5.1 fires `onPlayWhenReadyChanged` when only the stored
 * REASON changes — for the `prepare()` that follows the end-of-item pause.
 * The reason alone says nothing about the source.
 *
 * Two choke points write the ledger:
 *
 *  - [record]: the app's own commands. Every play/pause this app issues
 *    goes through PlayerConnection.commandPlay/commandPause, which records
 *    the command and its origin (the UI control, the clip preview, the
 *    empty-queue finish, ...) BEFORE dispatching it to the session.
 *  - [onSessionPlayerCommand]: the service side. The session player
 *    (WearSkipPlayer, the ForwardingPlayer the MediaSession drives) sees
 *    every playWhenReady change a CONTROLLER asked for — the app's own
 *    (one binder hop later, so the pending record matches) and every
 *    external one (nothing pending). media3's internal changes (audio
 *    focus loss, becoming noisy, end of media item) never pass through
 *    it: they originate inside ExoPlayer and reach the listener directly,
 *    and PlaybackTelemetry labels them by their reason.
 *
 * Same process on both sides (the service is not `android:process`), so a
 * plain singleton correlates the two; the binder hop is tens of
 * milliseconds, well inside [MATCH_WINDOW_MS]. Pure logic, injected clock,
 * unit-tested in PlaybackCommandsTest.
 */
object PlaybackCommands {
    enum class Cmd { PLAY, PAUSE }

    data class Request(val cmd: Cmd, val origin: String, val atElapsedMs: Long)

    /** A session-player command as the service side attributed it. */
    data class SessionCommand(val cmd: Cmd, val origin: String, val atElapsedMs: Long)

    const val EXTERNAL = "external_controller"
    const val INTERNAL = "player_internal"
    const val UNATTRIBUTED = "unattributed"
    private const val MATCH_WINDOW_MS = 3_000L
    private const val FRESH_MS = 500L

    /** Test seam: production logs through Telemetry. */
    @Volatile
    var eventSink: (String, Map<String, Any?>) -> Unit = Telemetry::event

    @Volatile
    private var pending: Request? = null

    @Volatile
    private var lastSessionCommand: SessionCommand? = null

    /** The app is about to dispatch [cmd] to the session (call BEFORE the
     *  controller call, so the record is there when the binder command
     *  lands). */
    fun record(cmd: Cmd, origin: String, nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        pending = Request(cmd, origin, nowElapsedMs)
    }

    /** A controller command reached the session player. Returns its origin:
     *  `app:<origin>` when the app recorded the same command inside the
     *  match window (consumed — one record, one command), else
     *  [EXTERNAL]. */
    fun onSessionPlayerCommand(
        cmd: Cmd,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ): String {
        val match = pending
        val origin = if (match != null && match.cmd == cmd &&
            nowElapsedMs - match.atElapsedMs in 0..MATCH_WINDOW_MS
        ) {
            pending = null
            "app:${match.origin}"
        } else {
            EXTERNAL
        }
        lastSessionCommand = SessionCommand(cmd, origin, nowElapsedMs)
        eventSink(
            "player_command",
            mapOf(
                "cmd" to cmd.name.lowercase(),
                "origin" to origin,
                "via" to "session"
            )
        )
        return origin
    }

    /** Origin for a playWhenReady change the player just reported: the
     *  session command attributed within [FRESH_MS] of now, when its
     *  direction matches; else null (the caller decides by reason). */
    fun sessionOriginFor(
        cmd: Cmd,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ): String? {
        val last = lastSessionCommand ?: return null
        val age = nowElapsedMs - last.atElapsedMs
        return if (last.cmd == cmd && age in 0..FRESH_MS) last.origin else null
    }

    /** Test seam. */
    fun reset() {
        pending = null
        lastSessionCommand = null
    }
}
