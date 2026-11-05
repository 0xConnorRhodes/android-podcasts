package com.connor.podcasts2.sync

import com.connor.podcasts2.data.EpisodeState
import com.connor.podcasts2.data.EpisodeStore
import com.connor.podcasts2.data.SubsStore
import com.connor.podcasts2.data.nowIso
import com.connor.podcasts2.net.SyncBackend
import com.connor.podcasts2.net.epDocToState
import com.connor.podcasts2.data.Subscription
import com.connor.podcasts2.data.subFromJson
import com.connor.podcasts2.telemetry.Telemetry
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * Cross-device sync over CouchDB (`podcasts-sync_v2`), local-first:
 *
 *  - Subscriptions (`sub:` docs) merge last-writer-wins by updatedAt; local
 *    unsubs are tombstoned so they propagate.
 *  - Episode progress (`ep:` docs) push on pause + periodically while
 *    playing, and pull on app open. A pulled state only overrides local when
 *    the remote `updatedAt` beats BOTH the local lastSync and the local
 *    updatedAt — the reconcile guard from the v1 podcast_player data-loss
 *    incident: recording lastSync after every successful push AND pull means
 *    this device's own pushes never read as "newer remote", so an offline
 *    session is never rewound by a stale server doc.
 *  - While offline, pushes are skipped entirely (local state IS the truth);
 *    the next online pull finds local updatedAt newer and pushes win.
 */
class SyncEngine(
    private val api: SyncBackend,
    private val subs: SubsStore,
    private val episodes: EpisodeStore,
    private val online: () -> Boolean,
    private val deviceName: () -> String
) {
    private val mutex = Mutex()

    val isOnline: Boolean get() = online()

    /** Pull subs + episode states; merge locally. Call on app open and
     *  connectivity regain. Never throws. */
    suspend fun pull() {
        if (!isOnline) return
        mutex.withLock {
            val (subDocs, epDocs) = api.allDocs()
            if (subDocs.isNotEmpty()) {
                subs.mergeRemote(subDocs.mapNotNull { runCatching { subFromJson(it) }.getOrNull() })
            }
            var adopted = 0
            for (doc in epDocs) {
                val remote = epDocToState(doc) ?: continue
                val local = episodes.get(remote.slug, remote.guid)
                if (local == null) {
                    // never played here — adopt as-is (position persists for
                    // resume; local updatedAt stays empty so a later local
                    // play overwrites cleanly)
                    episodes.adopt(remote)
                    adopted++
                } else if (remote.lastSync > local.lastSync && remote.lastSync > local.updatedAt) {
                    // genuinely newer remote write (another device)
                    val merged = remote.copy(
                        durationMs = if (remote.durationMs > 0) remote.durationMs else local.durationMs
                    )
                    episodes.adopt(merged)
                    adopted++
                } else if (remote.lastSync <= local.lastSync) {
                    // our own push (or stale): nothing
                }
            }
            if (adopted > 0) Unit // (hook for future telemetry)
        }
    }

    /** Push one episode state. Records lastSync on success. Returns the
     *  server updatedAt or null. */
    suspend fun pushEp(state: EpisodeState): String? {
        if (!isOnline) return null
        val at = putEpTimed(state)
        if (at != null) episodes.setLastSync(state.slug, state.guid, at)
        return at
    }

    /** Bulk push (bulk mark played/unplayed): a couple of HTTP round trips
     *  for any number of episodes, then one batched lastSync write. States
     *  that didn't commit keep updatedAt > lastSync, so flushOutdated
     *  retries them on the next app open. Returns the committed count. */
    suspend fun pushEpsBulk(states: List<EpisodeState>): Int {
        if (states.isEmpty() || !isOnline) return 0
        val t0 = android.os.SystemClock.elapsedRealtime()
        val committed = runCatching { api.putEpsBulk(states, deviceName()) }.getOrNull()
        Telemetry.recordSyncPush(android.os.SystemClock.elapsedRealtime() - t0, committed != null)
        val done = committed ?: return 0
        episodes.setAllLastSync(done.map { Triple(it.slug, it.guid, it.updatedAt) })
        return done.size
    }

    /** putEp with the duration + outcome folded into telemetry's in-memory
     *  push counters (one synchronized block; flushed as a rollup). */
    private suspend fun putEpTimed(state: EpisodeState): String? {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val at = api.putEp(state, deviceName())
        Telemetry.recordSyncPush(android.os.SystemClock.elapsedRealtime() - t0, at != null)
        return at
    }

    /** Push a subscription (create/edit/unsubscribe tombstone). */
    suspend fun pushSub(sub: Subscription): Boolean {
        if (!isOnline) return false
        return api.putSub(sub, deviceName()) != null
    }

    /** Push every local episode state whose updatedAt is newer than its
     *  lastSync (i.e. offline-written progress). Called on app open and
     *  connectivity regain. */
    suspend fun flushOutdated() {
        if (!isOnline) return
        mutex.withLock {
            val dirty = episodes.all().filter { it.updatedAt.isNotEmpty() && it.updatedAt > it.lastSync }
            for (state in dirty) {
                if (!online()) break
                val at = putEpTimed(state)
                if (at != null) episodes.setLastSync(state.slug, state.guid, at)
            }
        }
    }

    /** Push every local subscription (bulk initial sync of a fresh device's
     *  subscriptions, or edits made offline). */
    suspend fun flushSubs() {
        if (!isOnline) return
        for (sub in subs.subs.value) {
            if (!online()) break
            api.putSub(sub, deviceName())
        }
    }
}
