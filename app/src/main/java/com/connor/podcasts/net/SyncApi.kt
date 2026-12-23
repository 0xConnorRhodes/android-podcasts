package com.connor.podcasts.net

import android.util.Base64
import com.connor.podcasts.data.EpisodeState
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.sync.FOLDERS_DOC_ID
import com.connor.podcasts.sync.FolderSyncState
import com.connor.podcasts.sync.PLAYER_DOC_ID
import com.connor.podcasts.sync.PlayerState
import com.connor.podcasts.sync.folderStateToJson
import com.connor.podcasts.sync.playerStateToJson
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
 * Thin CouchDB REST client for the user-configured sync database,
 * local-first:
 *
 *  - Subscriptions and playback progress live in `sub:` and `ep:` docs;
 *    other clients on the same database (a desktop client, a player's
 *    sync script) stay in sync with the phone by reading the same docs.
 *
 * Doc contracts (the _design/validate_doc_ids contract enforces the prefixes):
 *   _id  = "sub:" + urlencode(slug)
 *   body = {type:"sub", slug, title, feedUrl, source, autoDownload, gainDb?,
 *           filterText?/filterMode?/filterField?, skipFirstSec?/skipLastSec?,
 *           addedAt, updatedAt, device, deleted?}
 *   _id  = "ep:" + urlencode(slug + "\t" + guid)
 *   body = {type:"ep", slug, guid, positionMs, durationMs, speed, finished,
 *           starred?, device, updatedAt}
 *
 * Reads pull everything via _all_docs?include_docs=true (the libraries are
 * small; GET-by-id keeps to the percent-encoded transport id, the same
 * reason as the v1 podcast_player client). Writes GET-then-PUT by the
 * percent-encoded transport id with one 409 retry. All calls are
 * best-effort: failures return null/empty so playback never blocks on the
 * network, except that allDocs reports its failure in
 * [SyncSnapshot.error] so a failed pull is never mistaken for an empty
 * library. When sync is not configured in Settings, every call is a
 * no-op.
 */

/** The CouchDB surface SyncEngine talks to (fakeable in tests). */
interface SyncBackend {
    suspend fun allDocs(): SyncSnapshot
    suspend fun putSub(sub: Subscription, device: String): String?
    suspend fun putEp(state: EpisodeState, device: String): String?

    /** PUT the shared `player:state` doc. Same GET-then-PUT discipline as
     *  [putEp]. Returns the server `updatedAt` on success, else null. */
    suspend fun putPlayer(state: com.connor.podcasts.sync.PlayerState, device: String): String?

    /** PUT the shared `folders:state` doc. Same GET-then-PUT discipline
     *  as [putPlayer]. Returns the server `updatedAt` on success, else
     *  null. Default is a no-op so test fakes that do not exercise
     *  folder sync keep compiling. */
    suspend fun putFolders(state: FolderSyncState, device: String): String? = null

    /** GET one `ep:` doc by slug+guid (the before-play reconcile; null on
     *  miss or failure). */
    suspend fun fetchEpDoc(slug: String, guid: String): JSONObject?

    /** Bulk-push many ep docs (the bulk mark played/unplayed path). Returns
     *  the subset of states that committed, or null on transport failure so
     *  the caller can leave them dirty for flushOutdated. */
    suspend fun putEpsBulk(states: List<EpisodeState>, device: String): List<EpisodeState>?
}

/** Everything one `_all_docs` round trip returns, split by prefix. The
 *  `player:` doc (the shared player-state, see sync/PlayerStateDoc) comes
 *  back raw; null when the db has none.
 *
 *  [error] is non-null when the pull itself failed (an HTTP error status
 *  or a transport exception): the lists are then empty because nothing
 *  was fetched, NOT because the server library is empty, and the caller
 *  must surface the raw error instead of treating the library as empty.
 *  A successful pull of an empty database has error == null. Sync not
 *  configured at all also has error == null: that is a no-op, not a
 *  failure. */
