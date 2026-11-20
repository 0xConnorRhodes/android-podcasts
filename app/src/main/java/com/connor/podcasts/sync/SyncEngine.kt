package com.connor.podcasts.sync

import com.connor.podcasts.data.EpisodeState
import com.connor.podcasts.data.EpisodeStore
import com.connor.podcasts.data.SubsStore
import com.connor.podcasts.data.nowIso
import com.connor.podcasts.net.SyncBackend
import com.connor.podcasts.net.epDocToState
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.data.subFromJson
import com.connor.podcasts.telemetry.Telemetry
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * Cross-device sync over CouchDB (`podcasts-sync`), local-first:
 *
 *  - Subscriptions (`sub:` docs) merge last-writer-wins by updatedAt; local
 *    unsubs are tombstoned so they propagate.
 *  - Episode progress (`ep:` docs) push on pause + periodically while
 *    playing, and pull on app open. A pulled state only overrides local when
 *    the remote `updatedAt` beats BOTH the local lastSync and the local
 *    updatedAt — the reconcile guard from the v1 podcast_player data-loss
 *    incident: recording lastSync after every successful push AND pull means
 *    this device's own pushes never read as "newer remote", so an offline
 *    session is never rewound by a stale server doc — AND the remote
 *    position is not behind the local one (further-position-wins).
 *  - The shared `player:state` doc (queue, current pointer, speed,
 *    exclusions, view state) publishes/consumes through
 *    [PlayerStateSync], pulled here after the ep docs so a restore of the
 *    remote current pointer sees reconciled positions.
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

    /** Wired by App: the shared player:state publisher/consumer. Its
     *  onPulled runs at the END of a pull, after the ep docs reconciled, so
     *  a restore of the remote current pointer reads fresh positions. */
    var playerSync: PlayerStateSync? = null

    val isOnline: Boolean get() = online()

    /** GET one ep doc from the server (the before-play reconcile). */
    suspend fun fetchEpDoc(slug: String, guid: String): JSONObject? {
        if (!isOnline) return null
        return api.fetchEpDoc(slug, guid)
    }

    /** Pull subs + episode states + the shared player:state; merge locally.
     *  Call on app open, foreground, and connectivity regain. Never throws. */
    suspend fun pull() {
        if (!isOnline) return
        mutex.withLock {
            val (subDocs, epDocs, playerDoc) = api.allDocs()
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
                } else if (remote.lastSync > local.lastSync && remote.lastSync > local.updatedAt &&
                    // Further-position-wins (the sync contract's clash rule):
                    // a remote doc newer than local still may not rewind the
                    // playhead below what this device reached — another
                    // device paused earlier (or marked played later) does
                    // not pull this device back. The local write re-pushes
                    // with a fresh timestamp, so the server converges to
                    // the furthest position either way.
                    remote.positionMs >= local.positionMs
                ) {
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
            playerSync?.onPulled(playerDoc)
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
