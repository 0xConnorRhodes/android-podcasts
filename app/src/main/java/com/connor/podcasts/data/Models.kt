package com.connor.podcasts.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** A subscribed podcast feed. Mirrors the CouchDB `sub:<slug>` doc. */
data class Subscription(
    val slug: String,
    val title: String,
    val feedUrl: String,
    /** "rss" = public feed; "yt" = private api /feeds feed (video channel). */
    val source: String = "rss",
    val autoDownload: Boolean = false,
    /** Per-podcast preamp override in dB (null = follow the global default). */
    val gainDb: Float? = null,
    /** Episode content filter: case-insensitive substring; blank = off.
     *  Syncs on the sub doc like autoDownload/gainDb. */
    val filterText: String = "",
    /** "show" = keep only episodes matching filterText; "hide" = drop matches. */
    val filterMode: String = "show",
    /** Where filterText must appear: "title", "notes" (show notes), "either". */
    val filterField: String = "title",
    /** Seconds skipped automatically at the start of every new episode of
     *  this podcast (intro skip). 0 = off. Syncs on the sub doc like
     *  autoDownload/gainDb. See player/SkipPolicy. */
    val skipFirstSec: Int = 0,
    /** Seconds skipped automatically at the end of every episode of this
     *  podcast (outro skip): playback finishes and advances this many
     *  seconds before the true end. 0 = off. */
    val skipLastSec: Int = 0,
    val addedAt: String = Instant.now().toString(),
    val updatedAt: String = Instant.now().toString(),
    /** Tombstone for cross-device unsubscribe sync. */
    val deleted: Boolean = false,
    /** Parked: not updated automatically, hidden from the subscriptions
     *  list and the New inbox, but everything else (episodes, played
     *  state, positions, downloads, queue entries) stays exactly as it
     *  was. Syncs on the sub doc like every other subscription flag.
     *  The web player reads it and hides the podcast the same way; it
     *  has no archive management of its own. */
    val archived: Boolean = false,
    /** When the current archive window started (set on archive). Kept
     *  after unarchive until the first refresh of the live podcast
     *  closes the window: episodes published in (archivedAt, that
     *  refresh] never enter the New inbox, so unarchiving does not dump
     *  a pile of stale "new" episodes. Cleared by that refresh. */
    val archivedAt: String? = null,
    /** Episode guids recorded as published while archived (per the
     *  archivedAt window). They stay off the New inbox forever — they
     *  remain visible on the podcast page itself — even across later
     *  archive cycles. Syncs on the sub doc with [archived]. */
    val newHiddenGuids: Set<String> = emptySet()
)

/** One feed item, as parsed from RSS. */
data class Episode(
    val guid: String,
    val title: String,
    val pubDate: String? = null,
    val durationSec: Long? = null,
    val enclosureUrl: String,
    val enclosureType: String? = null,
    val sizeBytes: Long? = null,
    /** Show notes: content:encoded, else itunes:summary, else description.
     *  May contain HTML; display through [android.text.Html]. */
    val description: String? = null,
    /** Podcasting 2.0 chapters sidecar (<podcast:chapters url=...>), if the
     *  episode ships one. Null = fall back to ID3 chapters in the media. */
    val chaptersUrl: String? = null
)

/** One chapter of an episode. [endMs] is exclusive and may be null when the
 *  sidecar doesn't provide it (filled from the next chapter at parse time). */
data class Chapter(
    val title: String,
    val startMs: Long,
    val endMs: Long? = null
)

/** Parsed feed snapshot cached on disk per slug. */
data class FeedSnapshot(
    val title: String,
    val coverUrl: String? = null,
    val episodes: List<Episode>,
    val fetchedAtMs: Long = System.currentTimeMillis()
)

/** Local playback state for one episode (slug+guid). Authoritative: network
 *  sync is a best-effort mirror (see sync/SyncEngine). */
