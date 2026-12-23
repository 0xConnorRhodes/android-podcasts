package com.connor.podcasts.sync

import android.content.Context
import androidx.core.content.edit
import com.connor.podcasts.data.LastPlayedStore
import com.connor.podcasts.data.QueueItem
import com.connor.podcasts.data.QueueStore
import com.connor.podcasts.data.SettingsStore
import com.connor.podcasts.data.nowIso
import com.connor.podcasts.net.SyncBackend
import com.connor.podcasts.player.PlayerConnection
import com.connor.podcasts.telemetry.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Publishes and consumes the shared `player:state` doc (see
 * [PlayerStateDoc]): queue, current pointer, global speed, New-inbox
 * exclusions, per-podcast view filter/sort — one doc, last writer wins by
 * `updatedAt`, whole doc.
 *
 * Local-first, same reconcile discipline as the ep docs' guard: remote is
 * adopted only when its `updatedAt` beats BOTH the recorded lastSync (set
 * after every successful push AND pull, so this device's own pushes never
 * read as "newer remote" — the v1 data-loss rule) and the timestamp of the
 * last local write. Local changes publish through a short debounce (queue
 * drags mutate in bursts); pushes are whole-doc, so any single change
 * carries every field.
 *
 * Bootstrap: a device that has never pulled player state (a reinstall,
 * or a device whose local writes all predate its first pull) MERGES
 * with the shared doc at first contact instead of choosing a winner
 * (see [mergeFirstContact]): an established device
 * keeps its queue/pointer/speed, a reinstall (empty stores) adopts the
 * doc's state, and the exclusion sets union. No publish from a fresh
 * device may overwrite doc state it has not pulled yet: [pushNow]
 * fetches and merges first. Publishing local wholesale at first contact
 * is what wiped the server's New-inbox exclusions on reinstall — the
 * fresh device's empty set overwrote the server's at its first pull.
 */
