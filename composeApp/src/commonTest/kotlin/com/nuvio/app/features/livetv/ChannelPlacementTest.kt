package com.nuvio.app.features.livetv

import com.nuvio.app.features.livetv.data.LiveTvCodec
import com.nuvio.app.features.livetv.data.LiveTvKeys
import com.nuvio.app.features.livetv.data.LiveTvPreferencesStore
import com.nuvio.app.features.livetv.data.PrefValue
import com.nuvio.app.features.livetv.model.ChannelGroup
import com.nuvio.app.features.livetv.model.ChannelPlacement
import com.nuvio.app.features.livetv.model.CustomGroup
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.model.LiveTvSettings
import com.nuvio.app.features.livetv.ui.LiveTvViewState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A copied channel gets its own spot tag (see ChannelPlacement), so hiding, removing or
 * favoriting one spot never takes the others with it. The tag format is the TV app's.
 */
class ChannelPlacementTest {
    private class TestStore : LiveTvPreferencesStore() {
        init { installPersistence(load = { null }, save = {}) }
    }

    private fun channel(key: String, name: String, group: String, number: Int) =
        LiveChannel(key, "pl", "Playlist", name, null, null, null, group, group, number, "http://h/$key.ts")

    private val channels = listOf(
        channel("news", "News One", "News", 1),
        channel("sport", "Sport One", "Sports", 2),
    )

    @Test
    fun spotTagsRoundTrip() {
        val spot = ChannelPlacement.keyFor("pl|n1|News One", "Sports")
        assertEquals("pl|n1|News One\ncopy:Sports", spot)
        assertTrue(ChannelPlacement.isPlacement(spot))
        assertEquals("pl|n1|News One", ChannelPlacement.baseKeyOf(spot))
        assertEquals("Sports", ChannelPlacement.groupOf(spot))
        assertFalse(ChannelPlacement.isPlacement("pl|n1|News One"))
        assertEquals("pl|n1|News One", ChannelPlacement.baseKeyOf("pl|n1|News One"))
        assertEquals(null, ChannelPlacement.groupOf("pl|n1|News One"))
    }

    @Test
    fun aCopyIsSavedUnderItsSpotTag() {
        val store = TestStore()
        store.copyChannel("Sports", "news")
        store.copyChannel("Sports", "news")
        val spot = ChannelPlacement.keyFor("news", "Sports")
        assertEquals(listOf(spot), store.currentUserState().channelCopies["Sports"])
        store.removeChannelCopy("Sports", spot)
        assertTrue(store.currentUserState().channelCopies.isEmpty())
    }

    @Test
    fun hidingTheOriginalLeavesTheCopyAndTheOtherWayRound() {
        val store = TestStore()
        val spot = ChannelPlacement.keyFor("news", "Sports")
        store.copyChannel("Sports", "news")
        store.setChannelHidden("news", true)
        var state = LiveTvViewState.build(channels, store.currentUserState(), LiveTvSettings(), hasSources = true)
        assertEquals(listOf("sport", spot), state.sections.first { it.group.id == "Sports" }.channels.map { it.key })
        assertTrue(state.sections.none { it.group.id == "News" && it.channels.isNotEmpty() })

        store.setChannelHidden("news", false)
        store.setChannelHidden(spot, true)
        state = LiveTvViewState.build(channels, store.currentUserState(), LiveTvSettings(), hasSources = true)
        assertEquals(listOf("news"), state.sections.first { it.group.id == "News" }.channels.map { it.key })
        assertEquals(listOf("sport"), state.sections.first { it.group.id == "Sports" }.channels.map { it.key })
    }

