package com.nuvio.app.features.livetv

import com.nuvio.app.features.livetv.data.*
import com.nuvio.app.features.livetv.record.RecordingRetention
import com.nuvio.app.features.livetv.record.NetworkFolderConfig
import com.nuvio.app.features.livetv.sync.LiveTvDriveSync
import com.nuvio.app.features.livetv.sync.SyncParts
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*

class PhoneDeviceSettingsBackupTest {
    private fun store() = LiveTvPreferencesStore().apply { installPersistence({ null }, {}) }
    private fun entry(type: String, value: Int) = buildJsonObject { put("t", type); put("v", value) }

    @Test fun localBufferChoicesDoNotUploadOrWakeAutomaticSync() = runTest {
        val phone = store()
        assertFalse(phone.currentSettings().timeshiftEnabled)
        assertFalse(phone.currentSettings().catchupCache)
        val portable = phone.exportForSync()
        var changes = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { phone.changes.collect { changes++ } }
        runCurrent()
        val before = changes
        phone.updateSettings { it.copy(timeshiftEnabled = true, rewindAlways = true, catchupCache = true, timeshiftMinutes = 20) }
        runCurrent()
        assertEquals(before, changes)
        assertEquals(portable, phone.exportForSync())
        assertTrue(phone.currentSettings().timeshiftEnabled)
        assertTrue(phone.currentSettings().catchupCache)
        assertEquals(20, phone.currentSettings().timeshiftMinutes)
    }

    @Test fun tvBufferAndRetentionChoicesNeverOptThePhoneIntoStorageWork() {
        val phone = store()
        val tv = buildJsonObject {
            for (key in listOf("timeshift_enabled", "rewind_always", "catchup_cache"))
                put(key, buildJsonObject { put("t", "b"); put("v", true) })
            put("timeshift_minutes", entry("i", 30))
            put("recording_keep_days", entry("i", 3))
        }
        phone.importFromSync(tv)
        assertFalse(phone.currentSettings().timeshiftEnabled)
        assertFalse(phone.currentSettings().rewindAlways)
        assertFalse(phone.currentSettings().catchupCache)
        assertEquals(0, phone.currentSettings().recordingKeepDays)
        for ((key, value) in tv) assertEquals(value, phone.exportForSync()[key])
        phone.updateSettings { it.copy(timeshiftEnabled = true) }
        assertEquals(tv["timeshift_enabled"], phone.exportForSync()["timeshift_enabled"])
    }

    @Test fun explicitFileRestoresPhoneChoicesAndOffDefaultsWithoutReplacingSources() = runTest {
        val source = store()
        source.updateSettings { it.copy(timeshiftEnabled = true, rewindAlways = true, catchupCache = true, timeshiftMinutes = 30) }
        RecordingRetention.configure(source, 7)
        val target = store()
        target.edit { it[LiveTvKeys.playlists] = PrefValue.Str("""[{"id":"local","name":"Local","url":"https://example.test/list.m3u"}]""") }
        val playlist = target.exportForSync()[LiveTvKeys.playlists]
        var reloads = 0
        val file = exportBackupFileText(source, "fixture", "Fixture", 1)
        importBackupFile(file, target) { reloads++ }.getOrThrow()
        assertTrue(target.currentSettings().timeshiftEnabled)
        assertTrue(target.currentSettings().rewindAlways)
        assertTrue(target.currentSettings().catchupCache)
        assertEquals(30, target.currentSettings().timeshiftMinutes)
        assertEquals(7, target.currentSettings().recordingKeepDays)
        assertEquals(PrefValue.Int(7), target.rawDevice.value[RecordingRetention.CONFIRMED_DAYS_KEY])
        assertEquals(playlist, target.exportForSync()[LiveTvKeys.playlists])
        assertEquals(1, reloads)
        importBackupFile(file, target) { reloads++ }.getOrThrow()
        assertEquals(1, reloads)
        importBackupFile(exportBackupFileText(store(), "fixture", "Fixture", 2), target) { reloads++ }.getOrThrow()
        assertFalse(target.currentSettings().timeshiftEnabled)
        assertFalse(target.currentSettings().rewindAlways)
        assertFalse(target.currentSettings().catchupCache)
        assertEquals(0, target.currentSettings().recordingKeepDays)
        assertEquals(PrefValue.Int(0), target.rawDevice.value[RecordingRetention.CONFIRMED_DAYS_KEY])
        assertEquals(playlist, target.exportForSync()[LiveTvKeys.playlists])
        assertEquals(2, reloads)
    }

