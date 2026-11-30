package com.connor.podcasts.data

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local-first stores for subscriptions, feed snapshots, episode playback
 * state, and download records. Everything persists through one
 * SharedPreferences-backed JSON blob per store (same pattern as
 * movie_player's PendingSyncStore): writes are immediate, the network is a
 * best-effort mirror layered on top by [com.connor.podcasts.sync.SyncEngine].
 *
 * Subscriptions and episode states expose [StateFlow]s so Compose screens
 * re-render on change.
 */
class SubsStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("subs", Context.MODE_PRIVATE)

    private val flow = MutableStateFlow(load())
    val subs: StateFlow<List<Subscription>> = flow

    init {
        // One-shot relabel to true-dB gains (Preamp.toTargetGain is now
        // *1000): values saved under the old scale are divided by 10 so
        // loudness is unchanged. updatedAt bumps so the Couch push wins.
        // (Must run AFTER `flow` is initialized — property initializers and
        // init blocks execute in declaration order.)
        if (!prefs.getBoolean(KEY_GAIN_MIGRATED, false)) {
            val current = load()
            if (current.any { it.gainDb != null }) {
                val relabeled = current.map {
                    if (it.gainDb == null) it
                    else it.copy(
                        gainDb = (it.gainDb / 10f).coerceIn(-25f, 25f),
                        updatedAt = nowIso()
                    )
                }
                flow.value = relabeled
                persist(relabeled)
            }
            prefs.edit { putBoolean(KEY_GAIN_MIGRATED, true) }
        }
    }

    fun live(): List<Subscription> = flow.value.filter { !it.deleted }

    fun bySlug(slug: String): Subscription? = live().firstOrNull { it.slug == slug }

    fun upsert(sub: Subscription) {
        val next = (load().filter { it.slug != sub.slug } + sub)
            .sortedBy { it.addedAt }
        flow.value = next
        persist(next)
    }

    fun remove(slug: String) {
        // Tombstone (deleted=true) so the unsubscribe syncs to other devices.
        val next = load().map { if (it.slug == slug) it.copy(deleted = true, updatedAt = nowIso()) else it }
        flow.value = next
        persist(next)
    }

    /** Replace from a sync pull; keeps local as the base and applies remote
     *  last-writer-wins by updatedAt. */
    fun mergeRemote(remote: List<Subscription>) {
        val mine = load().associateBy { it.slug }.toMutableMap()
        for (r in remote) {
            if (r.slug.isBlank() || r.feedUrl.isBlank()) continue
            val local = mine[r.slug]
            if (local == null || r.updatedAt > local.updatedAt) mine[r.slug] = r
        }
        val next = mine.values.sortedBy { it.addedAt }
        flow.value = next
        persist(next)
    }

    private fun load(): List<Subscription> {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList { for (i in 0 until arr.length()) add(subFromJson(arr.getJSONObject(i))) }
        }.getOrDefault(emptyList())
    }

    private fun persist(subs: List<Subscription>) {
        prefs.edit { putString(KEY, JSONArray().apply { subs.forEach { put(it.toJson()) } }.toString()) }
    }

    companion object {
        private const val KEY = "subs"
        private const val KEY_GAIN_MIGRATED = "gainMigratedTrueDb"
    }
}

class EpisodeStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("episodes", Context.MODE_PRIVATE)

    // The states blob is the app's biggest store (months of listening =
    // multi-MB JSON) and it sat on the critical path: parsing it in this
    // constructor blocked every cold start (220ms on the Pixel 8a at ~4.6k
    // states, ~470ms on the AVD; both measured with StartupTrace). The map
    // now parses on a background thread and MERGES into the flow under any
    // entries that landed first, so early writes (a sync adopt racing the
    // load) always win over the stale-on-disk copy, and mutation semantics
    // stay exactly as they were: inline, synchronous, same flow emissions.
    // Reads serve whatever is current: empty until the load lands (~200ms
    // into the launch; UI that depends on states — unplayed counts, the New
    // inbox — fills in via [loaded] instead of blocking the first frame).
    private val storeIo = Executors.newSingleThreadExecutor { r ->
        Thread(r, "episodes-store").apply { isDaemon = true }
    }
    private val flow = MutableStateFlow(emptyMap<String, EpisodeState>())
    val states: StateFlow<Map<String, EpisodeState>> = flow

    /** True once the persisted map is parsed and merged into [states]. */
    val loaded = MutableStateFlow(false)

    // States persist off the main thread (see persist). persist() runs on
    // every state touch — the 5s playback position save, mark-played, sync
    // setLastSync — and the states JSON grows without bound (months of
    // listening = multi-MB): org.json serializing that plus the
    // SharedPreferences memory write took 4s+ on the emulator at ~1k
    // states (telemetry ANR snapshots name this path directly), i.e.
    // recurring multi-hundred-ms freezes every 5s of playback on the
    // phone. The in-memory map + flow stay synchronous; only disk lags a
    // moment behind, same crash-window semantics as apply().
    private val persistPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "episodes-persist").apply { isDaemon = true }
    }
    private val persistQueued = AtomicBoolean(false)

    init {
        storeIo.execute {
            val persisted = load()
            val merged = flow.value.toMutableMap()
            for ((k, v) in persisted) merged.putIfAbsent(k, v)
            flow.value = merged
            loaded.value = true
            // Re-persist the merged map: any pre-load writes skipped their
            // persist (see persist), and one write here covers them plus the
            // loaded state in one disk pass.
            persist()
        }
    }

    fun key(slug: String, guid: String) = "$slug\t$guid"

    fun get(slug: String, guid: String): EpisodeState? = flow.value[key(slug, guid)]

    fun all(): Collection<EpisodeState> = flow.value.values

    fun update(slug: String, guid: String, mutate: (EpisodeState) -> EpisodeState): EpisodeState {
        val current = get(slug, guid) ?: EpisodeState(slug = slug, guid = guid)
        val next = mutate(current).copy(updatedAt = nowIso())
        val map = flow.value.toMutableMap()
        map[key(slug, guid)] = next
        flow.value = map
        persist()
        return next
    }

    /** Batch variant of [update]: mutate many episodes, emit the flow once
     *  and persist once (bulk mark played/unplayed touches thousands of
     *  rows; one JSON rewrite instead of one per row). Returns the new
     *  states. */
    fun updateAll(
        keys: List<Pair<String, String>>,
        mutate: (EpisodeState) -> EpisodeState
    ): List<EpisodeState> {
        if (keys.isEmpty()) return emptyList()
        val map = flow.value.toMutableMap()
        val updated = ArrayList<EpisodeState>(keys.size)
        for ((slug, guid) in keys) {
            val next = mutate(map[key(slug, guid)] ?: EpisodeState(slug = slug, guid = guid))
                .copy(updatedAt = nowIso())
            map[key(slug, guid)] = next
            updated.add(next)
        }
        flow.value = map
        persist()
        return updated
    }

    fun setLastSync(slug: String, guid: String, serverUpdatedAt: String) {
        val current = get(slug, guid) ?: return
        val map = flow.value.toMutableMap()
        map[key(slug, guid)] = current.copy(lastSync = serverUpdatedAt)
        flow.value = map
        persist()
    }

    fun setAllLastSync(entries: List<Triple<String, String, String>>) {
        if (entries.isEmpty()) return
        val map = flow.value.toMutableMap()
        for ((slug, guid, at) in entries) {
            val k = key(slug, guid)
            map[k]?.let { map[k] = it.copy(lastSync = at) }
        }
        flow.value = map
        persist()
    }

    /** Adopt one remote state (another device played further). */
    fun adopt(state: EpisodeState) {
        val map = flow.value.toMutableMap()
        map[key(state.slug, state.guid)] = state
        flow.value = map
        persist()
    }

    /** Batch variant of [adopt]: a pull that finds a whole server-side
     *  history this device never had (1,729 migration docs on 2026-11-27)
     *  must not emit once per doc — every `states` collector re-derives per
     *  emission, and the New inbox rebuilt per emission. One map copy, one
     *  emission, one persist for the whole batch. */
    fun adoptAll(states: List<EpisodeState>) {
        if (states.isEmpty()) return
        val map = flow.value.toMutableMap()
        for (state in states) map[key(state.slug, state.guid)] = state
        flow.value = map
        persist()
    }

    private fun load(): Map<String, EpisodeState> {
        val raw = prefs.getString(KEY, null) ?: return emptyMap()
        return runCatching {
            val arr = JSONArray(raw)
            buildMap {
                for (i in 0 until arr.length()) {
                    val s = episodeStateFromJson(arr.getJSONObject(i))
                    put(key(s.slug, s.guid), s)
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun persist() {
        // Pre-load writes must NOT hit disk: flow.value is only the early
        // partial map then, and persisting it would shrink the blob (and a
        // crash before the merge would lose the rest for good). The merge
        // task persists the full map once loaded; bursts coalesce below.
        if (!loaded.value) return
        persistQueued.set(true)
        persistPool.execute {
            // Only the first task of a burst serializes: it reads the
            // CURRENT store contents, so one write covers every update
            // that landed while it was queued. Updates arriving during
            // the write re-arm the flag and enqueue another task, so
            // nothing is lost; redundant tasks no-op in microseconds.
            if (!persistQueued.compareAndSet(true, false)) return@execute
            val json = JSONArray().apply {
                flow.value.values.forEach { put(it.toJson()) }
            }.toString()
            prefs.edit { putString(KEY, json) }
        }
    }

    companion object {
        private const val KEY = "states"
    }
}

/** Parsed feeds cached to filesDir so the episode list renders offline. */
class FeedCache(context: Context) {
    private val dir = context.applicationContext.filesDir.resolve("feeds").apply { mkdirs() }
    private val mem = java.util.concurrent.ConcurrentHashMap<String, FeedSnapshot>()

    // Feed snapshots are the other cold-start blocker: each is a full RSS
    // archive serialized to JSON (the big ones are MBs), and screens used to
    // read them synchronously in composition — ~13 cold file reads + org.json
    // parses on the main thread before the first frame. [loadAsync] parses on
    // a background loader and bumps [version]; startup renders rows without
    // snapshots and fills counts/artwork as bumps arrive, which also warms
    // [mem] for every later synchronous reader (podcast pages, queue, New).
    private val loader = Executors.newSingleThreadExecutor { r ->
        Thread(r, "feeds-load").apply { isDaemon = true }
    }
    private val loading = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )
    // Slugs whose file has been read (or found missing) by loadAsync/put.
    // Lets a peek-only reader tell "the loader has not got to it yet"
    // from "there is no cache" without touching the disk (see isPending).
    private val attempted = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )
    private val _version = MutableStateFlow(0)
    /** Bumps whenever a snapshot lands in memory ([loadAsync] or [put]), or
     *  a load attempt finds no file. */
    val version: StateFlow<Int> = _version

    /** Memory hit, else a synchronous disk read + parse. Only call from a
     *  background thread (or after [loadAsync] confirmed the snapshot is
     *  warm) — this is exactly the disk read StrictMode used to flag.
     *  [feedFromJson] re-parses on every miss, so callers should prefer
     *  mem hits; the background loader guarantees them after startup.
     *  NEVER from a path that can run several at once: each cold parse
     *  holds ~1.3x the file size in transient objects, and a screen that
     *  fanned these out across Dispatchers.Default at cold start is what
     *  OOM'd the New page (see NewInboxModel). */
    fun get(slug: String): FeedSnapshot? = mem[slug] ?: runCatching {
        val f = dir.resolve("$slug.json")
        if (f.isFile) readFeed(f).also { mem[slug] = it; attempted.add(slug) } else null
    }.getOrNull()

    /** Memory hit only — no disk read. UI composition paths use this (a
     *  miss pairs with [loadAsync] + observing [version]) so composing a
     *  screen can never block on a feed file. */
    fun peek(slug: String): FeedSnapshot? = mem[slug]

    /** True when [peek] misses AND the loader has not yet read (or found
     *  missing) this slug's file: the snapshot is still to come and a
     *  [version] bump will follow. False for a warm snapshot and for a cache
     *  the loader already found absent (a new subscription whose first
     *  fetch has not landed). Memory only. */
    fun isPending(slug: String): Boolean =
        !mem.containsKey(slug) && !attempted.contains(slug)

    /** Snapshot from memory, triggering + awaiting a background load on a
     *  miss (bounded — cold starts on a watch can race the loader). Safe
     *  from any thread, never blocks a caller on main. For non-UI
     *  resolvers like the media session's playback resumption; UI paths
     *  use [peek]/[loadAsync]/[version]. */
    suspend fun getOrLoad(slug: String): FeedSnapshot? {
        mem[slug]?.let { return it }
        loadAsync(slug)
        withTimeoutOrNull(1500) {
            version.first { mem[slug] != null }
        }
        return mem[slug]
    }

    /** Warm [mem] for [slug] off the caller's thread; bumps [version] when
     *  done (idempotent while in flight). */
    fun loadAsync(slug: String) {
        if (mem.containsKey(slug) || !loading.add(slug)) return
        loader.execute {
            try {
                val f = dir.resolve("$slug.json")
                if (f.isFile) {
                    val t0 = android.os.SystemClock.uptimeMillis()
                    val bytes = f.length()
                    runCatching { readFeed(f) }.getOrNull()
                        ?.let {
                            mem[slug] = it
                            if (com.connor.podcasts.BuildConfig.DEBUG) android.util.Log.d(
                                "StartupTrace", "feed $slug ${bytes / 1000}KB ${it.episodes.size}ep +${android.os.SystemClock.uptimeMillis() - t0}ms"
                            )
                        }
                }
            } finally {
                attempted.add(slug)
                loading.remove(slug)
                _version.value = _version.value + 1
            }
        }
    }

    fun put(slug: String, snapshot: FeedSnapshot) {
        mem[slug] = snapshot
        runCatching {
            val tmp = dir.resolve("$slug.json.tmp")
            tmp.writeText(snapshot.toJson().toString())
            tmp.renameTo(dir.resolve("$slug.json"))
        }
        attempted.add(slug)
        _version.value = _version.value + 1
    }
}

enum class DownloadState { QUEUED, RUNNING, PAUSED, DONE, FAILED }

data class DownloadRecord(
    val slug: String,
    val guid: String,
    val state: DownloadState = DownloadState.QUEUED,
    val bytes: Long = 0,
    val totalBytes: Long = 0,
    /** Relative file name under the Podcasts dir, e.g. "slug/guid.m4a". */
    val fileName: String = "",
    /** Enclosure URL, persisted so a download can resume after process
     *  death / reboot without resolving the feed again. Blank on records
     *  written before v310 (filled in on the next manual retry). */
    val enclosureUrl: String = "",
    /** Last ETag seen for the enclosure; sent as If-Range on resume so a
     *  changed file is never spliced onto a stale partial. */
    val etag: String? = null,
    val error: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis()
)

class DownloadStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("downloads", Context.MODE_PRIVATE)

    private val flow = MutableStateFlow(load())
    val records: StateFlow<Map<String, DownloadRecord>> = flow

    fun key(slug: String, guid: String) = "$slug\t$guid"

    fun get(slug: String, guid: String): DownloadRecord? = flow.value[key(slug, guid)]

    fun upsert(record: DownloadRecord) {
        val map = flow.value.toMutableMap()
        map[key(record.slug, record.guid)] = record
        flow.value = map
        persist(map)
    }

    fun remove(slug: String, guid: String) {
        val map = flow.value.toMutableMap()
        if (map.remove(key(slug, guid)) != null) {
            flow.value = map
            persist(map)
        }
    }

    private fun load(): Map<String, DownloadRecord> {
        val raw = prefs.getString(KEY, null) ?: return emptyMap()
        return runCatching {
            val arr = JSONArray(raw)
            buildMap {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val rec = DownloadRecord(
                        slug = o.optString("slug"),
                        guid = o.optString("guid"),
                        state = runCatching { DownloadState.valueOf(o.optString("state")) }
                            .getOrDefault(DownloadState.QUEUED),
                        bytes = o.optLong("bytes"),
                        totalBytes = o.optLong("totalBytes"),
                        fileName = o.optString("fileName"),
                        enclosureUrl = o.optString("enclosureUrl"),
                        etag = if (o.isNull("etag")) null else o.optString("etag"),
                        error = if (o.isNull("error")) null else o.optString("error"),
                        updatedAtMs = o.optLong("updatedAtMs")
                    )
                    put(key(rec.slug, rec.guid), rec)
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun persist(map: Map<String, DownloadRecord>) {
        val arr = JSONArray()
        map.values.forEach { r ->
            arr.put(JSONObject().apply {
                put("slug", r.slug); put("guid", r.guid); put("state", r.state.name)
                put("bytes", r.bytes); put("totalBytes", r.totalBytes)
                put("fileName", r.fileName)
                put("enclosureUrl", r.enclosureUrl)
                put("etag", r.etag ?: JSONObject.NULL)
                put("error", r.error ?: JSONObject.NULL)
                put("updatedAtMs", r.updatedAtMs)
            })
        }
        prefs.edit { putString(KEY, arr.toString()) }
    }

    companion object {
        private const val KEY = "downloads"
    }
}
