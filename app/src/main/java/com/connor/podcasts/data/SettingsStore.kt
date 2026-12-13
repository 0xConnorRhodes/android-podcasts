package com.connor.podcasts.data

import android.content.Context
import androidx.core.content.edit
import com.connor.podcasts.sync.ViewState
import com.connor.podcasts.sync.filterFromCanonical
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** App settings: device name for sync docs, the global default preamp gain,
 *  whether feeds refresh over any network or only unmetered ones, and the
 *  user-entered server settings (CouchDB sync, the private feed server,
 *  local diagnostics). The server settings are configured once in Settings;
 *  secrets are stored Keystore-encrypted at rest and nothing is baked into
 *  the build. Sync stays off and video channel registration stays hidden until
 *  they are filled in. */
class SettingsStore(context: Context, cipher: SecretCipher = KeystoreCipher()) {
    private val prefs = context.applicationContext
        .getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val cipher = cipher

    private val _deviceName = MutableStateFlow(prefs.getString(KEY_DEVICE, defaultDeviceName())!!)
    val deviceName: StateFlow<String> = _deviceName

    private val _defaultGainDb = MutableStateFlow(
        if (prefs.getBoolean(KEY_GAIN_MIGRATED, false)) {
            prefs.getFloat(KEY_GAIN, 0f)
        } else {
            // one-shot relabel to true dB (was value/10 effective); absent -> 0
            prefs.getFloat(KEY_GAIN, 0f) / 10f
        }
    )
    val defaultGainDb: StateFlow<Float> = _defaultGainDb

    private val _refreshUnmeteredOnly = MutableStateFlow(prefs.getBoolean(KEY_UNMETERED, true))
    val refreshUnmeteredOnly: StateFlow<Boolean> = _refreshUnmeteredOnly

    /** Skip silence during playback (ExoPlayer skipSilenceEnabled). */
    private val _skipSilence = MutableStateFlow(prefs.getBoolean(KEY_SKIP_SILENCE, true))
    val skipSilence: StateFlow<Boolean> = _skipSilence

    /** Subscription list style, mirroring AntennaPod: a text list or a grid
     *  of cover art (3 columns). */
    private val _gridView = MutableStateFlow(prefs.getBoolean(KEY_GRID_VIEW, false))
    val gridView: StateFlow<Boolean> = _gridView

    /** Whether grid tiles carry the podcast title underneath (AntennaPod
     *  "Show titles"). */
    private val _gridShowTitles = MutableStateFlow(prefs.getBoolean(KEY_GRID_TITLES, true))
    val gridShowTitles: StateFlow<Boolean> = _gridShowTitles

    /** Last folder a clip was saved to (SAF tree uri), preselected in the
     *  save-clip dialog. */
    private val _clipFolderUri = MutableStateFlow(prefs.getString(KEY_CLIP_FOLDER, null))
    val clipFolderUri: StateFlow<String?> = _clipFolderUri

    // ---- server settings, entered once in Settings -----------------------
    // The CouchDB connection: sync (positions, subscriptions, the shared
    // player:state doc) runs only when all four fields are set. The stored
    // password is Keystore-encrypted; a value that fails to decrypt (a
    // restored-from-backup prefs file, a Keystore reset) reads as unset,
    // which just means sync stays off until it is entered again.
    private val _couchUrl = MutableStateFlow(prefs.getString(KEY_COUCH_URL, "").orEmpty())
    val couchUrl: StateFlow<String> = _couchUrl
    private val _couchDbName = MutableStateFlow(prefs.getString(KEY_COUCH_DB, "").orEmpty())
    val couchDbName: StateFlow<String> = _couchDbName
    private val _couchUser = MutableStateFlow(prefs.getString(KEY_COUCH_USER, "").orEmpty())
    val couchUser: StateFlow<String> = _couchUser
    private val _couchPassword = MutableStateFlow(decryptSecret(prefs.getString(KEY_COUCH_PASSWORD, null)))
    val couchPassword: StateFlow<String> = _couchPassword

