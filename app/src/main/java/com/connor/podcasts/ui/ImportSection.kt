package com.connor.podcasts.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.connor.podcasts.App
import com.connor.podcasts.data.ConnectionTest
import com.connor.podcasts.data.ImportBundle
import com.connor.podcasts.data.ImportSectionResult
import com.connor.podcasts.data.InvalidBundleException
import com.connor.podcasts.data.AdbImport
import com.connor.podcasts.data.SettingsImport
import com.connor.podcasts.data.WrongAppException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.text.font.FontWeight

/**
 * Settings import: pick (or be handed) a settings bundle from the
 * synced settings folder, see which sections it fills, approve once,
 * and the values land through the same store the settings page uses
 * (secrets Keystore-encrypted through it). The Sync and Feed server
 * sections are then probed and the raw outcomes shown, exactly the
 * text the sections' own Test connection buttons produce.
 *
 * Values are never displayed: the summary names fields, the results
 * name sections. One approval tap stands between the file and the
 * store, and a bundle addressed to another app is refused outright.
 */
@Composable
fun ImportSection(pendingUri: String? = null) {
    val context = LocalContext.current
    val app = App.get()
    val scope = rememberCoroutineScope()

    var bundle by remember { mutableStateOf<ImportBundle?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var applying by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<ImportSectionResult>?>(null) }

    fun loadBundle(uri: Uri) {
        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)
                        ?.bufferedReader()?.use { it.readText() }
                        ?: throw InvalidBundleException("Could not read the selected file.")
                }
                val parsed = SettingsImport.parse(text)
                error = null
                results = null
                bundle = parsed
            } catch (e: WrongAppException) {
                bundle = null
                results = null
                error = e.message
            } catch (e: Exception) {
                bundle = null
                results = null
                error = e.message ?: e.toString()
            }
        }
    }

    // A bundle opened from outside (the synced folder's file browser →
    // open with this app) arrives as the pending Uri; take it once.
    LaunchedEffect(pendingUri) {
        if (!pendingUri.isNullOrBlank()) {
            loadBundle(Uri.parse(pendingUri))
        }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) loadBundle(uri) }

    Text("Import settings", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(4.dp))
    Text(
        "Fill the connection sections from a settings file in your synced " +
            "folder. You approve what it changes before anything is written.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))

    // The ADB pairing: when allowed, an adb shell can apply a bundle
    // for this app without the tap (data/AdbImport.kt). Toggled here
    // so it can also be revoked without touching app data.
    var adbAllowed by remember { mutableStateOf(AdbImport.approved(context)) }
    Spacer(Modifier.height(4.dp))
    Row {
        Text(
            "ADB import: " + if (adbAllowed) "always allowed" else "asks every time",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
        )
        Text(
            if (adbAllowed) "Revoke" else "Allow",
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .clickable {
                    AdbImport.setApproved(context, !adbAllowed)
                    adbAllowed = !adbAllowed
                }
                .padding(vertical = 8.dp, horizontal = 4.dp),
        )
    }

    if (bundle == null && error == null && results == null) {
        Text(
            "Choose settings file",
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .clickable {
                    picker.launch(
                        arrayOf("application/json", "text/plain", "application/octet-stream")
                    )
                }
                .padding(vertical = 8.dp, horizontal = 4.dp),
        )
    }

    bundle?.let { parsed ->
        Spacer(Modifier.height(4.dp))
        val bySection = parsed.fields.entries.groupBy(
            { entry -> SettingsImport.FIELD_SECTIONS[entry.key] },
            { entry -> entry.key },
        )
        val sections = bySection.keys.filterNotNull()
        if (sections.isNotEmpty()) {
            Text(
                "Fills: " + sections.joinToString(", "),
                style = MaterialTheme.typography.bodySmall,
            )
            bySection[null]?.let { skipped ->
                Text(
                    "Not used by this app: " + skipped.joinToString(", "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Text(
                "No fields this app uses.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = {
                if (applying) return@Button
                applying = true
                scope.launch {
                    val b = bundle
                    if (b != null) {
                        val applied = SettingsImport.apply(b, app.settings)
                        results = probeSections(app, applied)
                        bundle = null
                    }
                    applying = false
                }
            },
            enabled = !applying && sections.isNotEmpty(),
        ) { Text(if (applying) "Importing…" else "Import") }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = {
            bundle = null
            error = null
        }) { Text("Cancel") }
    }

    error?.let { message ->
        Spacer(Modifier.height(4.dp))
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }

    results?.let { lines ->
        Spacer(Modifier.height(8.dp))
        Column {
            lines.forEach { line ->
                Text(
                    "${line.section}: ${line.detail.replace("\n", " | ")}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = if (line.ok) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.error,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Choose another settings file",
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .clickable {
                    picker.launch(
                        arrayOf("application/json", "text/plain", "application/octet-stream")
                    )
                }
                .padding(vertical = 8.dp, horizontal = 4.dp),
        )
    }
}

/** The probes against the store as it now stands: only the sections
 *  the import filled. Same calls the sections' Test connection
 *  buttons make. Runs on the caller's context (suspending). */
internal suspend fun probeSections(
    app: App,
    applied: List<String>,
): List<ImportSectionResult> = withContext(Dispatchers.IO) {
    val results = mutableListOf<ImportSectionResult>()
    val sections = applied.mapNotNull { SettingsImport.FIELD_SECTIONS[it] }.toSet()
    if ("Sync (CouchDB)" in sections) {
        val s = app.settings
        val detail = if (s.couchUrl.value.isBlank() || s.couchDbName.value.isBlank() ||
            s.couchUser.value.isBlank() || s.couchPassword.value.isBlank()
        ) {
            "Failed: server URL, database, username, and password are all needed."
        } else {
            ConnectionTest.couch(
                s.couchUrl.value, s.couchDbName.value,
                s.couchUser.value, s.couchPassword.value,
            )
        }
        results += ImportSectionResult("Sync (CouchDB)", detail.startsWith("OK"), detail)
    }
    if ("Feed server" in sections) {
        val s = app.settings
        val detail = if (s.feedServerBase.value.isBlank() || s.feedServerKey.value.isBlank()) {
            "Failed: server base URL and API key are both needed."
        } else {
            ConnectionTest.feedServer(s.feedServerBase.value, s.feedServerKey.value)
        }
        results += ImportSectionResult("Feed server", ConnectionTest.probePassed(detail), detail)
    }
    results
}
