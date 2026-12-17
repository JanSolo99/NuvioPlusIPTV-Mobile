package com.nuvio.app.features.livetv.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import com.nuvio.app.features.livetv.record.NetworkFolderConfig
import com.nuvio.app.features.livetv.record.RecordingStorageSelection

/** Hardware and local-storage choices travel only in a deliberate device-settings backup. */
internal object DeviceLocalSettingsBackup {
    private val booleans = setOf(LiveTvKeys.catchupCache, LiveTvKeys.timeshiftEnabled, LiveTvKeys.rewindAlways, LiveTvKeys.showCommercialSkip, LiveTvKeys.autoSkipCommercials, LiveTvKeys.detectCommercials)
    private fun base(key: String) = key.replace(LiveTvKeys.PROFILE_SUFFIX, "")
    private fun valid(key: String, entry: Any?): Boolean {
        val value = entry as? JsonObject ?: return false
        val raw = value["v"] as? JsonPrimitive ?: return false
        return when (base(key)) {
            LiveTvKeys.recordingOptimization -> value["t"] == JsonPrimitive("str") && raw.isString && raw.content in setOf("OFF", "HEVC")
            LiveTvKeys.networkFolderOwn -> key == LiveTvKeys.networkFolderOwn && value["t"] == JsonPrimitive("str") &&
                raw.isString && NetworkFolderConfig.fromJson(raw.content) != null
            LiveTvKeys.recordingStorage -> key == LiveTvKeys.recordingStorage && value["t"] == JsonPrimitive("str") &&
                raw.isString && RecordingStorageSelection.normalize(raw.content) == raw.content
            in booleans -> value["t"] == JsonPrimitive("b") && !raw.isString && raw.booleanOrNull != null
            LiveTvKeys.timeshiftMinutes -> value["t"] == JsonPrimitive("i") && !raw.isString && raw.intOrNull?.let { it in 1..30 } == true
            LiveTvKeys.recordingKeepDays -> key == LiveTvKeys.recordingKeepDays && value["t"] == JsonPrimitive("i") &&
                !raw.isString && raw.intOrNull in LiveTvKeys.RECORDING_RETENTION_DAYS
            else -> false
        }
    }

    private fun container(data: JsonObject): JsonObject? = runCatching {
        if (!DeviceSettingsBackupCompatibility.containsValidSettings(data)) return null
        parseObject(data.optJSONObject(DeviceSettingsBackupCompatibility.KEY)!!.optString("v"))
    }.getOrNull()

    private fun readableContainer(data: JsonObject): JsonObject? = runCatching {
        val stored = data.optJSONObject(DeviceSettingsBackupCompatibility.KEY) ?: return null
        val raw = stored["v"] as? JsonPrimitive ?: return null
        if (stored["t"] != JsonPrimitive("str") || !raw.isString) return null
        parseObject(raw.content)
    }.getOrNull()

    private fun entry(payload: JsonObject) = buildJsonObject { put("t", "str"); put("v", payload.toString()) }

    /** Also removes a TV backup's opaque copy before the mobile adapters can carry it. */
    fun forSync(data: JsonObject): JsonObject {
        fun localOnly(key: String) = LiveTvKeys.isDeviceLocalSettingKey(key)
        val out = data.filterKeys { !localOnly(it) }.toMutableMap()
        val payload = readableContainer(data)
        if (payload != null) {
            val cleaned = payload.toMutableMap()
            for (section in listOf("liveTv", "playback")) payload.optJSONObject(section)?.let { values ->
                cleaned[section] = JsonObject(values.filterKeys { !localOnly(it) })
            }
            if (cleaned != payload) out[DeviceSettingsBackupCompatibility.KEY] = entry(JsonObject(cleaned))
        }
        return JsonObject(out)
    }

    fun entries(data: JsonObject): JsonObject {
        val legacy = data.filter { (key, value) -> valid(key, value) }
        val current = container(data)?.optJSONObject("liveTv").orEmpty()
            .filter { (key, value) -> valid(key, value) }
        return JsonObject(legacy + current)
    }

    fun values(data: JsonObject): Map<String, PrefValue> = entries(data).mapValues { (_, element) ->
        val value = element as JsonObject
        when (value.optString("t")) {
            "b" -> PrefValue.Bool(value.optBoolean("v"))
            "i" -> PrefValue.Int(value.optInt("v"))
            else -> PrefValue.Str(value.optString("v"))
        }
    }

