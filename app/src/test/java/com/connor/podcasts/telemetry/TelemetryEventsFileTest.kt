package com.connor.podcasts.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

class TelemetryEventsFileTest {

    @Test
    fun `nothing is shared when no events file exists`() {
        val filesDir = Files.createTempDirectory("diagnostics").toFile()

        assertNull(Telemetry.shareableEventsFile(filesDir))
    }

    @Test
    fun `the shared file is telemetry events jsonl under the files dir`() {
        val filesDir = Files.createTempDirectory("diagnostics").toFile()
        val written = filesDir.resolve(Telemetry.EVENTS_FILE)
        written.parentFile.mkdirs()
        written.writeText("{\"type\":\"app_start\"}\n")

        assertEquals(written, Telemetry.shareableEventsFile(filesDir))
    }

    @Test
    fun `an events file elsewhere in the files dir is not picked up`() {
        val filesDir = Files.createTempDirectory("diagnostics").toFile()
        filesDir.resolve("events.jsonl").writeText("{}\n")

        assertNull(Telemetry.shareableEventsFile(filesDir))
    }
}
