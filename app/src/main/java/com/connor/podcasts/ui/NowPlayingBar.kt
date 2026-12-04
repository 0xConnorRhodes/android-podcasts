package com.connor.podcasts.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Badge
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.connor.podcasts.App

/**
 * The queue-count badge: deliberately monochrome (dark-gray pill, white
 * text) instead of Material's red default, so a full queue never reads as
 * an unread-notification alert. Shared by the miniplayer and the player
 * page's cover-corner queue button. Positioned by the caller — keep it
 * fully inside the button's bounds (align TopEnd of the icon button's box);
 * the default BadgedBox placement overhangs the box and gets clipped in
 * the miniplayer bar.
 */
@Composable
fun QueueCountBadge(count: Int, modifier: Modifier = Modifier) {
    Badge(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.onSurfaceVariant,
        contentColor = MaterialTheme.colorScheme.surface
    ) { Text("$count") }
}

/**
 * AntennaPod-style miniplayer: cover art, episode title over podcast name,
 * a bare play/pause button, and a hairline progress bar directly under the
 * text row. The bar's surface runs all the way to the bottom edge of the
 * screen, so the strip behind the system gesture indicator stays part of
 * the tappable mini player — the text row itself always sits above the
 * gesture area. Tapping anywhere on it opens the full player; the queue
 * button (with a count badge) opens the player on the Up Next queue page.
 * A vertical swipe UP on the row is the drag-linked expand (the audiobook
 * mini player's pull): the full player births at the finger's position and
 * tracks it frame by frame — mid-drag reversals included — then settles
 * open or back down into the bar by drag distance and fling velocity
 * (see MiniPlayerExpandDrag). The play/pause and queue buttons keep their
 * own taps: the drag claims the pointer stream only after touch slop, so
 * a tap on either never expands.
 */
@Composable
fun NowPlayingBar(onOpenPlayer: () -> Unit, onOpenQueue: () -> Unit) {
    val app = App.get()
    val np by app.player.nowPlaying.collectAsState()
    val position by app.player.positionMs.collectAsState()
    val queueCount by app.queue.items.collectAsState()

    // Startup bench marker: the first composition that actually holds a
    // now-playing value (the persisted card at cold start, or the live
    // restore before v303) — read alongside the launch timestamp by the
    // cold-start interaction bench (scripts/android-e2e/podcasts/98-*).
    var loggedVisible by remember { mutableStateOf(false) }
    if (!loggedVisible && np != null) {
        loggedVisible = true
        android.util.Log.d(
            "StartupTrace",
            "mini composed at=${System.currentTimeMillis()} restoring=${np?.restoring}"
        )
    }

    AnimatedVisibility(visible = np != null) {
        np?.let { now ->
            Surface(
                tonalElevation = 2.dp,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(91.dp)
                            .clickable(onClick = onOpenPlayer)
                            .expandPlayerOnDrag(onOpenPlayer)
                            .padding(horizontal = 12.dp)
                    ) {
                        PodcastArtwork(
                            coverUrl = now.coverUrl,
                            title = now.podcast,
                            contentDescription = null,
                            cornerRadius = 8.dp,
                            modifier = Modifier.size(67.dp)
                        )
                        Column(
                            Modifier
                                .weight(1f)
                                .padding(horizontal = 12.dp)
                        ) {
                            Text(
                                now.title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                now.podcast,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        // Badge is a sibling of the IconButton, not its child:
                        // IconButton clips content to a circle, which cut the
                        // badge's corner off in the bar.
                        Box {
                            IconButton(onClick = onOpenQueue) {
                                Icon(
                                    Icons.AutoMirrored.Filled.PlaylistPlay,
                                    contentDescription = "Up Next queue"
                                )
                            }
                            if (queueCount.isNotEmpty()) {
                                QueueCountBadge(
                                    queueCount.size,
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(x = (-2).dp, y = 1.dp)
                                )
                            }
                        }
                        IconButton(
                            onClick = { app.player.togglePlayPause("mini_bar") },
                            modifier = Modifier.size(58.dp)
                        ) {
                            Icon(
                                if (now.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = if (now.isPlaying) "Pause" else "Play",
                                modifier = Modifier.size(36.dp)
                            )
                        }
                    }
                    if (now.durationMs > 0) {
                        // Progress hairline sits under the text row, above the
                        // gesture strip, so the indicator never covers it.
                        LinearProgressIndicator(
                            progress = { (position.toFloat() / now.durationMs).coerceIn(0f, 1f) },
                            trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                        )
                    }
                    // Full-bleed bottom: keep the bar's surface behind the
                    // gesture-navigation strip and leave it tappable, so the
                    // mini player is an easy thumb target right to the edge.
                    Spacer(
                        Modifier
                            .fillMaxWidth()
                            .windowInsetsBottomHeight(WindowInsets.navigationBars)
                            .clickable(onClick = onOpenPlayer)
                    )
                }
            }
        }
    }
}
