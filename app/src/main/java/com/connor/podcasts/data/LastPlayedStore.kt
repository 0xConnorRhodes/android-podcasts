package com.connor.podcasts.data

import android.content.Context
import androidx.core.content.edit
import org.json.JSONObject

/**
 * The "what was I playing" pointer: one persisted (slug, guid) pair, written
 * every time playback of an episode starts. This is the state that used to
 * be lost: the now-playing bar is derived from the live MediaController,
 * and when Android kills the process overnight (or an update restarts the
 * app) the controller comes back empty and the app showed "nothing playing"
 * even though positions were still in EpisodeStore. This store is the
 * missing pointer; PlayerConnection uses it to restore the episode —
 * paused, at its saved position — when the app opens.
 *
 * Contract (2026-11, Connor's explicit requirement): the pointer is NEVER
 * cleared automatically. The only legitimate clear is in
 * [decideRestore]'s UNRESTORABLE case — the episode itself is gone (feed
 * refreshed it away or subscription removed), so there is nothing to
 * restore; that one clear is deliberate and logged via telemetry. A
 * finished episode keeps its pointer (restore is skipped, not cleared).
 * The pointer survives process death, days of inactivity, and app updates
 * (SharedPreferences persist across updates — the applicationId is stable
 * on purpose, see app/build.gradle.kts).
 *
 * Since v303 the same blob is the mini player's cold-start card: every
 * episode load writes title/podcast/cover/position/duration next to the
 * pointer and every position save refreshes them, so the bar renders from
 * this ~200-byte file at first frame — ahead of the episode-states parse,
 * the feed-cache warm-up and the media controller connect, which the real
 * restore (PlayerConnection) still waits for.
 */
class LastPlayedStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("lastplayed", Context.MODE_PRIVATE)

    /** Latest episode playback started on, or null if none has ever been. */
    fun get(): LastPlayed? {
        val raw = prefs.getString(KEY, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            LastPlayed(
                slug = o.optString("slug"),
                guid = o.optString("guid"),
                savedAtMs = o.optLong("savedAtMs"),
                // optString turns an explicit null into the string "null"
                title = if (o.isNull("title")) null else o.optString("title").ifBlank { null },
                podcast = if (o.isNull("podcast")) null else o.optString("podcast").ifBlank { null },
                coverUrl = if (o.isNull("coverUrl")) null else o.optString("coverUrl").ifBlank { null },
                positionMs = o.optLong("positionMs"),
                durationMs = o.optLong("durationMs"),
                finished = o.optBoolean("finished", false)
            )
        }.getOrNull()?.takeIf { it.slug.isNotBlank() && it.guid.isNotBlank() }
    }

    /** Point at an episode. An unchanged pointer keeps its mini-player card
     *  (a remote player:state adopt re-sets the same pointer); a new one
     *  starts bare — [setCard] fills the card when the episode loads. */
    fun set(slug: String, guid: String) {
        val prev = get()
        val card = prev?.takeIf { it.slug == slug && it.guid == guid }
        write(
            LastPlayed(
                slug = slug, guid = guid, savedAtMs = System.currentTimeMillis(),
                title = card?.title, podcast = card?.podcast,
                // Another episode of the same podcast keeps its cover (the
                // next load peeks a possibly-cold cache for the real one).
                coverUrl = card?.coverUrl ?: prev?.takeIf { it.slug == slug }?.coverUrl,
                positionMs = card?.positionMs ?: 0L, durationMs = card?.durationMs ?: 0L
            )
        )
    }

    /** The mini-player card for the CURRENT pointer: everything the cold-start
     *  mini player draws (title, podcast, art, position, duration) without the
     *  episode states or the feed files. Written on every episode load (play,
     *  restore, session resumption — each right after the pointer was set to
     *  this episode). Never moves the pointer: a load of an episode the
     *  pointer has since left (a remote player:state adopt racing the
     *  cold-start restore) leaves the pointer alone, exactly as before. */
    fun setCard(
        slug: String,
        guid: String,
        title: String,
        podcast: String,
        coverUrl: String?,
        positionMs: Long,
        durationMs: Long
    ) {
        val cur = get()?.takeIf { it.slug == slug && it.guid == guid } ?: return
        write(
            cur.copy(
                savedAtMs = System.currentTimeMillis(),
                title = title, podcast = podcast,
                // A cold cache can miss the cover here (the caller peeks, never
                // reads): keep the podcast's known cover rather than dropping
                // it from the next cold start.
                coverUrl = coverUrl ?: cur.coverUrl,
                positionMs = positionMs, durationMs = durationMs,
                finished = false
            )
        )
    }

    /** Position/duration/finished of the pointed-at episode, as the player
     *  saves them. No-op for any other episode (the pointer moved first). */
    fun saveProgress(slug: String, guid: String, positionMs: Long, durationMs: Long, finished: Boolean) {
        val cur = get()?.takeIf { it.slug == slug && it.guid == guid } ?: return
        write(cur.copy(positionMs = positionMs, durationMs = durationMs, finished = finished))
    }

    private fun write(last: LastPlayed) {
        prefs.edit {
            putString(
                KEY,
                JSONObject()
                    .put("slug", last.slug)
                    .put("guid", last.guid)
                    .put("savedAtMs", last.savedAtMs)
                    .put("title", last.title ?: JSONObject.NULL)
                    .put("podcast", last.podcast ?: JSONObject.NULL)
                    .put("coverUrl", last.coverUrl ?: JSONObject.NULL)
                    .put("positionMs", last.positionMs)
                    .put("durationMs", last.durationMs)
                    .put("finished", last.finished)
                    .toString()
            )
        }
    }

    /** ONLY call this for the documented UNRESTORABLE case — see class doc. */
    fun clear() {
        prefs.edit { remove(KEY) }
    }

    companion object {
        private const val KEY = "lastPlayed"
    }
}

data class LastPlayed(
    val slug: String,
    val guid: String,
    val savedAtMs: Long,
    /** Mini-player card (v303): what the last load / position save wrote for
     *  this episode. Null title/podcast = a pointer this version (or an older
     *  build) never loaded — nothing to draw ahead of the live player. */
    val title: String? = null,
    val podcast: String? = null,
    val coverUrl: String? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val finished: Boolean = false
) {
    /** Enough to draw the mini player. A finished episode restores nothing
     *  (see [decideRestore]), so it has no card either. */
    val hasCard: Boolean
        get() = !title.isNullOrBlank() && !podcast.isNullOrBlank() && !finished
}

/** What PlayerConnection should do with the stored pointer at startup. */
enum class RestoreDecision {
    /** Load the episode paused at its saved position — the normal path. */
    RESTORE_PAUSED,

    /** The episode was listened to the end. Restore nothing (pointer stays). */
    SKIP_FINISHED,

    /** Sub or episode no longer exists (unsubscribed / refreshed away).
     *  Nothing to restore; clearing the pointer here is the one legitimate
     *  automatic clear — see LastPlayedStore's contract. */
    UNRESTORABLE_CLEAR
}

fun decideRestore(sub: Subscription?, episode: Episode?, state: EpisodeState?): RestoreDecision = when {
    sub == null || episode == null -> RestoreDecision.UNRESTORABLE_CLEAR
    state?.finished == true -> RestoreDecision.SKIP_FINISHED
    else -> RestoreDecision.RESTORE_PAUSED
}
