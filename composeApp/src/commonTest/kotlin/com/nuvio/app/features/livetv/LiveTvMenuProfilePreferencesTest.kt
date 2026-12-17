package com.nuvio.app.features.livetv

import com.nuvio.app.features.livetv.data.LiveTvKeys
import com.nuvio.app.features.livetv.data.LiveTvPreferencesStore
import com.nuvio.app.features.livetv.data.PrefValue
import com.nuvio.app.features.livetv.data.set
import com.nuvio.app.features.livetv.sports.SportsSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Menu & Features choices are kept per profile: one profile's menu never changes another's. */
class LiveTvMenuProfilePreferencesTest {
    private class TestStore(initial: Map<String, PrefValue> = emptyMap()) : LiveTvPreferencesStore() {
        init { installPersistence(load = { initial.ifEmpty { null } }, save = {}) }
    }

    private fun TestStore.bool(key: String): Boolean? = (rawData.value[key] as? PrefValue.Bool)?.value
    private fun TestStore.str(key: String): String? = (rawData.value[key] as? PrefValue.Str)?.value

    @Test
    fun menuChoicesMadeOnOneProfileDoNotChangeAnotherProfile() {
        val store = TestStore()
        store.updateSettings {
            it.copy(
                showInSidebar = false, sideMenuOrder = "HOME,SPORTS", openOn = "SPORTS", onDemandEnabled = false,
                onDemandInSidebar = false, recordingsInSidebar = false, calendarInMenu = true, sideMenuHidden = "SEARCH"
            )
        }

        store.onProfileChanged(2)
        // A profile that hasn't chosen yet starts from the first profile's menu.
        val inherited = store.currentSettings()
        assertFalse(inherited.showInSidebar)
        assertEquals("HOME,SPORTS", inherited.sideMenuOrder)
        assertEquals("SPORTS", inherited.openOn)
        assertFalse(inherited.onDemandEnabled)
        assertFalse(inherited.onDemandInSidebar)
        assertFalse(inherited.recordingsInSidebar)
        assertTrue(inherited.calendarInMenu)
        assertEquals("SEARCH", inherited.sideMenuHidden)

        store.updateSettings {
            it.copy(
                showInSidebar = true, sideMenuOrder = "HOME,LIVE_TV", openOn = "HOME", onDemandEnabled = true,
                onDemandInSidebar = true, recordingsInSidebar = true, calendarInMenu = false, sideMenuHidden = ""
            )
        }
        val second = store.currentSettings()
        assertTrue(second.showInSidebar)
        assertEquals("HOME,LIVE_TV", second.sideMenuOrder)
        assertEquals("HOME", second.openOn)
        assertTrue(second.onDemandEnabled)
        assertTrue(second.onDemandInSidebar)
        assertTrue(second.recordingsInSidebar)
        assertFalse(second.calendarInMenu)
        assertEquals("", second.sideMenuHidden)

        // The second profile's choices sit in its own copies (the TV app's key names);
        // the first profile's keys were not touched.
        assertEquals(true, store.bool("show_in_sidebar_p2"))
        assertEquals(false, store.bool("show_in_sidebar"))
        assertEquals("HOME,LIVE_TV", store.str("side_menu_order_p2"))
        assertEquals("HOME,SPORTS", store.str("side_menu_order"))
        assertEquals("HOME", store.str("open_on_p2"))
        assertEquals("SPORTS", store.str("open_on"))
        assertEquals(true, store.bool("on_demand_enabled_p2"))
        assertEquals(false, store.bool("on_demand_enabled"))

        store.onProfileChanged(1)
        val first = store.currentSettings()
        assertFalse(first.showInSidebar)
        assertEquals("HOME,SPORTS", first.sideMenuOrder)
        assertEquals("SPORTS", first.openOn)
        assertFalse(first.onDemandEnabled)
        assertFalse(first.onDemandInSidebar)
        assertFalse(first.recordingsInSidebar)
        assertTrue(first.calendarInMenu)
        assertEquals("SEARCH", first.sideMenuHidden)
    }

