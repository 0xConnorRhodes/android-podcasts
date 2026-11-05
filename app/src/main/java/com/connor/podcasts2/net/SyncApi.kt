package com.connor.podcasts2.net

import android.util.Base64
import com.connor.podcasts2.BuildConfig
import com.connor.podcasts2.data.EpisodeState
import com.connor.podcasts2.data.Subscription
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Thin CouchDB REST client for the `podcasts-sync_v2` database at
 * db.example.com — the same db the desktop client and the mpv
 * `desktop-sync.lua` script read/write, so subscriptions and playback progress
 * stay in sync across the Android app, Emacs, and (later) a web player.
 *
 * Doc contracts (design doc _design/validate_doc_ids enforces the prefixes):
 *   _id  = "sub:" + urlencode(slug)
 *   body = {type:"sub", slug, title, feedUrl, source, autoDownload, gainDb?,
 *           filterText?/filterMode?/filterField?, addedAt, updatedAt, device,
 *           deleted?}
 *   _id  = "ep:" + urlencode(slug + "\t" + guid)
 *   body = {type:"ep", slug, guid, positionMs, durationMs, speed, finished,
 *           device, updatedAt}
 *
 * Reads pull everything via _all_docs?include_docs=true (the libraries are
 * small; the Caddy proxy mangles %2F in GET-by-id paths, same reason as the
 * v1 podcast_player client). Writes GET-then-PUT by the percent-encoded
 * transport id with one 409 retry. All calls are best-effort: failures
 * return null/empty so playback never blocks on the network.
 */
/** The CouchDB surface SyncEngine talks to (fakeable in tests). */
interface SyncBackend {
    suspend fun allDocs(): Pair<List<JSONObject>, List<JSONObject>>
    suspend fun putSub(sub: Subscription, device: String): String?
    suspend fun putEp(state: EpisodeState, device: String): String?
}

