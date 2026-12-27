package com.connor.podcasts.data

import java.security.MessageDigest

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** A subscribed podcast feed. Mirrors the CouchDB `sub:<slug>` doc. */
data class Subscription(
    val slug: String,
    val title: String,
    val feedUrl: String,
    /** "rss" = public feed; "channel" = private api /feeds feed (video channel). */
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
    /** Starred by the user (long-press menu). Syncs on the ep doc like
     *  finished — a doc-level flag, not derived from anything. */
    val starred: Boolean = false,
    /** ISO timestamp of the last local write to this state. */
    val updatedAt: String = "",
    /** Server `updatedAt` at the last successful push OR pull — the reconcile
     *  guard. Own pushes update it, so they never read as "newer remote". */
    val lastSync: String = ""
)

/** Stable per-subscription id from a feed URL. For /feeds feeds this is the
 *  channel slug from the path; for public feeds it is host + first path
 *  segment plus a short hash of the full URL. The prefix alone is NOT unique:
 *  multi-tenant hosts share it across shows (every Omny feed lives at
 *  omnycontent.com/d/playlist/…, every Megaphone feed one level deep), and
 *  Shell Game vs Power On (both Bloomberg Omny, 2026-12) then merged into one
 *  subscription — the second add overwrote the first's title and feed URL, and
 *  both shows' artwork and episodes rendered under one slug. The hash makes
 *  distinct feed URLs map to distinct slugs; the prefix keeps sync docs
 *  readable. The hash is over the clean URL (query and fragment stripped), so
 *  tracking-param re-adds still dedupe. */
fun slugFromFeedUrl(url: String): String {
    val clean = url.substringBefore('?').substringBefore('#')
    val host = Regex("//([^/]+)/").find("$clean/")?.groupValues?.get(1) ?: "feed"
    val feeds = Regex("/feeds/([^./]+)\\.xml").find(clean)
    if (feeds != null) return feeds.groupValues[1]
    val firstSeg = Regex("//[^/]+/([^./]+)").find(clean)?.groupValues?.get(1) ?: ""
    val raw = if (firstSeg.isBlank()) host else "$host-$firstSeg"
    val readable = raw.lowercase().replace(Regex("[^a-z0-9_-]+"), "_").trim('_').take(48)
    val hash = MessageDigest.getInstance("SHA-256")
        .digest(clean.toByteArray(Charsets.UTF_8))
        .take(4)
        .joinToString("") { "%02x".format(it) }
    return "$readable-$hash"
}

/** True when two feed URLs denote the same feed: query and fragment are
 *  tracking noise, everything else must match exactly. The subscription
 *  dedup uses this instead of the slug, because a subscription added before
 *  a slug-format change carries the old slug and slug equality would miss
 *  it (or, pre-hash, wrongly merge two shows sharing a host prefix). */
