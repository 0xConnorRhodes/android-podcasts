package com.connor.podcasts.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.connor.podcasts.App
import com.connor.podcasts.data.DownloadState
import com.connor.podcasts.data.Episode
import com.connor.podcasts.data.QueueItem
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.data.applyEpisodeSort
import com.connor.podcasts.data.effectiveGainDb
import com.connor.podcasts.data.matchesContentFilter
import com.connor.podcasts.data.nowIso
import com.connor.podcasts.data.parseDateMs
import com.connor.podcasts.player.NowPlaying
import com.connor.podcasts.ui.theme.starOrange
import kotlinx.coroutines.launch

/** True when [nowPlaying] is the episode ([slug], [guid]): the loaded
 *  episode, playing or paused, that the mini player shows. The podcast
 *  episode list highlights exactly this row (accent title + NOW PLAYING
 *  label, mockup option B Connor approved 2026-11-22). */
internal fun isNowPlayingEpisode(nowPlaying: NowPlaying?, slug: String, guid: String): Boolean =
    nowPlaying != null && nowPlaying.slug == slug && nowPlaying.guid == guid

/** Episode list view filter (filter icon in the podcast top bar). */
private enum class EpisodeFilter(val mode: String, val label: String) {
    ALL("all", "All episodes"),
    UNPLAYED("unplayed", "Unplayed"),
    PLAYED("played", "Played"),
    DOWNLOADED("downloaded", "Downloaded")
}

/** Episode list sort order, same menu as the filters. Null (never chosen
 *  for this podcast) keeps the feed's own document order. */
