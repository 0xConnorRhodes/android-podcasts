package com.connor.podcasts.sync

import android.content.Context
import androidx.core.content.edit
import com.connor.podcasts.data.FolderStore
import com.connor.podcasts.data.nowIso
import com.connor.podcasts.net.SyncBackend
import com.connor.podcasts.telemetry.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Publishes and consumes the shared `folders:state` doc (see
 * [FolderStateDoc]): folders, assignments, home order, and folder
 * orders, one doc, last writer wins by `updatedAt`, adopted wholesale.
 *
 * Local-first, same reconcile discipline as [PlayerStateSync]: remote
 * is adopted only when its `updatedAt` beats both the recorded lastSync
 * and the last local write time (see [shouldAdoptFolderState]). Local
 * changes publish through a short debounce; pushes are whole-doc.
 *
 * No remote doc yet is not an error and never clears local folders: a
 * device that has never synced publishes its local state as the first
 * doc. A fresh install with no local writes adopts the remote doc, so
 * folders created on another device appear on first pull.
 */
class FolderStateSync(
    context: Context,
    private val api: SyncBackend,
    private val folders: FolderStore,
    private val online: () -> Boolean,
    private val deviceName: () -> String,
    private val scope: CoroutineScope
) {
    private val meta = context.applicationContext
        .getSharedPreferences("folder_sync_meta", Context.MODE_PRIVATE)

    private val adopting = AtomicBoolean(false)
    private val dirty = AtomicBoolean(false)
    private var pushJob: Job? = null

    fun lastSync(): String = meta.getString(KEY_LAST_SYNC, "") ?: ""
    fun localUpdatedAt(): String = meta.getString(KEY_LOCAL_UPDATED_AT, "") ?: ""

    /** True when this device has never pulled nor written folder state. */
    fun isFresh(): Boolean = lastSync().isEmpty() && localUpdatedAt().isEmpty()

    /**
     * A folder change happened locally (create, rename, delete, filing,
     * reorder). During remote adoption the store writes through this
     * same path, so the flag here keeps an adoption from re-publishing
     * the just-adopted doc.
     */
    fun onLocalChange() {
        if (adopting.get()) return
        meta.edit { putString(KEY_LOCAL_UPDATED_AT, nowIso()) }
        dirty.set(true)
        schedulePush()
    }

    private fun schedulePush() {
        synchronized(this) {
            pushJob?.cancel()
            pushJob = scope.launch {
                delay(PUSH_DEBOUNCE_MS)
                pushNow()
            }
        }
    }

    /** Build the doc from the local store and PUT it. Returns true on
     *  commit; stays dirty otherwise (retried on the next trigger). */
    suspend fun pushNow(): Boolean {
        if (!online()) return false
        val state = FolderSyncState(folders.state.value, nowIso(), deviceName())
        val t0 = android.os.SystemClock.elapsedRealtime()
        val serverAt = runCatching { api.putFolders(state, deviceName()) }.getOrNull()
        Telemetry.recordSyncPush(android.os.SystemClock.elapsedRealtime() - t0, serverAt != null)
        if (serverAt == null) return false
        dirty.set(false)
        meta.edit { putString(KEY_LAST_SYNC, serverAt) }
        return true
    }

    /** Push only when something local has not reached the server yet. */
    suspend fun pushIfDirty(): Boolean = dirty.get() && pushNow()

    /** Called by SyncEngine.pull with the `folders:state` doc (or null
     *  when the db has none). Never throws. */
    suspend fun onPulled(doc: JSONObject?) {
        val remote = doc?.let { runCatching { folderDocToState(it) }.getOrNull() }
        if (remote == null) {
            // No usable shared doc: a device that has never synced
            // publishes its local state as the first doc. Local folders
            // are never cleared by an absent doc.
            if (isFresh()) {
                dirty.set(true)
                pushNow()
            }
            return
        }
        // Record the pull on every successful read, adopted or not, but
        // monotonic: never move lastSync backward past an older doc.
        val guardPassed = shouldAdoptFolderState(remote.updatedAt, lastSync(), localUpdatedAt())
        if (isNewerTs(remote.updatedAt, lastSync())) {
            meta.edit { putString(KEY_LAST_SYNC, remote.updatedAt) }
        }
        if (!guardPassed) return

        adopting.set(true)
        try {
            folders.replaceAll(remote.state)
        } finally {
            adopting.set(false)
        }
        Telemetry.event(
            "folder_state_adopt",
            mapOf(
                "device" to remote.device,
                "folders" to remote.state.folders.size,
                "assignments" to remote.state.assignments.size
            )
        )
    }

    companion object {
        private const val KEY_LAST_SYNC = "lastSync"
        private const val KEY_LOCAL_UPDATED_AT = "localUpdatedAt"
        private const val PUSH_DEBOUNCE_MS = 750L
    }
}