data class EpisodeState(
    val slug: String,
    val guid: String,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val speed: Float = 1f,
    val finished: Boolean = false,
    /** ISO timestamp of the last local write to this state. */
    val updatedAt: String = "",
    /** Server `updatedAt` at the last successful push OR pull — the reconcile
     *  guard. Own pushes update it, so they never read as "newer remote". */
    val lastSync: String = ""
)

/** Stable per-subscription id from a feed URL. For /feeds feeds this is the
 *  channel slug from the path; for public feeds it is host + first path
 *  segment, which is unique in practice and readable in sync docs. */
fun slugFromFeedUrl(url: String): String {
    val clean = url.substringBefore('?').substringBefore('#')
    val host = Regex("//([^/]+)/").find("$clean/")?.groupValues?.get(1) ?: "feed"
    val feeds = Regex("/feeds/([^./]+)\\.xml").find(clean)
    if (feeds != null) return feeds.groupValues[1]
    val firstSeg = Regex("//[^/]+/([^./]+)").find(clean)?.groupValues?.get(1) ?: ""
    val raw = if (firstSeg.isBlank()) host else "$host-$firstSeg"
    return raw.lowercase().replace(Regex("[^a-z0-9_-]+"), "_").trim('_').take(64)
}

/** Effective preamp gain in dB for a subscription: per-podcast override or
 *  the global default. */
fun effectiveGainDb(sub: Subscription?, defaultGainDb: Float): Float =
    sub?.gainDb ?: defaultGainDb

/** The session gain a stored subscription write must leave playing: the
 *  same value an episode load derives from the written state, but only
 *  when the write targets the loaded podcast (other podcasts' writes
 *  change nothing audible). The player derives the gain solely on episode
 *  load, so updateSubscription pushes this for every write path — Use
 *  default, either screen's slider — and no path can diverge from a
 *  load. Returns null when there is nothing to push. */
fun sessionGainAfterSubWrite(
    sub: Subscription,
    defaultGainDb: Float,
    loadedSlug: String?
): Float? =
    if (sub.slug == loadedSlug) effectiveGainDb(sub, defaultGainDb) else null

/** True when [episode] passes [sub]'s content filter (case-insensitive
 *  substring in the chosen field). Blank filter text or a null sub means
 *  everything passes. Applied at display/auto-download time only — the
 *  feed cache keeps every episode, so loosening the filter brings hidden
 *  ones back with no refetch. */
fun Episode.matchesContentFilter(sub: Subscription?): Boolean {
    val s = sub ?: return true
    val needle = s.filterText.trim()
    if (needle.isEmpty()) return true
    val haystack = when (s.filterField) {
        "notes" -> description.orEmpty()
        "either" -> title + "\n" + description.orEmpty()
        else -> title
    }
    val hit = haystack.contains(needle, ignoreCase = true)
    return if (s.filterMode == "hide") !hit else hit
}

fun nowIso(): String = Instant.now().toString()

/**
 * Transport URL for an enclosure: podcast CDNs still advertise plain-http
 * enclosure URLs (e.g. podtrac redirect trackers), and the app's network
 * security config blocks cleartext outside loopback — which killed every
 * download from such feeds. Upgrade http to https; virtually every CDN
 * (podtrac included) serves the redirect + file over https. Loopback stays
 * http (e2e fixtures via adb reverse).
 */
fun enclosureTransportUrl(url: String): String {
    if (!url.startsWith("http://")) return url
    val host = (Regex("^http://([^/]+)").find(url)?.groupValues?.get(1) ?: "")
        .substringBefore(':')
    if (host == "127.0.0.1" || host == "localhost") return url
    return "https://" + url.removePrefix("http://")
}

/** Parse an ISO-ish timestamp to epoch millis, tolerating RFC-822 pubDates. */
fun parseDateMs(raw: String?): Long? {
    raw ?: return null
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    try {
        return OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
    }
    return try {
        DateTimeFormatter.RFC_1123_DATE_TIME.parse(trimmed, OffsetDateTime::from)
            .toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        null
    }
}

