package com.connor.podcasts.data

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** App settings: device name for sync docs, the global default preamp gain,
 *  and whether feeds refresh over any network or only unmetered ones. */
class SettingsStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("settings", Context.MODE_PRIVATE)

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

    fun setDeviceName(name: String) {
        _deviceName.value = name.trim().ifEmpty { defaultDeviceName() }
        prefs.edit { putString(KEY_DEVICE, _deviceName.value) }
    }

    /** Per-podcast episode list filter (all/unplayed/played/downloaded).
     *  Local-only, not synced. Defaults to unplayed so a podcast opens on
     *  what's left to hear; an explicit pick is remembered per podcast. */
    fun episodeFilter(slug: String): String =
        prefs.getString("filter_$slug", null) ?: "unplayed"

    fun setEpisodeFilter(slug: String, mode: String) {
        prefs.edit { putString("filter_$slug", mode) }
    }

    /** Per-podcast episode list sort order ("newest"/"oldest"), from the
     *  podcast screen's filter menu. Local-only, not synced. Null = never
     *  chosen: the feed's own document order, the historical default. */
    fun episodeSort(slug: String): String? =
        prefs.getString("sort_$slug", null)?.takeIf { it == "newest" || it == "oldest" }

    fun setEpisodeSort(slug: String, order: String) {
        prefs.edit { putString("sort_$slug", order) }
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
        private const val KEY_DEVICE = "deviceName"
        private const val KEY_GAIN = "defaultGainDb"
        private const val KEY_UNMETERED = "refreshUnmeteredOnly"
        private const val KEY_SKIP_SILENCE = "skipSilence"
        private const val KEY_GRID_VIEW = "gridView"
        private const val KEY_GRID_TITLES = "gridShowTitles"
        private const val KEY_CLIP_FOLDER = "clipFolderUri"
        private const val KEY_GAIN_MIGRATED = "gainMigratedTrueDb"

        fun defaultDeviceName(): String = android.os.Build.MODEL ?: "android"
    }
}
