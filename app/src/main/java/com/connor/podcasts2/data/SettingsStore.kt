package com.connor.podcasts2.data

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

    private val _defaultGainDb = MutableStateFlow(prefs.getFloat(KEY_GAIN, -6f))
    val defaultGainDb: StateFlow<Float> = _defaultGainDb

    private val _refreshUnmeteredOnly = MutableStateFlow(prefs.getBoolean(KEY_UNMETERED, true))
    val refreshUnmeteredOnly: StateFlow<Boolean> = _refreshUnmeteredOnly

    fun setDeviceName(name: String) {
        _deviceName.value = name.trim().ifEmpty { defaultDeviceName() }
        prefs.edit { putString(KEY_DEVICE, _deviceName.value) }
    }

    fun setDefaultGainDb(gain: Float) {
        _defaultGainDb.value = gain
        prefs.edit { putFloat(KEY_GAIN, gain) }
    }

    fun setRefreshUnmeteredOnly(only: Boolean) {
        _refreshUnmeteredOnly.value = only
        prefs.edit { putBoolean(KEY_UNMETERED, only) }
    }

    companion object {
        private const val KEY_DEVICE = "deviceName"
        private const val KEY_GAIN = "defaultGainDb"
        private const val KEY_UNMETERED = "refreshUnmeteredOnly"

        fun defaultDeviceName(): String = android.os.Build.MODEL ?: "android"
    }
}