    @Test
    fun savingASharedSettingOnOneProfileLeavesEveryProfilesMenuAlone() {
        val store = TestStore()
        store.updateSettings { it.copy(showInSidebar = false, sideMenuOrder = "HOME,SPORTS") }

        store.onProfileChanged(2)
        store.onProfileChanged(1)
        // The first profile's menu moves on after the second profile was set up.
        store.updateSettings { it.copy(showInSidebar = true, sideMenuOrder = "HOME,LIVE_TV") }

        store.onProfileChanged(2)
        store.updateSettings { it.copy(showChannelNumbers = false) }

        // The shared setting changed for everyone; neither menu moved, and the save did not
        // freeze the first profile's newer menu into the second profile.
        assertFalse(store.currentSettings().showChannelNumbers)
        assertFalse(store.currentSettings().showInSidebar)
        assertEquals("HOME,SPORTS", store.currentSettings().sideMenuOrder)
        assertEquals(false, store.bool("show_in_sidebar_p2"))

        store.onProfileChanged(1)
        assertFalse(store.currentSettings().showChannelNumbers)
        assertTrue(store.currentSettings().showInSidebar)
        assertEquals("HOME,LIVE_TV", store.currentSettings().sideMenuOrder)
    }

    @Test
    fun menuSeedingStartsFromTodaysSharedMenuOnce() {
        val store = TestStore()
        store.updateSettings { it.copy(showInSidebar = false, openOn = "LIVE_TV") }
        store.edit { it[LiveTvKeys.sports] = """{"showInSidebar":false}""" }

        store.onProfileChanged(2)
        assertEquals(true, store.bool("profile_menu_seeded_p2"))
        assertEquals(false, store.bool("show_in_sidebar_p2"))
        assertEquals("LIVE_TV", store.str("open_on_p2"))
        // Sports on/off is seeded from the shared Sports settings, as the TV app does.
        assertEquals(false, store.bool("sports_in_sidebar_p2"))
        assertFalse(store.sportsShowInSidebarNow())

        // Seeding happens once: the first profile's later menu changes don't reach this profile.
        store.onProfileChanged(1)
        store.updateSettings { it.copy(showInSidebar = true, openOn = "HOME") }
        store.onProfileChanged(2)
        assertFalse(store.currentSettings().showInSidebar)
        assertEquals("LIVE_TV", store.currentSettings().openOn)
    }

    @Test
    fun sportsOnOffIsPerProfileAndSharedSettingsKeepFirstProfilesChoice() {
        val store = TestStore()
        assertTrue(store.sportsShowInSidebarNow())
        // No per-profile copy yet: the flow says so, and the shared choice stands.
        assertNull(runBlocking { store.sportsShowInSidebar.first() })

        store.onProfileChanged(2)
        store.setSportsShowInSidebar(false)
        assertFalse(store.sportsShowInSidebarNow())
        assertEquals(false, runBlocking { store.sportsShowInSidebar.first() })

        // The shared Sports settings still say what the first profile chose.
        assertTrue(SportsSettings.fromJson(store.sportsSettingsNow()).showInSidebar)

        store.onProfileChanged(1)
        assertTrue(store.sportsShowInSidebarNow())

        store.setSportsShowInSidebar(false)
        assertFalse(store.sportsShowInSidebarNow())
        assertFalse(SportsSettings.fromJson(store.sportsSettingsNow()).showInSidebar)
        // The first profile's own copy is the original key, kept in step with the shared settings.
        assertEquals(false, store.bool("sports_in_sidebar"))

        store.onProfileChanged(2)
        assertFalse(store.sportsShowInSidebarNow())
        store.setSportsShowInSidebar(true)
        assertTrue(store.sportsShowInSidebarNow())
        // Turning Sports back on for the second profile doesn't touch the first profile's choice.
        assertFalse(SportsSettings.fromJson(store.sportsSettingsNow()).showInSidebar)
    }

    @Test
    fun editingSportsSettingsOnAnotherProfileDoesNotMoveFirstProfilesOnOff() {
        val store = TestStore()
        store.onProfileChanged(2)
        store.editSportsSettings { SportsSettings.fromJson(it).copy(showInSidebar = false, hideScores = true).toJson() }

        assertFalse(store.sportsShowInSidebarNow())
        val shared = SportsSettings.fromJson(store.sportsSettingsNow())
        assertTrue(shared.showInSidebar)
        assertTrue(shared.hideScores)

        store.onProfileChanged(1)
        assertTrue(store.sportsShowInSidebarNow())
    }