    @Test fun automaticReconciliationNeverRestoresAnExplicitDeviceSnapshot() {
        val source = store()
        source.updateSettings { it.copy(timeshiftEnabled = true, catchupCache = true, timeshiftMinutes = 30) }
        RecordingRetention.configure(source, 3)
        val backup = source.exportForBackup()
        for (data in listOf(backup, SyncParts.strip(backup),
            LiveTvDriveSync.merge(null, store().exportForSync(), backup, false, emptySet()))) {
            val target = store()
            target.importFromSync(data)
            assertFalse(target.currentSettings().timeshiftEnabled)
            assertFalse(target.currentSettings().catchupCache)
            assertEquals(0, target.currentSettings().recordingKeepDays)
            assertNull(target.rawDevice.value[RecordingRetention.CONFIRMED_DAYS_KEY])
            assertTrue(DeviceLocalSettingsBackup.entries(target.exportForSync()).isEmpty())
        }
        val saved = DeviceLocalSettingsBackup.keepSaved(source.exportForSync(), store().exportForBackup())
        val recovered = store()
        recovered.importFromBackup(saved)
        assertFalse(recovered.currentSettings().timeshiftEnabled)
        assertEquals(0, recovered.currentSettings().recordingKeepDays)
    }

    @Test fun unconfirmedPolicyAndForgedAuthorizationCannotEnableDeletionOnRestore() {
        val source = store()
        source.updateSettings { it.copy(recordingKeepDays = 3) }
        val target = store()
        target.importFromBackup(source.exportForBackup())
        assertEquals(0, target.currentSettings().recordingKeepDays)
        val malicious = buildJsonObject {
            put(RecordingRetention.CONFIRMED_DAYS_KEY, entry("i", 3))
            put(LiveTvKeys.recordingKeepDays, entry("i", 2))
            put(LiveTvKeys.timeshiftMinutes, entry("i", 3000))
            put(LiveTvKeys.timeshiftEnabled, buildJsonObject { put("t", "b"); put("v", "true") })
        }
        val oldDevice = target.rawDevice.value
        target.importFromBackup(malicious)
        assertEquals(0, target.currentSettings().recordingKeepDays)
        assertFalse(target.currentSettings().timeshiftEnabled)
        assertEquals(10, target.currentSettings().timeshiftMinutes)
        assertEquals(oldDevice, target.rawDevice.value)
    }

    @Test fun recordingDestinationIsAnExplicitLocalChoiceAndNeverSyncsThroughAliases() = runTest {
        val phone = store()
        val portable = phone.exportForSync()
        var changes = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { phone.changes.collect { changes++ } }
        runCurrent()
        val before = changes
        phone.setRecordingStorageChoice("app-volume:abcd-1234")
        runCurrent()
        assertEquals("app-volume:ABCD-1234", phone.currentSettings().recordingStorage)
        assertEquals(before, changes)
        assertEquals(portable, phone.exportForSync())
        val aliases = listOf("recording_storage", "phone_recording_storage", "phone_recording_storage_p2",
            "mobile_setting_v1_phone_recording_storage_profile_fixture", "tv_setting_v1_live_recording_storage_p3")
        val forged = buildJsonObject {
            for (key in aliases) put(key, buildJsonObject { put("t", "str"); put("v", "network") })
        }
        for (data in listOf(forged, SyncParts.strip(forged),
            LiveTvDriveSync.merge(null, store().exportForSync(), forged, false, emptySet()))) {
            val target = store()
            target.importFromSync(data)
            assertEquals("", target.currentSettings().recordingStorage)
            assertTrue(target.exportForSync().keys.none { it in aliases })
        }
        phone.updateSettings { it.copy(recordingStorage = "network") }
        runCurrent()
        assertEquals(before, changes)
        assertEquals("network", phone.currentSettings().recordingStorage)
    }

