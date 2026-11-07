package com.connor.podcasts2.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.connor.podcasts2.clip.ClipViewState
import com.connor.podcasts2.player.NowPlaying

private val NUDGE_STEPS_MS = listOf(-60_000L, -10_000L, 10_000L, 60_000L)
private val PREVIEW_SPEEDS = listOf(1.5F, 2F, 3F, 4F)

/**
 * Panel shown on the player screen while a clip is being selected (same
 * interface as the audiobook player's clip sheet, minus the bookmark
 * picker). The surrounding playback controls stay usable so the current
 * position can be moved with the regular seek and play controls.
 */
@Composable
internal fun ClipSheet(
    viewState: ClipViewState,
    now: NowPlaying,
    onSetStartFromCurrent: () -> Unit,
    onSetEndFromCurrent: () -> Unit,
    onAdjustStart: (Long) -> Unit,
    onAdjustEnd: (Long) -> Unit,
    onPreview: () -> Unit,
    onStopPreview: () -> Unit,
    onPreviewSpeedSelected: (Float) -> Unit,
    onSave: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    ElevatedCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Clip",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                if (viewState.saving) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    IconButton(onClick = onClose) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Close"
                        )
                    }
                }
            }

            Text(
                text = now.title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            ClipPointRow(
                label = "Start",
                timeMs = viewState.startMs,
                onNudge = onAdjustStart,
                onUseCurrent = onSetStartFromCurrent,
                useCurrentEnabled = true
            )
            ClipPointRow(
                label = "End",
                timeMs = viewState.endMs,
                onNudge = onAdjustEnd,
                onUseCurrent = onSetEndFromCurrent,
                useCurrentEnabled = viewState.canSetEndFromCurrent
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                val length = viewState.lengthMs
                Text(
                    text = when {
                        viewState.endMs == null -> "Set the end point"
                        length == null -> "End must be after start"
                        else -> "Length: ${formatMs(length)}"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (length == null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Preview speed",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(end = 4.dp)
                )
            }
            // FlowRow: on narrow screens the 4x chip wraps under the label
            // instead of clipping past the card edge.
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                PREVIEW_SPEEDS.forEach { speed ->
                    FilterChip(
                        selected = speed == viewState.previewSpeed,
                        onClick = { onPreviewSpeedSelected(speed) },
                        enabled = !viewState.previewing,
                        label = {
                            Text(text = formatPreviewSpeed(speed))
                        }
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                TextButton(
                    onClick = if (viewState.previewing) onStopPreview else onPreview,
                    enabled = viewState.previewing || viewState.canPreview
                ) {
                    Text(text = if (viewState.previewing) "Stop preview" else "Preview")
                }
                TextButton(
                    onClick = onSave,
                    enabled = viewState.canSave
                ) {
                    Text(text = "Save")
                }
            }
        }
    }
}

private fun formatPreviewSpeed(speed: Float): String {
    return if (speed % 1F == 0F) "${speed.toInt()}x" else "${speed}x"
}

@Composable
private fun ClipPointRow(
    label: String,
    timeMs: Long?,
    onNudge: (Long) -> Unit,
    onUseCurrent: () -> Unit,
    useCurrentEnabled: Boolean
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(end = 8.dp)
            )
            Text(
                text = timeMs?.let { formatMs(it) } ?: "–",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(onClick = onUseCurrent, enabled = useCurrentEnabled) {
                Text(text = "Use current position")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            NUDGE_STEPS_MS.forEach { step ->
                AssistChip(
                    onClick = { onNudge(step) },
                    label = {
                        Text(text = if (step > 0) "+${step / 1000}s" else "${step / 1000}s")
                    }
                )
            }
        }
    }
}

/**
 * Save dialog: file name field, the last-used output folder (persisted tree
 * uri) and a system folder picker. Same shape as the audiobook player's
 * save-clip dialog, minus the static folder list (the podcast app has none).
 */
@Composable
internal fun SaveClipDialog(
    defaultFileName: String,
    lastFolder: android.net.Uri?,
    onSave: (folderUri: android.net.Uri, fileName: String) -> Unit,
    onPickFolder: (android.net.Uri) -> Unit,
    onDismiss: () -> Unit
) {
    var fileName by remember { mutableStateOf(defaultFileName) }
    var selectedFolder by remember { mutableStateOf(lastFolder) }
    val chooseFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            onPickFolder(uri)
            selectedFolder = uri
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save clip") },
        text = {
            Column {
                OutlinedTextField(
                    value = fileName,
                    onValueChange = { fileName = it },
                    label = { Text("File name") },
                    suffix = { Text(".m4a") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp)
                )
                Text(
                    text = "Folder",
                    style = MaterialTheme.typography.labelLarge
                )
                if (selectedFolder != null) {
                    ListItem(
                        leadingContent = {
                            RadioButton(selected = true, onClick = null)
                        },
                        headlineContent = {
                            Text(
                                text = lastFolderName(selectedFolder!!),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                }
                HorizontalDivider()
                ListItem(
                    modifier = Modifier.clickable { chooseFolderLauncher.launch(null) },
                    headlineContent = {
                        Text(if (selectedFolder == null) "Choose folder…" else "Choose another folder…")
                    }
                )
            }
        },
        confirmButton = {
            val folder = selectedFolder
            Button(
                onClick = { folder?.let { onSave(it, fileName) } },
                enabled = fileName.isNotBlank() && folder != null
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

private fun lastFolderName(uri: android.net.Uri): String {
    return uri.lastPathSegment
        ?.substringAfter(':')
        ?.takeIf { it.isNotBlank() }
        ?: uri.toString()
}