    /** The private feed server (base URL + api key): registers video channel
     *  channels and carries the api key header for its own feed and file
     *  URLs. Empty base = the feature is hidden and every host is public. */
    private val _feedServerBase = MutableStateFlow(prefs.getString(KEY_FEED_BASE, "").orEmpty())
    val feedServerBase: StateFlow<String> = _feedServerBase
    private val _feedServerKey = MutableStateFlow(decryptSecret(prefs.getString(KEY_FEED_KEY, null)))
    val feedServerKey: StateFlow<String> = _feedServerKey

    /** Local diagnostics: app events and crash records appended to a file
     *  in the app's own storage, nothing leaves the device. Off by default. */
    private val _diagnosticsEnabled = MutableStateFlow(prefs.getBoolean(KEY_DIAGNOSTICS, false))
    val diagnosticsEnabled: StateFlow<Boolean> = _diagnosticsEnabled

    /** True when sync has everything it needs. The engine's `online` gate
     *  reads this per call, so filling the fields in turns sync on without
     *  a process restart. */
    fun syncConfigured(): Boolean =
        _couchUrl.value.isNotBlank() && _couchDbName.value.isNotBlank() &&
            _couchUser.value.isNotBlank() && _couchPassword.value.isNotBlank()

    fun feedServerConfigured(): Boolean = _feedServerBase.value.isNotBlank()

    fun setCouchUrl(url: String) {
        _couchUrl.value = url.trim().trimEnd('/')
        prefs.edit { putString(KEY_COUCH_URL, _couchUrl.value) }
    }

    fun setCouchDbName(db: String) {
        _couchDbName.value = db.trim()
        prefs.edit { putString(KEY_COUCH_DB, _couchDbName.value) }
    }

    fun setCouchUser(user: String) {
        _couchUser.value = user.trim()
        prefs.edit { putString(KEY_COUCH_USER, _couchUser.value) }
    }

    fun setCouchPassword(password: String) {
        _couchPassword.value = password
        prefs.edit { putString(KEY_COUCH_PASSWORD, cipher.encrypt(password)) }
    }

    fun setFeedServerBase(base: String) {
        _feedServerBase.value = base.trim().trimEnd('/')
        prefs.edit { putString(KEY_FEED_BASE, _feedServerBase.value) }
    }

    fun setFeedServerKey(key: String) {
        _feedServerKey.value = key
        prefs.edit { putString(KEY_FEED_KEY, cipher.encrypt(key)) }
    }

    fun setDiagnosticsEnabled(enabled: Boolean) {
        _diagnosticsEnabled.value = enabled
        prefs.edit { putBoolean(KEY_DIAGNOSTICS, enabled) }
    }

    private fun decryptSecret(stored: String?): String {
        if (stored.isNullOrBlank()) return ""
        return runCatching { cipher.decrypt(stored) }.getOrDefault("")
    }

    /** Swipe down on the full player to dismiss it: the commit distance in
     *  dp, judged from the raw drag displacement at release. Default 150dp,
     *  matching the podcasts app's mini-player setting. */
    private val _dismissSwipeDp = MutableStateFlow(
        prefs.getInt(KEY_DISMISS_SWIPE_DP, DEFAULT_DISMISS_SWIPE_DP)
    )
    val dismissSwipeDp: StateFlow<Int> = _dismissSwipeDp

    fun setDismissSwipeDp(distanceDp: Int) {
        _dismissSwipeDp.value = distanceDp
        prefs.edit { putInt(KEY_DISMISS_SWIPE_DP, distanceDp) }
    }

    /** Called by the player-state-synced setters (speed, New-inbox
     *  exclusions, per-podcast filter/sort). App wires this to
     *  PlayerStateSync so the shared `player:state` doc republishes. */
    var onPlayerStateChanged: (() -> Unit)? = null

    /** The one global playback speed: the speed Connor last chose, applied
     *  at load time to every item (see PlayerConnection.loadEpisode).
     *  Playback speed is a listener preference, not a per-episode
     *  property: it used to be read from each episode's own EpisodeState
     *  at load, so a fresh next episode in the queue (state speed still
     *  the 1f default) reset the player to 1x on every advance. */
    private val _playbackSpeed = MutableStateFlow(
        prefs.getFloat(KEY_PLAYBACK_SPEED, 1f).takeIf { it > 0f } ?: 1f
    )
    val playbackSpeed: StateFlow<Float> = _playbackSpeed