class SyncApi(
    private val client: OkHttpClient
) : SyncBackend {
    private val dbPath = "${BuildConfig.COUCH_URL}/$DB_NAME"
    private val authHeader = Credentials.basic(BuildConfig.COUCH_USER, BuildConfig.COUCH_PASSWORD)

    fun subDocId(slug: String): String =
        "sub:" + android.net.Uri.encode(slug, "")

    fun epDocId(slug: String, guid: String): String =
        "ep:" + android.net.Uri.encode("$slug\t$guid", "")

    /** Every sub:/ep: doc body from _all_docs. */
    override suspend fun allDocs(): Pair<List<JSONObject>, List<JSONObject>> =
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url("$dbPath/_all_docs?include_docs=true")
                    .header("Authorization", authHeader)
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList<JSONObject>() to emptyList()
                    val rows = JSONObject(resp.body?.string() ?: "{}")
                        .optJSONArray("rows") ?: return@use emptyList<JSONObject>() to emptyList()
                    val subs = ArrayList<JSONObject>()
                    val eps = ArrayList<JSONObject>()
                    for (i in 0 until rows.length()) {
                        val doc = rows.optJSONObject(i)?.optJSONObject("doc") ?: continue
                        val id = doc.optString("_id")
                        when {
                            id.startsWith("sub:") -> subs.add(doc)
                            id.startsWith("ep:") -> eps.add(doc)
                        }
                    }
                    subs to eps
                }
            } catch (_: Exception) {
                emptyList<JSONObject>() to emptyList()
            }
        }

    /**
     * PUT a `sub:` doc. Returns the server `updatedAt` on success, else null.
     * GET-then-PUT: preserves server-added fields and retries once on 409.
     */
    override suspend fun putSub(sub: Subscription, device: String): String? =
        withContext(Dispatchers.IO) {
            val transportId = subDocId(sub.slug)
            val now = sub.updatedAt
            for (attempt in 0 until 2) {
                try {
                    val base = fetchDoc(transportId) ?: JSONObject().put("_id", transportId)
                    val doc = JSONObject(base.toString())
                    doc.put("type", "sub")
                    doc.put("slug", sub.slug)
                    doc.put("title", sub.title)
                    doc.put("feedUrl", sub.feedUrl)
                    doc.put("source", sub.source)
                    doc.put("autoDownload", sub.autoDownload)
                    if (sub.gainDb != null) doc.put("gainDb", sub.gainDb.toDouble()) else doc.remove("gainDb")
                    if (sub.filterText.isNotBlank()) {
                        doc.put("filterText", sub.filterText)
                        doc.put("filterMode", sub.filterMode)
                        doc.put("filterField", sub.filterField)
                    } else {
                        doc.remove("filterText"); doc.remove("filterMode"); doc.remove("filterField")
                    }
                    doc.put("addedAt", sub.addedAt)
                    doc.put("updatedAt", now)
                    doc.put("device", device)
                    if (sub.deleted) doc.put("deleted", true) else doc.remove("deleted")
                    val put = Request.Builder()
                        .url("$dbPath/${android.net.Uri.encode(transportId, "")}")
                        .header("Authorization", authHeader)
                        .put(doc.toString().toRequestBody("application/json".toMediaType()))
                        .build()
                    client.newCall(put).execute().use { resp ->
                        if (resp.isSuccessful) return@withContext now
                        if (resp.code != 409) return@withContext null
                    }
                } catch (_: Exception) {
                    return@withContext null
                }
            }
            null
        }

    /** PUT an `ep:` doc. Same GET-then-PUT discipline as [putSub]. */
    override suspend fun putEp(state: EpisodeState, device: String): String? =
        withContext(Dispatchers.IO) {
            val transportId = epDocId(state.slug, state.guid)
            val now = state.updatedAt
            for (attempt in 0 until 2) {
                try {
                    val base = fetchDoc(transportId) ?: JSONObject().put("_id", transportId)
                    val doc = JSONObject(base.toString())
                    doc.put("type", "ep")
                    doc.put("slug", state.slug)
                    doc.put("guid", state.guid)
                    doc.put("positionMs", state.positionMs)
                    if (state.durationMs > 0) doc.put("durationMs", state.durationMs)
                    doc.put("speed", state.speed.toDouble())
                    doc.put("finished", state.finished)
                    doc.put("updatedAt", now)
                    doc.put("device", device)
                    val put = Request.Builder()
                        .url("$dbPath/${android.net.Uri.encode(transportId, "")}")
                        .header("Authorization", authHeader)
                        .put(doc.toString().toRequestBody("application/json".toMediaType()))
                        .build()
                    client.newCall(put).execute().use { resp ->
                        if (resp.isSuccessful) return@withContext now
                        if (resp.code != 409) return@withContext null
                    }
                } catch (_: Exception) {
                    return@withContext null
                }
            }
            null
        }

    private fun fetchDoc(transportId: String): JSONObject? {
        return try {
            val req = Request.Builder()
                .url("$dbPath/${android.net.Uri.encode(transportId, "")}")
                .header("Authorization", authHeader)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) JSONObject(resp.body?.string() ?: return null) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val DB_NAME = "podcasts-sync_v2"
    }
}

/** A remote `ep:` doc decoded to a local-shaped state (lastSync=updatedAt). */
fun epDocToState(doc: JSONObject): EpisodeState? {
    val slug = doc.optString("slug")
    val guid = doc.optString("guid")
    if (slug.isEmpty() || guid.isEmpty()) return null
    return EpisodeState(
        slug = slug,
        guid = guid,
        positionMs = doc.optLong("positionMs"),
        durationMs = doc.optLong("durationMs"),
        speed = doc.optDouble("speed", 1.0).toFloat(),
        finished = doc.optBoolean("finished", false),
        updatedAt = "",
        lastSync = doc.optString("updatedAt", "")
    )
}
