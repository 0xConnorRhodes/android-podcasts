package com.connor.podcasts2

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.connor.podcasts2.data.DownloadRecord
import com.connor.podcasts2.data.DownloadState
import com.connor.podcasts2.ui.DownloadPill
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Episode sheet's Download pill (variant B): state → label/tap wiring.
 *  Plain Application like SegmentedTabsTest — the manifest App wires media3
 *  playback on onCreate, which Robolectric can't survive. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = android.app.Application::class)
class DownloadPillTest {

    @get:Rule val rule = createComposeRule()

    private fun setContent(record: DownloadRecord?, onDownload: () -> Unit = {}, onDelete: () -> Unit = {}) {
        rule.setContent {
            MaterialTheme { DownloadPill(record = record, onDownload = onDownload, onDelete = onDelete) }
        }
    }

    @Test
    fun `no record shows Download and enqueues on tap`() {
        var downloaded = false
        setContent(null, onDownload = { downloaded = true })
        rule.onNodeWithText("Download").assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals(true, downloaded) }
    }

    @Test
    fun `running record shows percent and is not tappable`() {
        setContent(DownloadRecord(slug = "s", guid = "g", state = DownloadState.RUNNING, bytes = 57, totalBytes = 100))
        rule.onNodeWithText("57%").assertIsDisplayed()
        rule.onNodeWithText("57%").assertIsNotEnabled()
    }

    @Test
    fun `running record without byte totals shows ellipsis`() {
        setContent(DownloadRecord(slug = "s", guid = "g", state = DownloadState.QUEUED))
        rule.onNodeWithText("…").assertIsDisplayed()
    }

    @Test
    fun `done record shows Downloaded and deletes on tap`() {
        var deleted = false
        setContent(DownloadRecord(slug = "s", guid = "g", state = DownloadState.DONE), onDelete = { deleted = true })
        rule.onNodeWithText("Downloaded").assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals(true, deleted) }
    }

    @Test
    fun `failed record shows Retry and re-enqueues on tap`() {
        var downloaded = false
        setContent(DownloadRecord(slug = "s", guid = "g", state = DownloadState.FAILED), onDownload = { downloaded = true })
        rule.onNodeWithText("Retry").assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals(true, downloaded) }
    }
}
