package com.connor.podcasts.download

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DownloadEngineTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var server: MockWebServer
    private lateinit var engine: DownloadEngine
    private lateinit var target: File

    @Before fun setUp() {
        server = MockWebServer(); server.start()
        engine = DownloadEngine(OkHttpClient())
        target = File(tmp.root, "ep.mp3")
    }

    @After fun tearDown() { server.shutdown() }

    private fun url() = server.url("/ep.mp3").toString()
    private fun part() = File(target.path + ".part")
    private fun download(etag: String? = null) = runBlocking {
        engine.download(url(), null, target, etag = etag)
    }

    @Test fun `full download promotes and reports bytes`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello world").addHeader("ETag", "\"v1\""))
        val r = download()
        assertEquals("hello world", target.readText())
        assertEquals(11L, r.bytes)
        assertEquals("\"v1\"", r.etag)
        assertFalse(part().exists())
    }

    @Test fun `resume sends Range and If-Range and appends on a matching 206`() {
        part().writeText("hello ")
        val body = Buffer().writeUtf8("world")
        server.enqueue(
            MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 6-10/11")
                .setBody(body)
        )
        val r = download(etag = "\"v1\"")
        val req = server.takeRequest()
        assertEquals("bytes=6-", req.getHeader("Range"))
        assertEquals("\"v1\"", req.getHeader("If-Range"))
        assertEquals("hello world", target.readText())
        assertEquals(11L, r.bytes)
    }

    @Test fun `server ignoring Range with a 200 restarts instead of appending`() {
        part().writeText("hello ")
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello world"))
        download(etag = "\"stale\"")
        // Not "hello hello world": the full body replaced the partial.
        assertEquals("hello world", target.readText())
    }

    @Test fun `206 with the wrong start discards the partial and restarts from zero`() {
        part().writeText("hello ")
        server.enqueue(
            MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 3-10/11")
                .setBody("lo world")
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello world"))
        download()
        assertEquals("hello world", target.readText())
        assertEquals(2, server.requestCount)
        assertEquals("bytes=6-", server.takeRequest().getHeader("Range"))
        assertEquals(null, server.takeRequest().getHeader("Range")) // restart: no range
    }

    @Test fun `short chunked body is never promoted and the partial persists for resume`() {
        // Content-Range promises 11 total; the chunked body ends cleanly
        // after 5 new bytes. The old loop renamed this into a DONE file.
        part().writeText("hello ")
        server.enqueue(
            MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 6-10/11")
                .setChunkedBody("wor", 3)
        )
        val e = assertThrows(DownloadException::class.java) { download() }
        assertTrue(e.message!!.contains("truncated"))
        assertFalse(target.exists())
        assertEquals("hello wor", part().readText())
    }

    @Test fun `416 with total equal to the partial promotes the partial`() {
        part().writeText("hello world")
        server.enqueue(
            MockResponse().setResponseCode(416)
                .addHeader("Content-Range", "bytes */11")
        )
        val r = download()
        assertEquals("hello world", target.readText())
        assertEquals(11L, r.bytes)
    }

    @Test fun `http error keeps the partial and throws`() {
        part().writeText("hello ")
        server.enqueue(MockResponse().setResponseCode(404))
        assertThrows(DownloadException::class.java) { download() }
        assertEquals("hello ", part().readText())
        assertFalse(target.exists())
    }

    @Test fun `content range parsing`() {
        assertEquals(Triple(6L, 10L, 11L), DownloadEngine.parseContentRange("bytes 6-10/11"))
        assertEquals(Triple(6L, 10L, null), DownloadEngine.parseContentRange("bytes 6-10/*"))
        assertEquals(11L, DownloadEngine.parseContentRangeTotal("bytes */11"))
        assertEquals(null, DownloadEngine.parseContentRange("items 0-1/2"))
    }
}
