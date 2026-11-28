package com.connor.podcasts.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/** One inbox row: which feed, which unstarted/unfinished item inside it.
 *  `ts` is the parsed pubDate (epoch ms), computed once during the list
 *  build so rows never re-parse pubDate on recomposition. */
data class NewEntry(
    val sub: Subscription,
    val snapshot: FeedSnapshot?,
    val episode: Episode,
    val state: EpisodeState?,
    val ts: Long
)

/** The built inbox: every unfinished episode published inside the window, *  newest first, plus how many live subscriptions' feed caches were still
 *  cold when it was built ([pending] > 0 means the list may still grow —
 *  the loader bumps FeedCache.version as each one lands and this rebuilds).
 *
 *  Null (the model's state before the first build) means "nothing known
 *  yet": the screen shows its loading shell rather than a wrong "No new
 *  episodes". */
data class NewInbox(
    val entries: List<NewEntry> = emptyList(),
    val pending: Int = 0
)

/** Rows rendered by the inbox: the full list is kept (chip counts, the
 *  "Newest N of M" header) and the LazyColumn takes this many. */
const val MAX_NEW_EPISODES = 100

/** "New" means published within this window; older episodes stay on the
 *  podcast's own screen. */
val NEW_WINDOW_MS: Long = 7L * 24 * 60 * 60 * 1000

/** Epoch ms per raw pubDate string, parsed once and reused across rebuilds.
 *  parseDateMs is OffsetDateTime.parse with an RFC-1123 fallback: ~5µs an
 *  episode on the phone, a lot more in a cold, still-interpreted process.
 *  The inbox walks every episode of every feed (~13k on the large library),
 *  so the first build pays the parses and every later one is a map lookup.
 *
 *  [SHARED] is process-wide on purpose: reopening New is a common flow and
 *  the pubDates of a feed never change between refreshes, so the second
 *  open parses nothing. Synchronized, so any thread may use it (the
 *  builds themselves still run one at a time per [NewInboxModel]). */
class DateCache {
    private val map = HashMap<String, Long>()

    @Synchronized
    fun ts(pubDate: String?): Long {
        if (pubDate == null) return 0L
        return map.getOrPut(pubDate) { parseDateMs(pubDate) ?: 0L }
    }

    companion object {
        val SHARED = DateCache()
    }
}

/**
 * Cache-first model behind the New inbox (AntennaPod-style: unfinished
 * episodes from the last 7 days across all subscriptions, newest first) —
 * the same shape as [HomeRowModel]: derived OFF the main thread, from
 * memory, and re-keyed on what it reads.
 *
 * Why this exists (2026-11-27, v305): the screen used to build the inbox in
 * a `LaunchedEffect(subs, states, excluded)` whose body had no cancellation
 * point and called `FeedCache.get` — a synchronous disk read + org.json
 * parse of a feed cache that can be 5 MB. Two things turned that into a
 * crash on the large library:
 *
 *  - Every emission of the states flow restarted the effect, and a pull
 *    that adopts a server-side history emits once PER adopted state (1,729
 *    migration docs on 2026-11-27). Each restart queued another
 *    non-cancellable full build on Dispatchers.Default: ~1,700 builds over
 *    ~13k episodes each, i.e. a minute of backlog before the one that
 *    finally rendered.
 *  - While the loader was still warming the caches, each of those builds
 *    parsed the cold multi-MB feed files itself, up to eight at a time (one
 *    per core) on top of the serial loader — the heap hit the 256 MB growth
 *    limit and the process died (three OutOfMemoryError crashes in
 *    telemetry, no new_screen_open from any of them).
 *
 * This model is one coroutine per open screen: it waits for the states
 * load, then `combine(subs, states, exclusions, feed version).conflate()`
 * into ONE build at a time. A build always runs to completion and
 * publishes (the list fills in with every feed the loader lands); emissions
 * that arrive meanwhile collapse to the latest and run as one more build
 * after it — never a backlog, and never a walk thrown away half-done
 * (`collectLatest` restarted the build at each of the loader's 27 bumps
 * faster than a cold, interpreted walk could finish: the first complete
 * inbox came 5-19 s after the screen composed, v305 bench). Builds read
 * `peek` only: a cold cache counts as [NewInbox.pending] and gets
 * `loadAsync`, and the version bump when it lands runs the next build.
 * First content therefore waits on one walk of whatever is warm: the chip
 * row and those rows render within a frame or two of the tap, and the
 * list fills as the loader lands the rest. The loops keep yield /
 * ensureActive checkpoints, so leaving the screen cancels promptly.
 */
