package com.nuvio.app.features.livetv

import com.nuvio.app.features.livetv.data.LiveTvKeys
import com.nuvio.app.features.livetv.data.LiveTvPreferencesStore
import com.nuvio.app.features.livetv.data.PrefValue
import com.nuvio.app.features.livetv.data.set
import com.nuvio.app.features.livetv.model.Reminder
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Copy Settings" and "Keep Matched" for Live TV's choices: a copy carries favorites, hidden
 * groups, menu pages and the rest, but never watch history or reminders, and matched profiles
 * share one copy, the same as on the TV app.
 */
class LiveTvProfileCopyPreferencesTest {
    private class TestStore(initial: Map<String, PrefValue> = emptyMap()) : LiveTvPreferencesStore() {
        init { installPersistence(load = { initial.ifEmpty { null } }, save = {}) }
    }

    private fun TestStore.bool(key: String): Boolean? = (rawData.value[key] as? PrefValue.Bool)?.value
    private fun TestStore.str(key: String): String? = (rawData.value[key] as? PrefValue.Str)?.value

    @Test
    fun copyCarriesChoicesAndKeepsHistoryAndReminders() {
        val store = TestStore()
        // First profile: favorites, a hidden group, a menu, Sports off, a followed show.
        store.toggleFavorite("chan-a")
        store.setGroupHidden("group-1", true)
        store.updateSettings { it.copy(showInSidebar = false, sideMenuOrder = "HOME,SPORTS", openOn = "SPORTS") }
        store.setSportsShowInSidebar(false)
        store.editCalendarFollows { "show-1" }

        // Second profile: its own favorite, history and a reminder.
        store.onProfileChanged(2)
        store.toggleFavorite("chan-b")
        store.recordWatched("chan-b")
        store.addReminder(Reminder("chan-b", "Channel B", "News", 1234L))

        store.copyProfileChoices(sourceId = 1, targetId = 2)

        val second = store.currentUserState()
        assertEquals(listOf("chan-a"), second.favorites)
        assertEquals(setOf("group-1"), second.hiddenGroups)
        // History and reminders stay the second profile's own.
        assertEquals(listOf("chan-b"), second.recent)
        assertEquals(listOf("chan-b"), second.reminders.map { it.channelKey })

        val menu = store.currentSettings()
        assertFalse(menu.showInSidebar)
        assertEquals("HOME,SPORTS", menu.sideMenuOrder)
        assertEquals("SPORTS", menu.openOn)
        assertFalse(store.sportsShowInSidebarNow())
        assertEquals("show-1", store.calendarFollowsNow())

        // The copies sit in the second profile's own keys (the TV app's names).
        assertEquals(false, store.bool("show_in_sidebar_p2"))
        assertEquals("HOME,SPORTS", store.str("side_menu_order_p2"))
        assertEquals(false, store.bool("sports_in_sidebar_p2"))
        assertEquals(true, store.bool("profile_seeded_p2"))
        assertEquals(true, store.bool("profile_menu_seeded_p2"))

        // The first profile was not touched.
        store.onProfileChanged(1)
        assertEquals(listOf("chan-a"), store.currentUserState().favorites)
        assertFalse(store.currentSettings().showInSidebar)
    }

    @Test
    fun copyFromAnotherProfileReplacesTheTargetsChoices() {
        val store = TestStore()
        store.onProfileChanged(2)
        store.toggleFavorite("chan-b")
        store.updateSettings { it.copy(showInSidebar = false) }

        store.onProfileChanged(3)
        store.toggleFavorite("chan-c")
        store.updateSettings { it.copy(showInSidebar = true, openOn = "HOME") }

        store.copyProfileChoices(sourceId = 2, targetId = 3)

        assertEquals(listOf("chan-b"), store.currentUserState().favorites)
        assertFalse(store.currentSettings().showInSidebar)
    }

    @Test
    fun homeRowFollowsTheSourceOnCopy() {
        val store = TestStore()
        // The Live TV home row is hidden for the first profile only.
        store.updateSettings { it.copy(homeRowHiddenProfiles = setOf(1)) }

        store.onProfileChanged(2)
        assertFalse(2 in store.currentSettings().homeRowHiddenProfiles)

        store.copyProfileChoices(sourceId = 1, targetId = 2)
        assertTrue(2 in store.currentSettings().homeRowHiddenProfiles)

        // A profile the row shows for brings the row back when copied from.
        store.onProfileChanged(3)
        assertFalse(3 in store.currentSettings().homeRowHiddenProfiles)
        store.copyProfileChoices(sourceId = 3, targetId = 1)
        store.onProfileChanged(1)
        assertFalse(1 in store.currentSettings().homeRowHiddenProfiles)
        // The second profile still hides it: only the copy's target follows the source.
        store.onProfileChanged(2)
        assertTrue(2 in store.currentSettings().homeRowHiddenProfiles)
    }

