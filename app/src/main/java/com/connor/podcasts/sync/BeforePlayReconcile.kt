package com.connor.podcasts.sync

import com.connor.podcasts.data.EpisodeStore
import com.connor.podcasts.net.epDocToState
import org.json.JSONObject

/**
 * The before-play reconcile (the Audiobooks app's reconcileBeforeResume /
 * promptRemoteIfAhead mechanics, minus the prompt — Connor's call): pull
 * the current episode's `ep:` doc from the server and, when another device
 * has a genuinely newer write at a FURTHER position, adopt it and report a
 * jump. The caller starts playback from the local position immediately and
 * applies the jump in the background (never blocking on the network);
 * before seeking it snapshots the local position into the seek history so
 * the jump can be undone from the history dropdown.
 *
 * Further-position-wins is the whole point here, but a remote doc only
 * moves the playhead when it is genuinely newer than the last remote write
 * this device has seen ([EpisodeState.lastSync]) — an echoed own push or a
 * stale doc never rewinds a further local position (same rule the
 * SyncEngine pull guard enforces, on the play path).
 */
class BeforePlayReconciler(
    private val episodes: EpisodeStore,
    private val fetchEpDoc: suspend (slug: String, guid: String) -> JSONObject?
) {
    /** The remote position to jump to, and the device that wrote it (the
     *  history dropdown labels the entry with it). */
    data class Jump(val positionMs: Long, val device: String)

    suspend fun reconcile(slug: String, guid: String): Jump? {
        val doc = fetchEpDoc(slug, guid) ?: return null
        val remote = runCatching { epDocToState(doc) }.getOrNull() ?: return null
        val local = episodes.get(slug, guid)
        val localPos = local?.positionMs ?: 0L
        val seenRemoteAt = local?.lastSync ?: ""
        if (remote.lastSync.isEmpty()) return null
        if (!isNewerTs(remote.lastSync, seenRemoteAt)) return null
        if (remote.positionMs <= localPos) return null
        // Adopt before the jump so the store and the player agree even if
        // the caller skips the seek (and so the 5s ticker pushes the remote
        // position, not the stale local one).
        episodes.adopt(remote)
        return Jump(remote.positionMs, doc.optString("device"))
    }
}