    @Test
    fun yourOwnGroupHoldsASpotOfItsOwn() {
        val store = TestStore()
        val group = store.createCustomGroup("Mine")
        store.addToCustomGroup(group, "news")
        val spot = ChannelPlacement.keyFor("news", group)
        assertEquals(listOf(spot), store.currentUserState().customGroups.first { it.id == group }.channelKeys)
        // Hiding the channel in its own group doesn't take it out of yours.
        store.setChannelHidden("news", true)
        val state = LiveTvViewState.build(channels, store.currentUserState(), LiveTvSettings(), hasSources = true)
        assertEquals(listOf(spot), state.sections.first { it.group.id == group }.channels.map { it.key })
        store.removeFromCustomGroup(group, "news")
        assertTrue(store.currentUserState().customGroups.first { it.id == group }.channelKeys.isEmpty())
    }

    @Test
    fun favoritesArePerSpot() {
        val store = TestStore()
        val spot = ChannelPlacement.keyFor("news", "Sports")
        store.copyChannel("Sports", "news")
        store.toggleFavorite(spot)
        assertEquals(listOf(spot), store.currentUserState().favorites)
        val state = LiveTvViewState.build(channels, store.currentUserState(), LiveTvSettings(), hasSources = true)
        assertEquals(listOf(spot), state.sections.first { it.group.id == ChannelGroup.FAVORITES }.channels.map { it.key })
        // The original stays unfavorited; the copy keeps the original's name and number.
        val placed = state.sections.first { it.group.id == ChannelGroup.FAVORITES }.channels.single()
        assertEquals("News One", placed.name)
        assertEquals(1, placed.number)
    }

    @Test
    fun streamChoicesStayOnTheOriginal() {
        val store = TestStore()
        val spot = ChannelPlacement.keyFor("news", "Sports")
        store.setChannelAudio(spot, "en|English|2")
        assertEquals(mapOf("news" to "en|English|2"), store.currentUserState().channelAudio)
        store.recordWatched(spot)
        assertEquals("news", store.currentUserState().lastChannelKey)
        assertEquals(listOf("news"), store.currentUserState().recent)
    }

    @Test
    fun oldCopiesAreConvertedOnce() {
        val seeded = mapOf(
            LiveTvKeys.channelCopies to PrefValue.Str(LiveTvCodec.encodeListMap(mapOf("Sports" to listOf("news")))),
            LiveTvKeys.customGroups to PrefValue.Str(LiveTvCodec.encodeCustomGroups(listOf(CustomGroup("custom:mine", "Mine", listOf("news"))))),
            LiveTvKeys.channelOrder to PrefValue.Str(LiveTvCodec.encodeListMap(mapOf("Sports" to listOf("news", "sport")))),
            LiveTvKeys.hiddenChannels to PrefValue.StringSet(setOf("news")),
        )
        val store = LiveTvPreferencesStore().apply { installPersistence(load = { seeded }, save = {}) }
        val changed = store.convertCopiesToPlacements(channels)
        assertEquals(2, changed)
        val user = store.currentUserState()
        val sportsSpot = ChannelPlacement.keyFor("news", "Sports")
        val customSpot = ChannelPlacement.keyFor("news", "custom:mine")
        assertEquals(listOf(sportsSpot), user.channelCopies["Sports"])
        assertEquals(listOf(customSpot), user.customGroups.single().channelKeys)
        assertEquals(listOf(sportsSpot, "sport"), user.channelOrder["Sports"])
        // The original was hidden, so its new spots start hidden too: nothing reappears.
        assertEquals(setOf("news", sportsSpot, customSpot), user.hiddenChannels)
        // Running it again changes nothing.
        assertEquals(0, store.convertCopiesToPlacements(channels))
        assertEquals(user, store.currentUserState())
    }

    @Test
    fun noCopiesNoChange() {
        val store = TestStore()
        val state = LiveTvViewState.build(channels, store.currentUserState(), LiveTvSettings(), hasSources = true)
        assertEquals(listOf("news"), state.sections.first { it.group.id == "News" }.channels.map { it.key })
        assertEquals(listOf("sport"), state.sections.first { it.group.id == "Sports" }.channels.map { it.key })
        assertEquals(0, store.convertCopiesToPlacements(channels))
    }
}
