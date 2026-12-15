package com.connor.podcasts.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.connor.podcasts.App
import kotlinx.coroutines.launch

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
                        val kind = classifyPastedLink(trimmed)
                        val resolved = when (kind) {
                            PastedLink.ChannelPage -> app.fetcher.addChannelFeed(trimmed).getOrNull()?.let { it to "channel" }
                            PastedLink.AppleShow -> app.fetcher.resolveApplePodcast(trimmed).getOrNull()?.let { it to "rss" }
                            PastedLink.RssFeed -> app.fetcher.resolveFeedUrl(trimmed).getOrNull()
                        }
                        val feedUrl: String? = resolved?.first
                        if (feedUrl == null) {
                            error = when (kind) {
                                PastedLink.ChannelPage -> "Couldn't register that video channel"
                                PastedLink.AppleShow -> "Couldn't resolve that Apple Podcasts link"
                                PastedLink.RssFeed -> "Couldn't fetch that feed"
                            }
                            busy = false
                            return@launch
                        }
                        val snapshot = app.fetcher.fetch(feedUrl)
                        if (snapshot == null && kind != PastedLink.ChannelPage && resolved?.second != "channel") {
                            val why = app.fetcher.lastFailure?.let { " ($it)" } ?: ""
                            error = "Couldn't fetch that feed$why"
                            busy = false
                            return@launch
                        }
                        val title = snapshot?.title ?: trimmed.substringAfter("//").take(40)
                        val sub = app.addSubscription(
                            feedUrl = feedUrl,
                            title = title,
                            source = resolved?.second ?: "rss"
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
