package com.connor.podcasts.net

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * allDocs must never report a failed pull as an empty library: an HTTP
 * error or a transport failure lands in SyncSnapshot.error, raw, while a
 * successful pull (even of an empty database) and the not-configured
 * no-op both leave it null.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncApiTest {

    private fun apiFor(server: MockWebServer) = SyncApi(OkHttpClient()) {
        SyncConfig(
            url = server.url("/").toString(),
            db = "podcasts-test",
            user = "podcasts-app",
            password = "secret"
        )
    }

    @Test
    fun `http error lands in the snapshot error with status and body`() = runBlocking {
        val server = MockWebServer(); server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(401)
                    .setBody("{\"error\":\"unauthorized\",\"reason\":\"Name or password is incorrect.\"}")
            )
            val snap = apiFor(server).allDocs()
            assertTrue(snap.subs.isEmpty())
            assertTrue(snap.error!!.contains("HTTP 401"))
            assertTrue(snap.error!!.contains("unauthorized"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `successful pull splits sub docs and has no error`() = runBlocking {
        val server = MockWebServer(); server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"total_rows":1,"offset":0,"rows":[{"id":"sub:feed-a","key":"sub:feed-a",""" +
                        """"doc":{"_id":"sub:feed-a","type":"sub","slug":"feed-a",""" +
                        """"title":"Feed A","feedUrl":"https://example.com/a.xml"}}]}"""
                )
            )
            val snap = apiFor(server).allDocs()
            assertNull(snap.error)
            assertEquals(1, snap.subs.size)
            assertEquals("feed-a", snap.subs[0].optString("slug"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `successful pull of an empty database has no error`() = runBlocking {
        val server = MockWebServer(); server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody("""{"total_rows":0,"offset":0,"rows":[]}""")
            )
            val snap = apiFor(server).allDocs()
            assertNull(snap.error)
            assertTrue(snap.subs.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `not configured is a no-op with no error`() = runBlocking {
        val snap = SyncApi(OkHttpClient()) { null }.allDocs()
        assertNull(snap.error)
        assertTrue(snap.subs.isEmpty())
    }
}
