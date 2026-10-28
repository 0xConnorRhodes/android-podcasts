package com.connor.podcasts2.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay30
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.connor.podcasts2.App
import com.connor.podcasts2.data.effectiveGainDb
import com.connor.podcasts2.data.nowIso

private val SPEEDS = listOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(onBack: () -> Unit) {
    val app = App.get()
    val np by app.player.nowPlaying.collectAsState()
    val position by app.player.positionMs.collectAsState()
    val subs by app.subs.subs.collectAsState()
    val defaultGain by app.settings.defaultGainDb.collectAsState()

    val now = np
    val sub = now?.let { n -> subs.firstOrNull { it.slug == n.slug && !it.deleted } }
    val duration = now?.durationMs ?: 0L

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(now?.podcast ?: "Player") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(32.dp))

            Text(
                now?.title ?: "Nothing playing",
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(8.dp))
            Text(
                now?.podcast ?: "",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(40.dp))

            // Seek
            var scrub by remember(now?.guid) { mutableFloatStateOf(Float.MIN_VALUE) }
            val shown = if (scrub > Float.MIN_VALUE) (scrub * duration).toLong() else position
            Slider(
                value = if (duration > 0) shown.toFloat() / duration else 0f,
                onValueChange = { scrub = it },
                onValueChangeFinished = {
                    if (duration > 0 && scrub > Float.MIN_VALUE) {
                        app.player.seekTo((scrub * duration).toLong())
                    }
                    scrub = Float.MIN_VALUE
                },
                valueRange = 0f..1f,
                modifier = Modifier.fillMaxWidth()
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatMs(shown), style = MaterialTheme.typography.labelMedium)
                Text(if (duration > 0) formatMs(duration) else "--:--",
                    style = MaterialTheme.typography.labelMedium)
            }

            Spacer(Modifier.height(24.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                IconButton(onClick = { app.player.skip(-30) }, modifier = Modifier.size(56.dp)) {
                    Icon(Icons.Filled.Replay30, contentDescription = "Back 30s",
                        modifier = Modifier.size(40.dp))
                }
                Spacer(Modifier.width(28.dp))
                IconButton(onClick = { app.player.togglePlayPause() }, modifier = Modifier.size(72.dp)) {
                    Icon(
                        if (now?.isPlaying == true) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (now?.isPlaying == true) "Pause" else "Play",
                        modifier = Modifier.size(56.dp)
                    )
                }
                Spacer(Modifier.width(28.dp))
                IconButton(onClick = { app.player.skip(30) }, modifier = Modifier.size(56.dp)) {
                    Icon(Icons.Filled.Forward30, contentDescription = "Forward 30s",
                        modifier = Modifier.size(40.dp))
                }
            }

            Spacer(Modifier.height(28.dp))

            // Speed + silence skipping
            val skipSilence by app.settings.skipSilence.collectAsState()
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SPEEDS.forEach { s ->
                    FilterChip(
                        selected = now?.let {
                            app.player.controller.value?.playbackParameters?.speed == s
                        } == true,
                        onClick = { app.player.setSpeed(s) },
                        label = { Text("${s}x") }
                    )
                }
                FilterChip(
                    selected = skipSilence,
                    onClick = { app.settings.setSkipSilence(!skipSilence) },
                    label = { Text("Skip silence") }
                )
            }

            Spacer(Modifier.height(28.dp))

            // Preamp
            if (sub != null && now != null) {
                var value by remember(sub.slug, sub.gainDb) {
                    mutableFloatStateOf(sub.gainDb ?: defaultGain)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (sub.gainDb != null)
                            "Preamp ${"%.0f".format(sub.gainDb)} dB"
                        else "Preamp ${"%.0f".format(value)} dB (default)",
                        style = MaterialTheme.typography.labelLarge
                    )
                    Spacer(Modifier.weight(1f))
                    if (sub.gainDb != null) {
                        TextButton(onClick = {
                            app.updateSubscription(sub.copy(gainDb = null, updatedAt = nowIso()))
                        }) { Text("Use default") }
                    }
                }
                Slider(
                    value = value,
                    onValueChange = { value = it },
                    onValueChangeFinished = {
                        app.updateSubscription(sub.copy(gainDb = value, updatedAt = nowIso()))
                        com.connor.podcasts2.player.Preamp.set(value)
                    },
                    valueRange = -25f..10f
                )
            }
        }
    }
}
