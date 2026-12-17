package com.nuvio.app.features.livetv

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.livetv.data.LiveTvPreferencesStore
import com.nuvio.app.features.livetv.model.ChannelPlacement
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.model.LiveTvSettings
import com.nuvio.app.features.livetv.ui.ChannelNumberDialog
import com.nuvio.app.features.livetv.ui.CopyChannelToGroupDialog
import com.nuvio.app.features.livetv.ui.LiveTvViewState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChannelEditDialogsTest {
    @get:Rule val compose = createComposeRule()
    private fun store() = LiveTvPreferencesStore().apply { installPersistence(load = { null }, save = {}) }

    @Test fun numberDialogRejectsInvalidNumbersAndSavesTheManualOverride() {
        val preferences = store()
        var dismissed = false
        compose.setContent {
            NuvioTheme {
                if (!dismissed) ChannelNumberDialog(7,
                    onSave = { preferences.setChannelNumber("news", it) }, onDismiss = { dismissed = true })
            }
        }
        for (invalid in listOf("0", "-1", "not a number", "2147483648")) {
            compose.onNode(hasSetTextAction()).performTextReplacement(invalid)
            compose.onNodeWithText("Save").assertIsNotEnabled()
        }
        compose.onNode(hasSetTextAction()).performTextReplacement("42")
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(42, preferences.currentUserState().channelNumbers["news"])
            assertTrue(dismissed)
        }
    }

    @Test fun clearingTheNumberRestoresProviderNumberWithoutLeavingAnEmptyOverride() {
        val preferences = store().apply { setChannelNumber("news", 42) }
        compose.setContent {
            NuvioTheme {
                ChannelNumberDialog(42, onSave = { preferences.setChannelNumber("news", it) }, onDismiss = {})
            }
        }
        compose.onNode(hasSetTextAction()).performTextReplacement("")
        compose.onNodeWithText("Save").performClick()
        compose.runOnIdle { assertFalse(preferences.currentUserState().channelNumbers.containsKey("news")) }
    }

    @Test fun copyPickerUsesVisibleUnlockedProviderGroupsAndRetainsTheOriginalChannel() {
        val preferences = store()
        val source = channel("news", "News", 1)
        val channels = listOf(source, channel("sports", "Sports", 2), channel("adult", "Adult", 3),
            channel("hidden", "Hidden", 4), channel("already", "Already copied", 5))
        preferences.setGroupHidden("Hidden", true)
        preferences.copyChannel("Already copied", source.key)
        val custom = preferences.createCustomGroup("My group")
        preferences.addToCustomGroup(custom, source.key)
        val settings = LiveTvSettings(parentalPin = "1234", lockAdultContent = true)
        fun state() = LiveTvViewState.build(channels, preferences.currentUserState(), settings, hasSources = true)
        val shown = mutableStateOf(true)
        compose.setContent {
            NuvioTheme {
                if (shown.value) CopyChannelToGroupDialog(source, state(),
                    onCopy = { preferences.copyChannel(it, source.key) }, onDismiss = { shown.value = false })
            }
        }
        compose.onNodeWithText("News").assertDoesNotExist()
        compose.onNodeWithText("Adult").assertDoesNotExist()
        compose.onNodeWithText("Hidden").assertDoesNotExist()
        compose.onNodeWithText("My group").assertDoesNotExist()
        compose.onNodeWithText("Already copied").assertDoesNotExist()
        compose.onNodeWithText("Sports").performClick()
        compose.runOnIdle {
            // The copy is saved under its own spot tag for the Sports group.
            assertEquals(listOf(ChannelPlacement.keyFor(source.key, "Sports")), preferences.currentUserState().channelCopies["Sports"])
            val projected = state()
            assertTrue(projected.sections.first { it.group.id == "News" }.channels.any { it.key == source.key })
            assertEquals(1, projected.sections.first { it.group.id == "Sports" }.channels.count { ChannelPlacement.baseKeyOf(it.key) == source.key })
            assertFalse(shown.value)
        }
    }

    private fun channel(key: String, group: String, number: Int) =
        LiveChannel(key, "provider", "Provider", key, null, null, null, group, group, number, "https://fixture.invalid/$key.ts")
}