    /** Automatic Drive saves retain the last deliberate snapshot, never current local choices. */
    fun keepSaved(data: JsonObject, saved: JsonObject?): JsonObject {
        val prior = saved?.let(::container)?.optJSONObject("liveTv").orEmpty()
            .filter { (key, value) -> valid(key, value) }
        if (prior.isEmpty()) return data
        val payload = container(data) ?: buildJsonObject {
            put("version", 1); put("liveTv", JsonObject(emptyMap())); put("playback", JsonObject(emptyMap()))
        }
        return JsonObject(data + (DeviceSettingsBackupCompatibility.KEY to entry(JsonObject(payload +
            ("liveTv" to JsonObject(payload.optJSONObject("liveTv")!! + prior))))))
    }

    fun export(data: JsonObject, local: Map<String, PrefValue>, mode: String, retentionDays: Int = 0): JsonObject {
        val payload = container(data) ?: buildJsonObject {
            put("version", 1); put("liveTv", JsonObject(emptyMap())); put("playback", JsonObject(emptyMap()))
        }
        val live = payload.optJSONObject("liveTv")!!.filterKeys { !LiveTvKeys.isDeviceLocalSettingKey(it) }.toMutableMap()
        local.forEach { (key, value) ->
            val encoded = when (value) {
                is PrefValue.Str -> buildJsonObject { put("t", "str"); put("v", value.value) }
                is PrefValue.Bool -> buildJsonObject { put("t", "b"); put("v", value.value) }
                is PrefValue.Int -> buildJsonObject { put("t", "i"); put("v", value.value) }
                else -> null
            }
            if (key != LiveTvKeys.recordingKeepDays && valid(key, encoded)) live[key] = encoded!!
        }
        // Defaults must be explicit so restoring Off/Never disables an enabled receiving device.
        live[LiveTvKeys.recordingOptimization] = buildJsonObject { put("t", "str"); put("v", mode) }
        live[LiveTvKeys.recordingStorage] = buildJsonObject {
            put("t", "str"); put("v", RecordingStorageSelection.normalize((local[LiveTvKeys.recordingStorage] as? PrefValue.Str)?.value))
        }
        for (key in booleans) live[key] = buildJsonObject { put("t", "b"); put("v", (local[key] as? PrefValue.Bool)?.value ?: false) }
        live[LiveTvKeys.timeshiftMinutes] = buildJsonObject {
            put("t", "i"); put("v", ((local[LiveTvKeys.timeshiftMinutes] as? PrefValue.Int)?.value ?: 10).coerceIn(1, 30))
        }
        live[LiveTvKeys.recordingKeepDays] = buildJsonObject {
            put("t", "i"); put("v", retentionDays.takeIf { it in LiveTvKeys.RECORDING_RETENTION_DAYS } ?: 0)
        }
        return JsonObject(data + (DeviceSettingsBackupCompatibility.KEY to entry(JsonObject(payload +
            ("liveTv" to JsonObject(live))))))
    }
}

internal fun LiveTvPreferencesStore.withDeviceSettingsBackup(data: JsonObject): JsonObject {
    val settings = currentSettings()
    val confirmed = (rawDevice.value["recording_retention_confirmed_days"] as? PrefValue.Int)?.value
    val explicit = JsonObject(data + (LiveTvKeys.onDemandArtworkSource to buildJsonObject {
        put("t", "str"); put("v", settings.onDemandArtworkSource)
    }))
    return DeviceLocalSettingsBackup.export(explicit, rawData.value, settings.recordingOptimization,
        settings.recordingKeepDays.takeIf { it == confirmed } ?: 0)
}

internal fun LiveTvPreferencesStore.exportForBackup():JsonObject {
    val stamp=com.nuvio.app.features.sharing.SharingTransactions.snapshot()
    val result=withDeviceSettingsBackup(JsonObject(exportForSync()+ (com.nuvio.app.features.sharing.SharingBackup.KEY to com.nuvio.app.features.sharing.SharingBackup.encode(com.nuvio.app.features.sharing.SharingPlatform.export(true)))))
    com.nuvio.app.features.sharing.SharingTransactions.verify(stamp)
    return result
}

internal fun LiveTvPreferencesStore.importFromBackup(data: JsonObject, applyVpnBackup: Boolean = true): Set<String> =
    importFromSync(data, applyVpnBackup, restoreDeviceSettings = true)