    fun setPlaybackSpeed(speed: Float) {
        if (speed <= 0f) return
        _playbackSpeed.value = speed
        prefs.edit { putFloat(KEY_PLAYBACK_SPEED, speed) }
        onPlayerStateChanged?.invoke()
    }

    fun setDeviceName(name: String) {
        _deviceName.value = name.trim().ifEmpty { defaultDeviceName() }
        prefs.edit { putString(KEY_DEVICE, _deviceName.value) }
    }

    /** Per-podcast episode list filter (all/unplayed/played/downloaded).
     *  Synced in `player:state` viewState (same canonical strings).
     *  Defaults to unplayed so a podcast opens on what's left to hear; an
     *  explicit pick is remembered per podcast. */
    fun episodeFilter(slug: String): String =
        prefs.getString("filter_$slug", null) ?: "unplayed"

    /** Slugs with an explicitly chosen filter, slug -> mode. */
    fun explicitFilters(): Map<String, String> =
        prefs.all.mapNotNull { (k, v) ->
            if (k.startsWith("filter_")) k.removePrefix("filter_") to (v as? String ?: "")
            else null
        }.toMap().filterValues { it.isNotBlank() }

    fun setEpisodeFilter(slug: String, mode: String) {
        prefs.edit { putString("filter_$slug", mode) }
        onPlayerStateChanged?.invoke()
    }

    /** Per-podcast episode list sort order ("newest"/"oldest"), from the
     *  podcast screen's filter menu. Synced in `player:state` viewState as
     *  "newest"/"oldest"/"feed" (null = feed order, translated at the sync
     *  boundary). Null = never chosen: the feed's own document order, the
     *  historical default. */
    fun episodeSort(slug: String): String? =
        prefs.getString("sort_$slug", null)?.takeIf { it == "newest" || it == "oldest" }

    /** Slugs with an explicitly chosen sort, slug -> order. */
    fun explicitSorts(): Map<String, String> =
        prefs.all.mapNotNull { (k, v) ->
            if (k.startsWith("sort_")) k.removePrefix("sort_") to (v as? String ?: "")
            else null
        }.toMap().filterValues { it == "newest" || it == "oldest" }

    /** Null order clears the pick (back to feed order) — the "feed" value
     *  arriving from a `player:state` pull lands here. */
    fun setEpisodeSort(slug: String, order: String?) {
        prefs.edit {
            if (order == null) remove("sort_$slug") else putString("sort_$slug", order)
        }
        onPlayerStateChanged?.invoke()
    }

    /** Replace the whole per-podcast view state from a `player:state` pull:
     *  write every slug's filter/sort, clear local picks the shared doc no
     *  longer has (whole-doc last-writer-wins). Canonical "feed" sort
     *  clears the local key; unknown filter values fall back to default. */
    fun setViewStateAll(viewState: Map<String, ViewState>) {
        val keepFilters = mutableSetOf<String>()
        val keepSorts = mutableSetOf<String>()
        for ((slug, vs) in viewState) {
            prefs.edit { putString("filter_$slug", filterFromCanonical(vs.filter)) }
            keepFilters += slug
            if (vs.sort == com.connor.podcasts.sync.VIEW_SORT_FEED) {
                prefs.edit { remove("sort_$slug") }
            } else {
                prefs.edit { putString("sort_$slug", vs.sort) }
                keepSorts += slug
            }
        }
        for (slug in explicitFilters().keys) {
            if (slug !in keepFilters) prefs.edit { remove("filter_$slug") }
        }
        for (slug in explicitSorts().keys) {
            if (slug !in keepSorts) prefs.edit { remove("sort_$slug") }
        }
        onPlayerStateChanged?.invoke()
    }

