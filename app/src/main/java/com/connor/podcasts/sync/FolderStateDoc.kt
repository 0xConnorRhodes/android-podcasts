package com.connor.podcasts.sync

import com.connor.podcasts.data.FolderStore
import com.connor.podcasts.data.PodcastFolder
import org.json.JSONArray
import org.json.JSONObject

/** `_id` of the one shared folder-state doc in the sync database. */
const val FOLDERS_DOC_ID = "folders:state"

/**
 * The whole shared `folders:state` doc: the folder list, the slug to
 * folder assignments, the home grid order, and each folder's member
 * order. One doc per database, last writer wins by [updatedAt], adopted
 * wholesale (a folder deleted on one device is gone on the other).
 * Folder ids are random and device-independent; assignments key on the
 * subscription slug, which is the same on every device.
 */
data class FolderSyncState(
    val state: FolderStore.State,
    val updatedAt: String,
    val device: String
)

/** Parse a `folders:state` doc body. Null when unusable (wrong shape). */
fun folderDocToState(doc: JSONObject): FolderSyncState? {
    if (doc.optString("type") != "folders") return null
    val updatedAt = doc.optString("updatedAt")
    if (updatedAt.isEmpty()) return null
    val folders = buildList {
        val a = doc.optJSONArray("folders") ?: JSONArray()
        for (i in 0 until a.length()) {
            val f = a.optJSONObject(i) ?: continue
            val id = f.optString("id")
            if (id.isNotBlank()) add(PodcastFolder(id, f.optString("name")))
        }
    }
    val assignments = buildMap {
        val a = doc.optJSONObject("assignments") ?: JSONObject()
        for (k in a.keys()) put(k, a.getString(k))
    }
    val homeOrder = buildList {
        val a = doc.optJSONArray("homeOrder") ?: JSONArray()
        for (i in 0 until a.length()) add(a.getString(i))
    }
    val folderOrders = buildMap {
        val m = doc.optJSONObject("folderOrders") ?: JSONObject()
        for (k in m.keys()) {
            val a = m.optJSONArray(k) ?: continue
            put(k, buildList { for (i in 0 until a.length()) add(a.getString(i)) })
        }
    }
    return FolderSyncState(
        state = FolderStore.State(folders, assignments, homeOrder, folderOrders),
        updatedAt = updatedAt,
        device = doc.optString("device")
    )
}

/** Doc body for a PUT (no `_id`/`_rev`; SyncApi merges those onto the
 *  fetched base doc, same discipline as the player put). */
fun folderStateToJson(sync: FolderSyncState): JSONObject = JSONObject().apply {
    val s = sync.state
    put("type", "folders")
    put("folders", JSONArray().apply {
        s.folders.forEach { put(JSONObject().put("id", it.id).put("name", it.name)) }
    })
    put("assignments", JSONObject().apply { s.assignments.forEach { (k, v) -> put(k, v) } })
    put("homeOrder", JSONArray().apply { s.homeOrder.forEach { put(it) } })
    put("folderOrders", JSONObject().apply {
        s.folderOrders.forEach { (k, v) -> put(k, JSONArray().apply { v.forEach { put(it) } }) }
    })
    put("updatedAt", sync.updatedAt)
    put("device", sync.device)
}

/**
 * The merge guard, same discipline as the player doc: a remote state is
 * adopted only when its `updatedAt` beats BOTH the recorded lastSync
 * (set after every successful push and pull, so this device's own pushes
 * never read as a newer remote) and the timestamp of the last local
 * write. Anything else keeps the local state.
 */
fun shouldAdoptFolderState(remoteUpdatedAt: String, lastSync: String, localUpdatedAt: String): Boolean =
    isNewerTs(remoteUpdatedAt, lastSync) && isNewerTs(remoteUpdatedAt, localUpdatedAt)
