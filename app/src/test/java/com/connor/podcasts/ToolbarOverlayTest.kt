package com.connor.podcasts

import com.connor.podcasts.ui.PlayerOverlay
import com.connor.podcasts.ui.ToolbarButton
import com.connor.podcasts.ui.toolbarButtonVisible
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolbarOverlayTest {
    @Test fun noOverlayShowsEveryToolbarButton() {
        ToolbarButton.entries.forEach {
            assertTrue(toolbarButtonVisible(it, null))
        }
    }

    @Test fun speedOverlayTakesOverToolbar() {
        assertTrue(toolbarButtonVisible(ToolbarButton.Speed, PlayerOverlay.Speed))
        assertFalse(toolbarButtonVisible(ToolbarButton.Preamp, PlayerOverlay.Speed))
        assertFalse(toolbarButtonVisible(ToolbarButton.Shownotes, PlayerOverlay.Speed))
    }

    @Test fun preampOverlayTakesOverToolbar() {
        assertTrue(toolbarButtonVisible(ToolbarButton.Preamp, PlayerOverlay.Preamp))
        assertFalse(toolbarButtonVisible(ToolbarButton.Speed, PlayerOverlay.Preamp))
        assertFalse(toolbarButtonVisible(ToolbarButton.Shownotes, PlayerOverlay.Preamp))
    }

    @Test fun clipPanelLeavesToolbarAlone() {
        // Clip is not a toolbar overlay: its panel sits below the
        // playback controls, so the pill row stays complete while it
        // is open (the audiobook player's clip sheet does the same).
        ToolbarButton.entries.forEach {
            assertTrue(toolbarButtonVisible(it, PlayerOverlay.Clip))
        }
    }
}