    /** Podcasts hidden from the New-episodes inbox. Synced in
     *  `player:state` so the web inbox hides exactly the same podcasts. A StateFlow (not a getter)
     *  because the inbox rebuild re-keys on it: un-excluding must re-insert
     *  the podcast's episodes without reopening the screen. Cleared when the
     *  podcast is unsubscribed so a resubscribe starts un-excluded. */
    private val _newExcluded = MutableStateFlow(
        prefs.getStringSet(KEY_NEW_EXCLUDED, null).orEmpty().toSet()
    )
    val newExcluded: StateFlow<Set<String>> = _newExcluded

    fun isNewExcluded(slug: String): Boolean = slug in _newExcluded.value

    fun setNewExcluded(slug: String, excluded: Boolean) {
        val next = _newExcluded.value.toMutableSet()
        if (excluded) next += slug else next -= slug
        _newExcluded.value = next.toSet()
        prefs.edit { putStringSet(KEY_NEW_EXCLUDED, _newExcluded.value) }
        onPlayerStateChanged?.invoke()
    }

    /** Replace the whole exclusion set from a `player:state` pull
     *  (whole-doc last-writer-wins). */
    fun setNewExcludedAll(slugs: Set<String>) {
        _newExcluded.value = slugs
        prefs.edit { putStringSet(KEY_NEW_EXCLUDED, slugs) }
        onPlayerStateChanged?.invoke()
    }

    fun setDefaultGainDb(gain: Float) {
        _defaultGainDb.value = gain
        prefs.edit {
            putFloat(KEY_GAIN, gain)
            putBoolean(KEY_GAIN_MIGRATED, true)
        }
    }

    fun setRefreshUnmeteredOnly(only: Boolean) {
        _refreshUnmeteredOnly.value = only
        prefs.edit { putBoolean(KEY_UNMETERED, only) }
    }

    fun setSkipSilence(skip: Boolean) {
        _skipSilence.value = skip
        prefs.edit { putBoolean(KEY_SKIP_SILENCE, skip) }
    }

    fun setGridView(grid: Boolean) {
        _gridView.value = grid
        prefs.edit { putBoolean(KEY_GRID_VIEW, grid) }
    }

    fun setGridShowTitles(show: Boolean) {
        _gridShowTitles.value = show
        prefs.edit { putBoolean(KEY_GRID_TITLES, show) }
    }

    fun setClipFolderUri(uri: String) {
        _clipFolderUri.value = uri
        prefs.edit { putString(KEY_CLIP_FOLDER, uri) }
    }

    companion object {
        /** Commit distance options for the player swipe-down dismiss (dp),
         *  most sensitive first — mirrored in the audiobooks app's setting. */
        val DISMISS_SWIPE_OPTIONS = intArrayOf(50, 100, 150, 200)
        const val DEFAULT_DISMISS_SWIPE_DP = 150

        private const val KEY_DEVICE = "deviceName"
        private const val KEY_PLAYBACK_SPEED = "playbackSpeed"
        private const val KEY_DISMISS_SWIPE_DP = "dismissSwipeDp"
        private const val KEY_GAIN = "defaultGainDb"
        private const val KEY_UNMETERED = "refreshUnmeteredOnly"
        private const val KEY_SKIP_SILENCE = "skipSilence"
        private const val KEY_GRID_VIEW = "gridView"
        private const val KEY_GRID_TITLES = "gridShowTitles"
        private const val KEY_CLIP_FOLDER = "clipFolderUri"
        private const val KEY_GAIN_MIGRATED = "gainMigratedTrueDb"
        private const val KEY_NEW_EXCLUDED = "newExcluded"
        private const val KEY_COUCH_URL = "couchUrl"
        private const val KEY_COUCH_DB = "couchDbName"
        private const val KEY_COUCH_USER = "couchUser"
        private const val KEY_COUCH_PASSWORD = "couchPasswordEnc"
        private const val KEY_FEED_BASE = "feedServerBase"
        private const val KEY_FEED_KEY = "feedServerKeyEnc"
        private const val KEY_DIAGNOSTICS = "diagnosticsEnabled"

        fun defaultDeviceName(): String = android.os.Build.MODEL ?: "android"
    }
}
