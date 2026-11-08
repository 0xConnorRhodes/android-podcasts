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
                savedAtMs = o.optLong("savedAtMs")
            )
        }.getOrNull()?.takeIf { it.slug.isNotBlank() && it.guid.isNotBlank() }
    }

    fun set(slug: String, guid: String) {
        prefs.edit {
            putString(
                KEY,
                JSONObject()
                    .put("slug", slug)
                    .put("guid", guid)
                    .put("savedAtMs", System.currentTimeMillis())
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

data class LastPlayed(val slug: String, val guid: String, val savedAtMs: Long)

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
