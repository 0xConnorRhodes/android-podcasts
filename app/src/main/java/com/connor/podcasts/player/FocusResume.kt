package com.connor.podcasts.player

/**
 * One active playback configuration, as a normal app can see it
 * ([android.media.AudioPlaybackConfiguration.getAudioAttributes] only —
 * uid and player state are system APIs and come back anonymized).
 *
 * Usage and content type are the platform `AudioAttributes` int values.
 */
data class ActivePlayer(val usage: Int, val contentType: Int)

/**
 * True when some other app is actually producing sound.
 *
 * The public playback-config list only contains players that are active
 * right now. Our own paused player drops off it. A single remaining
 * MEDIA/UNKNOWN + SPEECH config is us, still winding down after the focus
 * loss — not a reason to stay paused. Anything else (another media/game
 * player, a second config, a navigation prompt, a notification still
 * playing) means the interruption is real.
 */
fun anotherAppIsPlaying(active: List<ActivePlayer>): Boolean {
    if (active.isEmpty()) return false
    if (active.size == 1) {
        val only = active[0]
        val maybeUs = only.contentType == FocusResumeController.CONTENT_TYPE_SPEECH &&
            (only.usage == FocusResumeController.USAGE_MEDIA ||
                only.usage == FocusResumeController.USAGE_UNKNOWN)
        if (maybeUs) return false
    }
    return true
}

/** Why playback stopped. Only [Interrupt.Focus] is eligible to auto-resume. */
enum class Interrupt {
    /** Audio focus loss or transient suppression. */
    Focus,

    /** User, headphone unplug, bluetooth button, end of episode. Stay paused. */
    User
}

/**
 * Resumes playback after a focus steal that didn't belong to a real other
 * player.
 *
 * media3 with CONTENT_TYPE_SPEECH pauses on every focus loss, and a
 * permanent `AUDIOFOCUS_LOSS` sets playWhenReady false and abandons focus,
 * so it never resumes — even when the other app only grabbed focus as it
 * came to the foreground and never played anything. Transient losses do
 * resume, but only if that app eventually abandons focus.
 *
 * This waits [delayMs], then resumes unless a call is up or another app
 * is actually playing. When that other playback stops, it resumes then.
 * Headphones-unplugged and explicit pauses are not resumed. A focus
 * request that is refused is retried up to [MAX_ATTEMPTS], then left
 * paused so two players don't fight forever.
 */
class FocusResumeController(
    private val delayMs: Long = DELAY_MS,
    private val schedule: (Long, () -> Unit) -> Unit,
    private val cancel: () -> Unit,
    private val inCall: () -> Boolean,
    private val anotherAppPlaying: () -> Boolean,
    private val canPlay: () -> Boolean,
    private val needsRestart: () -> Boolean,
    private val resume: () -> Unit,
    private val onDecision: (String) -> Unit = {}
) {
    private var armed = false
    private var delayElapsed = false
    private var attempts = 0
    private var lastDecision: String? = null

    /** playWhenReady went true and playback is not suppressed. */
    fun onPlaying() {
        attempts = 0
        disarm()
    }

    fun onInterrupted(kind: Interrupt) {
        if (kind == Interrupt.User) {
            attempts = 0
            disarm()
            return
        }
        arm()
    }

    /** Call, mode, or the set of active players changed. */
    fun onEnvironmentChanged() {
        if (!armed || !delayElapsed) return
        evaluate("env")
    }

    private fun arm() {
        if (armed) return
        if (attempts >= MAX_ATTEMPTS) return
        armed = true
        delayElapsed = false
        schedule(delayMs) {
            delayElapsed = true
            evaluate("delay")
        }
    }

    private fun disarm() {
        armed = false
        delayElapsed = false
        lastDecision = null
        cancel()
    }

    private fun report(decision: String) {
        if (decision == lastDecision) return
        lastDecision = decision
        onDecision(decision)
    }

    private fun evaluate(why: String) {
        if (!armed) return
        if (!canPlay()) {
            report("nothing_to_play")
            disarm()
            return
        }
        if (inCall()) {
            report("hold_call")
            return
        }
        if (anotherAppPlaying()) {
            report("hold_other")
            return
        }
        if (!needsRestart()) {
            disarm()
            return
        }
        if (attempts >= MAX_ATTEMPTS) {
            report("give_up")
            disarm()
            return
        }
        attempts++
        // Drop the arm before resume() so a synchronous re-entrant
        // interruption can arm a fresh wait, and so a success path that
        // reports onPlaying() doesn't see a stale armed flag.
        val decision = "resume_$why"
        disarm()
        report(decision)
        resume()
    }

    companion object {
        const val DELAY_MS = 1_500L
        const val MAX_ATTEMPTS = 3

        // android.media.AudioAttributes values. Inlined so the decision
        // function doesn't touch the Android framework in unit tests.
        const val USAGE_UNKNOWN = 0
        const val USAGE_MEDIA = 1
        const val USAGE_GAME = 14
        const val CONTENT_TYPE_SPEECH = 1
        const val CONTENT_TYPE_MUSIC = 2
        const val CONTENT_TYPE_MOVIE = 3
    }
}
