package com.connor.podcasts.ui

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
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
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sign
import kotlinx.coroutines.Job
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
fun QueuePage(onRowSwipeClaimed: () -> Unit = {}) {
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
                onClaimHorizontal = onRowSwipeClaimed,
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

/** Direction a queue-row touch has locked to. Decided once per touch. */
internal enum class RowDragLock { UNDECIDED, HORIZONTAL, VERTICAL, YIELDED }

/**
 * Horizontal dominance a row drag needs before it may become a swipe:
 * the drag must sit within about 30 degrees of horizontal
 * (|dx| > 1.73 * |dy|; tan(30°) ≈ 0.577). Anything steeper belongs to
 * the sheet / list. The decision uses the total displacement when the
 * drag reaches the arbitration decision distance (48dp, see
 * [ArbitratedRowSwipe]) and is sticky for the rest of the touch (the
 * same latch principle as the sheet drag in PlayerScreen): a swipe
 * that starts clearly sideways and turns downward stays a row swipe,
 * and a downward swipe with slight sideways drift never becomes one.
 * A release inside the decision distance decides by the final
 * displacement instead, so short flicks keep working.
 */
internal const val QUEUE_ROW_HORIZONTAL_DOMINANCE = 1.73f

internal fun queueRowDragLock(dx: Float, dy: Float): RowDragLock =
    if (abs(dx) > abs(dy) * QUEUE_ROW_HORIZONTAL_DOMINANCE) {
        RowDragLock.HORIZONTAL
    } else {
        RowDragLock.VERTICAL
    }

/**
 * Swipe-to-dismiss container for one queue row, with direction
 * arbitration against the queue sheet's vertical drag. Replaces
 * Material3's SwipeToDismissBox, whose anchored draggable claims a
 * gesture on horizontal movement alone: a downward swipe over a row
 * with slight sideways drift got captured by the row, the sheet never
 * dismissed, and the episode sometimes got swiped off by accident.
 *
 * - While the direction is UNDECIDED (drag inside the decision
 *   distance, 48dp of travel — deliberately larger than touch slop,
 *   so both components have room to be seen moving, and smaller than
 *   the sheet's 56dp commit distance, so the sheet can never commit
 *   during arbitration) the row already follows the finger's
 *   horizontal component, and nothing is consumed, so the list scroll
 *   and the sheet's nested-scroll pull follow the vertical component
 *   exactly as they do for a drag that starts off a row. No dead
 *   zone: both surfaces track from the first pixel of movement.
 * - At the decision distance the total displacement decides the lock (see
 *   [queueRowDragLock]). HORIZONTAL: this detector consumes the rest
 *   of the gesture, the row tracks the finger 1:1, and
 *   [onClaimHorizontal] fires once so the sheet springs back the few
 *   pixels it followed. VERTICAL: the row springs back to rest and
 *   never touches the gesture again; the sheet / list machinery owns
 *   it outright, so a diagonal-down swipe dismisses the sheet with
 *   the queue untouched.
 * - A press still held at the long-press timeout with sub-slop travel
 *   YIELDS: the row content's long-press reorder detector owns the
 *   gesture from there.
 * - Release after a horizontal lock dismisses past the commit rule
 *   the old SwipeToDismissBox used (offset beyond 25% of the row
 *   width, or a fling in the offset's direction); otherwise the row
 *   springs back to rest.
 * - The arbitration filter stays attached even while the row is the
 *   reorder-dragged row ([enabled] false): it drains the touch
 *   unconsumed and sits out. Detaching a pointerInput mid-gesture
 *   cancels the gesture for the whole subtree, and the reorder
 *   detector lives in that subtree (the content), so swapping the
 *   modifier off on drag start killed the reorder drag the moment it
 *   began (A/B-verified against main, 2026-12-06).
 */
@Composable
private fun ArbitratedRowSwipe(
    enabled: Boolean,
    onClaimHorizontal: () -> Unit,
    onRemove: () -> Unit,
    background: @Composable () -> Unit,
    content: @Composable () -> Unit
) {
    val scope = rememberCoroutineScope()
    val enabledState = rememberUpdatedState(enabled)
    var offsetX by remember { mutableFloatStateOf(0f) }
    var widthPx by remember { mutableFloatStateOf(0f) }
    var settleJob by remember { mutableStateOf<Job?>(null) }

    /** Spring / fling the row to [target], cancelling any settle in flight. */
    fun settle(target: Float, spec: AnimationSpec<Float>, onDone: (() -> Unit)? = null) {
        settleJob?.cancel()
        settleJob = scope.launch {
            animate(offsetX, target, animationSpec = spec) { value, _ -> offsetX = value }
            onDone?.invoke()
        }
    }
    val springBack: () -> Unit = {
        settle(0f, spring(stiffness = Spring.StiffnessMediumLow))
    }

    // A reorder drag starting on this row takes the row over
    // completely; drop any arbitration offset it may carry.
    LaunchedEffect(enabled) {
        if (!enabled) {
            settleJob?.cancel()
            offsetX = 0f
        }
    }
    Box(
        Modifier
            .fillMaxWidth()
            .onSizeChanged { widthPx = it.width.toFloat() }
    ) {
        background()
        Box(
            Modifier
                .graphicsLayer { translationX = offsetX }
                .pointerInput(Unit) {
                    // Arbitration decision distance: both gesture
                    // components track the finger until the drag
                    // has travelled this far, then the direction
                    // locks. Larger than touch slop so the
                    // tracking is visible; smaller than the
                    // sheet's 56dp commit distance so the sheet
                    // never commits mid-arbitration.
                    val decisionPx = 48.dp.toPx()
                    awaitEachGesture {
                        settleJob?.cancel()
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (!enabledState.value) {
                            // This row is the reorder-dragged row: the
                            // content's long-press detector owns the
                            // touch. Drain it unconsumed and sit out
                            // (see the class doc: the filter must not
                            // detach mid-gesture).
                            var drained = false
                            while (!drained) {
                                val e = awaitPointerEvent()
                                val c = e.changes.firstOrNull { it.id == down.id }
                                if (c == null || (c.previousPressed && !c.pressed)) {
                                    drained = true
                                }
                            }
                            return@awaitEachGesture
                        }
                        var lock = RowDragLock.UNDECIDED
                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPosition(down.uptimeMillis, down.position)
                        var springBackOnly = false
                        var lastDx = 0f
                        var lastDy = 0f
                        var ended = false
                        while (!ended) {
                            val event = awaitPointerEvent()
                            if (event.changes.size > 1) {
                                // A second finger ends the arbitration
                                // (multi-touch belongs to other
                                // detectors): yield without having
                                // consumed anything, and never let the
                                // partial drag dismiss the row.
                                springBackOnly = true
                                break
                            }
                            val change = event.changes
                                .firstOrNull { it.id == down.id } ?: break
                            velocityTracker.addPosition(
                                change.uptimeMillis, change.position
                            )
                            val dx = change.position.x - down.position.x
                            val dy = change.position.y - down.position.y
                            lastDx = dx
                            lastDy = dy
                            if (change.previousPressed && !change.pressed) {
                                ended = true
                                break
                            }
                            when (lock) {
                                RowDragLock.UNDECIDED -> {
                                    val travel = hypot(dx, dy)
                                    val heldForLongPress =
                                        change.uptimeMillis - down.uptimeMillis >=
                                            viewConfiguration.longPressTimeoutMillis
                                    if (heldForLongPress &&
                                        travel < viewConfiguration.touchSlop
                                    ) {
                                        lock = RowDragLock.YIELDED
                                    } else if (travel >= decisionPx) {
                                        lock = queueRowDragLock(dx, dy)
                                        if (lock == RowDragLock.HORIZONTAL) {
                                            onClaimHorizontal()
                                            change.consume()
                                            offsetX = dx
                                        } else {
                                            springBack()
                                        }
                                    } else {
                                        // Arbitration window: follow the
                                        // horizontal component, consume
                                        // nothing, so the vertical
                                        // component reaches the list /
                                        // sheet untouched.
                                        offsetX = dx
                                    }
                                }
                                RowDragLock.HORIZONTAL -> {
                                    change.consume()
                                    offsetX = dx
                                }
                                RowDragLock.VERTICAL, RowDragLock.YIELDED -> Unit
                            }
                        }
                        if (lock == RowDragLock.UNDECIDED) {
                            // Released inside the decision distance:
                            // decide by the final displacement, so a
                            // short sideways flick still swipes the
                            // row (the old box claimed those at
                            // touch slop) and a short downward flick
                            // stays the sheet's.
                            lock = queueRowDragLock(lastDx, lastDy)
                            if (lock == RowDragLock.HORIZONTAL) {
                                onClaimHorizontal()
                            }
                        }
                        when (lock) {
                            RowDragLock.HORIZONTAL -> {
                                val current = offsetX
                                val velocityX = velocityTracker.calculateVelocity().x
                                val direction = when {
                                    current != 0f -> sign(current)
                                    else -> sign(velocityX)
                                }
                                val pastDistance =
                                    widthPx > 0f && abs(current) > widthPx * 0.25f
                                val flung = abs(velocityX) > 500f &&
                                    sign(velocityX) == direction &&
                                    abs(current) > viewConfiguration.touchSlop
                                if (!springBackOnly && direction != 0f &&
                                    (pastDistance || flung)
                                ) {
                                    settle(direction * widthPx, tween(180)) { onRemove() }
                                } else {
                                    springBack()
                                }
                            }
                            RowDragLock.VERTICAL -> {
                                if (offsetX != 0f) springBack()
                            }
                            RowDragLock.UNDECIDED, RowDragLock.YIELDED -> Unit
                        }
                    }
                }
        ) {
            content()
        }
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
    onClaimHorizontal: () -> Unit,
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
            ArbitratedRowSwipe(
                enabled = !isDragging,
                onClaimHorizontal = onClaimHorizontal,
                onRemove = { onRemove(entry) },
                background = {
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
