package com.nuvio.app.features.livetv.model

import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.ui.PlaylistFilter
import com.nuvio.app.features.profiles.ProfileRepository

/**
 * Settings that decide what the user sees, read when the report is copied or shared (so they
 * are always there, however long the app has been running): the profile, each playlist and
 * whether it's on and shown on this profile, and the On Demand view settings.
 */
internal object ReportSettingsLines {
    fun lines(): List<String> = runCatching {
        val settings = LiveTvPreferences.currentSettings()
        val user = LiveTvPreferences.currentUserState()
        val playlists = LiveTvPreferences.currentPlaylists()
        val profile = ProfileRepository.state.value.activeProfile?.name?.takeIf { it.isNotBlank() }
            ?: "profile ${LiveTvPreferences.activeProfile.value}"

        val playlistLine = if (playlists.isEmpty()) "Playlists: none" else "Playlists: " + playlists.joinToString(" | ") { p ->
            val parts = buildList {
                add(if (p.enabled) "on" else "off")
                if (p.id in user.hiddenPlaylists) add("HIDDEN on this profile")
                add(if (p.importLive) "live on" else "live off")
                add(if (p.importVod) "movies & series on" else "movies & series off")
            }
            "\"${p.name}\": " + parts.joinToString(", ")
        }

        val picked = PlaylistFilter.selected.value
        val pickedText = when {
            picked == null -> "all playlists"
            else -> playlists.firstOrNull { it.id == picked }?.name?.let { "\"$it\"" } ?: "a playlist that's gone (shows all)"
        }
        val onDemandLine = "On Demand view: Tidy View ${onOff(user.vodTidy)} · Hide Non-English Titles ${onOff(settings.vodHideNonEnglish)}" +
            " · playlist picker: $pickedText · hidden groups: ${user.vodHiddenCategories.size}"

        listOf("Profile: $profile", playlistLine, onDemandLine)
    }.getOrElse { listOf("Settings: couldn't be read (${it::class.simpleName})") }

    private fun onOff(on: Boolean) = if (on) "on" else "off"
}