    @Test
    fun matchProfilesSharesOneCopyAndRemovesTheOthers() {
        val store = TestStore()
        store.toggleFavorite("chan-a")
        store.updateSettings { it.copy(showInSidebar = false) }

        store.onProfileChanged(2)
        store.toggleFavorite("chan-b")
        store.updateSettings { it.copy(showInSidebar = true) }

        store.matchProfiles(sourceId = 1, targetId = 2)

        assertEquals(listOf(setOf(1, 2)), runBlocking { store.profileMatchGroups.first() })
        // The group keeps the first profile's copy; the second profile's own copies are gone.
        assertNull(store.str("favorites_p2"))
        assertNull(store.bool("show_in_sidebar_p2"))

        // Both profiles now see the same choices.
        assertEquals(listOf("chan-a"), store.currentUserState().favorites)
        assertFalse(store.currentSettings().showInSidebar)
        store.onProfileChanged(1)
        assertEquals(listOf("chan-a"), store.currentUserState().favorites)

        // A change on one matched profile changes them all.
        store.onProfileChanged(2)
        store.toggleFavorite("chan-c")
        store.onProfileChanged(1)
        assertEquals(listOf("chan-a", "chan-c"), store.currentUserState().favorites)
    }

    @Test
    fun copyToAMatchedTargetChangesTheWholeGroup() {
        val store = TestStore()
        store.edit { it[LiveTvKeys.profileMatch] = setOf("2,3") }
        store.toggleFavorite("chan-a")

        store.onProfileChanged(2)
        store.toggleFavorite("chan-b")

        // Copying onto a matched profile changes the group's one shared copy.
        store.copyProfileChoices(sourceId = 1, targetId = 3)

        store.onProfileChanged(2)
        assertEquals(listOf("chan-a"), store.currentUserState().favorites)
        store.onProfileChanged(3)
        assertEquals(listOf("chan-a"), store.currentUserState().favorites)
        // The copy landed in the group's copy (the lowest profile's keys), not profile 3's own.
        assertNull(store.str("favorites_p3"))
    }

    @Test
    fun stopMatchingKeepsACopyAndTheRestStaysMatched() {
        val store = TestStore()
        store.edit { it[LiveTvKeys.profileMatch] = setOf("1,2,3") }
        store.toggleFavorite("chan-a")
        store.updateSettings { it.copy(showInSidebar = false) }

        store.stopMatching(2)

        assertEquals(listOf(setOf(1, 3)), runBlocking { store.profileMatchGroups.first() })
        // The second profile kept a copy of the group's choices...
        store.onProfileChanged(2)
        assertEquals(listOf("chan-a"), store.currentUserState().favorites)
        assertFalse(store.currentSettings().showInSidebar)
        // ...and now changes only its own.
        store.toggleFavorite("chan-b")
        store.onProfileChanged(1)
        assertEquals(listOf("chan-a"), store.currentUserState().favorites)
        store.onProfileChanged(3)
        assertEquals(listOf("chan-a"), store.currentUserState().favorites)
    }

    @Test
    fun stopMatchingTheOwnerHandsTheGroupCopyToTheNextProfile() {
        val store = TestStore()
        store.edit { it[LiveTvKeys.profileMatch] = setOf("1,2,3") }
        store.toggleFavorite("chan-a")

        // The first profile (the group's owner) stops matching: the rest keep the choices.
        store.stopMatching(1)

        assertEquals(listOf(setOf(2, 3)), runBlocking { store.profileMatchGroups.first() })
        store.onProfileChanged(2)
        assertEquals(listOf("chan-a"), store.currentUserState().favorites)
        store.onProfileChanged(3)
        assertEquals(listOf("chan-a"), store.currentUserState().favorites)
        // The first profile keeps its own (it was the owner, so nothing to copy).
        store.onProfileChanged(1)
        assertEquals(listOf("chan-a"), store.currentUserState().favorites)
    }

    @Test
    fun stopMatchingWithoutACopyForgetsTheProfile() {
        val store = TestStore()
        store.edit { it[LiveTvKeys.profileMatch] = setOf("1,2") }
        store.toggleFavorite("chan-a")

        store.onProfileChanged(2)
        store.recordWatched("chan-b")
        store.addReminder(Reminder("chan-b", "Channel B", "News", 1234L))

        // Deleting a profile: no copy is kept and its own choices go with it.
        store.stopMatching(2, keepCopy = false)

        assertEquals(emptyList(), runBlocking { store.profileMatchGroups.first() })
        assertNull(store.str("favorites_p2"))
        assertNull(store.str("recent_p2"))
        assertNull(store.str("reminders_p2"))
        assertNull(store.bool("profile_seeded_p2"))
        assertNull(store.bool("profile_menu_seeded_p2"))

        // The first profile is untouched.
        store.onProfileChanged(1)
        assertEquals(listOf("chan-a"), store.currentUserState().favorites)
    }

    @Test
    fun forgetProfileTakesOutOnlyThatProfilesChoices() {
        val store = TestStore()
        store.toggleFavorite("chan-a")
        store.onProfileChanged(2)
        store.toggleFavorite("chan-b")

        store.forgetProfile(2)

        assertNull(store.str("favorites_p2"))
        assertNull(store.bool("profile_seeded_p2"))
        store.onProfileChanged(1)
        assertEquals(listOf("chan-a"), store.currentUserState().favorites)
    }

    @Test
    fun copyingOntoItselfOrWithinAGroupDoesNothing() {
        val store = TestStore()
        store.toggleFavorite("chan-a")
        store.edit { it[LiveTvKeys.profileMatch] = setOf("1,2") }

        store.copyProfileChoices(sourceId = 1, targetId = 1)
        store.copyProfileChoices(sourceId = 2, targetId = 1)
        store.matchProfiles(sourceId = 1, targetId = 1)

        store.onProfileChanged(2)
        assertEquals(listOf("chan-a"), store.currentUserState().favorites)
        assertEquals(listOf(setOf(1, 2)), runBlocking { store.profileMatchGroups.first() })
    }
}
