package com.connor.podcasts2.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.connor.podcasts2.App
import com.connor.podcasts2.data.DownloadState
import com.connor.podcasts2.data.Episode
import com.connor.podcasts2.data.Subscription
import com.connor.podcasts2.data.effectiveGainDb
import com.connor.podcasts2.data.nowIso
import com.connor.podcasts2.data.parseDateMs
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PodcastScreen(
    slug: String,
    onBack: () -> Unit,
    onOpenPlayer: () -> Unit
) {
    val app = App.get()
    val subs by app.subs.subs.collectAsState()
    val sub = subs.firstOrNull { it.slug == slug && !it.deleted }
    val states by app.episodes.states.collectAsState()
    val downloads by app.downloads.records.collectAsState()
    val defaultGain by app.settings.defaultGainDb.collectAsState()
    var snapshot by remember(slug) { mutableStateOf(app.feeds.get(slug)) }
    var refreshing by remember { mutableStateOf(false) }
    var showUnsubscribe by remember { mutableStateOf(false) }
    var showGain by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(slug) {
        if (sub != null && snapshot == null) {
            refreshing = true
            snapshot = app.refreshSubscription(sub)
            refreshing = false
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = { NowPlayingBar(onOpenPlayer) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(sub?.title ?: slug,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleLarge)
                        if (refreshing) Text("Refreshing…",
                            style = MaterialTheme.typography.labelSmall)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { showGain = !showGain }) {
                        Text("dB", style = MaterialTheme.typography.labelLarge)
                    }
                    IconButton(onClick = { showUnsubscribe = true }) {
                        Icon(Icons.Filled.Delete, contentDescription = "Unsubscribe")
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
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
                        if (sub.source == "yt") {
                            Text("video channel",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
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
            val episodes = snapshot?.episodes.orEmpty()
            if (episodes.isEmpty() && !refreshing) {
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
                            snapshot = app.feeds.get(slug)
                            refreshing = false
                        }
                    }) { Text("Refresh") }
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(episodes, key = { it.guid }) { ep ->
                        EpisodeRow(
                            sub = sub,
                            episode = ep,
                            state = states["$slug\t${ep.guid}"],
                            record = downloads["$slug\t${ep.guid}"],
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
                            }
                        )
                    }
                }
            }
        }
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

@Composable
private fun EpisodeRow(
    sub: Subscription?,
    episode: Episode,
    state: com.connor.podcasts2.data.EpisodeState?,
    record: com.connor.podcasts2.data.DownloadRecord?,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onPlay)
            .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 8.dp)
    ) {
        Row {
            // AntennaPod marks unplayed episodes with a leading dot.
            Box(Modifier.width(12.dp)) {
                if (state == null || !state.finished) {
                    Box(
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
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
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
            IconButton(onClick = onPlay) {
                Icon(Icons.Filled.PlayArrow, contentDescription = "Play")
            }
        }
    }
}