    @Test fun deliberateBackupRestoresCanonicalStorageAndInternalDefaultButRejectsPathsAndTvChoices() {
        val source = store()
        val target = store()
        source.setRecordingStorageChoice("app-volume:1234-ABCD")
        target.importFromBackup(source.exportForBackup())
        assertEquals("app-volume:1234-ABCD", target.currentSettings().recordingStorage)
        target.importFromBackup(store().exportForBackup())
        assertEquals("", target.currentSettings().recordingStorage)
        source.setRecordingStorageChoice("network")
        val automatic = store()
        automatic.importFromSync(source.exportForBackup())
        assertEquals("", automatic.currentSettings().recordingStorage)
        target.importFromBackup(source.exportForBackup())
        assertEquals("network", target.currentSettings().recordingStorage)
        for (bad in listOf("/storage/USB/recordings", "../other", "app-volume:../other", "app-volume:abcd-1234")) {
            target.importFromBackup(buildJsonObject {
                put(LiveTvKeys.recordingStorage, buildJsonObject { put("t", "str"); put("v", bad) })
            })
            assertEquals("network", target.currentSettings().recordingStorage)
        }
        val inherited = store()
        inherited.edit {
            it["recording_storage"] = PrefValue.Str("network")
            it[LiveTvKeys.networkFolder] = PrefValue.Str("inherited folder")
            it[LiveTvKeys.networkFolderOwn] = PrefValue.Str("configured here but never selected")
        }
        assertEquals("", inherited.currentSettings().recordingStorage)
    }


    @Test fun networkFolderBackupRestoresBothLocationsEvenWithLocalRecordingStorage() = runTest {
        val source = store()
        val savedFolder = NetworkFolderConfig("home.test", "media", "TV", "viewer", "fixture",
            awayHost = "away.test:445", useAway = true)
        val seed = savedFolder.toJson(includeLocations = false)
        source.setNetworkFolderJson(savedFolder.toJson(), seed)
        assertEquals("", source.currentSettings().recordingStorage)

        val backup = source.exportForBackup()
        val target = store()
        importBackupFile(exportBackupFileText(source, "fixture", "Fixture", 1), target) {}.getOrThrow()
        assertEquals(savedFolder, NetworkFolderConfig.fromJson(target.currentNetworkFolderJson()))
        assertEquals("", target.currentSettings().recordingStorage)
        assertFalse(source.exportForSync().toString().contains("away.test"))

        val other = savedFolder.copy(host = "other-home.test", awayHost = "other-away.test", useAway = false)
        target.setNetworkFolderJson(other.toJson(), other.toJson(includeLocations = false))
        target.importFromSync(backup)
        assertEquals(other, NetworkFolderConfig.fromJson(target.currentNetworkFolderJson()))
        target.importFromBackup(store().exportForBackup())
        assertEquals(other, NetworkFolderConfig.fromJson(target.currentNetworkFolderJson()))

        val autoSaved = DeviceLocalSettingsBackup.keepSaved(target.exportForSync(), backup)
        val restoredFromDrive = store()
        restoredFromDrive.importFromBackup(autoSaved)
        assertEquals(savedFolder, NetworkFolderConfig.fromJson(restoredFromDrive.currentNetworkFolderJson()))
    }

    @Test fun upgradePreservesOnlyAnAlreadySelectedNetworkDestinationWithItsOwnLocalConfiguration() {
        val folder = PrefValue.Str(NetworkFolderConfig("nas.example.test", "recordings").toJson())
        val old = mapOf("recording_storage" to PrefValue.Str("network"), LiveTvKeys.networkFolderOwn to folder)
        var saved: Map<String, PrefValue>? = null
        val upgraded = LiveTvPreferencesStore().apply { installPersistence({ old }, { saved = it }) }
        assertEquals("network", upgraded.currentSettings().recordingStorage)
        assertEquals(PrefValue.Str("network"), saved?.get(LiveTvKeys.recordingStorage))
        assertNull(upgraded.exportForSync()[LiveTvKeys.recordingStorage])
        for (legacy in listOf(
            mapOf("recording_storage" to PrefValue.Str("network"), LiveTvKeys.networkFolder to folder),
            mapOf(LiveTvKeys.networkFolderOwn to folder),
            old + (LiveTvKeys.recordingStorage to PrefValue.Str("")),
            old + ("recording_storage" to PrefValue.Str("/storage/old-tv-drive")),
        )) {
            val phone = LiveTvPreferencesStore().apply { installPersistence({ legacy }, {}) }
            assertEquals("", phone.currentSettings().recordingStorage)
        }
        val receiver = store()
        receiver.importFromSync(buildJsonObject {
            put("recording_storage", buildJsonObject { put("t", "str"); put("v", "network") })
            put(LiveTvKeys.networkFolderOwn, buildJsonObject { put("t", "str"); put("v", (folder as PrefValue.Str).value) })
        })
        assertEquals("", receiver.currentSettings().recordingStorage)
    }
}
