package com.connor.podcasts.download

import com.connor.podcasts.net.podcastsHttpClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The Enterprise AI Show downloads failing on the phone (2026-12-26):
 * Buzzsprout's media CDN (audio.buzzsprout.com behind CloudFront) started
 * blocking generic library user agents. The enclosure URL 302s to the
 * media host, which answers 403 "Request blocked" to "okhttp/4.x" and
 * answers 200 with the full file to identified clients. The app sent no
 * User-Agent, so OkHttp identified itself as "okhttp/<ver>" and every
 * Buzzsprout download died as HTTP 403 -> FAILED -> red error badge,
 * while playback (ExoPlayer's own UA) and the feed host kept working.
 *
 * The failure shape, mirrored here: a dispatcher that redirects UA-less
 * or okhttp-identified requests to a second endpoint that 403s, and
 * serves the file to any other UA — which is what the live CDN does.
 */
class CdnUserAgentBlockTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var server: MockWebServer
    private lateinit var target: File

    @Before fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val ua = request.getHeader("User-Agent")
                if (request.path == "/media.mp3") {
                    // The media host: blocked UAs get CloudFront's 403.
                    return if (ua == null || ua.startsWith("okhttp") || ua.startsWith("Java")) {
                        MockResponse().setResponseCode(403)
                            .setHeader("Content-Type", "text/html").setBody("403 ERROR: Request blocked.")
                    } else {
                        MockResponse().setResponseCode(200)
                            .setHeader("Content-Type", "audio/mpeg")
                            .setHeader("Content-Length", "4")
                            .setBody("abcd")
                    }
                }
                // The feed's web host: 302 to the media host regardless of UA.
                return MockResponse().setResponseCode(302)
                    .setHeader("Location", server.url("/media.mp3").toString())
            }
        }
        server.start()
        target = File(tmp.root, "ep.mp3")
    }

    @After fun tearDown() { server.shutdown() }

    private fun url() = server.url("/ep.mp3").toString()

    @Test fun `app client downloads through the redirect because it identifies itself`() {
        val engine = DownloadEngine(podcastsHttpClient())
        val r = runBlocking { engine.download(url(), null, target) }
        assertEquals("abcd", target.readText())
        assertEquals(4L, r.bytes)
        val ua = server.takeRequest().getHeader("User-Agent")
        assertNotNull("every request must carry a User-Agent", ua)
        assertTrue("UA should name the app, got: $ua", ua!!.startsWith("Podcasts/"))
        assertTrue("UA should name the platform, got: $ua", ua.contains("Android"))
    }

    @Test fun `pre-fix client (bare okhttp UA) is blocked with 403 like the live CDN`() {
        val engine = DownloadEngine(OkHttpClient())
        val e = assertThrows(DownloadException::class.java) {
            runBlocking { engine.download(url(), null, target) }
        }
        assertEquals("HTTP 403", e.message)
        assertFalse("403 is a policy failure, not transient", e.retryable)
    }

    @Test fun `caller-set User-Agent survives`() {
        val server2 = MockWebServer()
        server2.enqueue(MockResponse().setResponseCode(200).setBody("x"))
        server2.start()
        try {
            podcastsHttpClient().newCall(
                okhttp3.Request.Builder().url(server2.url("/"))
                    .header("User-Agent", "MyOwnClient/1.0").build()
            ).execute().use { assertEquals(200, it.code) }
            assertEquals("MyOwnClient/1.0", server2.takeRequest().getHeader("User-Agent"))
        } finally { server2.shutdown() }
    }

    @Test fun `one User-Agent after a redirect, not two`() {
        val queueServer = MockWebServer()
        queueServer.start()
        queueServer.enqueue(MockResponse().setResponseCode(302)
            .setHeader("Location", queueServer.url("/final")))
        queueServer.enqueue(MockResponse().setResponseCode(200).setBody("x"))
        try {
            podcastsHttpClient().newCall(
                okhttp3.Request.Builder().url(queueServer.url("/")).build()
            ).execute().use { assertEquals(200, it.code) }
            queueServer.takeRequest() // the 302
            val ua = queueServer.takeRequest().getHeader("User-Agent")
            assertNotNull("redirected request must still carry the UA", ua)
            assertEquals(1, Regex("Podcasts/").findAll(ua!!).count())
        } finally { queueServer.shutdown() }
    }
}
