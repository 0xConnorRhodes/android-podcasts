package com.connor.podcasts.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.connor.podcasts.App
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.data.parseDateMs

/** Alphabetical by title (mock-up: "N PODCASTS · A–Z"), locale order so
 *  the list matches the subscriptions screen's title sorting. */
internal fun sortedArchived(subs: List<Subscription>): List<Subscription> =
    subs.filter { !it.deleted && it.archived }.sortedBy { it.title.lowercase() }

/**
 * The archive list: every parked podcast, A–Z. Reached from the
 * subscriptions page's three-dot menu. Opening a row shows the podcast
 * page exactly as it was (episodes play normally, Archived pill on);
 * unarchiving happens from that page's menu, not here.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArchiveScreen(
    onBack: () -> Unit,
    onOpenPodcast: (String) -> Unit,
    onOpenPlayer: () -> Unit,
    onOpenQueue: () -> Unit
) {
    val app = App.get()
    val subs by app.subs.subs.collectAsState()
    val feedsVersion by app.feeds.version.collectAsState()
    val archived = remember(subs) { sortedArchived(subs) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Archived podcasts") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        },
        bottomBar = { NowPlayingBar(onOpenPlayer, onOpenQueue) }
    ) { padding ->
        if (archived.isEmpty()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("No archived podcasts", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Archive one from its podcast page menu",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            Column(Modifier.fillMaxSize().padding(padding)) {
                Text(
                    "${archived.size} PODCAST${if (archived.size == 1) "" else "S"} · A–Z",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, top = 4.dp, bottom = 6.dp)
                )
                LazyColumn(Modifier.weight(1f)) {
                    items(archived, key = { it.slug }) { sub ->
                        // Cache-first (PodcastScreen pattern): compose from the
                        // memory peek only, load in the background on a miss,
                        // fill in when the FeedCache version bumps. Never a
                        // synchronous feed-file read inside composition.
                        var snapshot by remember(sub.slug) { mutableStateOf(app.feeds.peek(sub.slug)) }
                        LaunchedEffect(sub.slug, feedsVersion) {
                            if (snapshot == null) snapshot = app.feeds.peek(sub.slug)
                        }
                        LaunchedEffect(sub.slug) { app.feeds.loadAsync(sub.slug) }
                        ArchivedRow(
                            sub = sub,
                            snapshot = snapshot
                        ) { onOpenPodcast(sub.slug) }
                    }
                }
                // Static explainer card, per the mock-up footer.
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Text(
                        "Archived podcasts don't update automatically and " +
                            "don't appear in New. Open one to play its " +
                            "episodes or unarchive it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ArchivedRow(
    sub: Subscription,
    snapshot: com.connor.podcasts.data.FeedSnapshot?,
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
            coverUrl = snapshot?.coverUrl,
            title = sub.title,
            contentDescription = null,
            cornerRadius = 8.dp,
            modifier = Modifier.size(52.dp)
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
            val last = snapshot?.episodes
                ?.maxOfOrNull { parseDateMs(it.pubDate) ?: 0L }
                ?.takeIf { it > 0 }
                ?.let { formatDateMs(it) }
            Text(
                if (last != null) "Archived · Last episode $last" else "Archived",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
