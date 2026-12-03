package com.connor.podcasts.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.connor.podcasts.App
import com.connor.podcasts.data.Episode
import com.connor.podcasts.data.FeedSnapshot
import com.connor.podcasts.data.QueueItem
import com.connor.podcasts.data.Subscription
import kotlinx.coroutines.launch

/** Total-duration label for the page header: "1h 37m" / "42m" / "38s". */
private fun queueTotalLabel(totalMs: Long): String {
    val h = totalMs / 3_600_000
    val m = (totalMs % 3_600_000) / 60_000
    return when {
        h > 0 -> "${h}h ${m}m"
        m > 0 -> "${m}m"
        else -> "${totalMs / 1000}s"
    }
}

/** Resolved view of a queue entry: everything the row and tap-to-play need.
 *  Null when the feed or episode vanished (unsubscribed / refreshed away);
 *  such entries are dead weight and get removed on sight. */
private data class ResolvedQueueEntry(
    val item: QueueItem,
    val sub: Subscription,
    val snapshot: FeedSnapshot,
    val episode: Episode
)

/**
 * The Up Next queue, hosted in the player's bottom sheet: swipe up on the
 * player (or tap the player's queue button) slides the sheet up over the
 * player; swipe down on it — handle, header, or a list already at its
 * top — or press back, slides it back down. Contents unchanged from the
 * old full-screen queue page: a NOW PLAYING card on top, then the queue —
 * drag a row to reorder, swipe it away to remove, tap to play it now,
 * Clear for the whole list (with a confirm).
 */
