package com.nuvio.app.features.downloads

internal expect object DownloadsStorage {
    fun loadPayload(): String?
    fun savePayload(payload: String)

    /** Lists kept per profile by earlier versions (key -> payload), merged into the shared one once. */
    fun legacyProfilePayloads(): Map<String, String>
    fun removeLegacyPayloads(keys: Collection<String>)
}