data class SyncSnapshot(
    val subs: List<JSONObject>,
    val eps: List<JSONObject>,
    val player: JSONObject?,
    val folders: JSONObject? = null,
    val error: String? = null
)

/** One sync connection, read fresh from Settings for every call: filling
 *  the fields in turns sync on without a process restart, and clearing any
 *  of them turns it off. */
data class SyncConfig(val url: String, val db: String, val user: String, val password: String)

class SyncApi(
    private val client: OkHttpClient,
    private val config: () -> SyncConfig? = { null }
) : SyncBackend {

    /** The connection for one call: (dbUrl, Authorization header), or null
     *  when sync is not configured (every method then reads as a miss). */
    private fun session(): Pair<String, String>? {
        val c = config() ?: return null
        val url = c.url.trimEnd('/')
        if (url.isBlank() || c.db.isBlank() || c.user.isBlank()) return null
        return "$url/${c.db}" to Credentials.basic(c.user, c.password)
    }

    fun subDocId(slug: String): String =
        "sub:" + android.net.Uri.encode(slug, "")

    fun epDocId(slug: String, guid: String): String =
        "ep:" + android.net.Uri.encode("$slug\t$guid", "")

    /** Every sub:/ep: doc body plus the shared `player:` doc from
     *  _all_docs. */
    override suspend fun allDocs(): SyncSnapshot =
        withContext(Dispatchers.IO) {
            val (dbPath, authHeader) = session() ?: return@withContext SyncSnapshot(emptyList(), emptyList(), null)
            try {
                val req = Request.Builder()
                    .url("$dbPath/_all_docs?include_docs=true")
                    .header("Authorization", authHeader)
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@use SyncSnapshot(
                            emptyList(), emptyList(), null,
                            error = "Failed: HTTP ${resp.code} ${resp.message}\n$body"
                        )
                    }
                    val rows = JSONObject(body)
                        .optJSONArray("rows")
                        ?: return@use SyncSnapshot(
                            emptyList(), emptyList(), null,
                            error = "Failed: response had no rows array\n$body"
                        )
                    val subs = ArrayList<JSONObject>()
                    val eps = ArrayList<JSONObject>()
                    var player: JSONObject? = null
                    var foldersDoc: JSONObject? = null
                    for (i in 0 until rows.length()) {
                        val doc = rows.optJSONObject(i)?.optJSONObject("doc") ?: continue
                        val id = doc.optString("_id")
                        when {
                            id.startsWith("sub:") -> subs.add(doc)
                            id.startsWith("ep:") -> eps.add(doc)
                            id == com.connor.podcasts.sync.PLAYER_DOC_ID -> player = doc
                            id == FOLDERS_DOC_ID -> foldersDoc = doc
                        }
                    }
                    SyncSnapshot(subs, eps, player, foldersDoc)
                }
            } catch (e: Exception) {
                SyncSnapshot(
                    emptyList(), emptyList(), null,
                    error = "Failed: ${e.javaClass.name}: ${e.message}"
                )
            }
        }

    /**
     * PUT a `sub:` doc. Returns the server `updatedAt` on success, else null.
     * GET-then-PUT: preserves server-added fields and retries once on 409.
     */
    override suspend fun putSub(sub: Subscription, device: String): String? =
        withContext(Dispatchers.IO) {
            val (dbPath, authHeader) = session() ?: return@withContext null
            val transportId = subDocId(sub.slug)
            val now = sub.updatedAt
            for (attempt in 0 until 2) {
                try {
                    val base = fetchDoc(dbPath, authHeader, transportId) ?: JSONObject().put("_id", transportId)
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
                    if (sub.skipFirstSec > 0) doc.put("skipFirstSec", sub.skipFirstSec) else doc.remove("skipFirstSec")
                    if (sub.skipLastSec > 0) doc.put("skipLastSec", sub.skipLastSec) else doc.remove("skipLastSec")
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
            val (dbPath, authHeader) = session() ?: return@withContext null
            val transportId = epDocId(state.slug, state.guid)
            val now = state.updatedAt
            for (attempt in 0 until 2) {
                try {
                    val base = fetchDoc(dbPath, authHeader, transportId) ?: JSONObject().put("_id", transportId)
                    val doc = JSONObject(base.toString())
                    doc.put("type", "ep")
                    doc.put("slug", state.slug)
                    doc.put("guid", state.guid)
                    doc.put("positionMs", state.positionMs)
                    if (state.durationMs > 0) doc.put("durationMs", state.durationMs)
                    doc.put("speed", state.speed.toDouble())
                    doc.put("finished", state.finished)
                    // Unconditional, unlike the sub doc's only-when-set
                    // fields: an unstar must be able to clear the flag on
                    // the doc, not just fail to set it.
                    doc.put("starred", state.starred)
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

    /** PUT the shared `player:state` doc. Same GET-then-PUT discipline as
     *  [putEp]: preserves server-added fields (_rev) and retries once on
     *  409. */
    override suspend fun putPlayer(
        state: com.connor.podcasts.sync.PlayerState,
        device: String
    ): String? =
        withContext(Dispatchers.IO) {
            val (dbPath, authHeader) = session() ?: return@withContext null
            for (attempt in 0 until 2) {
                try {
                    val base = fetchDoc(dbPath, authHeader, PLAYER_DOC_ID)
                        ?: JSONObject().put("_id", PLAYER_DOC_ID)
                    val doc = JSONObject(base.toString())
                    val body = playerStateToJson(state)
                    for (key in body.keys()) {
                        doc.put(key, body.get(key))
                    }
                    doc.put("_id", PLAYER_DOC_ID)
                    val put = Request.Builder()
                        .url("$dbPath/${android.net.Uri.encode(PLAYER_DOC_ID, "")}")
                        .header("Authorization", authHeader)
                        .put(doc.toString().toRequestBody("application/json".toMediaType()))
                        .build()
                    client.newCall(put).execute().use { resp ->
                        if (resp.isSuccessful) return@withContext state.updatedAt
                        if (resp.code != 409) return@withContext null
                    }
                } catch (_: Exception) {
                    return@withContext null
                }
            }
            null
        }

    /** PUT the shared `folders:state` doc. Same GET-then-PUT discipline
     *  as [putPlayer]: preserves server-added fields (_rev) and retries
     *  once on 409. */
    override suspend fun putFolders(
        state: FolderSyncState,
        device: String
    ): String? =
        withContext(Dispatchers.IO) {
            val (dbPath, authHeader) = session() ?: return@withContext null
            for (attempt in 0 until 2) {
                try {
                    val base = fetchDoc(dbPath, authHeader, FOLDERS_DOC_ID)
                        ?: JSONObject().put("_id", FOLDERS_DOC_ID)
                    val doc = JSONObject(base.toString())
                    val body = folderStateToJson(state)
                    for (key in body.keys()) {
                        doc.put(key, body.get(key))
                    }
                    doc.put("_id", FOLDERS_DOC_ID)
                    val put = Request.Builder()
                        .url("$dbPath/${android.net.Uri.encode(FOLDERS_DOC_ID, "")}")
                        .header("Authorization", authHeader)
                        .put(doc.toString().toRequestBody("application/json".toMediaType()))
                        .build()
                    client.newCall(put).execute().use { resp ->
                        if (resp.isSuccessful) return@withContext state.updatedAt
                        if (resp.code != 409) return@withContext null
                    }
                } catch (_: Exception) {
                    return@withContext null
                }
            }
            null
        }

    /** GET one `ep:` doc by slug+guid (the before-play reconcile). */
    override suspend fun fetchEpDoc(slug: String, guid: String): JSONObject? =
        withContext(Dispatchers.IO) {
            val (dbPath, authHeader) = session() ?: return@withContext null
            fetchDoc(dbPath, authHeader, epDocId(slug, guid))
        }

    /**
     * Bulk-push ep docs: one POST to _all_docs (keys) fetches existing docs
     * (preserves server fields + _rev — the same GET-then-PUT discipline as
     * [putEp], just batched), then one _bulk_docs POST per 1000-doc chunk.
     * Per-doc conflicts (doc changed server-side between the two requests)
     * fall back to per-doc [putEp]. Returns the committed states, null on
     * transport failure.
     */
    override suspend fun putEpsBulk(states: List<EpisodeState>, device: String): List<EpisodeState>? =
        withContext(Dispatchers.IO) {
            val (dbPath, authHeader) = session() ?: return@withContext null
            val committed = ArrayList<EpisodeState>(states.size)
            for (chunk in states.chunked(BULK_CHUNK)) {
                try {
                    val byId = chunk.associateBy { epDocId(it.slug, it.guid) }
                    val baseById = fetchDocs(dbPath, authHeader, byId.keys.toList())
                    val docs = org.json.JSONArray()
                    for ((id, st) in byId) {
                        val base = baseById[id] ?: JSONObject().put("_id", id)
                        val doc = JSONObject(base.toString())
                        doc.put("type", "ep")
                        doc.put("slug", st.slug)
                        doc.put("guid", st.guid)
                        doc.put("positionMs", st.positionMs)
                        if (st.durationMs > 0) doc.put("durationMs", st.durationMs)
                        doc.put("speed", st.speed.toDouble())
                        doc.put("finished", st.finished)
                        doc.put("starred", st.starred)
                        doc.put("updatedAt", st.updatedAt)
                        doc.put("device", device)
                        docs.put(doc)
                    }
                    val body = JSONObject().put("docs", docs).toString()
                    val req = Request.Builder()
                        .url("$dbPath/_bulk_docs")
                        .header("Authorization", authHeader)
                        .post(body.toRequestBody("application/json".toMediaType()))
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@withContext null
                        val results = JSONObject(resp.body?.string() ?: "{}")
                            .optJSONArray("results") ?: return@withContext null
                        val conflicted = ArrayList<EpisodeState>()
                        for (i in 0 until results.length()) {
                            val r = results.getJSONObject(i)
                            val st = byId[r.optString("id")] ?: continue
                            if (r.optBoolean("ok")) committed.add(st) else conflicted.add(st)
                        }
                        // _bulk_docs can't merge with server fields per-doc;
                        // retry conflicts through the single-doc path.
                        for (st in conflicted) {
                            if (putEp(st, device) != null) committed.add(st)
                        }
                    }
                } catch (_: Exception) {
                    return@withContext null
                }
            }
            committed
        }

    /** One POST to _all_docs (keys + include_docs) for the given transport
     *  ids; missing docs are absent from the result. */
    private fun fetchDocs(dbPath: String, authHeader: String, transportIds: List<String>): Map<String, JSONObject> {
        return try {
            val body = JSONObject()
                .put("keys", JSONArray(transportIds))
                .put("include_docs", true)
                .toString()
            val req = Request.Builder()
                .url("$dbPath/_all_docs")
                .header("Authorization", authHeader)
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyMap()
                val rows = JSONObject(resp.body?.string() ?: "{}").optJSONArray("rows")
                    ?: return@use emptyMap()
                val out = HashMap<String, JSONObject>(rows.length())
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val doc = row.optJSONObject("doc") ?: continue
                    out[row.optString("id")] = doc
                }
                out
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun fetchDoc(dbPath: String, authHeader: String, transportId: String): JSONObject? {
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
        private const val BULK_CHUNK = 1000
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
        starred = doc.optBoolean("starred", false),
        updatedAt = "",
        lastSync = doc.optString("updatedAt", "")
    )
}
