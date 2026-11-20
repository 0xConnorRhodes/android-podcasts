package com.connor.podcasts.sync

import com.connor.podcasts.data.QueueItem
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.format.DateTimeParseException

/** `_id` of the one shared player-state doc in `podcasts-sync`. */
const val PLAYER_DOC_ID = "player:state"

/** Canonical per-podcast view values carried by the doc. */
const val VIEW_FILTER_ALL = "all"
const val VIEW_FILTER_UNPLAYED = "unplayed"
const val VIEW_FILTER_PLAYED = "played"
const val VIEW_FILTER_DOWNLOADED = "downloaded"
const val VIEW_SORT_FEED = "feed"

/** Filter/sort state for one podcast, as the doc carries it (canonical
 *  strings; the app's local stores use the same filter strings and null
 *  sort for "feed order" — translated at this boundary). */
data class ViewState(val filter: String, val sort: String)

/**
 * The whole shared `player:state` doc. One doc per database, last writer
 * wins by [updatedAt]: queue (the whole Up Next), the current/last-played
 * pointer, the one global playback speed, the New-inbox exclusions, and
 * per-podcast view filter/sort. Positions stay in the `ep:` docs; this doc
 * points at the episode, it never carries a playhead.
 */
data class PlayerState(
    val queue: List<QueueItem>,
    val current: QueueItem?,
    val speed: Float,
    val newExcluded: Set<String>,
    val viewState: Map<String, ViewState>,
    val updatedAt: String,
    val device: String
)

/** Local store sort value (null = feed order) -> canonical doc value. */
fun sortToCanonical(local: String?): String = local ?: VIEW_SORT_FEED

/** Canonical doc sort value -> local store value (null = feed order). */
fun sortFromCanonical(canonical: String): String? = canonical.takeIf { it != VIEW_SORT_FEED }

/** Local filter strings are already the canonical set; unknown values fall
 *  back to the app default so a foreign doc can't break the menu. */
fun filterFromCanonical(canonical: String): String =
    when (canonical) {
        VIEW_FILTER_ALL, VIEW_FILTER_UNPLAYED, VIEW_FILTER_PLAYED, VIEW_FILTER_DOWNLOADED -> canonical
        else -> VIEW_FILTER_UNPLAYED
    }

/** Parse a `player:state` doc body. Null when unusable (wrong shape). */
fun playerDocToState(doc: JSONObject): PlayerState? {
    if (doc.optString("type") != "player") return null
    val queue = buildList {
        val arr = doc.optJSONArray("queue") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val slug = o.optString("slug")
            val guid = o.optString("guid")
            if (slug.isNotBlank() && guid.isNotBlank()) add(QueueItem(slug, guid))
        }
    }
    val current = doc.optJSONObject("current")?.let {
        val slug = it.optString("slug")
        val guid = it.optString("guid")
        if (slug.isNotBlank() && guid.isNotBlank()) QueueItem(slug, guid) else null
    }
    val viewState = buildMap {
        val vs = doc.optJSONObject("viewState") ?: JSONObject()
        for (key in vs.keys()) {
            val o = vs.optJSONObject(key) ?: continue
            // canonical values carried as-is; local translation (sort
            // "feed" -> null key, unknown filter -> default) happens at
            // the store boundary (SettingsStore.setViewStateAll)
            this[key] = ViewState(
                filter = filterFromCanonical(o.optString("filter")),
                sort = o.optString("sort")
            )
        }
    }
    val excluded = buildSet {
        val arr = doc.optJSONArray("newExcluded") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i)
            if (s.isNotBlank()) add(s)
        }
    }
    val updatedAt = doc.optString("updatedAt")
    if (updatedAt.isEmpty()) return null
    return PlayerState(
        queue = queue,
        current = current,
        speed = doc.optDouble("speed", 1.0).toFloat().takeIf { it > 0f } ?: 1f,
        newExcluded = excluded,
        viewState = viewState,
        updatedAt = updatedAt,
        device = doc.optString("device")
    )
}

/** Doc body for a PUT (no `_id`/`_rev`; SyncApi merges those onto the
 *  fetched base doc, same discipline as the sub/ep puts). */
fun playerStateToJson(state: PlayerState): JSONObject = JSONObject().apply {
    put("type", "player")
    put(
        "queue",
        JSONArray().apply {
            for (item in state.queue) put(JSONObject().put("slug", item.slug).put("guid", item.guid))
        }
    )
    put(
        "current",
        state.current?.let {
            JSONObject().put("slug", it.slug).put("guid", it.guid)
        } ?: JSONObject.NULL
    )
    put("speed", state.speed.toDouble())
    put("newExcluded", JSONArray().apply { for (slug in state.newExcluded) put(slug) })
    put(
        "viewState",
        JSONObject().apply {
            for ((slug, vs) in state.viewState) {
                put(slug, JSONObject().put("filter", vs.filter).put("sort", vs.sort))
            }
        }
    )
    put("updatedAt", state.updatedAt)
    put("device", state.device)
}

/**
 * Timestamp comparison for sync guards. Cross-device writes may carry
 * different UTC-offset spellings of the same instant, which string compare
 * misorders; parse both sides when they parse, fall back to the string
 * compare the sub/ep sync has always used when one side is unparseable.
 * True when [a] is strictly newer than [b].
 */
fun isNewerTs(a: String, b: String): Boolean {
    val ia = runCatching { Instant.parse(a) }.getOrNull()
    val ib = runCatching { Instant.parse(b) }.getOrNull()
    if (ia != null && ib != null) return ia.isAfter(ib)
    return a > b
}
