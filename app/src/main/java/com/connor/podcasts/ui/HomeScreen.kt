package com.connor.podcasts.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.connor.podcasts.App
import com.connor.podcasts.data.Subscription
import kotlinx.coroutines.launch

/**
 * Subscription list, following AntennaPod's subscriptions screen: a text
 * list or a 3-column cover-art grid, switchable from the top bar (with a
 * "show titles" option for the grid), unplayed counts on both.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onOpenPodcast: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPlayer: () -> Unit,
    onOpenQueue: () -> Unit,
    onOpenNew: () -> Unit,
    onOpenArchive: () -> Unit
) {
    val app = App.get()
    val subs by app.subs.subs.collectAsState()
    val rowInfo by app.homeRows.rows.collectAsState()
    val downloads by app.downloads.records.collectAsState()
    val gridView by app.settings.gridView.collectAsState()
    val gridShowTitles by app.settings.gridShowTitles.collectAsState()
    val refreshing = remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var showAdd by remember { mutableStateOf(false) }
    var showViewMenu by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }

    // The subscriptions page shows the normal flow only: archived podcasts
    // live in the archive list (three-dot menu).
    val live = subs.filter { !it.deleted && !it.archived }

    // Startup profiling: one log line on the first composition pass with
    // row data present, so cold-start traces can compare "first frame"
    // against "rows actually on screen" (read alongside App.onCreate's
    // stage timings, tag StartupTrace).
    val loggedPopulated = remember { mutableStateOf(false) }
    if (!loggedPopulated.value && live.isNotEmpty()) {
        loggedPopulated.value = true
        android.util.Log.d(
            "StartupTrace",
            "home composed rows=${live.size} +${
                android.os.SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis()
            }ms"
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Podcasts") },
                actions = {
                    // Inbox icon; taps open the New screen.
                    IconButton(onClick = onOpenNew) {
                        Icon(Icons.Filled.Inbox, contentDescription = "New episodes")
                    }
                    // AntennaPod's view options live in a top-bar menu.
                    IconButton(onClick = { showViewMenu = true }) {
                        Icon(
                            if (gridView) Icons.Filled.Apps else Icons.Filled.ViewList,
                            contentDescription = "Change view"
                        )
                    }
                    DropdownMenu(
                        expanded = showViewMenu,
                        onDismissRequest = { showViewMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("List view") },
                            trailingIcon = {
                                if (!gridView) Icon(Icons.Filled.Check, contentDescription = null)
                            },
                            onClick = {
                                app.settings.setGridView(false)
                                showViewMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Grid view") },
                            trailingIcon = {
                                if (gridView) Icon(Icons.Filled.Check, contentDescription = null)
                            },
                            onClick = {
                                app.settings.setGridView(true)
                                showViewMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Show titles") },
                            enabled = gridView,
                            trailingIcon = {
                                if (gridView && gridShowTitles) {
                                    Icon(Icons.Filled.Check, contentDescription = null)
                                }
                            },
                            onClick = {
                                app.settings.setGridShowTitles(!gridShowTitles)
                            }
                        )
                    }
                    // The overflow menu owns the subscription-level actions
                    // (moved out of the top bar): adding a feed, app settings,
                    // and the archive list. AddFeedDialog's title is also
                    // "Add podcast".
                    Box {
                        IconButton(onClick = { showOverflowMenu = true }) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "More options")
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Add podcast") },
                                onClick = {
                                    showOverflowMenu = false
                                    showAdd = true
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Settings") },
                                onClick = {
                                    showOverflowMenu = false
                                    onOpenSettings()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Archived podcasts") },
                                trailingIcon = {
                                    Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null)
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    onOpenArchive()
                                }
                            )
                        }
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
            if (live.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "No subscriptions yet",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        "Open the ⋮ menu to add an RSS feed or video channel",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else if (gridView) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    items(live, key = { it.slug }) { sub ->
                        val info = rowInfo[sub.slug]
                        GridCell(
                            sub = sub,
                            coverUrl = info?.coverUrl,
                            unplayed = info?.unplayed ?: 0,
                            showTitle = gridShowTitles,
                            onClick = { onOpenPodcast(sub.slug) }
                        )
                    }
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(live, key = { it.slug }) { sub ->
                        val info = rowInfo[sub.slug]
                        SubscriptionRow(
                            sub = sub,
                            coverUrl = info?.coverUrl,
                            episodeCount = info?.episodeCount,
                            unplayed = info?.unplayed ?: 0,
                            hasActiveDownload = downloads.values.any {
                                it.slug == sub.slug && (it.state == com.connor.podcasts.data.DownloadState.QUEUED
                                    || it.state == com.connor.podcasts.data.DownloadState.RUNNING)
                            }
                        ) { onOpenPodcast(sub.slug) }
                    }
                }
            }
        }
    }

    if (showAdd) {
        AddFeedDialog(
            onDismiss = { showAdd = false },
            onAdded = {
                showAdd = false
                onOpenPodcast(it)
            }
        )
    }
}

/** AntennaPod grid tile: square cover art with an unplayed-count badge and
 *  an optional title underneath. Cover URL + counts come from HomeRowModel
 *  (derived off main); a row renders the lettered placeholder until its
 *  info lands, then fills in. */