private enum class EpisodeSort(val mode: String, val label: String) {
    NEWEST("newest", "Newest first"),
    OLDEST("oldest", "Oldest first")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PodcastScreen(
    slug: String,
    onBack: () -> Unit,
    onOpenPlayer: () -> Unit,
    onOpenQueue: () -> Unit
) {
    val app = App.get()
    val subs by app.subs.subs.collectAsState()
    val sub = subs.firstOrNull { it.slug == slug && !it.deleted }
    val states by app.episodes.states.collectAsState()
    val nowPlaying by app.player.nowPlaying.collectAsState()
    val downloads by app.downloads.records.collectAsState()
    val defaultGain by app.settings.defaultGainDb.collectAsState()
    // Cache-first: compose from the memory cache only — a cold cache used
    // to read + org.json-parse the feed file HERE, on the main thread,
    // between the row tap and a usable page (the v210 responsiveness
    // regression). On a miss, load in the background and fill in when the
    // FeedCache version bumps (covers pull-to-refresh, which put()s and
    // bumps too).
    var snapshot by remember(slug) { mutableStateOf(app.feeds.peek(slug)) }
    val feedsVersion by app.feeds.version.collectAsState()
    LaunchedEffect(slug, feedsVersion) {
        if (snapshot == null) snapshot = app.feeds.peek(slug)
    }
    LaunchedEffect(slug) { app.feeds.loadAsync(slug) }
    // Startup profiling: when this page first composes and when its episode
    // data is actually on screen (snapshot parse landed), so cold-start
    // traces can separate "navigation happened" from "content rendered"
    // (read alongside the tap timestamp in the interaction bench).
    var loggedPodcastCompose by remember(slug) { mutableStateOf(false) }
    var loggedPodcastData by remember(slug) { mutableStateOf(false) }
    if (!loggedPodcastCompose) {
        loggedPodcastCompose = true
        android.util.Log.d(
            "StartupTrace",
            "podcast composed slug=$slug rows=${snapshot?.episodes?.size ?: 0} +${
                android.os.SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis()
            }ms"
        )
    }
    if (!loggedPodcastData && snapshot != null) {
        loggedPodcastData = true
        android.util.Log.d(
            "StartupTrace",
            "podcast data slug=$slug rows=${snapshot?.episodes?.size ?: 0} +${
                android.os.SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis()
            }ms"
        )
    }
    var refreshing by remember { mutableStateOf(false) }
    var showUnsubscribe by remember { mutableStateOf(false) }
    var showArchiveConfirm by remember(slug) { mutableStateOf(false) }
    var showUnarchiveConfirm by remember(slug) { mutableStateOf(false) }
    var showGain by remember { mutableStateOf(false) }
    var showFilterMenu by remember { mutableStateOf(false) }
    var showContentFilter by remember(slug) { mutableStateOf(false) }
    var showSkipSettings by remember(slug) { mutableStateOf(false) }
    var selection by remember(slug) { mutableStateOf<Set<String>>(emptySet()) }
    var filter by remember(slug) { mutableStateOf(app.settings.episodeFilter(slug)) }
    var sort by remember(slug) { mutableStateOf(app.settings.episodeSort(slug)) }
    var starredOnly by remember(slug) { mutableStateOf(false) }
    var newExcluded by remember(slug) { mutableStateOf(app.settings.isNewExcluded(slug)) }
    var showEpisode by remember(slug) { mutableStateOf<Episode?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    fun setOneFinished(s: Subscription, ep: Episode, finished: Boolean) {
        scope.launch {
            val st = app.episodes.update(s.slug, ep.guid) {
                it.copy(finished = finished, positionMs = if (finished) it.positionMs else 0)
            }
            runCatching { app.sync.pushEp(st) }
            snackbar.showSnackbar(if (finished) "Marked played" else "Marked unplayed")
        }
    }

    /** Star/unstar from the row's long-press menu. Same write-and-push
     *  shape as [setOneFinished]: the store update is the truth, the ep
     *  doc push is the best-effort mirror. */
    fun toggleStarred(s: Subscription, ep: Episode) {
        scope.launch {
            val st = app.episodes.update(s.slug, ep.guid) { it.copy(starred = !it.starred) }
            runCatching { app.sync.pushEp(st) }
        }
    }

    /** Queue one episode (head or tail) with an Undo snackbar. */
    fun queueEpisode(ep: Episode, next: Boolean) {
        val item = QueueItem(slug, ep.guid)
        if (next) app.queue.addNext(item) else app.queue.addLast(item)
        scope.launch {
            val r = snackbar.showSnackbar(
                "1 episode added to Up Next",
                actionLabel = "Undo"
            )
            if (r == SnackbarResult.ActionPerformed) app.queue.remove(item.slug, item.guid)
        }
    }

    // Bulk mark played/unplayed: one local batch write (instant — the old
    // code did a full-store JSON rewrite + a sequential CouchDB round trip
    // PER EPISODE, so 2500 selections took an hour), then one bulk push on
    // a background scope so the UI never waits on the network. Leftover
    // unpushed states are retried by flushOutdated on the next app open.
    fun setSelectionFinished(finished: Boolean) {
        val s = sub ?: return
        val targets = snapshot?.episodes.orEmpty().filter { it.guid in selection }
        if (targets.isEmpty()) return
        val updated = app.episodes.updateAll(targets.map { s.slug to it.guid }) {
            it.copy(finished = finished, positionMs = if (finished) it.positionMs else 0)
        }
        scope.launch {
            snackbar.showSnackbar("Marked ${updated.size} ${if (finished) "played" else "unplayed"}")
        }
        app.applicationScope.launch {
            runCatching { app.sync.pushEpsBulk(updated) }
        }
    }

    LaunchedEffect(slug) {
        if (sub != null && snapshot == null) {
            refreshing = true
            snapshot = app.refreshSubscription(sub)
            refreshing = false
        }
    }

    // View filter: which episodes the list shows. Applies to select-all too,
    // so "select all" means everything currently visible. The subscription's
    // content filter (filterText/mode/field) applies first, shrinking the
    // universe the view filter sees.
    val allEpisodes = snapshot?.episodes.orEmpty().filter { it.matchesContentFilter(sub) }
    // pubDate epoch per guid, parsed once per snapshot, not per sort call:
    // parseDateMs throws its way through two parsers per call (see the
    // new-inbox-sort learning) and the episode list rebuilds on every
    // recomposition while playing.
    val pubTs = remember(snapshot) {
        HashMap<String, Long?>().apply {
            snapshot?.episodes?.forEach { put(it.guid, parseDateMs(it.pubDate)) }
        }
    }
    val episodes = applyEpisodeSort(
        allEpisodes
            .filter {
                when (filter) {
                    EpisodeFilter.UNPLAYED.mode -> states["$slug\t${it.guid}"]?.finished != true
                    EpisodeFilter.PLAYED.mode -> states["$slug\t${it.guid}"]?.finished == true
                    EpisodeFilter.DOWNLOADED.mode -> downloads["$slug\t${it.guid}"]?.state == DownloadState.DONE
                    else -> true
                }
            }
            // The Starred chip (mockup frame 4): a boolean overlay on the
            // view filter, on when starredOnly, off (everything) when not.
            .filter { !starredOnly || states["$slug\t${it.guid}"]?.starred == true },
        sort
    ) { pubTs[it] }
    val allGuids = episodes.map { it.guid }.toSet()
    BackHandler(enabled = selection.isNotEmpty()) { selection = emptySet() }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (selection.isEmpty()) {
                NowPlayingBar(onOpenPlayer, onOpenQueue)
            } else {
                SelectionSheet(
                    count = selection.size,
                    canDeleteDownloads = selection.any {
                        downloads["$slug\t$it"]?.state == DownloadState.DONE
                    },
                    onMarkPlayed = { setSelectionFinished(true) },
                    onMarkUnplayed = { setSelectionFinished(false) },
                    onDownload = {
                        val s = sub ?: return@SelectionSheet
                        val targets = snapshot?.episodes.orEmpty().filter { it.guid in selection }
                        targets.forEach { app.downloadManager.enqueue(s, it) }
                        if (targets.isNotEmpty()) scope.launch {
                            snackbar.showSnackbar("Downloading ${targets.size} episodes")
                        }
                    },
                    onDeleteDownloads = {
                        val s = sub ?: return@SelectionSheet
                        val targets = snapshot?.episodes.orEmpty().filter { it.guid in selection }
                        targets.forEach { app.downloadManager.delete(s, it) }
                        if (targets.isNotEmpty()) scope.launch {
                            snackbar.showSnackbar("Deleted ${targets.size} downloads")
                        }
                    },
                    onSelectAll = { selection = allGuids },
                    onInvert = { selection = allGuids - selection }
                )
            }
        },
        topBar = {
            TopAppBar(
                title = {
                    if (selection.isNotEmpty()) {
                        Text("Select episodes",
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleLarge)
                    } else {
                        Column {
                            Text(sub?.title ?: slug,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleLarge)
                            if (refreshing) Text("Refreshing…",
                                style = MaterialTheme.typography.labelSmall)
                        }
                    }
                },
                navigationIcon = {
                    if (selection.isNotEmpty()) {
                        IconButton(onClick = { selection = emptySet() }) {
                            Icon(Icons.Filled.Close, contentDescription = "Clear selection")
                        }
                    } else {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
                actions = {
                    if (selection.isNotEmpty()) {
                        IconButton(onClick = { selection = allGuids }) {
                            Icon(Icons.Filled.DoneAll, contentDescription = "Select all")
                        }
                    } else {
                        Box {
                            IconButton(onClick = { showFilterMenu = true }) {
                                Icon(
                                    Icons.Filled.MoreVert,
                                    contentDescription = "Podcast options"
                                )
                            }
                            DropdownMenu(
                                expanded = showFilterMenu,
                                onDismissRequest = { showFilterMenu = false }
                            ) {
                                for (f in EpisodeFilter.entries) {
                                    DropdownMenuItem(
                                        text = { Text(f.label) },
                                        trailingIcon = {
                                            if (filter == f.mode) {
                                                Icon(Icons.Filled.Check, contentDescription = null)
                                            }
                                        },
                                        onClick = {
                                            filter = f.mode
                                            app.settings.setEpisodeFilter(slug, f.mode)
                                            showFilterMenu = false
                                        }
                                    )
                                }
                                HorizontalDivider()
                                Text(
                                    "Sort order",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 18.dp, top = 8.dp, bottom = 2.dp)
                                )
                                for (s in EpisodeSort.entries) {
                                    DropdownMenuItem(
                                        text = { Text(s.label) },
                                        trailingIcon = {
                                            if (sort == s.mode) {
                                                Icon(Icons.Filled.Check, contentDescription = null)
                                            }
                                        },
                                        onClick = {
                                            sort = s.mode
                                            app.settings.setEpisodeSort(slug, s.mode)
                                            showFilterMenu = false
                                        }
                                    )
                                }
                                HorizontalDivider()
                                // Exclude this podcast from the New inbox.
                                // Same sectioned-menu pattern as "Sort
                                // order"; check = shown in New, eye-off =
                                // hidden (still subscribed everywhere else).
                                // Archived podcasts are out of New wholesale,
                                // so the toggle only shows while live.
                                if (sub?.archived != true) {
                                    Text(
                                        "New episodes",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(start = 18.dp, top = 8.dp, bottom = 2.dp)
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Show in New") },
                                        trailingIcon = {
                                            if (!newExcluded) {
                                                Icon(Icons.Filled.Check, contentDescription = null)
                                            } else {
                                                Icon(
                                                    Icons.Filled.VisibilityOff,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        },
                                        onClick = {
                                            newExcluded = !newExcluded
                                            app.settings.setNewExcluded(slug, newExcluded)
                                            showFilterMenu = false
                                            scope.launch {
                                                snackbar.showSnackbar(
                                                    if (newExcluded) "Hidden from New episodes"
                                                    else "Back in New episodes"
                                                )
                                            }
                                        }
                                    )
                                    HorizontalDivider()
                                }
                                DropdownMenuItem(
                                    text = { Text("Content filter…") },
                                    onClick = {
                                        showFilterMenu = false
                                        showContentFilter = true
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Skip intro and outro…") },
                                    onClick = {
                                        showFilterMenu = false
                                        showSkipSettings = true
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Preamp…") },
                                    onClick = {
                                        showFilterMenu = false
                                        showGain = !showGain
                                    }
                                )
                                HorizontalDivider()
                                // Archive lives ONLY here (the podcast page
                                // menu): parks the podcast out of updates,
                                // subscriptions and New. From an archived
                                // podcast the same slot offers Unarchive, and
                                // Unsubscribe moves into the menu. Menu text
                                // stays the standard color (v207: the accent
                                // tint read as broken next to the other items;
                                // only the dialogs' confirm buttons keep the
                                // accent, as in the approved mock-ups).
                                if (sub?.archived == true) {
                                    DropdownMenuItem(
                                        text = { Text("Unarchive") },
                                        onClick = {
                                            showFilterMenu = false
                                            showUnarchiveConfirm = true
                                        }
                                    )
                                } else {
                                    DropdownMenuItem(
                                        text = { Text("Archive") },
                                        onClick = {
                                            showFilterMenu = false
                                            showArchiveConfirm = true
                                        }
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("Unsubscribe") },
                                    onClick = {
                                        showFilterMenu = false
                                        showUnsubscribe = true
                                    }
                                )
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        // Pull-to-refresh on this podcast only: fetch its feed, swap the
        // snapshot in place. Same M3 indicator as the home screen; the
        // episode list's nested scroll defers the drag to the indicator
        // only at the top of the list.
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                val s = sub ?: return@PullToRefreshBox
                scope.launch {
                    refreshing = true
                    snapshot = app.refreshSubscription(s)
                    refreshing = false
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Column(Modifier.fillMaxSize()) {
                // AntennaPod-style header: cover art beside the feed name.
                if (sub != null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        PodcastArtwork(
                            coverUrl = snapshot?.coverUrl,
                            title = sub.title,
                            contentDescription = null,
                            cornerRadius = 10.dp,
                            modifier = Modifier.size(84.dp)
                        )
                        Column(Modifier.padding(horizontal = 14.dp)) {
                            Text(sub.title,
                                style = MaterialTheme.typography.titleLarge,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                            if (sub.source == "channel") {
                                Text("Video channel",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            // Outlined Archived pill while the podcast is
                            // parked (mock-up screen 5: same pill family as
                            // the Hidden from New marker, one row under the
                            // title). Gone the moment it unarchives.
                            if (sub.archived) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = Color.Transparent,
                                    border = BorderStroke(
                                        1.dp,
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                                    ),
                                    modifier = Modifier.padding(top = 6.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    ) {
                                        Icon(
                                            Icons.Filled.Archive,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(12.dp)
                                        )
                                        Text(
                                            "Archived",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(start = 4.dp)
                                        )
                                    }
                                }
                            }
                            // Visible state marker while this podcast is
                            // hidden from the New inbox.
                            if (newExcluded) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Filled.VisibilityOff,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Text(
                                        "Hidden from New",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(start = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                }
                if (sub != null && showGain) {
                    GainPanel(
                        sub = sub,
                        defaultGainDb = defaultGain,
                        onGain = { gain ->
                            app.updateSubscription(sub.copy(gainDb = gain, updatedAt = nowIso()))
                        }
                    )
                }
                if (sub != null && sub.autoDownload) {
                    Text(
                        "Auto-download on",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp)
                    )
                }
                if (sub != null && (sub.skipFirstSec > 0 || sub.skipLastSec > 0)) {
                    val parts = listOfNotNull(
                        if (sub.skipFirstSec > 0) "first ${sub.skipFirstSec}s" else null,
                        if (sub.skipLastSec > 0) "last ${sub.skipLastSec}s" else null
                    )
                    Text(
                        "Skips ${parts.joinToString(" and ")} of each episode",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp)
                    )
                }
                if (allEpisodes.isNotEmpty()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        val starredCount = allEpisodes.count { states["$slug\t${it.guid}"]?.starred == true }
                        PodcastStarredChip(starredCount, starredOnly) { starredOnly = !starredOnly }
                    }
                }
                if (allEpisodes.isEmpty() && !refreshing) {
                    Column(
                        Modifier.fillMaxSize().padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("No episodes yet",
                            style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = {
                            scope.launch {
                                refreshing = true
                                app.refreshAll()
                                snapshot = app.feeds.peek(slug)
                                refreshing = false
                            }
                        }) { Text("Refresh") }
                    }
                } else if (episodes.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            if (starredOnly) "No starred episodes" else "No ${filter.lowercase()} episodes",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                } else {
                    LazyColumn(Modifier.fillMaxSize()) {
                        items(episodes, key = { it.guid }) { ep ->
                            EpisodeRow(
                                sub = sub,
                                episode = ep,
                                isCurrent = isNowPlayingEpisode(nowPlaying, slug, ep.guid),
                                state = states["$slug\t${ep.guid}"],
                                record = downloads["$slug\t${ep.guid}"],
                                selecting = selection.isNotEmpty(),
                                selected = ep.guid in selection,
                                onToggleSelect = {
                                    selection = if (ep.guid in selection) selection - ep.guid else selection + ep.guid
                                },
                                onSelect = {
                                    selection = setOf(ep.guid)
                                },
                                // Row tap opens the notes/chapters sheet; the
                                // play icon on the title line is what plays.
                                onOpen = { showEpisode = ep },
                                onPlay = {
                                    if (app.downloadManager.fileFor(sub!!, ep) == null) {
                                        app.downloadManager.enqueue(sub, ep)
                                    }
                                    app.player.play(sub!!, ep)
                                    onOpenPlayer()
                                },
                                onDownload = {
                                    if (sub != null) app.downloadManager.enqueue(sub, ep)
                                },
                                onDelete = {
                                    if (sub != null) app.downloadManager.delete(sub, ep)
                                },
                                onQueueNext = { queueEpisode(ep, next = true) },
                                onQueueLast = { queueEpisode(ep, next = false) },
                                onTogglePlayed = {
                                    sub?.let { s ->
                                        setOneFinished(
                                            s, ep,
                                            states["$slug\t${ep.guid}"]?.finished != true
                                        )
                                    }
                                },
                                onToggleStar = { sub?.let { s -> toggleStarred(s, ep) } }
                            )
                        }
                    }
                }
            }
        }
    }

    val sheetEpisode = showEpisode
    if (sheetEpisode != null && sub != null) {
        EpisodeSheet(
            sub = sub,
            snapshot = snapshot,
            episode = sheetEpisode,
            onDismiss = { showEpisode = null },
            onPlay = { startMs ->
                val s = sub
                val ep = sheetEpisode
                showEpisode = null
                if (app.downloadManager.fileFor(s, ep) == null) {
                    app.downloadManager.enqueue(s, ep)
                }
                app.player.play(s, ep, startMs)
                onOpenPlayer()
            },
            onQueue = {
                queueEpisode(sheetEpisode, next = false)
                showEpisode = null
            },
            onTogglePlayed = {
                setOneFinished(
                    sub, sheetEpisode,
                    states["$slug\t${sheetEpisode.guid}"]?.finished != true
                )
            }
        )
    }

    if (showContentFilter && sub != null) {
        ContentFilterDialog(
            sub = sub,
            onSave = { next ->
                app.updateSubscription(next)
                showContentFilter = false
            },
            onDismiss = { showContentFilter = false }
        )
    }

    if (showSkipSettings && sub != null) {
        SkipSettingsDialog(
            sub = sub,
            onSave = { next ->
                app.updateSubscription(next)
                showSkipSettings = false
            },
            onDismiss = { showSkipSettings = false }
        )
    }

    if (showUnsubscribe && sub != null) {
        AlertDialog(
            onDismissRequest = { showUnsubscribe = false },
            title = { Text("Unsubscribe?") },
            text = { Text("Removes ${sub.title} from all synced devices. Downloaded files are deleted here only.") },
            confirmButton = {
                TextButton(onClick = {
                    app.downloadManager.removeFolder(sub.slug)
                    app.unsubscribe(sub.slug)
                    showUnsubscribe = false
                    onBack()
                }) { Text("Unsubscribe") }
            },
            dismissButton = {
                TextButton(onClick = { showUnsubscribe = false }) { Text("Cancel") }
            }
        )
    }

    // Archive parks the podcast: everything stays intact, it just leaves
    // the normal flow. Confirming returns to the subscriptions list.
    if (showArchiveConfirm && sub != null) {
        AlertDialog(
            onDismissRequest = { showArchiveConfirm = false },
            title = { Text("Archive ${sub.title}?") },
            text = {
                Column {
                    Text("${sub.title} will stop updating and move to Archived podcasts. It won't appear in New or Subscriptions.")
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Episodes, played state, positions, and downloads are kept.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    app.archiveSubscription(sub)
                    showArchiveConfirm = false
                    onBack()
                }) { Text("Archive", color = MaterialTheme.colorScheme.primary) }
            },
            dismissButton = {
                TextButton(onClick = { showArchiveConfirm = false }) { Text("Cancel") }
            }
        )
    }

    // Unarchive brings it back exactly as it was, ON this page (no
    // navigation): the pill clears and episodes keep playing normally.
    // No refresh fires here by design — the next pull-to-refresh or
    // update cycle fetches new episodes, and anything published while
    // archived was recorded against New.
    if (showUnarchiveConfirm && sub != null) {
        AlertDialog(
            onDismissRequest = { showUnarchiveConfirm = false },
            title = { Text("Unarchive ${sub.title}?") },
            text = {
                Column {
                    Text("${sub.title} will return to your subscriptions, exactly as it was — episodes, played state, and downloads intact.")
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "It won't refresh yet. Pull to refresh on its page to fetch new episodes, and episodes from while it was archived won't appear in New.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    app.unarchiveSubscription(sub)
                    showUnarchiveConfirm = false
                }) { Text("Unarchive", color = MaterialTheme.colorScheme.primary) }
            },
            dismissButton = {
                TextButton(onClick = { showUnarchiveConfirm = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
fun GainPanel(
    sub: Subscription,
    defaultGainDb: Float,
    onGain: (Float?) -> Unit
) {
    val effective = effectiveGainDb(sub, defaultGainDb)
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (sub.gainDb != null)
                    "Preamp: ${"%.0f".format(sub.gainDb)} dB"
                else "Preamp: ${"%.0f".format(effective)} dB (default)",
                style = MaterialTheme.typography.labelLarge
            )
            Spacer(Modifier.weight(1f))
            if (sub.gainDb != null) {
                TextButton(onClick = { onGain(null) }) { Text("Use default") }
            }
        }
        var value by remember(sub.slug, sub.gainDb) {
            mutableStateOf(if (sub.gainDb != null) sub.gainDb else defaultGainDb)
        }
        Slider(
            value = value,
            onValueChange = { value = it },
            onValueChangeFinished = { onGain(value) },
            valueRange = -25f..25f
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EpisodeRow(
    sub: Subscription?,
    episode: Episode,
    isCurrent: Boolean = false,
    state: com.connor.podcasts.data.EpisodeState?,
    record: com.connor.podcasts.data.DownloadRecord?,
    selecting: Boolean,
    selected: Boolean,
    onToggleSelect: () -> Unit,
    onSelect: () -> Unit,
    onOpen: () -> Unit,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
    onQueueNext: () -> Unit,
    onQueueLast: () -> Unit,
    onTogglePlayed: () -> Unit,
    onToggleStar: () -> Unit
) {
    val haptics = LocalHapticFeedback.current
    val menuState = rememberLongPressMenuState()
    val starred = state?.starred == true
    Box {
        Column(
            Modifier
                .fillMaxWidth()
                .background(
                    if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
                    else Color.Transparent
                )
                .then(
                    // Long-press opens the star context menu (the approved
                    // starred-episodes design). In selection mode it keeps
                    // its existing toggle-select role, and the menu item
                    // below is how selection mode is entered.
                    if (selecting) {
                        Modifier.combinedClickable(
                            onClick = onToggleSelect,
                            onLongClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                onToggleSelect()
                            }
                        )
                    } else {
                        Modifier.longPressMenu(menuState, onOpen)
                    }
                )
                .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 8.dp)
        ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // In selection mode a check circle replaces AntennaPod's leading
            // unplayed dot.
            Box(Modifier.width(24.dp)) {
                when {
                    selecting -> Box(
                        Modifier
                            .align(Alignment.Center)
                            .size(22.dp)
                            .background(
                                if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                                CircleShape
                            )
                            .border(2.dp, MaterialTheme.colorScheme.primary, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        if (selected) {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                    state == null || !state.finished -> Box(
                        Modifier
                            .align(Alignment.Center)
                            .size(8.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape)
                    )
                }
            }
            Text(
                episode.title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (isCurrent) MaterialTheme.colorScheme.primary
                    else Color.Unspecified,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            // Play lives on the title line's far right; the row body opens
            // the episode sheet instead of playing. A starred episode's
            // filled star sits in the same trailing button column, to its
            // left (approved mockup frame 2); hidden while selecting, like
            // the actions it sits beside.
            if (!selecting) {
                if (starred) {
                    StarredRowStar()
                }
                IconButton(onClick = onPlay) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = "Play")
                }
            }
        }
        // Option B highlight for the loaded episode: accent title (above)
        // plus this compact label over the date line. No fill or border,
        // and no other row carries it, so the label's presence in a
        // uiautomator dump means exactly "this row is current".
        if (isCurrent) {
            Text(
                "NOW PLAYING",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 24.dp, top = 2.dp)
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 12.dp)
        ) {
            val meta = listOfNotNull(
                formatDateMs(parseDateMs(episode.pubDate)),
                formatSec(episode.durationSec)
            ).joinToString(" · ")
            Text(
                meta,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            if (state != null && state.durationMs > 0 && !state.finished) {
                LinearProgressIndicator(
                    progress = { (state.positionMs.toFloat() / state.durationMs).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .width(64.dp)
                        .padding(horizontal = 8.dp)
                )
            }
            when {
                record?.state == DownloadState.DONE ->
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Filled.DownloadDone, contentDescription = "Downloaded (tap to delete)")
                    }
                record?.state == DownloadState.FAILED ->
                    IconButton(onClick = onDownload) {
                        Icon(Icons.Filled.ErrorOutline, contentDescription = "Download failed (tap to retry)",
                            tint = MaterialTheme.colorScheme.error)
                    }
                record?.state == DownloadState.RUNNING || record?.state == DownloadState.QUEUED -> {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    if (record.totalBytes > 0) {
                        Text("${(record.bytes * 100 / record.totalBytes)}%",
                            style = MaterialTheme.typography.labelSmall)
                    }
                }
                else ->
                    IconButton(onClick = onDownload) {
                        Icon(Icons.Filled.Download, contentDescription = "Download")
                    }
            }
            // Row menu: queue placement + the same download/played actions.
            // Hidden while selecting so it doesn't read as a selection
            // action; the selection sheet owns bulk operations.
            if (!selecting) {
                var menuOpen by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "More options")
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Play next") },
                            leadingIcon = {
                                Icon(
                                    Icons.AutoMirrored.Filled.PlaylistPlay,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            },
                            onClick = { menuOpen = false; onQueueNext() }
                        )
                        DropdownMenuItem(
                            text = { Text("Play last") },
                            leadingIcon = {
                                Icon(
                                    Icons.AutoMirrored.Filled.PlaylistAdd,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            },
                            onClick = { menuOpen = false; onQueueLast() }
                        )
                        HorizontalDivider()
                        if (record?.state == DownloadState.DONE) {
                            DropdownMenuItem(
                                text = { Text("Delete download") },
                                leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null) },
                                onClick = { menuOpen = false; onDelete() }
                            )
                        } else {
                            DropdownMenuItem(
                                text = { Text("Download") },
                                leadingIcon = { Icon(Icons.Filled.Download, contentDescription = null) },
                                onClick = { menuOpen = false; onDownload() }
                            )
                        }
                        if (state?.finished == true) {
                            DropdownMenuItem(
                                text = { Text("Mark unplayed") },
                                leadingIcon = {
                                    Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = null)
                                },
                                onClick = { menuOpen = false; onTogglePlayed() }
                            )
                        } else {
                            DropdownMenuItem(
                                text = { Text("Mark played") },
                                leadingIcon = { Icon(Icons.Filled.DoneAll, contentDescription = null) },
                                onClick = { menuOpen = false; onTogglePlayed() }
                            )
                        }
                    }
                }
            }
        }
        }

        EpisodeStarMenu(
            expanded = menuState.expanded,
            pressOffset = menuState.pressOffset,
            starred = starred,
            onDismiss = { menuState.dismiss() },
            onToggleStar = onToggleStar,
            onSelect = onSelect.takeUnless { selecting },
        )
    }
}

/** Mock 2: rounded bottom sheet with a labeled action grid. Non-modal: the
 *  list above stays interactive so rows can be toggled while it is open. */
@Composable
private fun SelectionSheet(
    count: Int,
    canDeleteDownloads: Boolean,
    onMarkPlayed: () -> Unit,
    onMarkUnplayed: () -> Unit,
    onDownload: () -> Unit,
    onDeleteDownloads: () -> Unit,
    onSelectAll: () -> Unit,
    onInvert: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        shadowElevation = 8.dp
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp)
                .padding(top = 10.dp, bottom = 16.dp)
        ) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(
                    Modifier
                        .size(width = 32.dp, height = 4.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape)
                )
            }
            Text(
                "$count selected",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(start = 12.dp, top = 12.dp, bottom = 4.dp)
            )
            Row {
                SelectionTile("Mark played", Icons.Filled.Check, true, onMarkPlayed, Modifier.weight(1f))
                SelectionTile("Mark unplayed", Icons.AutoMirrored.Filled.Undo, true, onMarkUnplayed, Modifier.weight(1f))
                SelectionTile("Download", Icons.Filled.Download, true, onDownload, Modifier.weight(1f))
            }
            Row {
                SelectionTile("Delete downloads", Icons.Filled.Delete, canDeleteDownloads, onDeleteDownloads, Modifier.weight(1f))
                SelectionTile("Invert", Icons.Filled.SwapHoriz, true, onInvert, Modifier.weight(1f))
                SelectionTile("Select all", Icons.Filled.DoneAll, true, onSelectAll, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun SelectionTile(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tint = if (enabled) MaterialTheme.colorScheme.onSurface
        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
    Column(
        modifier
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = if (enabled) MaterialTheme.colorScheme.primary else tint,
            modifier = Modifier.size(24.dp)
        )
        Spacer(Modifier.height(7.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** Per-podcast intro/outro skip, stored on the subscription (syncs via
 *  CouchDB like the content filter): new episodes start skipFirstSec in,
 *  and playback finishes skipLastSec before the true end. 0 = off. */
@Composable
private fun SkipSettingsDialog(
    sub: Subscription,
    onSave: (Subscription) -> Unit,
    onDismiss: () -> Unit
) {
    var first by remember {
        mutableStateOf(if (sub.skipFirstSec > 0) sub.skipFirstSec.toString() else "")
    }
    var last by remember {
        mutableStateOf(if (sub.skipLastSec > 0) sub.skipLastSec.toString() else "")
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Skip intro and outro") },
        text = {
            Column {
                OutlinedTextField(
                    value = first,
                    onValueChange = { first = it.filter(Char::isDigit).take(5) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                    ),
                    label = { Text("Skip first (seconds)") }
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = last,
                    onValueChange = { last = it.filter(Char::isDigit).take(5) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                    ),
                    label = { Text("Skip last (seconds)") }
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Applies when an episode of this podcast starts " +
                        "playing. Blank or 0 turns a skip off.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(
                    sub.copy(
                        skipFirstSec = first.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                        skipLastSec = last.toIntOrNull()?.coerceAtLeast(0) ?: 0
                    )
                )
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

/** Per-podcast episode content filter, stored on the subscription (syncs via
 *  CouchDB like autoDownload/gainDb): hide or show-only episodes whose title
 *  or show notes contain a case-insensitive substring. Blank text = off. */
@Composable
private fun ContentFilterDialog(
    sub: Subscription,
    onSave: (Subscription) -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember { mutableStateOf(sub.filterText) }
    var mode by remember { mutableStateOf(sub.filterMode) }
    var field by remember { mutableStateOf(sub.filterField) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Episode filter") },
        text = {
            Column {
                Text(
                    "Matching",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                FilterPills(
                    labels = listOf("Title", "Show notes", "Either"),
                    values = listOf("title", "notes", "either"),
                    selected = field,
                    onSelect = { field = it }
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("e.g. Sample Host") },
                    label = { Text("Search text (blank = off)") }
                )
                Spacer(Modifier.height(10.dp))
                FilterPills(
                    labels = listOf("Show only matches", "Hide matches"),
                    values = listOf("show", "hide"),
                    selected = mode,
                    onSelect = { mode = it }
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Applies to this podcast's list, the New inbox, and " +
                        "auto-download. Episodes stay cached; blanking the " +
                        "text brings them back.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(
                    sub.copy(
                        filterText = text.trim(),
                        filterMode = mode,
                        filterField = field
                    )
                )
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

/** Segmented pill row (same selection language as EpisodeSheet's tabs). */
@Composable
private fun FilterPills(
    labels: List<String>,
    values: List<String>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        labels.forEachIndexed { i, label ->
            val sel = values[i] == selected
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium,
                color = if (sel) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(
                        if (sel) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                        else Color.Transparent
                    )
                    .clickable { onSelect(values[i]) }
                    .padding(vertical = 8.dp)
            )
        }
    }
}

/** The Starred filter chip (approved mockups frames 3-4): active state in
 *  the star orange, not the blue the podcast menu's filters share — it is
 *  a boolean overlay on the view filter, tapped on and tapped off. When
 *  on, the list shows only starred episodes. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PodcastStarredChip(count: Int, active: Boolean, onToggle: () -> Unit) {
    val orange = starOrange()
    FilterChip(
        selected = active,
        onClick = onToggle,
        leadingIcon = {
            Icon(
                Icons.Filled.Star,
                contentDescription = null,
                tint = if (active) orange else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
        },
        label = { Text("Starred · $count") },
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = orange.copy(alpha = 0.16f),
            selectedLabelColor = orange,
        )
    )
}
