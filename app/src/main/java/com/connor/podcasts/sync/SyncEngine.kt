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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** The outcome of one [SyncEngine.pull]. `error` non-null = the pull RAN
 *  and failed (the raw failure, also in [SyncEngine.lastPullError]).
 *  `skippedReason` non-null = the pull never ran: a gate (offline / sync
 *  disabled) stopped it before any network call, nothing was adopted and
 *  nothing will be retried by this call. Both null = ran and merged.
 *
 *  The distinction is load-bearing: pull() used to return a bare null for
 *  both "merged clean" and "skipped", so a device with sync silently
 *  disabled showed "Sync pull: OK" in the settings import while adopting
 *  nothing — indistinguishable from a clean pull of an empty server
 *  (the 2026-12-22 zero-subscriptions bug). */
data class PullResult(
    val error: String? = null,
    val skippedReason: String? = null
)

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
 *    session is never rewound by a stale server doc. When it does win, the
 *    doc's flags (finished, starred) adopt wholesale while the playhead
 *    keeps the further of the two positions (further-position-wins).
 *  - The shared `folders:state` doc (folders, assignments, home and
 *    folder orders) publishes/consumes through [FolderStateSync],
 *    pulled here alongside the player doc.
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
    private val deviceName: () -> String,
    /** Why sync is gated right now, for the pull-skip report (the engine
     *  only sees the boolean; the wiring knows which gate closed). Null =
     *  generic "offline" wording. */
    private val offlineReason: () -> String? = { null }
) {
    private val mutex = Mutex()

    /** The raw error from the most recent failed pull (HTTP status and
     *  body, or the transport exception), shown verbatim in the Settings
     *  sync section. Null when the last pull succeeded, or none has run.
     *  A failed pull adopts nothing: the local library stays exactly as
     *  it was. */
    private val _lastPullError = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val lastPullError: kotlinx.coroutines.flow.StateFlow<String?> = _lastPullError

    /** Wired by App: the shared player:state publisher/consumer. Its
     *  onPulled runs at the END of a pull, after the ep docs reconciled, so
     *  a restore of the remote current pointer reads fresh positions. */
    var playerSync: PlayerStateSync? = null

    /** Wired by App: the shared folders:state publisher/consumer. Its
     *  onPulled runs at the END of a pull, alongside the player doc. */
    var folderSync: FolderStateSync? = null

    val isOnline: Boolean get() = online()

    /** GET one ep doc from the server (the before-play reconcile). */
    suspend fun fetchEpDoc(slug: String, guid: String): JSONObject? {
        if (!isOnline) return null
        return api.fetchEpDoc(slug, guid)
    }

    /** Pull subs + episode states + the shared player:state; merge locally.
     *  Call on app open, foreground, and connectivity regain. Never throws.
     *  Returns the outcome: ran-and-failed (error), skipped-by-a-gate
     *  (skippedReason), or ran-and-merged (both null). A failed pull
     *  records the error in [lastPullError] and adopts nothing; a skipped
     *  pull adopts nothing too, and says so. */
    suspend fun pull(): PullResult {
        if (!isOnline) return PullResult(skippedReason = offlineReason() ?: "sync offline")
        return mutex.withLock {
            // The reconcile guards below read the local states; against a
            // store that is still parsing its blob every doc reads as
            // "never played here" and gets adopted — and a pre-load adopt
            // wins over the persisted local state in the store's merge
            // (v306 bench: "adopted 4995" on runs where the fixture server
            // answered before the parse). Wait for the load first; it is
            // the app-open pull, never on a hot path.
            episodes.loaded.first { it }
            val t0 = android.os.SystemClock.uptimeMillis()
            val snapshot = api.allDocs()
            snapshot.error?.let { err ->
                _lastPullError.value = err
                return@withLock PullResult(error = err)
            }
            _lastPullError.value = null
            val (subDocs, epDocs, playerDoc, foldersDoc) = snapshot
            val fetchedMs = android.os.SystemClock.uptimeMillis() - t0
            if (subDocs.isNotEmpty()) {
                subs.mergeRemote(subDocs.mapNotNull { runCatching { subFromJson(it) }.getOrNull() })
            }
            // Collect first, adopt once: every `states` collector re-derives
            // per emission (home counts, the New inbox), and a first pull of
            // a merged server history is over a thousand docs — one
            // emission per doc was a burst that restarted the New inbox
            // build per adopted state (the v306 OOM, see NewInboxModel).
            val toAdopt = ArrayList<EpisodeState>()
            for (doc in epDocs) {
                val remote = epDocToState(doc) ?: continue
                val local = episodes.get(remote.slug, remote.guid)
                if (local == null) {
                    // never played here — adopt as-is (position persists for
                    // resume; local updatedAt stays empty so a later local
                    // play overwrites cleanly)
                    toAdopt.add(remote)
                } else if (remote.lastSync > local.lastSync && remote.lastSync > local.updatedAt) {
                    // genuinely newer remote write (another device). The doc's
                    // flags (finished, starred) are last-writer-wins at the
                    // doc level, so they adopt; the PLAYHEAD alone is guarded
                    // by further-position-wins (the sync contract's clash
                    // rule): a remote doc newer than local still may not
                    // rewind the playhead below what this device reached —
                    // another device paused earlier (or starred an episode
                    // this one is halfway through) does not pull this device
                    // back. The local write re-pushes with a fresh timestamp,
                    // so the server converges to the furthest position either
                    // way, and without the floor a star push from a device
                    // that never played the episode (positionMs 0) would
                    // clobber the listening device's position on its next
                    // pull.
                    toAdopt.add(
                        remote.copy(
                            durationMs = if (remote.durationMs > 0) remote.durationMs else local.durationMs,
                            positionMs = maxOf(remote.positionMs, local.positionMs)
                        )
                    )
                } else if (remote.lastSync <= local.lastSync) {
                    // our own push (or stale): nothing
                }
            }
            episodes.adoptAll(toAdopt)
            if (com.connor.podcasts.BuildConfig.DEBUG) android.util.Log.d(
                "StartupTrace", "sync pull +${android.os.SystemClock.uptimeMillis() - t0}ms (fetch ${fetchedMs}ms, ${epDocs.size} docs, adopted ${toAdopt.size})"
            )
            playerSync?.onPulled(playerDoc)
            folderSync?.onPulled(foldersDoc)
            PullResult()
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