@Composable
fun QueuePage() {
    val app = App.get()
    val items by app.queue.items.collectAsState()
    val np by app.player.nowPlaying.collectAsState()
    val position by app.player.positionMs.collectAsState()
    val states by app.episodes.states.collectAsState()
    val subs by app.subs.subs.collectAsState()
    var showClear by remember { mutableStateOf(false) }
    var showEpisode by remember { mutableStateOf<ResolvedQueueEntry?>(null) }
    val scope = rememberCoroutineScope()

    /** Mark played/unplayed from the episode sheet. */
    fun toggleFinished(entry: ResolvedQueueEntry) {
        scope.launch {
            val finished = states["${entry.item.slug}\t${entry.item.guid}"]?.finished != true
            val st = app.episodes.update(entry.item.slug, entry.item.guid) {
                it.copy(finished = finished, positionMs = if (finished) it.positionMs else 0)
            }
            runCatching { app.sync.pushEp(st) }
        }
    }

    // Resolve entries against live stores; drop the dead ones. Memory
    // cache only (v303): this page composes with the player, which a tap on
    // the cold-start mini player can open while the feed loader is still
    // parsing — a synchronous get() per entry read multi-MB files on the
    // main thread between the tap and a drawn player. Misses resolve on the
    // next FeedCache version bump.
    val feedsVersion by app.feeds.version.collectAsState()
    val subBySlug = subs.associateBy { it.slug }
    val resolved = remember(items, subs, feedsVersion) {
        items.mapNotNull { item ->
            val sub = subBySlug[item.slug] ?: return@mapNotNull null
            if (sub.deleted) return@mapNotNull null
            val snapshot = app.feeds.peek(item.slug) ?: return@mapNotNull null
            val episode = snapshot.episodes.firstOrNull { it.guid == item.guid }
                ?: return@mapNotNull null
            ResolvedQueueEntry(item, sub, snapshot, episode)
        }
    }

    // Purge dead entries (unsubscribed / episode gone from the feed) so
    // they never come back on the next app start either. A feed still being
    // loaded is not dead: load it and decide on its version bump.
    LaunchedEffect(items, feedsVersion) {
        for (item in items) {
            val sub = subBySlug[item.slug]
            val snap = app.feeds.peek(item.slug)
            if (snap == null) {
                app.feeds.loadAsync(item.slug)
                continue
            }
            val resolvable = sub != null && !sub.deleted && snap.episodes.any { it.guid == item.guid }
            if (!resolvable) app.queue.remove(item.slug, item.guid)
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp)
        ) {
            Column {
                Text("Queue", style = MaterialTheme.typography.titleLarge)
                val totalMs = resolved.sumOf { entry ->
                    val ep = entry.episode
                    states["${entry.item.slug}\t${ep.guid}"]?.durationMs?.takeIf { it > 0 }
                        ?: (ep.durationSec ?: 0L) * 1000
                }
                Text(
                    "${resolved.size} episode${if (resolved.size == 1) "" else "s"} · ${queueTotalLabel(totalMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.weight(1f))
            if (items.isNotEmpty()) {
                TextButton(onClick = { showClear = true }) {
                    Icon(Icons.Filled.Delete, contentDescription = null,
                        modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(6.dp))
                    Text("Clear")
                }
            }
        }

        val now = np
        if (now != null) {
            Text(
                "NOW PLAYING",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 22.dp, top = 6.dp)
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 22.dp, vertical = 8.dp)
            ) {
                PodcastArtwork(
                    coverUrl = now.coverUrl,
                    title = now.podcast,
                    contentDescription = null,
                    modifier = Modifier.size(56.dp)
                )
                Column(
                    Modifier
                        .weight(1f)
                        .padding(horizontal = 12.dp)
                ) {
                    Text(
                        now.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val left = (now.durationMs - position).coerceAtLeast(0)
                    Text(
                        "${now.podcast} · ${formatMs(left)} left of ${formatMs(now.durationMs)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (now.durationMs > 0) {
                        LinearProgressIndicator(
                            progress = {
                                (position.toFloat() / now.durationMs).coerceIn(0f, 1f)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp)
                        )
                    }
                }
                IconButton(onClick = { app.player.togglePlayPause("queue_page") }) {
                    Icon(
                        if (now.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (now.isPlaying) "Pause" else "Play"
                    )
                }
            }
        }

        if (items.isEmpty()) {
            Text(
                "Nothing queued up. Add episodes from a podcast's ⋮ menu.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 22.dp, vertical = 32.dp)
            )
        } else if (resolved.isNotEmpty()) {
            Text(
                "UP NEXT",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 22.dp, top = 6.dp)
            )
            QueueRows(
                entries = resolved,
                // Row tap opens the notes/chapters sheet; the play icon on
                // the title line plays now.
                onOpen = { entry -> showEpisode = entry },
                onPlay = { entry ->
                    app.player.play(entry.sub, entry.episode)
                },
                onRemove = { entry -> app.queue.remove(entry.item.slug, entry.item.guid) },
                onMove = { from, to -> app.queue.move(from, to) },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )
        } else {
            Spacer(Modifier.weight(1f))
        }
    }

    val sheetEntry = showEpisode
    if (sheetEntry != null) {
        EpisodeSheet(
            sub = sheetEntry.sub,
            snapshot = sheetEntry.snapshot,
            episode = sheetEntry.episode,
            onDismiss = { showEpisode = null },
            onPlay = { startMs ->
                app.player.play(sheetEntry.sub, sheetEntry.episode, startMs)
                showEpisode = null
            },
            // Entries here are already queued — no Up next button.
            onQueue = null,
            onTogglePlayed = { toggleFinished(sheetEntry) }
        )
    }

    if (showClear) {
        AlertDialog(
            onDismissRequest = { showClear = false },
            title = { Text("Clear queue?") },
            text = { Text("Removes all ${items.size} queued episodes. Downloads are kept.") },
            confirmButton = {
                TextButton(onClick = {
                    app.queue.clear()
                    showClear = false
                }) { Text("Clear") }
            },
            dismissButton = {
                TextButton(onClick = { showClear = false }) { Text("Cancel") }
            }
        )
    }
}

/**
 * The draggable, swipeable queue rows. Long-press drag reorders (the queue
 * store mutates live mid-drag, one row per full row-height of travel);
 * swipe either direction removes; tap plays now.
 */