fun sameFeedUrl(a: String, b: String): Boolean {
    val cleanA = a.substringBefore('?').substringBefore('#')
    val cleanB = b.substringBefore('?').substringBefore('#')
    return cleanA == cleanB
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

/** Parse an ISO-ish timestamp to epoch millis, tolerating RFC-822 pubDates.
 *  Every RSS pubDate in practice is RFC 1123 ("Mon, 02 Jan 2006 15:04:05
 *  GMT"), so trying the ISO parser first made each one pay a
 *  DateTimeParseException — a stack trace per episode — before the
 *  fallback. Over the ~13k-episode large library that was seconds of the
 *  New inbox's first build at cold start (thread dumps, 2026-11-27). The
 *  weekday-comma prefix picks the order; a string that matches neither
 *  still returns null as before. */
fun parseDateMs(raw: String?): Long? {
    raw ?: return null
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val rfc1123First = trimmed.length > 3 && trimmed[3] == ','
    return if (rfc1123First) {
        parseRfc1123Ms(trimmed) ?: parseIsoMs(trimmed)
    } else {
        parseIsoMs(trimmed) ?: parseRfc1123Ms(trimmed)
    }
}

private fun parseIsoMs(trimmed: String): Long? =
    try {
        OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        null
    }

private fun parseRfc1123Ms(trimmed: String): Long? =
    // runCatching: a malformed string may end mid-field (index past the end).
    runCatching { parseRfc1123FastMs(trimmed) }.getOrNull() ?: try {
        DateTimeFormatter.RFC_1123_DATE_TIME.parse(trimmed, OffsetDateTime::from)
            .toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        null
    }

/** The standard RSS pubDate, "Mon, 02 Jan 2006 15:04:05 GMT" (also a
 *  one-digit day, +HHmm / -HHmm numeric zones, UT/UTC/Z), without a
 *  DateTimeFormatter: the inbox's first build parses ~13k of these at cold
 *  start, in a process that is still interpreting, and the formatter
 *  round-trip (parse context, resolved temporal, OffsetDateTime, Instant)
 *  was seconds there (v306 bench: build #1 +8.5 s). Anything that is not
 *  exactly this shape falls back to the formatter. */
private fun parseRfc1123FastMs(s: String): Long? {
    // weekday ',' ' ' d or dd ' ' MMM ' ' yyyy ' ' HH ':' mm ':' ss ' ' zone
    if (s.length < 25 || s[3] != ',' || s[4] != ' ') return null
    if (!s[0].isLetter() || !s[1].isLetter() || !s[2].isLetter()) return null
    var i = 5
    if (!s[i].isDigit()) return null
    var day = s[i] - '0'
    i++
    if (s[i].isDigit()) {
        day = day * 10 + (s[i] - '0')
        i++
    }
    if (s[i] != ' ') return null
    i++
    val month = when (s.substring(i, i + 3)) {
        "Jan" -> 1; "Feb" -> 2; "Mar" -> 3; "Apr" -> 4; "May" -> 5; "Jun" -> 6
        "Jul" -> 7; "Aug" -> 8; "Sep" -> 9; "Oct" -> 10; "Nov" -> 11; "Dec" -> 12
        else -> return null
    }
    i += 3
    if (s[i] != ' ') return null
    i++
    var year = 0
    repeat(4) {
        if (!s[i].isDigit()) return null
        year = year * 10 + (s[i] - '0')
        i++
    }
    if (s[i] != ' ') return null
    i++
    var hour = 0
    repeat(2) {
        if (!s[i].isDigit()) return null
        hour = hour * 10 + (s[i] - '0')
        i++
    }
    if (s[i] != ':') return null
    i++
    var minute = 0
    repeat(2) {
        if (!s[i].isDigit()) return null
        minute = minute * 10 + (s[i] - '0')
        i++
    }
    if (s[i] != ':') return null
    i++
    var second = 0
    repeat(2) {
        if (!s[i].isDigit()) return null
        second = second * 10 + (s[i] - '0')
        i++
    }
    if (s[i] != ' ') return null
    i++
    if (month !in 1..12 || day !in 1..31 || hour > 23 || minute > 59 || second > 60) return null
    val offsetSeconds = when (val zone = s.substring(i)) {
        "GMT", "UT", "UTC", "Z" -> 0
        else -> {
            if (zone.length != 5) return null
            val sign = when (zone[0]) {
                '+' -> 1
                '-' -> -1
                else -> return null
            }
            if (!zone[1].isDigit() || !zone[2].isDigit() || !zone[3].isDigit() || !zone[4].isDigit()) return null
            sign * ((zone[1] - '0') * 10 + (zone[2] - '0')) * 3600 +
                sign * ((zone[3] - '0') * 10 + (zone[4] - '0')) * 60
        }
    }
    // Days since 1970-01-01 from a civil date (Howard Hinnant's algorithm).
    val y = if (month <= 2) year - 1 else year
    val era = (if (y >= 0) y else y - 399) / 400
    val yoe = y - era * 400
    val doy = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    val days = era.toLong() * 146097 + doe - 719468
    return (days * 86400 + hour * 3600L + minute * 60L + second - offsetSeconds) * 1000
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
    source = o.optString("source", "rss").let { if (it == "rss" || it.isBlank()) "rss" else "channel" },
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

/** Parse a cached feed file (FeedCache's on-disk form, [FeedSnapshot.toJson]).
 *  Streams it with android.util.JsonReader instead of reading it into one
 *  String and building a JSONObject tree: a 5 MB cache used to cost ~3x
 *  its size in transient objects per parse (the bytes, a 10 MB UTF-16
 *  String for a file with any non-ASCII shownotes, plus the parsed tree)
 *  on top of the ~70 MB the whole large library occupies once warm — the
 *  transient headroom every concurrent parse ate before the v306 OOM. The
 *  stream holds only the Episode strings it builds, i.e. the result, so
 *  steady state is unchanged and the parse allocates ~1x instead. */
fun readFeed(file: File): FeedSnapshot =
    JsonReader(BufferedReader(FileReader(file), 1 shl 16)).use { reader ->
        var title = ""
        var coverUrl: String? = null
        var fetchedAtMs: Long? = null
        val episodes = ArrayList<Episode>()
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "title" -> title = reader.nextString()
                "coverUrl" -> coverUrl = reader.nextStringOrNull()
                "fetchedAtMs" -> fetchedAtMs = reader.nextStringOrNull()?.toLongOrNull()
                "episodes" -> {
                    reader.beginArray()
                    while (reader.hasNext()) episodes.add(readEpisode(reader))
                    reader.endArray()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        FeedSnapshot(
            title = title,
            coverUrl = coverUrl,
            episodes = episodes,
            fetchedAtMs = fetchedAtMs ?: System.currentTimeMillis()
        )
    }

/** Same defaults as [episodeFromJson]: a blank guid falls back to the
 *  enclosure URL, a blank title to the guid, absent/null fields to null. */
private fun readEpisode(reader: JsonReader): Episode {
    var guid = ""
    var title = ""
    var pubDate: String? = null
    var durationSec: Long? = null
    var enclosureUrl = ""
    var enclosureType: String? = null
    var sizeBytes: Long? = null
    var description: String? = null
    var chaptersUrl: String? = null
    reader.beginObject()
    while (reader.hasNext()) {
        when (reader.nextName()) {
            "guid" -> guid = reader.nextString()
            "title" -> title = reader.nextString()
            "pubDate" -> pubDate = reader.nextStringOrNull()
            "durationSec" -> durationSec = reader.nextStringOrNull()?.toLongOrNull()
            "enclosureUrl" -> enclosureUrl = reader.nextString()
            "enclosureType" -> enclosureType = reader.nextStringOrNull()
            "sizeBytes" -> sizeBytes = reader.nextStringOrNull()?.toLongOrNull()
            "description" -> description = reader.nextStringOrNull()
            "chaptersUrl" -> chaptersUrl = reader.nextStringOrNull()
            else -> reader.skipValue()
        }
    }
    reader.endObject()
    return Episode(
        guid = guid,
        title = title.ifBlank { guid },
        pubDate = pubDate,
        durationSec = durationSec,
        enclosureUrl = enclosureUrl,
        enclosureType = enclosureType,
        sizeBytes = sizeBytes,
        description = description,
        chaptersUrl = chaptersUrl
    )
}

/** A JSON string or number as text, a JSON null as Kotlin null.
 *  (JsonReader.nextString reads NUMBER tokens too.) */
private fun JsonReader.nextStringOrNull(): String? =
    if (peek() == JsonToken.NULL) { nextNull(); null } else nextString()

fun EpisodeState.toJson(): JSONObject = JSONObject().apply {
    put("slug", slug); put("guid", guid); put("positionMs", positionMs)
    put("durationMs", durationMs); put("speed", speed.toDouble())
    put("finished", finished)
    if (starred) put("starred", true)
    put("updatedAt", updatedAt); put("lastSync", lastSync)
}

fun episodeStateFromJson(o: JSONObject): EpisodeState = EpisodeState(
    slug = o.optString("slug"),
    guid = o.optString("guid"),
    positionMs = o.optLong("positionMs"),
    durationMs = o.optLong("durationMs"),
    speed = o.optDouble("speed", 1.0).toFloat(),
    finished = o.optBoolean("finished", false),
    starred = o.optBoolean("starred", false),
    updatedAt = o.optString("updatedAt", ""),
    lastSync = o.optString("lastSync", "")
)