class PlayerStateSync(
    context: Context,
    private val api: SyncBackend,
    private val queue: QueueStore,
    private val lastPlayed: LastPlayedStore,
    private val settings: SettingsStore,
    private val online: () -> Boolean,
    private val deviceName: () -> String,
    private val scope: CoroutineScope
) {
    /** Wired by App after PlayerConnection exists; restore + live-speed
     *  application hook. Null in unit tests. */
    var player: PlayerConnection? = null

    private val meta = context.applicationContext
        .getSharedPreferences("player_sync_meta", Context.MODE_PRIVATE)

    private val adopting = AtomicBoolean(false)
    private val dirty = AtomicBoolean(false)
    private var pushJob: Job? = null

    fun lastSync(): String = meta.getString(KEY_LAST_SYNC, "") ?: ""
    fun localUpdatedAt(): String = meta.getString(KEY_LOCAL_UPDATED_AT, "") ?: ""

    /** True when this device has never pulled player state. lastSync is
     *  recorded after every successful push AND pull, so this is really
     *  "never synced": a local write alone does NOT clear it — that is
     *  the point, since a write before the first pull must not license
     *  publishing over a doc the device has never seen (the write stamps
     *  localUpdatedAt, which would also win the adopt guard forever). */
    fun neverPulled(): Boolean = lastSync().isEmpty()

    /**
     * A queue/speed/exclusion/view/pointer change happened locally. During
     * remote adoption the stores write through this same path, so the flag
     * here keeps an adoption from re-publishing the just-adopted doc.
     */
    fun onLocalChange() {
        if (adopting.get()) return
        meta.edit { putString(KEY_LOCAL_UPDATED_AT, nowIso()) }
        dirty.set(true)
        schedulePush()
    }

    /** Debounced: queue drags and menu bursts produce many writes; one
     *  whole-doc push carries them all. */
    private fun schedulePush() {
        synchronized(this) {
            pushJob?.cancel()
            pushJob = scope.launch {
                delay(PUSH_DEBOUNCE_MS)
                pushNow()
            }
        }
    }

    /** Build the doc from the local stores and PUT it. Returns true on
     *  commit; stays dirty otherwise (retried on the next trigger/app open). */
    suspend fun pushNow(): Boolean {
        if (!online()) return false
        if (neverPulled()) {
            // First publish ever: this device has not pulled the shared
            // doc yet, so publishing now would overwrite server state it
            // has never seen. Fetch and merge the doc first; a failed
            // fetch defers the push instead of letting it go out blind.
            val snap = runCatching { api.allDocs() }.getOrNull()
            if (snap == null || snap.error != null) return false
            val remote = snap.player?.let {
                runCatching { playerDocToState(it) }.getOrNull()
            }
            if (remote != null) {
                val merged = mergeFirstContact(remote)
                if (sameContent(merged, remote)) {
                    dirty.set(false)
                    return true
                }
                // Fall through: publish the merged stores below.
            }
        }
        val at = nowIso()
        val state = snapshot(at, deviceName())
        val t0 = android.os.SystemClock.elapsedRealtime()
        val serverAt = runCatching { api.putPlayer(state, deviceName()) }.getOrNull()
        Telemetry.recordSyncPush(android.os.SystemClock.elapsedRealtime() - t0, serverAt != null)
        if (serverAt == null) return false
        dirty.set(false)
        // Record only the sync point — localUpdatedAt stays the actual last
        // local WRITE time, which is what the guard compares against.
        meta.edit { putString(KEY_LAST_SYNC, serverAt) }
        return true
    }

    /** Push only when something local hasn't reached the server yet.
     *  True when a push committed (also false when there was nothing to
     *  push — callers that need the distinction check [dirty] first). */
    suspend fun pushIfDirty(): Boolean = dirty.get() && pushNow()

    /** Called by SyncEngine.pull with the `player:state` doc (or null when
     *  the db has none). Never throws. */
    suspend fun onPulled(doc: JSONObject?) {
        val remote = doc?.let { runCatching { playerDocToState(it) }.getOrNull() }
        if (remote == null) {
            // No usable shared doc: bootstrap ours (fresh device publishes
            // its existing state; a device that already synced has nothing
            // to do — its doc will come back on the next pull).
            if (neverPulled()) {
                dirty.set(true)
                pushNow()
            }
            return
        }
        val fresh = neverPulled()
        val guardPassed = isNewerTs(remote.updatedAt, lastSync()) &&
            isNewerTs(remote.updatedAt, localUpdatedAt())
        // Record the pull on every successful read, adopted or not — but
        // monotonic: never move lastSync backward past an older doc.
        if (isNewerTs(remote.updatedAt, lastSync())) {
            meta.edit { putString(KEY_LAST_SYNC, remote.updatedAt) }
        }
        if (fresh) {
            // First contact WITH a shared doc: merge, never overwrite
            // (see mergeFirstContact). The merged state is published only
            // when it adds something the doc does not already carry.
            val merged = mergeFirstContact(remote)
            if (!sameContent(merged, remote)) {
                dirty.set(true)
                pushNow()
            }
            Telemetry.event(
                "player_state_adopt",
                mapOf(
                    "device" to remote.device,
                    "queue" to merged.queue.size,
                    "hasCurrent" to (merged.current != null)
                )
            )
            player?.onRemoteStateAdopted(merged)
            return
        }
        if (!guardPassed) return

        adopting.set(true)
        try {
            queue.replaceAll(remote.queue)
            // The pointer contract says never clear automatically; a remote
            // current of null just leaves the local pointer alone.
            remote.current?.let { lastPlayed.set(it.slug, it.guid) }
            settings.setPlaybackSpeed(remote.speed)
            settings.setNewExcludedAll(remote.newExcluded)
            settings.setViewStateAll(remote.viewState)
        } finally {
            adopting.set(false)
        }
        Telemetry.event(
            "player_state_adopt",
            mapOf(
                "device" to remote.device,
                "queue" to remote.queue.size,
                "hasCurrent" to (remote.current != null)
            )
        )
        player?.onRemoteStateAdopted(remote)
    }

    /**
     * Merge a shared doc this device has never pulled into the local
     * stores, field by field, and return the merged state:
     * - queue and pointer: local wins when present (an established
     *   device's Up Next predates the doc; a reinstall has neither and
     *   adopts the doc's), otherwise the doc's.
     * - speed: local wins when it differs from the 1x default (an
     *   explicit local pick), otherwise the doc's.
     * - exclusions: the union. A hide on either side survives; an
     *   un-hide cannot predate first contact (a slug only becomes
     *   visible to un-hide once adopted), so unioning cannot resurrect
     *   a hide the user removed.
     * - view state: the doc's entries overlaid with local explicit
     *   picks, local winning per slug.
     * The stores write through the adoption path, so no echo publish is
     * scheduled and no local-write stamp is taken; lastSync records the
     * doc as pulled.
     */
    private fun mergeFirstContact(remote: PlayerState): PlayerState {
        adopting.set(true)
        try {
            if (queue.items.value.isEmpty()) queue.replaceAll(remote.queue)
            if (lastPlayed.get() == null) {
                remote.current?.let { lastPlayed.set(it.slug, it.guid) }
            }
            if (settings.playbackSpeed.value == 1f) {
                settings.setPlaybackSpeed(remote.speed)
            }
            settings.setNewExcludedAll(settings.newExcluded.value + remote.newExcluded)
            settings.setViewStateAll(remote.viewState + localViewState())
        } finally {
            adopting.set(false)
        }
        meta.edit { putString(KEY_LAST_SYNC, remote.updatedAt) }
        return snapshot(remote.updatedAt, deviceName())
    }

    /** Content equality, ignoring the writer stamps (updatedAt/device). */
    private fun sameContent(a: PlayerState, b: PlayerState): Boolean =
        a.queue == b.queue && a.current == b.current && a.speed == b.speed &&
            a.newExcluded == b.newExcluded && a.viewState == b.viewState

    /** The local per-podcast view state in the doc's canonical form. */
    private fun localViewState(): Map<String, ViewState> {
        val filters = settings.explicitFilters()
        val sorts = settings.explicitSorts()
        return buildMap {
            (filters.keys + sorts.keys).forEach { slug ->
                put(
                    slug,
                    ViewState(
                        filter = filters[slug] ?: settings.episodeFilter(slug),
                        sort = sortToCanonical(sorts[slug])
                    )
                )
            }
        }
    }

    private fun snapshot(at: String, device: String): PlayerState {
        return PlayerState(
            queue = queue.items.value,
            current = lastPlayed.get()?.let { QueueItem(it.slug, it.guid) },
            speed = settings.playbackSpeed.value,
            newExcluded = settings.newExcluded.value,
            viewState = localViewState(),
            updatedAt = at,
            device = device
        )
    }

    companion object {
        private const val KEY_LAST_SYNC = "lastSync"
        private const val KEY_LOCAL_UPDATED_AT = "localUpdatedAt"
        private const val PUSH_DEBOUNCE_MS = 750L
    }
}
