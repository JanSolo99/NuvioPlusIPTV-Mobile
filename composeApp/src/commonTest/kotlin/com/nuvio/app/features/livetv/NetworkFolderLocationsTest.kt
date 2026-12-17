package com.nuvio.app.features.livetv

import com.nuvio.app.features.livetv.record.NetworkFolderConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NetworkFolderLocationsTest {
    @Test
    fun existingFolderRemainsHome() {
        val folder = assertNotNull(NetworkFolderConfig.fromJson("""{"host":"home.test","share":"TV","path":"Recordings"}"""))
        assertEquals(folder.host, folder.activeHost)
        assertEquals(folder.label, folder.activeLabel)
        assertFalse(folder.awaySelected)
    }

    @Test
    fun localRoundTripKeepsBothAddressesAndPortableCopyKeepsHome() {
        val home = NetworkFolderConfig("home.test", "TV", "Recordings", "viewer", "fixture", awayHost = "away.test:445")
        val away = home.copy(useAway = true)
        val local = assertNotNull(NetworkFolderConfig.fromJson(away.toJson()))

        assertEquals(away, local)
        assertEquals("away.test:445", local.activeHost)
        assertEquals(home.label, local.label)
        assertEquals(home.activeLabel, local.copy(useAway = false).activeLabel)
        assertEquals(home.copy(awayHost = ""), NetworkFolderConfig.fromJson(away.toJson(includeLocations = false)))
    }

    @Test
    fun clearingAwayFallsBackToHome() {
        assertTrue(NetworkFolderConfig.isValidAwayHost(""))
        assertTrue(NetworkFolderConfig.isValidAwayHost("[fd00::12]:445"))
        assertFalse(NetworkFolderConfig.isValidAwayHost("smb://away.test/TV"))
        assertEquals("home.test", NetworkFolderConfig("home.test", "TV", useAway = true).activeHost)
    }
}
