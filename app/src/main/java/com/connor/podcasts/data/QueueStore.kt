package com.connor.podcasts.data

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** One queued episode: which podcast feed, which item inside it. The feed
 *  snapshot resolves it back to title/artwork/enclosure at render or play
 *  time, so queue storage stays tiny and survives feed refreshes. */
data class QueueItem(val slug: String, val guid: String) {
    val key: String get() = "$slug\t$guid"
}

/**
 * The Up Next queue: a single global, ordered, locally-persisted list.
 * Playback consumes the head when an episode ends (see PlayerConnection);
 * empty queue means playback stops — the queue replaces the old
 * per-podcast feed-order auto-advance.
 *
 * Same SharedPreferences-JSON-blob persistence pattern as SubsStore.
 * Each episode appears at most once: queueing repositions it instead of
 * duplicating it.
 *
 * Nothing but Connor's own actions (or playback consuming the head) may
 * shrink this list. In particular there is NO automatic cleanup of
 * entries that stop resolving against a feed snapshot: a refresh whose
 * snapshot no longer carries a queued episode must not delete it (that
 * purge, in QueuePage, is what emptied the queue on the first launch
 * after an app update — see
 * $home_repo/apps/android/learnings/queue-page-purge-silently-empties-queue.md). And a stored
 * blob that cannot be parsed surfaces as [loadError] with the blob
 * preserved, never as a silent empty queue.
 */
class QueueStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("queue", Context.MODE_PRIVATE)

    /** Why the persisted queue could not be read at startup, or null when
     *  it read cleanly (a fresh install with nothing stored included).
     *  When set, [items] is empty but the unreadable blob has been
     *  preserved verbatim under the backup key, and QueuePage shows this
     *  text: an unreadable store is a visible error, not an empty queue. */
    var loadError: String? = null
        private set

    private val flow = MutableStateFlow(load())
    val items: StateFlow<List<QueueItem>> = flow

    /** Called after every local queue mutation (add/remove/reorder/clear/
     *  advance/play-replace). App wires this to PlayerStateSync so the
     *  shared queue in `player:state` republishes. Not called for remote
     *  adoptions — replaceAll is the shared state arriving, not a change
     *  to publish. */
    var onChanged: (() -> Unit)? = null

    val size: Int get() = flow.value.size

    fun indexOf(slug: String, guid: String): Int =
        flow.value.indexOfFirst { it.slug == slug && it.guid == guid }

    fun contains(slug: String, guid: String): Boolean = indexOf(slug, guid) >= 0

    /** Insert at the head (Play next). An existing entry moves here. */
    fun addNext(item: QueueItem) {
        val next = listOf(item) + flow.value.filter { it.key != item.key }
        flow.value = next
        persist(next)
        onChanged?.invoke()
    }

    /** Append at the tail (Play last). An existing entry moves here. */
    fun addLast(item: QueueItem) {
        val next = flow.value.filter { it.key != item.key } + item
        flow.value = next
        persist(next)
        onChanged?.invoke()
    }

    /**
     * The queue after a play press replaces the loaded episode: [pressed]
     * becomes current and leaves the queue, and the outgoing [current] takes
     * the spot right after it — inserted at the head if absent, moved there
     * if already queued (never duplicated). A null [current] (nothing was
     * loaded) or [current] == [pressed] (replaying the loaded episode)
     * leaves the queue unchanged apart from [pressed] leaving. Playback
     * positions live in EpisodeStore, keyed by slug+guid, so no position
     * can be lost or reset here.
     */
    fun playReplacesCurrent(pressed: QueueItem, current: QueueItem?) {
        val keep = current?.takeIf { it.key != pressed.key }
        val next = buildList {
            if (keep != null) add(keep)
            addAll(flow.value.filter { it.key != pressed.key && it.key != keep?.key })
        }
        if (next == flow.value) return
        flow.value = next
        persist(next)
        onChanged?.invoke()
    }

    fun remove(slug: String, guid: String) {
        val next = flow.value.filter { !(it.slug == slug && it.guid == guid) }
        if (next.size == flow.value.size) return
        flow.value = next
        persist(next)
        onChanged?.invoke()
    }

    /** Replace the whole queue from a `player:state` pull (the shared Up
     *  Next). Bad rows dropped, duplicates collapsed keeping first order.
     *  Does NOT fire [onChanged]: this is the shared state arriving, not a
     *  local change to publish. */
    fun replaceAll(items: List<QueueItem>) {
        val next = buildList {
            val seen = mutableSetOf<String>()
            for (item in items) {
                if (item.slug.isBlank() || item.guid.isBlank()) continue
                if (!seen.add(item.key)) continue
                add(item)
            }
        }
        if (next == flow.value) return
        flow.value = next
        persist(next)
    }

    fun head(): QueueItem? = flow.value.firstOrNull()

    /** Take the head off the queue (the finished-episode advance). */
    fun popHead(): QueueItem? {
        val head = flow.value.firstOrNull() ?: return null
        val next = flow.value.drop(1)
        flow.value = next
        persist(next)
        onChanged?.invoke()
        return head
    }

    fun move(from: Int, to: Int) {
        val current = flow.value
        if (from !in current.indices || to !in current.indices || from == to) return
        val item = current[from]
        val next = current.toMutableList().apply {
            removeAt(from)
            add(to, item)
        }
        flow.value = next
        persist(next)
        onChanged?.invoke()
    }

    fun clear() {
        flow.value = emptyList()
        persist(flow.value)
        onChanged?.invoke()
    }

    private fun load(): List<QueueItem> {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(QueueItem(o.optString("slug"), o.optString("guid")))
                }
            }.filter { it.slug.isNotBlank() && it.guid.isNotBlank() }
        } catch (e: Exception) {
            // Preserve the unreadable blob before any later persist can
            // overwrite it, and surface the failure. The old code caught
            // this and returned emptyList(): the queue read as empty and
            // the next mutation destroyed the stored list for good.
            if (prefs.getString(KEY_BACKUP, null) == null) {
                prefs.edit { putString(KEY_BACKUP, raw) }
            }
            loadError = "${e.javaClass.simpleName}: ${e.message}"
            emptyList()
        }
    }

    private fun persist(items: List<QueueItem>) {
        prefs.edit {
            putString(
                KEY,
                JSONArray().apply {
                    for (i in items) put(JSONObject().put("slug", i.slug).put("guid", i.guid))
                }.toString()
            )
        }
    }

    companion object {
        private const val KEY = "queue"
        private const val KEY_BACKUP = "queueUnreadableBackup"
    }
}
