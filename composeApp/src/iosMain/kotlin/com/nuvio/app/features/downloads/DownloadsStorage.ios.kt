package com.nuvio.app.features.downloads

import platform.Foundation.NSUserDefaults

/** Downloads belong to the device, not a profile (like recordings): one list for every profile. */
internal actual object DownloadsStorage {
    private const val payloadKey = "downloads_payload"
    private const val sharedKey = "downloads_payload_shared"

    actual fun loadPayload(): String? =
        NSUserDefaults.standardUserDefaults.stringForKey(sharedKey)

    actual fun savePayload(payload: String) {
        NSUserDefaults.standardUserDefaults.setObject(payload, forKey = sharedKey)
    }

    actual fun legacyProfilePayloads(): Map<String, String> {
        val defaults = NSUserDefaults.standardUserDefaults
        return defaults.dictionaryRepresentation().keys.mapNotNull { key ->
            val name = key as? String ?: return@mapNotNull null
            if (!name.startsWith("${payloadKey}_") || name.removePrefix("${payloadKey}_").toIntOrNull() == null) null
            else defaults.stringForKey(name)?.let { name to it }
        }.toMap()
    }

    actual fun removeLegacyPayloads(keys: Collection<String>) {
        keys.forEach { NSUserDefaults.standardUserDefaults.removeObjectForKey(it) }
    }
}
