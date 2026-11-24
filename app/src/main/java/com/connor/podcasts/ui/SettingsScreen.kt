package com.connor.podcasts.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
import androidx.compose.ui.unit.dp
import com.connor.podcasts.App
import com.connor.podcasts.BuildConfig
import com.connor.podcasts.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val app = App.get()
    val device by app.settings.deviceName.collectAsState()
    val dismissSwipeDp by app.settings.dismissSwipeDp.collectAsState()
    val defaultGain by app.settings.defaultGainDb.collectAsState()
    val unmeteredOnly by app.settings.refreshUnmeteredOnly.collectAsState()
    val subs by app.subs.subs.collectAsState()
    val states by app.episodes.states.collectAsState()
    var storageText by remember { mutableStateOf("…") }
    var deviceField by remember(device) { mutableStateOf(device) }

    LaunchedEffect(Unit) {
        storageText = withContext(Dispatchers.IO) {
            val dir = app.downloadManager.root()
            var bytes = 0L
            dir.walkTopDown().filter { it.isFile }.forEach { bytes += it.length() }
            "${formatBytes(bytes)} downloaded"
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
        ) {
            Text("Device name", style = MaterialTheme.typography.titleSmall)
            Text("Written into sync docs so CouchDB writes are attributable.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(
                value = deviceField,
                onValueChange = { deviceField = it },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                trailingIcon = {
                    androidx.compose.material3.TextButton(onClick = {
                        app.settings.setDeviceName(deviceField)
                    }) { Text("Save") }
                }
            )

            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(20.dp))

            Text("Default preamp", style = MaterialTheme.typography.titleSmall)
            Text("Applied to podcasts without their own override. Files are never re-encoded.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            var gain by remember(defaultGain) { mutableStateOf(defaultGain) }
            Text("${"%.0f".format(gain)} dB",
                style = MaterialTheme.typography.labelLarge)
            Slider(
                value = gain,
                onValueChange = { gain = it },
                onValueChangeFinished = { app.settings.setDefaultGainDb(gain) },
                valueRange = -25f..25f
            )

            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(20.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Auto-download on unmetered only",
                        style = MaterialTheme.typography.titleSmall)
                    Text("When off, auto-download also runs on mobile data.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(
                    checked = unmeteredOnly,
                    onCheckedChange = { app.settings.setRefreshUnmeteredOnly(it) }
                )
            }

            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(20.dp))

            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(20.dp))

            Text("Swipe down to dismiss player", style = MaterialTheme.typography.titleSmall)
            Text("How far to drag the player down before it collapses to the mini player.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            SettingsStore.DISMISS_SWIPE_OPTIONS.forEach { distanceDp ->
                val label = when (distanceDp) {
                    SettingsStore.DISMISS_SWIPE_OPTIONS.first() -> "$distanceDp dp — most sensitive"
                    SettingsStore.DISMISS_SWIPE_OPTIONS.last() -> "$distanceDp dp — least sensitive"
                    else -> "$distanceDp dp"
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { app.settings.setDismissSwipeDp(distanceDp) }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = distanceDp == dismissSwipeDp,
                        onClick = { app.settings.setDismissSwipeDp(distanceDp) }
                    )
                    Text(label, style = MaterialTheme.typography.bodyLarge)
                }
            }

            Text("Library", style = MaterialTheme.typography.titleSmall)
            val finished = states.values.count { it.finished }
            Text(
                "${subs.count { !it.deleted }} subscriptions · ${states.size} episodes in progress · $finished finished",
                style = MaterialTheme.typography.bodyMedium
            )
            Text(storageText, style = MaterialTheme.typography.bodyMedium)
            Text(
                "Sync: CouchDB ${com.connor.podcasts.net.SyncApi.DB_NAME}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(20.dp))

            Text("Version", style = MaterialTheme.typography.titleSmall)
            Text(
                "${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})",
                style = MaterialTheme.typography.bodyMedium
            )

            Spacer(Modifier.height(32.dp))
        }
    }
}
