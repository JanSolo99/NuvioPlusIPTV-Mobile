package com.nuvio.app.features.downloads

import android.content.Context
import android.content.SharedPreferences

/** Downloads belong to the device, not a profile (like recordings): one list for every profile. */
internal actual object DownloadsStorage {
    private const val preferencesName = "nuvio_downloads"
    private const val payloadKey = "downloads_payload"
    private const val sharedKey = "downloads_payload_shared"

    private var preferences: SharedPreferences? = null

    fun initialize(context: Context) {
        preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    }

    actual fun loadPayload(): String? =
        preferences?.getString(sharedKey, null)

    actual fun savePayload(payload: String) {
        preferences
            ?.edit()
            ?.putString(sharedKey, payload)
            ?.apply()
    }

    actual fun legacyProfilePayloads(): Map<String, String> =
        preferences?.all.orEmpty().mapNotNull { (key, value) ->
            if (key.removePrefix("${payloadKey}_").toIntOrNull() == null || !key.startsWith("${payloadKey}_")) null
            else (value as? String)?.let { key to it }
        }.toMap()

    actual fun removeLegacyPayloads(keys: Collection<String>) {
        val editor = preferences?.edit() ?: return
        keys.forEach(editor::remove)
        editor.apply()
    }
}