/** Per-podcast episode list sort order. "newest" / "oldest" order by
 *  parsed pubDate; episodes without a parsable date sink to the bottom in
 *  either direction; ties keep feed order (stable sort). Any other value
 *  (null = never chosen for this podcast) keeps the feed's own document
 *  order, the historical default. Timestamps come from [ts], never parsed
 *  here: parseDateMs is too expensive to run inside a sort or per
 *  recomposition (see podcasts learnings,
 *  new-inbox-sort-comparator-date-parsing.md). */
fun applyEpisodeSort(eps: List<Episode>, order: String?, ts: (String) -> Long?): List<Episode> =
    when (order) {
        "oldest" -> eps.sortedBy { ts(it.guid) ?: Long.MAX_VALUE }
        "newest" -> eps.sortedByDescending { ts(it.guid) ?: Long.MIN_VALUE }
        else -> eps
    }

/** Subscriptions that feed the New-episodes inbox: live, not excluded,
 *  and not archived. Exclusion is a pure listing filter — playback state,
 *  downloads, and the queue of an excluded podcast are untouched, and the
 *  filter applies before the inbox's 7-day window and render cap (those
 *  see only the surviving subs). Slugs missing from [excluded] stay in. */
fun applyNewExclusion(subs: List<Subscription>, excluded: Set<String>): List<Subscription> =
    subs.filter { !it.deleted && !it.archived && it.slug !in excluded }

/** Episodes of [sub] that never enter the New inbox because they arrived
 *  while the podcast was archived: guid recorded in newHiddenGuids.
 *  Recorded at refresh time from the archivedAt window (see
 *  [archiveHiddenGuids]); the set rides the sub doc so phone and web
 *  inbox agree. */
fun isNewHiddenFor(sub: Subscription?, guid: String): Boolean =
    sub != null && guid in sub.newHiddenGuids

/** The episode guids a feed fetch contributes to the archive-hidden set:
 *  everything published after the archive window opened ([sub.archivedAt]).
 *  Recording is by publish date against the window start, not by "not seen
 *  before", so the first refresh after unarchiving still catches episodes
 *  that dropped during the archive even when no refresh ran while parked.
 *  Dateless episodes can't be dated against the window and stay visible. */
fun archiveHiddenGuids(sub: Subscription, snapshot: FeedSnapshot): List<String> {
    val archivedMs = parseDateMs(sub.archivedAt) ?: return emptyList()
    return snapshot.episodes
        .filter { ep ->
            val ts = parseDateMs(ep.pubDate)
            ts != null && ts > archivedMs && ep.guid !in sub.newHiddenGuids
        }
        .map { it.guid }
}

// --- JSON codecs (org.json keeps the app dependency-light) ------------------

fun Subscription.toJson(): JSONObject = JSONObject().apply {
    put("type", "sub"); put("slug", slug); put("title", title); put("feedUrl", feedUrl)
    put("source", source); put("autoDownload", autoDownload)
    if (gainDb != null) put("gainDb", gainDb.toDouble())
    if (filterText.isNotBlank()) {
        put("filterText", filterText); put("filterMode", filterMode); put("filterField", filterField)
    }
    if (skipFirstSec > 0) put("skipFirstSec", skipFirstSec)
    if (skipLastSec > 0) put("skipLastSec", skipLastSec)
    put("addedAt", addedAt); put("updatedAt", updatedAt); put("deleted", deleted)
    if (archived) put("archived", true)
    if (archivedAt != null) put("archivedAt", archivedAt)
    if (newHiddenGuids.isNotEmpty())
        put("newHiddenGuids", JSONArray().apply { for (g in newHiddenGuids.sorted()) put(g) })
}