@Composable
private fun GridCell(
    sub: Subscription,
    coverUrl: String?,
    unplayed: Int,
    showTitle: Boolean,
    onClick: () -> Unit
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Box {
            PodcastArtwork(
                coverUrl = coverUrl,
                title = sub.title,
                contentDescription = sub.title,
                cornerRadius = 10.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
            )
            if (unplayed > 0) {
                Surface(
                    shape = androidx.compose.foundation.shape.CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                ) {
                    Text(
                        unplayed.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
        if (showTitle) {
            Text(
                sub.title,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}

@Composable
private fun SubscriptionRow(
    sub: Subscription,
    coverUrl: String?,
    episodeCount: Int?,
    unplayed: Int,
    hasActiveDownload: Boolean,
    onClick: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        PodcastArtwork(
            coverUrl = coverUrl,
            title = sub.title,
            contentDescription = null,
            cornerRadius = 8.dp,
            modifier = Modifier.size(56.dp)
        )
        Column(
            Modifier
                .weight(1f)
                .padding(horizontal = 14.dp)
        ) {
            Text(
                sub.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (episodeCount == null) {
                // Counts derive off-main (HomeRowModel); hold the line open
                // until they land so rows don't jump when they do.
                Text(" ", style = MaterialTheme.typography.bodySmall)
            } else {
                val summary = buildString {
                    append(episodeCount).append(" episodes")
                    if (unplayed > 0) append(" · $unplayed unplayed")
                    if (sub.source == "yt") append(" · video channel")
                }
                Text(
                    summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (hasActiveDownload) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        }
    }
}

@Composable
fun AddFeedDialog(
    onDismiss: () -> Unit,
    onAdded: (String) -> Unit
) {
    val app = App.get()
    var url by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add podcast") },
        text = {
            Column {
                Text("Paste an RSS feed URL, a video channel URL, or an Apple Podcasts link.")
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it; error = null },
                    label = { Text("URL") },
                    singleLine = true,
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth()
                )
                if (error != null) {
                    Text(error!!, color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && url.isNotBlank(),
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        val trimmed = url.trim()
                        val isYt = "example.com" in trimmed || "example.com" in trimmed
                        val isApple = "podcasts.apple.com" in trimmed
                        val feedUrl: String? = when {
                            isYt -> app.fetcher.addChannelFeed(trimmed).getOrNull()
                            isApple -> app.fetcher.resolveApplePodcast(trimmed).getOrNull()
                            else -> trimmed
                        }
                        if (feedUrl == null) {
                            error = when {
                                isYt -> "Couldn't register that video channel"
                                isApple -> "Couldn't resolve that Apple Podcasts link"
                                else -> "Couldn't fetch that feed"
                            }
                            busy = false
                            return@launch
                        }
                        val snapshot = app.fetcher.fetch(feedUrl)
                        if (snapshot == null && !isYt) {
                            val why = app.fetcher.lastFailure?.let { " ($it)" } ?: ""
                            error = "Couldn't fetch that feed$why"
                            busy = false
                            return@launch
                        }
                        val title = snapshot?.title ?: trimmed.substringAfter("//").take(40)
                        val sub = app.addSubscription(
                            feedUrl = feedUrl,
                            title = title,
                            source = if (isYt) "yt" else "rss"
                        )
                        busy = false
                        onAdded(sub.slug)
                    }
                }
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                }
                Text("Subscribe")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
