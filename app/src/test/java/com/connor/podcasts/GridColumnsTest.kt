package com.connor.podcasts

import com.connor.podcasts.ui.gridCellWidthPx
import com.connor.podcasts.ui.gridColumnsForWidth
import org.junit.Assert.assertEquals
import org.junit.Test

class GridColumnsTest {
    @Test fun foldedWidthsAre3() {
        assertEquals(3, gridColumnsForWidth(360f))
        assertEquals(3, gridColumnsForWidth(411f))
        assertEquals(3, gridColumnsForWidth(599f))
    }
    @Test fun unfoldedWidthsAre6() {
        assertEquals(6, gridColumnsForWidth(600f))
        assertEquals(6, gridColumnsForWidth(692f)) // e2e unfolded override: 2076px at 480dpi
        assertEquals(6, gridColumnsForWidth(852f)) // Pixel 9 Pro Fold inner: 2076px at 390dpi
    }
    @Test fun cellWidthMatchesGridPaddingAndSpacing() {
        // 3 cols: (width - 2*pad - 2*gap) / 3; the old hardcoded (w - 48dp) / 3 at pad=gap=12
        assertEquals((1000f - 24f - 24f) / 3f, gridCellWidthPx(1000f, 3, 12f, 12f), 0.01f)
        // 6 cols: (width - 2*pad - 5*gap) / 6
        assertEquals((2000f - 24f - 60f) / 6f, gridCellWidthPx(2000f, 6, 12f, 12f), 0.01f)
    }
}
