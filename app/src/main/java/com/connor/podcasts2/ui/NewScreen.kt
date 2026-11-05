package com.connor.podcasts2.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.connor.podcasts2.App
import com.connor.podcasts2.data.Episode
import com.connor.podcasts2.data.EpisodeState
import com.connor.podcasts2.data.FeedSnapshot
import com.connor.podcasts2.data.QueueItem
import com.connor.podcasts2.data.Subscription
import com.connor.podcasts2.data.matchesContentFilter
import com.connor.podcasts2.data.parseDateMs
import com.connor.podcasts2.telemetry.Telemetry
import kotlinx.coroutines.launch

/** One inbox row: which feed, which unstarted/unfinished item inside it. */
private data class NewEntry(
    val sub: Subscription,
    val snapshot: FeedSnapshot?,
    val episode: Episode,
    val state: EpisodeState?
)

/** Rows rendered by the inbox. The inbox rebuild below runs on every
 *  recomposition, and an unbounded list at ~6k episodes made the screen
 *  (and input) lag — hence the 7-day window and the render cap. */
private const val MAX_NEW_EPISODES = 100

/** "New" means published within this window; older episodes stay on the
 *  podcast's own screen. */
private val NEW_WINDOW_MS = 7L * 24 * 60 * 60 * 1000