class NewInboxModel(
    scope: CoroutineScope,
    private val subs: StateFlow<List<Subscription>>,
    private val episodes: EpisodeStore,
    excluded: StateFlow<Set<String>>,
    private val feeds: FeedCache,
    private val windowMs: Long = NEW_WINDOW_MS,
    private val now: () -> Long = System::currentTimeMillis,
    private val dates: DateCache = DateCache.SHARED,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private var builds = 0 // debug trace counter (StartupTrace "new inbox build #n")
    private val _inbox = MutableStateFlow<NewInbox?>(null)
    /** The current inbox, or null until the first build lands. */
    val inbox: StateFlow<NewInbox?> = _inbox

    init {
        scope.launch(dispatcher) {
            // Hold the first build until the persisted states are parsed:
            // against an empty map every episode reads as unfinished and
            // the list would flash finished episodes (HomeRowModel's rule).
            episodes.loaded.first { it }
            combine(subs, episodes.states, excluded, feeds.version) { s, st, ex, _ ->
                Key(s, st, ex)
            }.conflate().collect { (s, st, ex) ->
                val n = ++builds
                val t0 = if (DEBUG) android.os.SystemClock.uptimeMillis() else 0L
                val inbox = build(s, st, ex)
                if (DEBUG) android.util.Log.d(
                    "StartupTrace",
                    "new inbox build #$n +${android.os.SystemClock.uptimeMillis() - t0}ms count=${inbox.entries.size} pending=${inbox.pending}"
                )
                _inbox.value = inbox
            }
        }
    }

    private data class Key(val subs: List<Subscription>, val states: Map<String, EpisodeState>, val excluded: Set<String>)

    /** One build. Suspend-only cancellation points; reads [FeedCache.peek],
     *  never the file. */
    private suspend fun build(
        subs: List<Subscription>,
        states: Map<String, EpisodeState>,
        excluded: Set<String>
    ): NewInbox {
        val live = applyNewExclusion(subs, excluded)
        val cutoffMs = now() - windowMs
        val out = ArrayList<NewEntry>(256)
        var pending = 0
        for (sub in live) {
            currentCoroutineContext().ensureActive()
            val snapshot = feeds.peek(sub.slug)
            if (snapshot == null) {
                // Cold cache: the loader parses it (one file at a time, on
                // its own thread); the version bump re-runs this build. A
                // cache with no load attempted (and none in flight) is
                // still to come; one that was attempted and found nothing
                // (new subscription, failed first fetch) has nothing.
                if (feeds.isPending(sub.slug)) {
                    feeds.loadAsync(sub.slug)
                    pending++
                }
                continue
            }
            var seen = 0
            for (ep in snapshot.episodes) {
                if (!ep.matchesContentFilter(sub)) continue
                // Episodes published while the podcast was archived never
                // enter the inbox (they stay on the podcast page) — the
                // archive window recorded them.
                if (isNewHiddenFor(sub, ep.guid)) continue
                val state = states[episodes.key(sub.slug, ep.guid)]
                if (state?.finished == true) continue
                val ts = dates.ts(ep.pubDate)
                if (ts >= cutoffMs) out.add(NewEntry(sub, snapshot, ep, state, ts))
                // A 2,500-episode feed is ~50 ms of hash lookups; give a
                // newer emission a chance to cancel mid-feed too.
                if (++seen % 1024 == 0) currentCoroutineContext().ensureActive()
            }
            yield()
        }
        out.sortWith(compareByDescending<NewEntry> { it.ts })
        return NewInbox(out, pending)
    }

    private companion object {
        private val DEBUG = com.connor.podcasts.BuildConfig.DEBUG
    }
}
