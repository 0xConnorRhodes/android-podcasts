package com.connor.podcasts.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.connor.podcasts.data.SettingsStore
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

/**
 * fetch()'s offline gate must decide on a fresh connectivity read, not a
 * snapshot taken at process start — the 2026-11-09 bug where every fetch
 * failed as "offline" all day (including add-by-Apple-URL, whose iTunes
 * lookup had already succeeded) because the process woke in doze.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FeedFetcherNetworkGateTest {

    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    /** Unconfigured store: no feed server base, so every host is public. */
    private fun settings(): SettingsStore = SettingsStore(ctx, com.connor.podcasts.data.PlainCipher())

    private fun setOnlineCaps(online: Boolean) {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val nc = ShadowNetworkCapabilities.newInstance()
        shadowOf(nc).clearCapabilities()
        if (online) {
            shadowOf(nc).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            shadowOf(nc).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, nc)
    }

    private fun rss() =
        "<rss version=\"2.0\"><channel><title>The Headlines</title></channel></rss>"

    @Test
    fun `fetch recovers in-process when connectivity returns`() = runBlocking {
        val server = MockWebServer()
        server.start()
        setOnlineCaps(true)
        val monitor = NetworkMonitor(ctx)
        val fetcher = FeedFetcher(podcastsHttpClient(), monitor, settings())

        server.enqueue(MockResponse().setBody(rss()))
        val first = fetcher.fetch(server.url("/feed").toString())
        assertNotNull(
            "first fetch returned null (lastFailure=${fetcher.lastFailure}, " +
                "monitor online=${monitor.online.value})",
            first
        )

        // Network dies mid-process (doze wake, Wi-Fi drop): offline, with reason.
        setOnlineCaps(false)
        assertNull(
            "second fetch unexpectedly succeeded (monitor online=${monitor.online.value})",
            fetcher.fetch(server.url("/feed").toString())
        )
        assertEquals("offline", fetcher.lastFailure)

        // Network returns: same process must fetch again — a stale snapshot
        // (the old bug) would keep failing "offline" forever. fetch() itself
        // re-reads connectivity (no callback needed), like the real recovery.
        setOnlineCaps(true)
        server.enqueue(MockResponse().setBody(rss()))
        val third = fetcher.fetch(server.url("/feed").toString())
        assertNotNull(
            "recovery fetch returned null (lastFailure=${fetcher.lastFailure}, " +
                "monitor online=${monitor.online.value})",
            third
        )

        server.shutdown()
    }
}
