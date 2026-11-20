package com.connor.podcasts.data

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import kotlin.math.abs

/**
 * Playback positions per episode, snapshotted right before a seek lands so
 * an accidental skip (a stray tap on the seek bar, a chapter jump) can be
 * undone from the "previous positions" list on the player screen. Newest
 * first. Same behavior as the audiobook player's SeekHistoryStore
 * (features/playbackScreen), adapted to episodes: episodes are single
 * files, so entries carry only a position, no chapter id. Per-episode keys
 * ("slug\tguid") keep episodes' histories independent.
 *
 * Persisted through SharedPreferences as one JSON array per episode;
 * survives process death like the other stores.
 */
class SeekHistoryStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("seek_history", Context.MODE_PRIVATE)

    fun entries(slug: String, guid: String): List<SeekHistoryEntry> {
        val raw = prefs.getString(key(slug, guid), null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val positionMs = arr.optLong(i)
                    if (positionMs > 0) add(SeekHistoryEntry(positionMs))
                }
            }
        }.getOrDefault(emptyList())
    }
    fun add(slug: String, guid: String, entry: SeekHistoryEntry) {
        if (entry.positionMs <= 0) return
        val current = entries(slug, guid)
            .filterNot { abs(it.positionMs - entry.positionMs) < DEDUP_MS }
            .toMutableList()
        current.add(0, entry)
        prefs.edit {
            putString(
                key(slug, guid),
                JSONArray().apply {
                    current.take(MAX_ENTRIES).forEach { put(it.positionMs) }
                }.toString()
            )
        }
    }

    private fun key(slug: String, guid: String) = "$slug\t$guid"

    companion object {
        private const val MAX_ENTRIES = 20
        private const val DEDUP_MS = 1000L
    }
}

/** A previously-played position in the current episode, in ms. [source]
 *  labels where it came from when it was not a local seek snapshot — the
 *  synced position another device wrote (labeled by device name in the
 *  history dropdown). */
data class SeekHistoryEntry(val positionMs: Long, val source: String? = null)
