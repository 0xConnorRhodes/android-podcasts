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
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.compose.ui.platform.LocalContext
import com.connor.podcasts.telemetry.Telemetry
import androidx.compose.runtime.Composable
import com.connor.podcasts.data.ConnectionTest
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.connor.podcasts.App
import com.connor.podcasts.BuildConfig
import com.connor.podcasts.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit, pendingImportUri: String? = null) {
    val app = App.get()
    val device by app.settings.deviceName.collectAsState()
    val dismissSwipeDp by app.settings.dismissSwipeDp.collectAsState()
    val defaultGain by app.settings.defaultGainDb.collectAsState()
    val unmeteredOnly by app.settings.refreshUnmeteredOnly.collectAsState()
    val diagnosticsOn by app.settings.diagnosticsEnabled.collectAsState()
    val subs by app.subs.subs.collectAsState()
    val states by app.episodes.states.collectAsState()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var storageText by remember { mutableStateOf("…") }
    var deviceField by remember(device) { mutableStateOf(device) }

    // Sync + feed-server fields. Seeded from the store once; saved by the
    // section's Save button (the store re-reads per sync call, so saving is
    // live). The password field starts blank: the stored secret never comes
    // back to the screen, and saving without retyping it keeps the stored one.
    val couchUrl by app.settings.couchUrl.collectAsState()
    val couchDbName by app.settings.couchDbName.collectAsState()
    val couchUser by app.settings.couchUser.collectAsState()
    val feedBase by app.settings.feedServerBase.collectAsState()
    var urlField by remember(couchUrl) { mutableStateOf(couchUrl) }
    var dbField by remember(couchDbName) { mutableStateOf(couchDbName) }
    var userField by remember(couchUser) { mutableStateOf(couchUser) }
    var passwordField by remember(couchUser) { mutableStateOf("") }
    var feedBaseField by remember(feedBase) { mutableStateOf(feedBase) }
    var feedKeyField by remember(feedBase) { mutableStateOf("") }

    LaunchedEffect(Unit) {
        storageText = withContext(Dispatchers.IO) {
            val dir = app.downloadManager.root()
            var bytes = 0L
            dir.walkTopDown().filter { it.isFile }.forEach { bytes += it.length() }
            "${formatBytes(bytes)} downloaded"
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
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
            ImportSection(pendingUri = pendingImportUri)

            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(20.dp))

            Text("Sync (CouchDB)", style = MaterialTheme.typography.titleSmall)
            Text(
                "Positions, subscriptions, and the queue sync through a CouchDB " +
                    "database of your own. Configured once here; sync runs as soon " +
                    "as every field is set, and stays off until then.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = urlField,
                onValueChange = { urlField = it },
                label = { Text("Server URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            )
            OutlinedTextField(
                value = dbField,
                onValueChange = { dbField = it },
                label = { Text("Database") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            )
            OutlinedTextField(
                value = userField,
                onValueChange = { userField = it },
                label = { Text("Username") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            )
            OutlinedTextField(
                value = passwordField,
                onValueChange = { passwordField = it },
                label = { Text(if (app.settings.couchPassword.value.isBlank()) "Password" else "Password (stored; type to replace)") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            )
            val syncOn = app.settings.syncConfigured()
            Text(
                if (syncOn) "Configured — sync on" else "Not configured — sync off",
                style = MaterialTheme.typography.bodySmall,
                color = if (syncOn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp)
            )
            // A failed sync pull shows its raw error here (HTTP status
            // and body, or the transport exception) instead of the app
            // silently looking like an empty, never-synced library.
            val pullError by app.sync.lastPullError.collectAsState()
            pullError?.let {
                Text(
                    "Last sync pull failed: ${it.replace("\n", " | ")}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            androidx.compose.material3.TextButton(onClick = {
                app.settings.setCouchUrl(urlField)
                app.settings.setCouchDbName(dbField)
                app.settings.setCouchUser(userField)
                if (passwordField.isNotEmpty()) app.settings.setCouchPassword(passwordField)
                passwordField = ""
            }) { Text("Save sync settings") }
            // Test connection: the values as typed (a just-typed password
            // that has not saved yet still counts), raw result shown.
            var syncTest by remember { mutableStateOf<String?>(null) }
            var syncTesting by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            Row {
                androidx.compose.material3.TextButton(onClick = {
                    if (syncTesting) return@TextButton
                    syncTesting = true
                    syncTest = null
                    scope.launch {
                        syncTest = ConnectionTest.couch(
                            urlField, dbField, userField,
                            passwordField.ifEmpty { app.settings.couchPassword.value },
                        )
                        syncTesting = false
                    }
                }) { Text(if (syncTesting) "Testing..." else "Test connection") }
                syncTest?.let {
                    Text(
                        it.replace("\n", " | "),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = if (it.startsWith("OK")) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(20.dp))

            Text("Device name", style = MaterialTheme.typography.titleSmall)
            Text("Written into sync docs so writes are attributable.",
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

            Text("Feed server (optional)", style = MaterialTheme.typography.titleSmall)
            Text(
                "A private server that turns video channels into RSS feeds " +
                    "(POST <base>/feeds/channels) and serves the resulting files. " +
                    "Leave empty to hide the video channel path; RSS and Apple Podcasts " +
                    "links work without it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = feedBaseField,
                onValueChange = { feedBaseField = it },
                label = { Text("Server base URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            )
            OutlinedTextField(
                value = feedKeyField,
                onValueChange = { feedKeyField = it },
                label = { Text(if (app.settings.feedServerKey.value.isBlank()) "API key" else "API key (stored; type to replace)") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            )
            androidx.compose.material3.TextButton(onClick = {
                app.settings.setFeedServerBase(feedBaseField)
                if (feedKeyField.isNotEmpty()) app.settings.setFeedServerKey(feedKeyField)
                feedKeyField = ""
            }) { Text("Save feed server") }
            var feedTest by remember { mutableStateOf<String?>(null) }
            var feedTesting by remember { mutableStateOf(false) }
            val feedScope = rememberCoroutineScope()
            Row {
                androidx.compose.material3.TextButton(onClick = {
                    if (feedTesting) return@TextButton
                    feedTesting = true
                    feedTest = null
                    feedScope.launch {
                        feedTest = ConnectionTest.feedServer(
                            feedBaseField,
                            feedKeyField.ifEmpty { app.settings.feedServerKey.value },
                        )
                        feedTesting = false
                    }
                }) { Text(if (feedTesting) "Testing..." else "Test connection") }
                feedTest?.let {
                    Text(
                        it.replace("\n", " | "),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = if (ConnectionTest.probePassed(it)) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                }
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
                if (syncOn) "Sync: on (${dbField.ifBlank { "database not set" }})" else "Sync: off",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(20.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Local diagnostics", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Append app events and crash records to a file in the app's " +
                            "own storage. Nothing leaves the device. Off by default.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = diagnosticsOn,
                    onCheckedChange = { app.settings.setDiagnosticsEnabled(it) }
                )
            }

            // Share the events file as it exists right now; an empty
            // history shows its own state instead of sharing nothing.
            val shareScope = rememberCoroutineScope()
            TextButton(onClick = {
                shareScope.launch {
                    val file = withContext(Dispatchers.IO) { Telemetry.eventsFile() }
                    if (file == null) {
                        snackbar.showSnackbar("No diagnostics file yet")
                        return@launch
                    }
                    val uri = FileProvider.getUriForFile(
                        context,
                        context.packageName + ".diagnosticsprovider",
                        file
                    )
                    val send = Intent(Intent.ACTION_SEND)
                        .setType("application/json")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.startActivity(Intent.createChooser(send, null))
                }
            }) { Text("Share diagnostics") }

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
