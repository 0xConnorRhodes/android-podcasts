package com.connor.podcasts.player

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.Service
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.shadows.ShadowService

/**
 * The service-foreground flag must never lie — the 2026-12-31 freeze carried
 * serviceForeground=true while the process was unprotected, because v356 set
 * the flag BEFORE the platform call and never cleared it on refusal. Pinned
 * here: set only after a successful startForeground, cleared on refusal and
 * when the service leaves the foreground state. And the focus pause must not
 * leave the foreground state at all: its resume fires from the background,
 * where Android 12+ refuses the promotion back — the refused re-entry v356
 * built (six playback_foreground_refused events on 2026-12-31, each followed
 * by a cached-process freeze). A user pause still detaches.
 *
 * Robolectric, attached WITHOUT onCreate (no player, session or telemetry —
 * the methods under test touch only the two flag objects, the notification
 * manager and the service's own foreground calls; the test JVM cannot prove
 * the platform restriction itself, that is the e2e scenario's job).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackServiceForegroundTest {

    @After
    fun resetFlags() {
        PlaybackForeground.set(false)
        FocusPause.set(false)
    }

    private fun shadow(svc: PlaybackService): ShadowService = Shadows.shadowOf(svc)

    @Test
    fun `successful startForeground sets the flag`() {
        val svc = Robolectric.buildService(PlaybackService::class.java).get()
        PlaybackForeground.set(false)
        svc.startPlaybackForeground(1, Notification())
        assertTrue(PlaybackForeground.active.value)
    }

    @Test
    fun `focus pause holds the foreground state`() {
        val svc = Robolectric.buildService(PlaybackService::class.java).get()
        PlaybackForeground.set(true)
        FocusPause.set(true)
        svc.postPlaybackNotification(1, Notification())
        assertTrue("the flag must not drop on a focus pause", PlaybackForeground.active.value)
        assertFalse("stopForeground must not run on a focus pause", shadow(svc).isForegroundStopped)
    }

    @Test
    fun `user pause detaches and clears the flag`() {
        val svc = Robolectric.buildService(PlaybackService::class.java).get()
        PlaybackForeground.set(true)
        FocusPause.set(false)
        svc.postPlaybackNotification(1, Notification())
        assertFalse(PlaybackForeground.active.value)
        assertTrue(shadow(svc).isForegroundStopped)
        // DETACH (2), not REMOVE (1): the paused notification stays.
        assertFalse(shadow(svc).getNotificationShouldRemoved())
    }

    @Test
    fun `hide clears the flag and removes the notification`() {
        val svc = Robolectric.buildService(PlaybackService::class.java).get()
        PlaybackForeground.set(true)
        svc.hidePlaybackNotification()
        assertFalse(PlaybackForeground.active.value)
        assertTrue(shadow(svc).getNotificationShouldRemoved())
    }
}

/** The platform's refusal: Service.startForeground() throwing
 *  ForegroundServiceStartNotAllowedException on an Android 12+ background
 *  promotion (the 2026-12-31 telemetry). Robolectric's shadow never throws,
 *  so these tests pin the throw themselves. */
@Implements(Service::class)
class ShadowRefusingForegroundService : ShadowService() {
    @Implementation
    protected override fun startForeground(id: Int, notification: Notification, foregroundServiceType: Int) {
        throw ForegroundServiceStartNotAllowedException(
            "Service.startForeground() not allowed: service test (background promotion refused)"
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ShadowRefusingForegroundService::class])
class PlaybackServiceForegroundRefusedTest {

    @After
    fun resetFlags() {
        PlaybackForeground.set(false)
        FocusPause.set(false)
    }

    @Test
    fun `a refused startForeground clears the flag`() {
        val svc = Robolectric.buildService(PlaybackService::class.java).get()
        PlaybackForeground.set(true) // the stale lie of the 2026-12-31 freeze
        svc.startPlaybackForeground(1, Notification())
        assertFalse(
            "telemetry must never read serviceForeground true after a refusal",
            PlaybackForeground.active.value
        )
    }
}