    @Test
    fun togglingSportsThroughSportsSettingsWorksWhenOwnChoiceDiffersFromFirstProfiles() {
        val store = TestStore()
        // First profile: Sports on, so the shared settings say on.
        store.setSportsShowInSidebar(true)

        // Second profile: Sports off (its own choice differs from the shared settings).
        store.onProfileChanged(2)
        store.setSportsShowInSidebar(false)
        assertFalse(store.sportsShowInSidebarNow())

        // Toggle on the way SportsRepository.updateSettings does: start from what this
        // profile sees (its own on/off overlaid), then flip the on/off.
        val flagBeforeOn = store.sportsShowInSidebarNow()
        store.editSportsSettings { raw ->
            SportsSettings.fromJson(raw).copy(showInSidebar = flagBeforeOn).copy(showInSidebar = true).toJson()
        }
        assertTrue(store.sportsShowInSidebarNow())
        assertEquals(true, store.bool("sports_in_sidebar_p2"))
        // The shared settings still keep the first profile's choice.
        assertTrue(SportsSettings.fromJson(store.sportsSettingsNow()).showInSidebar)
        store.onProfileChanged(1)
        assertTrue(store.sportsShowInSidebarNow())

        // The other way round: shared settings say off, second profile's own choice is on.
        store.setSportsShowInSidebar(false)
        store.onProfileChanged(2)
        store.setSportsShowInSidebar(true)
        assertTrue(store.sportsShowInSidebarNow())

        val flagBeforeOff = store.sportsShowInSidebarNow()
        store.editSportsSettings { raw ->
            SportsSettings.fromJson(raw).copy(showInSidebar = flagBeforeOff).copy(showInSidebar = false).toJson()
        }
        assertFalse(store.sportsShowInSidebarNow())
        assertEquals(false, store.bool("sports_in_sidebar_p2"))
        assertFalse(SportsSettings.fromJson(store.sportsSettingsNow()).showInSidebar)
        store.onProfileChanged(1)
        assertFalse(store.sportsShowInSidebarNow())
    }

    @Test
    fun matchedProfilesShareOneMenu() {
        val store = TestStore()
        store.edit { it[LiveTvKeys.profileMatch] = setOf("1,2") }
        store.updateSettings { it.copy(showInSidebar = false, sideMenuOrder = "HOME,SPORTS") }

        store.onProfileChanged(2)
        assertFalse(store.currentSettings().showInSidebar)
        assertEquals("HOME,SPORTS", store.currentSettings().sideMenuOrder)

        // Changing the menu while matched changes it for the whole group, in the group's one
        // copy (the first profile's keys here); no copy of the second profile's own is made.
        store.updateSettings { it.copy(showInSidebar = true) }
        assertEquals(true, store.bool("show_in_sidebar"))
        assertNull(store.bool("show_in_sidebar_p2"))
        store.onProfileChanged(1)
        assertTrue(store.currentSettings().showInSidebar)
    }

    @Test
    fun matchedGroupWithoutFirstProfileSharesTheLowestProfilesMenu() {
        val store = TestStore()
        store.edit { it[LiveTvKeys.profileMatch] = setOf("2,3") }
        store.updateSettings { it.copy(showInSidebar = false) }

        store.onProfileChanged(2)
        // No copy of its own yet: the group sees the first profile's menu until it chooses.
        assertFalse(store.currentSettings().showInSidebar)
        store.updateSettings { it.copy(showInSidebar = true) }
        assertEquals(true, store.bool("show_in_sidebar_p2"))
        assertEquals(false, store.bool("show_in_sidebar"))

        store.onProfileChanged(3)
        assertTrue(store.currentSettings().showInSidebar)
        // Sports on/off set on one matched profile is the group's.
        store.setSportsShowInSidebar(false)
        assertEquals(false, store.bool("sports_in_sidebar_p2"))
        store.onProfileChanged(2)
        assertFalse(store.sportsShowInSidebarNow())

        store.onProfileChanged(1)
        assertFalse(store.currentSettings().showInSidebar)
        assertTrue(store.sportsShowInSidebarNow())
    }

    @Test
    fun tvOnlyMenuLookKeysPassThroughAndSeedPerProfile() {
        val store = TestStore(
            mapOf(
                "side_menu_line" to PrefValue.Bool(true),
                "side_menu_fit" to PrefValue.Bool(false)
            )
        )
        store.onProfileChanged(2)
        // Seeded like the TV app seeds them, so a setup synced back keeps each profile's copy.
        assertEquals(true, store.bool("side_menu_line_p2"))
        assertEquals(false, store.bool("side_menu_fit_p2"))

        // The phone never writes them: saving settings leaves every copy as it was.
        store.updateSettings { it.copy(showInSidebar = false) }
        assertEquals(true, store.bool("side_menu_line"))
        assertEquals(false, store.bool("side_menu_fit"))
        assertEquals(true, store.bool("side_menu_line_p2"))
        assertEquals(false, store.bool("side_menu_fit_p2"))
    }
}
