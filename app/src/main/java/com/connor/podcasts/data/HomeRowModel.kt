package com.connor.podcasts.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** What one subscriptions-list row shows beyond its title: cover art URL,
 *  total matching episodes, and how many are unplayed. */
data class HomeRowInfo(
    val coverUrl: String? = null,
    val episodeCount: Int = 0,
    val unplayed: Int = 0
)

/**
 * Cache-first subscriptions-list model: episode counts, unplayed counts and
 * cover URLs derived OFF the main thread.
 *
 * Cold start used to read + org.json-parse every feed-cache file and count
 * thousands of episodes per row inside composition — per-row StrictMode
 * DiskReadViolations, ~1.9s on the Pixel 8a and multiples of that on the AVD
 * between tap and a populated list. Rows now render instantly from the
 * subscriptions store (title + lettered artwork placeholder); [rows] fills
 * in counts and cover URLs as the episode states finish loading and the
 * background loader parses each feed — render last known state, refresh
 * behind it.
 *
 * Kicking the loader from here warms [FeedCache]'s memory cache for every
 * live subscription, so podcast pages, the New inbox and the queue read
 * their snapshots from memory afterwards instead of re-reading files on
 * main. The loader is the only parser (the rows `peek`); nothing here
 * reads a feed file.
 *
 * Recomputes when subscriptions change, when any feed lands, or (debounced —
 * playback saves positions into the states map every 5s) when episode
 * states change. Each pass is a linear scan over cached lists: microseconds
 * per episode, never on the caller's thread.
 */
@kotlinx.coroutines.FlowPreview
class HomeRowModel(
    private val scope: CoroutineScope,
    subs: StateFlow<List<Subscription>>,
    private val episodes: EpisodeStore,
    private val feeds: FeedCache
) {
    private val _rows = MutableStateFlow<Map<String, HomeRowInfo>>(emptyMap())
    val rows: StateFlow<Map<String, HomeRowInfo>> = _rows

    init {
        scope.launch {
            // Kick the feed loader for every live subscription immediately:
            // warm memory ASAP so early taps never race a cold cache
            // (serial on FeedCache's loader thread, version bumps as each
            // lands). Counts still wait for the states load below.
            val live = subs.value.filter { !it.deleted && !it.archived }
            for (sub in live) feeds.loadAsync(sub.slug)
            // Counts read the finished flags: hold everything until the
            // states blob is parsed, so rows never flash "all unplayed"
            // against an empty states map.
            episodes.loaded.first { it }
            combine(subs, episodes.states, feeds.version) { s, _, _ -> s }
                .debounce(DEBOUNCE_MS)
                .collectLatest { subsList ->
                    val statesMap = episodes.states.value
                    val out = HashMap<String, HomeRowInfo>(subsList.size)
                    for (sub in subsList) {
                        if (sub.deleted || sub.archived) continue
                        // Memory only. `feeds.get` here was a second
                        // synchronous parser on a Default worker, racing the
                        // serial loader over the same cold multi-MB files
                        // at every cold start (a core of CPU and ~1.3x a
                        // feed in transient memory the New page then also
                        // needed — the v305 OOM's neighbourhood). The loader
                        // is the one parser; its version bump re-runs us.
                        val snapshot = feeds.peek(sub.slug)
                        if (snapshot == null) {
                            // Not warm yet: ask the loader (only while it has
                            // not already read this file — a subscription
                            // with no cache must not loop load/bump/re-run);
                            // this pass omits its row info and the version
                            // bump re-runs us.
                            if (feeds.isPending(sub.slug)) feeds.loadAsync(sub.slug)
                            continue
                        }
                        var count = 0
                        var unplayed = 0
                        for (ep in snapshot.episodes) {
                            if (!ep.matchesContentFilter(sub)) continue
                            count++
                            if (statesMap[episodes.key(sub.slug, ep.guid)]?.finished != true) unplayed++
                        }
                        out[sub.slug] = HomeRowInfo(snapshot.coverUrl, count, unplayed)
                    }
                    _rows.value = out
                }
        }
    }

    companion object {
        private const val DEBOUNCE_MS = 200L
    }
}
