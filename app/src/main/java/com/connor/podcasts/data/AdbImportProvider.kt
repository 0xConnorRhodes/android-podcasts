package com.connor.podcasts.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.util.Log

/** ADB settings import: only adb shell uid may call. */
class AdbImportProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val result = Bundle()
        val uid = Binder.getCallingUid()
        if (uid != 2000 && uid != 0) {
            result.putString("result", "rejected"); result.putString("reason", "caller_not_adb"); return result
        }
        if (method != "import") {
            result.putString("result", "rejected"); result.putString("reason", "unknown_method"); return result
        }
        val blob = extras?.getString("blob") ?: arg
        if (blob.isNullOrBlank()) {
            result.putString("result", "rejected"); result.putString("reason", "empty_blob"); return result
        }
        return try {
            val bundle = SettingsImport.parse(blob)
            val applied = SettingsImport.apply(bundle, SettingsStore(context!!))
            Log.i("AdbSettingsImport", "RESULT APPLIED fields=${applied.sorted()}")
            result.putString("result", "applied")
            result.putString("fields", applied.sorted().joinToString(","))
            result
        } catch (e: Exception) {
            Log.w("AdbSettingsImport", "RESULT REJECTED reason=${e.message}")
            result.putString("result", "rejected"); result.putString("reason", e.message ?: "error"); result
        }
    }
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0
}