@Composable
private fun QueueRows(
    entries: List<ResolvedQueueEntry>,
    onOpen: (ResolvedQueueEntry) -> Unit,
    onPlay: (ResolvedQueueEntry) -> Unit,
    onRemove: (ResolvedQueueEntry) -> Unit,
    onMove: (Int, Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = LocalHapticFeedback.current
    val rowHeightPx = with(LocalDensity.current) { 68.dp.toPx() }
    var draggingKey by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    // Index of the dragged row in the CURRENT list. Recomputed at drag
    // start (the onDrag closure would otherwise capture a stale list);
    // mutated as rows swap underneath the drag.
    var dragIndex by remember { mutableStateOf(-1) }

    LazyColumn(modifier = modifier) {
        items(entries, key = { it.item.key }) { entry ->
            val isDragging = entry.item.key == draggingKey
            val dismissState = rememberSwipeToDismissBoxState(
                confirmValueChange = { value ->
                    when (value) {
                        SwipeToDismissBoxValue.StartToEnd,
                        SwipeToDismissBoxValue.EndToStart -> {
                            onRemove(entry)
                            true
                        }
                        else -> false
                    }
                }
            )
            SwipeToDismissBox(
                state = dismissState,
                enableDismissFromStartToEnd = !isDragging,
                enableDismissFromEndToStart = !isDragging,
                backgroundContent = {
                    Row(
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(68.dp)
                            .background(
                                MaterialTheme.colorScheme.error,
                                MaterialTheme.shapes.small
                            )
                            .padding(horizontal = 16.dp)
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onError
                            )
                            Text(
                                "Remove",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onError
                            )
                        }
                    }
                }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .then(if (isDragging) Modifier.zIndex(1f) else Modifier)
                        .graphicsLayer {
                            translationY = if (isDragging) dragOffset else 0f
                            shadowElevation = if (isDragging) 16f else 0f
                        }
                        .height(68.dp)
                        .background(MaterialTheme.colorScheme.background)
                        .clickable { onOpen(entry) }
                        .pointerInput(entry.item.key) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = {
                                    draggingKey = entry.item.key
                                    dragOffset = 0f
                                    dragIndex = entries.indexOfFirst { it.item.key == entry.item.key }
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                },
                                onDrag = { change, amount ->
                                    change.consume()
                                    dragOffset += amount.y
                                    if (dragIndex < 0) return@detectDragGesturesAfterLongPress
                                    while (dragOffset > rowHeightPx &&
                                        dragIndex + 1 < entries.size
                                    ) {
                                        onMove(dragIndex, dragIndex + 1)
                                        dragIndex++
                                        dragOffset -= rowHeightPx
                                    }
                                    while (dragOffset < -rowHeightPx && dragIndex > 0) {
                                        onMove(dragIndex, dragIndex - 1)
                                        dragIndex--
                                        dragOffset += rowHeightPx
                                    }
                                },
                                onDragEnd = {
                                    draggingKey = null
                                    dragOffset = 0f
                                    dragIndex = -1
                                },
                                onDragCancel = {
                                    draggingKey = null
                                    dragOffset = 0f
                                    dragIndex = -1
                                }
                            )
                        }
                        .padding(horizontal = 8.dp)
                ) {
                    Icon(
                        Icons.Filled.DragHandle,
                        contentDescription = "Drag to reorder",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 6.dp)
                    )
                    Spacer(Modifier.size(10.dp))
                    PodcastArtwork(
                        coverUrl = entry.snapshot.coverUrl,
                        title = entry.sub.title,
                        contentDescription = null,
                        modifier = Modifier.size(48.dp)
                    )
                    Column(
                        Modifier
                            .weight(1f)
                            .padding(horizontal = 12.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                entry.episode.title,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            // Play on the title line's far right; the row
                            // body opens the episode sheet instead.
                            IconButton(onClick = { onPlay(entry) }) {
                                Icon(Icons.Filled.PlayArrow, contentDescription = "Play")
                            }
                        }
                        val dur = entry.episode.durationSec?.let { formatSec(it) }
                        Text(
                            if (dur != null) "${entry.sub.title} · $dur" else entry.sub.title,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}
