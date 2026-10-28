package com.connor.podcasts2

import com.connor.podcasts2.data.Episode
import com.connor.podcasts2.download.DownloadManager
import org.junit.Assert.assertEquals
import org.junit.Test

class FileNameTest {
    @Test
    fun `extension from url preferred`() {
        assertEquals(
            "ep-1.m4a",
            DownloadManager.fileNameFor(
                Episode(guid = "ep-1", title = "t",
                    enclosureUrl = "https://example.com/audio/ep-1.m4a?token=x")
            )
        )
    }

    @Test
    fun `feeds url without extension falls back to type then mp3`() {
        // feeds file URLs carry no extension; Content-Disposition names the
        // real file at download time, so naming here just needs to be stable.
        assertEquals(
            "abc123.mp3",
            DownloadManager.fileNameFor(
                Episode(guid = "abc123", title = "t",
                    enclosureUrl = "https://api.example.com/files/s/abc123?x=1")
            )
        )
        assertEquals(
            "abc123.m4a",
            DownloadManager.fileNameFor(
                Episode(guid = "abc123", title = "t",
                    enclosureUrl = "https://api.example.com/files/s/abc123",
                    enclosureType = "audio/mp4")
            )
        )
    }

    @Test
    fun `extension from mime type when url has none`() {
        assertEquals(
            "ep-1.mp3",
            DownloadManager.fileNameFor(
                Episode(guid = "ep-1", title = "t",
                    enclosureUrl = "https://example.com/audio",
                    enclosureType = "audio/mpeg")
            )
        )
    }

    @Test
    fun `guid sanitized`() {
        assertEquals(
            "a_b_c.mp3",
            DownloadManager.fileNameFor(
                Episode(guid = "a/b c", title = "t",
                    enclosureUrl = "https://example.com/audio")
            )
        )
    }
}