/**
 * AntennaPod-style inbox: unfinished episodes from the last 7 days across
 * all subscriptions, newest first. Reached from the Home top-bar inbox icon.
 * Rows carry the feed's cover art (episodes from different shows mix here,
 * so the artwork is what tells them apart), a filter chip row (All /
 * Unplayed / In progress), and a per-row add-to-queue button; tapping a
 * row plays the episode like everywhere else.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewScreen(
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPlayer: () -> Unit,
    onOpenQueue: () -> Unit
) {
    val app = App.get()
    val subs by app.subs.subs.collectAsState()
    val states by app.episodes.states.collectAsState()
    val refreshing = remember { mutableStateOf(false) }
    var filter by rememberSaveable { mutableStateOf("all") }
    var showEpisode by remember { mutableStateOf<NewEntry?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // FeedCache is a plain memory+disk cache, not a Flow (same as the
    // subscription screens): re-read per composition, recomposition is
    // driven by the subs/states flows plus the refreshing flag flips.
    val live = subs.filter { !it.deleted }
    // parseDateMs is OffsetDateTime.parse — expensive. Sorting with it in
    // the comparator called it once per COMPARISON (O(n log n) parses; at
    // ~6k episodes that was ~a second of main-thread work per recomposition
    // — the inbox lag). Parse once per episode instead, sort by the
    // precomputed key. "New" = unfinished AND published within the 7-day
    // window; an episode with no parseable date parses to 0L and falls
    // below the cutoff, so it is excluded too.
    val cutoffMs = System.currentTimeMillis() - NEW_WINDOW_MS
    val all = buildList {
        for (sub in live) {
            val snapshot = app.feeds.get(sub.slug) ?: continue
            for (ep in snapshot.episodes) {
                if (!ep.matchesContentFilter(sub)) continue
                val state = states["${sub.slug}\t${ep.guid}"]
                if (state?.finished == true) continue
                val ts = parseDateMs(ep.pubDate) ?: 0L
                if (ts >= cutoffMs) add(NewEntry(sub, snapshot, ep, state) to ts)
            }
        }
    }.sortedByDescending { it.second }.map { it.first }

    // Report inbox size once per screen entry (tiny event; queue-only on
    // the caller). Lets telemetry watch the list scale that drives this
    // screen's cost.
    LaunchedEffect(Unit) {
        Telemetry.event("new_screen_open", mapOf("episodes" to all.size))
    }

    fun durationMs(e: NewEntry): Long =
        e.state?.takeIf { it.durationMs > 0 }?.durationMs
            ?: (e.episode.durationSec ?: 0L) * 1000

    /** Mark played/unplayed from the episode sheet. */
    fun toggleFinished(e: NewEntry) {
        val finished = e.state?.finished != true
        scope.launch {
            val st = app.episodes.update(e.sub.slug, e.episode.guid) {
                it.copy(finished = finished, positionMs = if (finished) it.positionMs else 0)
            }
            runCatching { app.sync.pushEp(st) }
            snackbar.showSnackbar(if (finished) "Marked played" else "Marked unplayed")
        }
    }

    // "In progress" uses the same condition as the row progress bar in
    // PodcastScreen (a state with a known duration, not finished).
    fun inProgress(e: NewEntry) = e.state != null && e.state.durationMs > 0 && !e.state.finished

    val entries = when (filter) {
        "unplayed" -> all.filterNot { inProgress(it) }.take(MAX_NEW_EPISODES)
        "progress" -> all.filter { inProgress(it) }.take(MAX_NEW_EPISODES)
        else -> all.take(MAX_NEW_EPISODES)
    }

    val sheetEntry = showEpisode
    if (sheetEntry != null) {
        EpisodeSheet(
            sub = sheetEntry.sub,
            snapshot = sheetEntry.snapshot,
            episode = sheetEntry.episode,
            onDismiss = { showEpisode = null },
            onPlay = { startMs ->
                val e = sheetEntry
                showEpisode = null
                if (app.downloadManager.fileFor(e.sub, e.episode) == null) {
                    app.downloadManager.enqueue(e.sub, e.episode)
                }
                app.player.play(e.sub, e.episode, startMs)
                onOpenPlayer()
            },
            onQueue = {
                val item = QueueItem(sheetEntry.sub.slug, sheetEntry.episode.guid)
                app.queue.addLast(item)
                showEpisode = null
                scope.launch {
                    val r = snackbar.showSnackbar(
                        "1 episode added to Up Next",
                        actionLabel = "Undo"
                    )
                    if (r == SnackbarResult.ActionPerformed) {
                        app.queue.remove(item.slug, item.guid)
                    }
                }
            },
            onTogglePlayed = { toggleFinished(sheetEntry) }
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("New", style = MaterialTheme.typography.titleLarge)
                        if (refreshing.value) Text(
                            "Refreshing…",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = {
                        scope.launch {
                            refreshing.value = true
                            app.refreshAll()
                            app.sync.pull()
                            refreshing.value = false
                        }
                    }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Refresh")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = "Settings")
                    }
                }
            )
        },
        bottomBar = { NowPlayingBar(onOpenPlayer, onOpenQueue) }
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = refreshing.value,
            onRefresh = {
                scope.launch {
                    refreshing.value = true
                    app.refreshAll()
                    app.sync.pull()
                    refreshing.value = false
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (all.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "No new episodes",
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            } else {
                Column {
                    if (entries.isNotEmpty()) {
                        Text(
                            (if (all.size > entries.size) "Newest ${entries.size} of ${all.size} episodes · "
                                else "${entries.size} ${if (entries.size == 1) "episode" else "episodes"} · ") +
                                totalLabel(entries) + " · newest first",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 16.dp, top = 10.dp, end = 16.dp)
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Chip("All", all.size, filter == "all") { filter = "all" }
                        Chip("Unplayed", all.size - all.count { inProgress(it) },
                            filter == "unplayed") { filter = "unplayed" }
                        Chip("In progress", all.count { inProgress(it) },
                            filter == "progress") { filter = "progress" }
                    }
                    if (entries.isEmpty()) {
                        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            Text(
                                "No new episodes",
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                    } else {
                        LazyColumn(Modifier.fillMaxSize()) {
                            items(entries, key = { "${it.sub.slug}\t${it.episode.guid}" }) { entry ->
                                NewRow(
                                    entry = entry,
                                    // Row tap opens the notes/chapters
                                    // sheet; the play icon on the title
                                    // line plays.
                                    onOpen = { showEpisode = entry },
                                    onPlay = {
                                        if (app.downloadManager.fileFor(entry.sub, entry.episode) == null) {
                                            app.downloadManager.enqueue(entry.sub, entry.episode)
                                        }
                                        app.player.play(entry.sub, entry.episode)
                                        onOpenPlayer()
                                    },
                                    onQueue = {
                                        val item = QueueItem(entry.sub.slug, entry.episode.guid)
                                        app.queue.addLast(item)
                                        scope.launch {
                                            val r = snackbar.showSnackbar(
                                                "1 episode added to Up Next",
                                                actionLabel = "Undo"
                                            )
                                            if (r == SnackbarResult.ActionPerformed) {
                                                app.queue.remove(item.slug, item.guid)
                                            }
                                        }
                                    }
                                )
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = 75.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Chip(label: String, count: Int, selected: Boolean, onClick: () -> Unit) {
    // App palette, not M3's default lavender: the app's selection language
    // everywhere is a primary-tinted wash (see PodcastScreen selection).
    FilterChip(
        selected = selected,
        onClick = onClick,
        leadingIcon = if (selected) {
            {
                Icon(
                    Icons.Filled.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
            }
        } else null,
        label = { Text("$label · $count") },
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
            selectedLabelColor = MaterialTheme.colorScheme.primary
        )
    )
}

@Composable
private fun NewRow(
    entry: NewEntry,
    onOpen: () -> Unit,
    onPlay: () -> Unit,
    onQueue: () -> Unit
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PodcastArtwork(
                coverUrl = entry.snapshot?.coverUrl,
                title = entry.sub.title,
                contentDescription = entry.sub.title,
                modifier = Modifier.size(48.dp)
            )
            Column(
                Modifier
                    .weight(1f)
                    .padding(start = 13.dp)
            ) {
                Text(
                    entry.sub.title,
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        entry.episode.title,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    // Play on the title line's far right; the row body
                    // opens the episode sheet instead of playing.
                    IconButton(onClick = onPlay) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = "Play")
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 4.dp)
                ) {
                    val meta = listOfNotNull(
                        formatDateMs(parseDateMs(entry.episode.pubDate)),
                        formatSec(entry.episode.durationSec)
                    ).joinToString(" · ")
                    Text(
                        meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    if (entry.state != null && entry.state.durationMs > 0 && !entry.state.finished) {
                        LinearProgressIndicator(
                            progress = {
                                (entry.state.positionMs.toFloat() / entry.state.durationMs)
                                    .coerceIn(0f, 1f)
                            },
                            modifier = Modifier
                                .width(64.dp)
                                .padding(horizontal = 8.dp)
                        )
                    }
                    IconButton(onClick = onQueue) {
                        Icon(
                            Icons.AutoMirrored.Filled.PlaylistAdd,
                            contentDescription = "Add to Up Next"
                        )
                    }
                }
            }
        }
    }
}

/** "7h 45m" / "42m" total-listen label for the summary line. */
private fun totalLabel(entries: List<NewEntry>): String {
    var ms = 0L
    for (e in entries) {
        ms += e.state?.takeIf { it.durationMs > 0 }?.durationMs
            ?: (e.episode.durationSec ?: 0L) * 1000
    }
    val min = ms / 60000
    val h = min / 60
    return if (h > 0) "${h}h ${min % 60}m" else "${min}m"
}
