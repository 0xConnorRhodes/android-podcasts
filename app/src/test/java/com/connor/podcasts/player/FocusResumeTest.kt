package com.connor.podcasts.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusResumeTest {

    @Test
    fun `single speech config is our own player, not another app`() {
        assertFalse(
            anotherAppIsPlaying(
                listOf(ActivePlayer(FocusResumeController.USAGE_MEDIA, FocusResumeController.CONTENT_TYPE_SPEECH))
            )
        )
        assertFalse(anotherAppIsPlaying(emptyList()))
    }

    @Test
    fun `music, movie, game, or a second player counts as someone else`() {
        assertTrue(
            anotherAppIsPlaying(
                listOf(ActivePlayer(FocusResumeController.USAGE_MEDIA, FocusResumeController.CONTENT_TYPE_MUSIC))
            )
        )
        assertTrue(
            anotherAppIsPlaying(
                listOf(ActivePlayer(FocusResumeController.USAGE_MEDIA, FocusResumeController.CONTENT_TYPE_MOVIE))
            )
        )
        assertTrue(
            anotherAppIsPlaying(
                listOf(ActivePlayer(FocusResumeController.USAGE_GAME, FocusResumeController.CONTENT_TYPE_MUSIC))
            )
        )
        assertTrue(
            anotherAppIsPlaying(
                listOf(
                    ActivePlayer(FocusResumeController.USAGE_MEDIA, FocusResumeController.CONTENT_TYPE_SPEECH),
                    ActivePlayer(FocusResumeController.USAGE_MEDIA, FocusResumeController.CONTENT_TYPE_MUSIC)
                )
            )
        )
    }

    @Test
    fun `focus loss with nobody else playing resumes after the delay`() {
        val harness = Harness()
        harness.controller.onInterrupted(Interrupt.Focus)
        assertEquals(0, harness.resumes)
        harness.fireDelay()
        assertEquals(1, harness.resumes)
        assertEquals("resume_delay", harness.decisions.single())
    }

    @Test
    fun `another app playing holds, then stopping it resumes`() {
        val harness = Harness(otherPlaying = true)
        harness.controller.onInterrupted(Interrupt.Focus)
        harness.fireDelay()
        assertEquals(0, harness.resumes)
        assertEquals("hold_other", harness.decisions.single())

        harness.otherPlaying = false
        harness.controller.onEnvironmentChanged()
        assertEquals(1, harness.resumes)
        assertEquals("resume_env", harness.decisions.last())
    }

    @Test
    fun `explicit pause and headphone unplug do not resume`() {
        val harness = Harness()
        harness.controller.onInterrupted(Interrupt.User)
        harness.fireDelay()
        assertEquals(0, harness.resumes)
        assertTrue(harness.decisions.isEmpty())
    }

    @Test
    fun `user pause during the wait cancels the resume`() {
        val harness = Harness()
        harness.controller.onInterrupted(Interrupt.Focus)
        harness.controller.onInterrupted(Interrupt.User)
        harness.fireDelay()
        assertEquals(0, harness.resumes)
    }

    @Test
    fun `a call holds until the call ends`() {
        val harness = Harness(inCall = true)
        harness.controller.onInterrupted(Interrupt.Focus)
        harness.fireDelay()
        assertEquals(0, harness.resumes)
        assertEquals("hold_call", harness.decisions.single())

        harness.inCall = false
        harness.controller.onEnvironmentChanged()
        assertEquals(1, harness.resumes)
    }

    @Test
    fun `environment change before the delay does not resume early`() {
        val harness = Harness()
        harness.controller.onInterrupted(Interrupt.Focus)
        harness.controller.onEnvironmentChanged()
        assertEquals(0, harness.resumes)
        harness.fireDelay()
        assertEquals(1, harness.resumes)
    }

    @Test
    fun `refused focus retries then gives up`() {
        val harness = Harness()
        harness.controller.onInterrupted(Interrupt.Focus)
        repeat(FocusResumeController.MAX_ATTEMPTS) {
            harness.fireDelay()
            // Synchronous refusal: play() didn't stick, so the guard
            // reports the interruption again.
            harness.controller.onInterrupted(Interrupt.Focus)
        }
        assertEquals(FocusResumeController.MAX_ATTEMPTS, harness.resumes)
        harness.fireDelay()
        assertEquals(FocusResumeController.MAX_ATTEMPTS, harness.resumes)
    }

    @Test
    fun `a successful play resets the retry cap`() {
        val harness = Harness()
        harness.controller.onInterrupted(Interrupt.Focus)
        repeat(FocusResumeController.MAX_ATTEMPTS) {
            harness.fireDelay()
            harness.controller.onInterrupted(Interrupt.Focus)
        }
        harness.controller.onPlaying()
        harness.controller.onInterrupted(Interrupt.Focus)
        harness.fireDelay()
        assertEquals(FocusResumeController.MAX_ATTEMPTS + 1, harness.resumes)
    }

    @Test
    fun `nothing loaded is not resumed`() {
        val harness = Harness(canPlay = false)
        harness.controller.onInterrupted(Interrupt.Focus)
        harness.fireDelay()
        assertEquals(0, harness.resumes)
        assertEquals("nothing_to_play", harness.decisions.single())
    }

    private class Harness(
        var otherPlaying: Boolean = false,
        var inCall: Boolean = false,
        var canPlay: Boolean = true,
        var needsRestart: Boolean = true
    ) {
        var resumes = 0
        val decisions = mutableListOf<String>()
        private var pending: (() -> Unit)? = null

        val controller = FocusResumeController(
            schedule = { _, block -> pending = block },
            cancel = { pending = null },
            inCall = { inCall },
            anotherAppPlaying = { otherPlaying },
            canPlay = { canPlay },
            needsRestart = { needsRestart },
            resume = { resumes++ },
            onDecision = { decisions += it }
        )

        fun fireDelay() {
            val block = pending
            pending = null
            block?.invoke()
        }
    }
}
