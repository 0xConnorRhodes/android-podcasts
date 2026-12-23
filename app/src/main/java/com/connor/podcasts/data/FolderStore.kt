package com.connor.podcasts.data

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A home-screen folder. A podcast belongs to at most one folder or is unfiled. */
data class PodcastFolder(val id: String, val name: String)

/** Home grid item: a folder tile or an unfiled podcast tile, one shared order. */
sealed interface HomeItem {
    val key: String
    data class FolderItem(val folder: PodcastFolder) : HomeItem { override val key get() = "f:" + folder.id }
    data class PodcastItem(val slug: String) : HomeItem { override val key get() = "p:" + slug }
}

/** Stored home order filtered to live items, missing items appended in their natural order. */
fun orderedHomeItems(liveSlugs: List<String>, folders: List<PodcastFolder>, assignments: Map<String, String>, storedOrder: List<String>): List<HomeItem> {
    val unfiled = liveSlugs.filter { assignments[it] == null }
    val byKey = LinkedHashMap<String, HomeItem>()
    for (f in folders) byKey["f:" + f.id] = HomeItem.FolderItem(f)
    for (s in unfiled) byKey["p:" + s] = HomeItem.PodcastItem(s)
    val out = ArrayList<HomeItem>()
    for (k in storedOrder) byKey.remove(k)?.let { out.add(it) }
    out.addAll(byKey.values)
    return out
}

/** A folder's podcasts in its own stored order, missing members appended. */
fun orderedFolderSlugs(folderId: String, liveSlugs: List<String>, assignments: Map<String, String>, storedOrder: List<String>): List<String> {
    val members = liveSlugs.filter { assignments[it] == folderId }
    val rest = members.toMutableSet()
    val out = ArrayList<String>()
    for (s in storedOrder) if (s in rest) { out.add(s); rest.remove(s) }
    out.addAll(members.filter { it in rest })
    return out
}

/** List view: folders alphabetical, then unfiled podcasts in home order. */
fun listViewItems(liveSlugs: List<String>, folders: List<PodcastFolder>, assignments: Map<String, String>, storedOrder: List<String>): List<HomeItem> {
    val foldersSorted = folders.sortedBy { it.name.lowercase() }.map { HomeItem.FolderItem(it) }
    val unfiled = orderedHomeItems(liveSlugs, emptyList(), assignments, storedOrder).filterIsInstance<HomeItem.PodcastItem>()
    return foldersSorted + unfiled
}

class FolderStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("folders", Context.MODE_PRIVATE)
    data class State(val folders: List<PodcastFolder> = emptyList(), val assignments: Map<String, String> = emptyMap(), val homeOrder: List<String> = emptyList(), val folderOrders: Map<String, List<String>> = emptyMap())
    private val _state = MutableStateFlow(load())
    val state: StateFlow<State> = _state
    /** Wired by App: every local mutation republishes the shared
     *  `folders:state` doc (FolderStateSync suppresses the echo while it
     *  adopts remote state). Null in unit tests. */
    var onChanged: (() -> Unit)? = null
    fun createFolder(name: String): PodcastFolder {
        val f = PodcastFolder(UUID.randomUUID().toString().take(8), name.trim())
        update(_state.value.copy(folders = _state.value.folders + f))
        return f
    }
    fun renameFolder(id: String, name: String) {
        update(_state.value.copy(folders = _state.value.folders.map { if (it.id == id) it.copy(name = name.trim()) else it }))
    }
    /** Delete a folder: its assignments are unfiled, its member order and
     *  its home tile go with it. */
    fun deleteFolder(id: String) {
        val s = _state.value
        update(s.copy(
            folders = s.folders.filter { it.id != id },
            assignments = s.assignments.filterValues { it != id },
            homeOrder = s.homeOrder.filter { it != "f:$id" },
            folderOrders = s.folderOrders - id
        ))
    }
    /** Replace the whole state from a sync pull (wholesale, including
     *  deletions made on the other device). */
    fun replaceAll(s: State) = update(s)
    fun setAssignment(slug: String, folderId: String?) {
        val a = _state.value.assignments.toMutableMap()
        if (folderId == null) a.remove(slug) else a[slug] = folderId
        update(_state.value.copy(assignments = a))
    }
    fun setHomeOrder(keys: List<String>) = update(_state.value.copy(homeOrder = keys))
    fun setFolderOrder(folderId: String, slugs: List<String>) = update(_state.value.copy(folderOrders = _state.value.folderOrders + (folderId to slugs)))
    private fun update(s: State) { _state.value = s; persist(s); onChanged?.invoke() }
    private fun load(): State = runCatching {
        val raw = prefs.getString(KEY, null) ?: return State()
        val o = JSONObject(raw)
        val folders = buildList { val a = o.optJSONArray("folders") ?: JSONArray(); for (i in 0 until a.length()) { val f = a.getJSONObject(i); add(PodcastFolder(f.getString("id"), f.getString("name"))) } }
        val assignments = buildMap { val a = o.optJSONObject("assignments") ?: JSONObject(); for (k in a.keys()) put(k, a.getString(k)) }
        val home = buildList { val a = o.optJSONArray("homeOrder") ?: JSONArray(); for (i in 0 until a.length()) add(a.getString(i)) }
        val fo = buildMap { val m = o.optJSONObject("folderOrders") ?: JSONObject(); for (k in m.keys()) { val a = m.getJSONArray(k); put(k, buildList { for (i in 0 until a.length()) add(a.getString(i)) }) } }
        State(folders, assignments, home, fo)
    }.getOrDefault(State())
    private fun persist(s: State) {
        val o = JSONObject().apply {
            put("folders", JSONArray().apply { s.folders.forEach { put(JSONObject().put("id", it.id).put("name", it.name)) } })
            put("assignments", JSONObject().apply { s.assignments.forEach { (k, v) -> put(k, v) } })
            put("homeOrder", JSONArray().apply { s.homeOrder.forEach { put(it) } })
            put("folderOrders", JSONObject().apply { s.folderOrders.forEach { (k, v) -> put(k, JSONArray().apply { v.forEach { put(it) } }) } })
        }
        prefs.edit { putString(KEY, o.toString()) }
    }
    companion object { private const val KEY = "folderState" }
}