fun subFromJson(o: JSONObject): Subscription = Subscription(
    slug = o.optString("slug"),
    title = o.optString("title", o.optString("slug")),
    feedUrl = o.optString("feedUrl"),
    source = o.optString("source", "rss"),
    autoDownload = o.optBoolean("autoDownload", false),
    gainDb = if (o.has("gainDb") && !o.isNull("gainDb")) o.optDouble("gainDb").toFloat() else null,
    filterText = o.optString("filterText", ""),
    filterMode = o.optString("filterMode", "show"),
    filterField = o.optString("filterField", "title"),
    skipFirstSec = o.optInt("skipFirstSec", 0).coerceAtLeast(0),
    skipLastSec = o.optInt("skipLastSec", 0).coerceAtLeast(0),
    addedAt = o.optString("addedAt", ""),
    updatedAt = o.optString("updatedAt", ""),
    deleted = o.optBoolean("deleted", false),
    archived = o.optBoolean("archived", false),
    archivedAt = if (o.has("archivedAt") && !o.isNull("archivedAt")) o.optString("archivedAt") else null,
    newHiddenGuids = buildSet {
        val arr = o.optJSONArray("newHiddenGuids") ?: JSONArray()
        for (i in 0 until arr.length()) add(arr.getString(i))
    }
)

fun Episode.toJson(): JSONObject = JSONObject().apply {
    put("guid", guid); put("title", title)
    if (pubDate != null) put("pubDate", pubDate)
    if (durationSec != null) put("durationSec", durationSec)
    put("enclosureUrl", enclosureUrl)
    if (enclosureType != null) put("enclosureType", enclosureType)
    if (sizeBytes != null) put("sizeBytes", sizeBytes)
    if (description != null) put("description", description)
    if (chaptersUrl != null) put("chaptersUrl", chaptersUrl)
}

fun episodeFromJson(o: JSONObject): Episode = Episode(
    guid = o.optString("guid"),
    title = o.optString("title", o.optString("guid")),
    pubDate = if (o.has("pubDate") && !o.isNull("pubDate")) o.optString("pubDate") else null,
    durationSec = if (o.has("durationSec") && !o.isNull("durationSec")) o.optLong("durationSec") else null,
    enclosureUrl = o.optString("enclosureUrl"),
    enclosureType = if (o.has("enclosureType") && !o.isNull("enclosureType")) o.optString("enclosureType") else null,
    sizeBytes = if (o.has("sizeBytes") && !o.isNull("sizeBytes")) o.optLong("sizeBytes") else null,
    description = if (o.has("description") && !o.isNull("description")) o.optString("description") else null,
    chaptersUrl = if (o.has("chaptersUrl") && !o.isNull("chaptersUrl")) o.optString("chaptersUrl") else null
)

fun FeedSnapshot.toJson(): JSONObject = JSONObject().apply {
    put("title", title)
    if (coverUrl != null) put("coverUrl", coverUrl)
    put("fetchedAtMs", fetchedAtMs)
    put("episodes", JSONArray().apply { episodes.forEach { put(it.toJson()) } })
}

fun feedFromJson(o: JSONObject): FeedSnapshot = FeedSnapshot(
    title = o.optString("title"),
    coverUrl = if (o.has("coverUrl") && !o.isNull("coverUrl")) o.optString("coverUrl") else null,
    episodes = buildList {
        val arr = o.optJSONArray("episodes") ?: JSONArray()
        for (i in 0 until arr.length()) add(episodeFromJson(arr.getJSONObject(i)))
    },
    fetchedAtMs = o.optLong("fetchedAtMs", System.currentTimeMillis())
)

fun EpisodeState.toJson(): JSONObject = JSONObject().apply {
    put("slug", slug); put("guid", guid); put("positionMs", positionMs)
    put("durationMs", durationMs); put("speed", speed.toDouble())
    put("finished", finished); put("updatedAt", updatedAt); put("lastSync", lastSync)
}

fun episodeStateFromJson(o: JSONObject): EpisodeState = EpisodeState(
    slug = o.optString("slug"),
    guid = o.optString("guid"),
    positionMs = o.optLong("positionMs"),
    durationMs = o.optLong("durationMs"),
    speed = o.optDouble("speed", 1.0).toFloat(),
    finished = o.optBoolean("finished", false),
    updatedAt = o.optString("updatedAt", ""),
    lastSync = o.optString("lastSync", "")
)
