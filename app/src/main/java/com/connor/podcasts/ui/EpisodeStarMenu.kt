package com.connor.podcasts.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarOutline
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import com.connor.podcasts.ui.theme.starOrange

/**
 * The filled orange star a starred episode's row shows on the right side
 * of its bar, to the left of the row's trailing buttons (approved
 * starred-episodes mockups, frames 1-2). Indicator only — starring and
 * unstarring go through the row's long-press menu ([EpisodeStarMenu]).
 */
@Composable
fun StarredRowStar(modifier: Modifier = Modifier) {
    Icon(
        Icons.Filled.Star,
        contentDescription = "Starred",
        tint = starOrange(),
        modifier = modifier
            .padding(horizontal = 8.dp)
            .size(22.dp),
    )
}

/**
 * Long-press context menu for an episode row (Movie Player's row-menu
 * pattern: opens at the touch point via [TouchDropdownMenu], clamped to
 * stay on screen; dismisses on outside tap or back). The star item reads
 * "Star episode" while the episode is unstarred and "Unstar episode"
 * while it is starred; choosing it toggles the starred state (which
 * syncs on the episode's ep doc).
 *
 * [onSelect] is the bulk-selection entry for the per-podcast list, whose
 * long-press this menu replaces; null on the New inbox, which has no
 * selection mode.
 */
@Composable
fun EpisodeStarMenu(
    expanded: Boolean,
    pressOffset: Offset,
    starred: Boolean,
    onDismiss: () -> Unit,
    onToggleStar: () -> Unit,
    onSelect: (() -> Unit)? = null,
) {
    TouchDropdownMenu(
        expanded = expanded,
        pressOffset = pressOffset,
        onDismiss = onDismiss,
        modifier = Modifier.width(220.dp),
    ) {
        DropdownMenuItem(
            text = {
                Text(
                    if (starred) "Unstar episode" else "Star episode",
                    color = starOrange(),
                )
            },
            leadingIcon = {
                Icon(
                    if (starred) Icons.Filled.Star else Icons.Filled.StarOutline,
                    contentDescription = null,
                    tint = starOrange(),
                )
            },
            onClick = {
                onDismiss()
                onToggleStar()
            },
        )
        if (onSelect != null) {
            DropdownMenuItem(
                text = { Text("Select") },
                leadingIcon = {
                    Icon(Icons.Filled.Check, contentDescription = null)
                },
                onClick = {
                    onDismiss()
                    onSelect()
                },
            )
        }
    }
}
