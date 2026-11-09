package com.connor.podcasts.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

/**
 * The 2026-11-09 add-by-Apple-URL bug: NetworkMonitor sampled connectivity
 * exactly once at process start (WorkManager wakes the process in doze, the
 * network reads unvalidated) and froze that snapshot for the whole process
 * lifetime — every fetch then failed as "offline" on a working Wi-Fi.
 * These tests pin the two halves of the fix: live re-reads, and a gate that
 * doesn't trust Android's VALIDATED probe flag.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NetworkMonitorTest {

    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val cm get() = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    /** Capabilities for the shadow's active network. Empty = a network with
     *  no usable capabilities; default Robolectric caps include VALIDATED. */
    private fun setActiveCaps(vararg capabilities: Int) {
        val nc = ShadowNetworkCapabilities.newInstance()
        shadowOf(nc).clearCapabilities()
        shadowOf(nc).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        for (cap in capabilities) shadowOf(nc).addCapability(cap)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, nc)
    }

    @Test
    fun `unvalidated but usable network counts as online`() {
        setActiveCaps(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        // The captive-portal false negative: VALIDATED is Android's
        // connectivitycheck probe result, missing on DNS-filtered LANs where
        // real HTTPS works. The old code required it and reported offline.
        assertTrue(NetworkMonitor(ctx).online.value)
    }

    @Test
    fun `network without internet capability is offline`() {
        setActiveCaps()
        assertFalse(NetworkMonitor(ctx).online.value)
    }

    @Test
    fun `validated network is online`() {
        setActiveCaps(
            NetworkCapabilities.NET_CAPABILITY_INTERNET,
            NetworkCapabilities.NET_CAPABILITY_VALIDATED
        )
        assertTrue(NetworkMonitor(ctx).online.value)
    }

    @Test
    fun `state tracks network changes within one process`() {
        setActiveCaps(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val monitor = NetworkMonitor(ctx)
        assertTrue(monitor.online.value)

        // Wi-Fi drops: same process, new reality.
        shadowOf(cm).setDefaultNetworkActive(false)
        monitor.refresh()
        assertFalse(monitor.online.value)

        // Wi-Fi returns: the frozen-snapshot bug stayed offline here forever.
        shadowOf(cm).setDefaultNetworkActive(true)
        monitor.refresh()
        assertTrue(monitor.online.value)
    }
}
