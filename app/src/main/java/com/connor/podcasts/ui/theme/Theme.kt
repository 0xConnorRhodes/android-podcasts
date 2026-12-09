package com.connor.podcasts.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.core.view.WindowCompat

// AntennaPod-style palette: blue accent on a cool light-gray surface (warm
// gray bars sit a step below the page background, like its miniplayer/nav).
private val LightColors = lightColorScheme(
    primary = Color(0xFF1573D9),
    onPrimary = Color.White,
    secondary = Color(0xFF3B6A94),
    background = Color(0xFFF5F7FA),
    surface = Color(0xFFF5F7FA),
    surfaceContainerLow = Color(0xFFEFF2F7),
    surfaceContainer = Color(0xFFE9EDF3),
    surfaceContainerHigh = Color(0xFFE3E8EF)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF9CCBFF),
    onPrimary = Color(0xFF00325C),
    secondary = Color(0xFFA9CBE6),
    background = Color(0xFF14171C),
    surface = Color(0xFF14171C),
    surfaceContainerLow = Color(0xFF1B1F26),
    surfaceContainer = Color(0xFF20252D),
    surfaceContainerHigh = Color(0xFF282E37)
)

/** The star accent (approved starred-episodes mockups, 2026-12-09): the
 *  filled row star, the menu's star item and the active Starred filter
 *  chip are all this orange, distinct from the app's blue primary. */
val StarOrangeLight = Color(0xFFEF6C00)  // material orange 800, legible on light
val StarOrangeDark = Color(0xFFFFB74D)   // material orange 300, legible on dark

@Composable
fun starOrange(): Color = if (isSystemInDarkTheme()) StarOrangeDark else StarOrangeLight

@Composable
fun PodcastsTheme(content: @Composable () -> Unit) {
    val darkTheme = isSystemInDarkTheme()
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            bars(window, darkTheme)
        }
    }
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content
    )
}

/**
 * Re-apply status/nav-bar icon contrast to a Compose dialog window. Call
 * INSIDE ModalBottomSheet / Dialog content: the sheet is its own window whose
 * bar-appearance flags material3 1.3.1 sets once at creation and never
 * refreshes, so after a system dark/light flip while the sheet is open the
 * status bar icons can go unreadable over it. Pass [darkTheme] read in the
 * ACTIVITY composition (isSystemInDarkTheme() at screen level) — the dialog
 * window's own configuration can lag a uiMode config change.
 * See podcast_player learnings: modal-bottom-sheet-freezes-status-bar-contrast.
 */
@Composable
fun DialogBarContrast(darkTheme: Boolean) {
    val view = LocalView.current
    SideEffect {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
        bars(window, darkTheme)
    }
}

private fun bars(window: android.view.Window, darkTheme: Boolean) {
    val bars = WindowCompat.getInsetsController(window, window.decorView)
    bars.isAppearanceLightStatusBars = !darkTheme
    bars.isAppearanceLightNavigationBars = !darkTheme
}
