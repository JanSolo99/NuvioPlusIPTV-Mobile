package com.nuvio.app.features.profiles

import co.touchlab.kermit.Logger
import com.nuvio.app.core.sync.ProfileSettingsSync
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import kotlinx.coroutines.CancellationException

private val log = Logger.withTag("ProfileSettingsCopy")

/**
 * "Copy Settings" for one profile: Live TV's choices first (favorites, hidden groups, menu
 * pages and the rest), then the phone's own settings. With [keepMatched] the two profiles
 * stay matched afterwards, so a later change on one changes them all. A Live TV failure is
 * logged and the phone's settings are still copied, the same as on the TV app; the result
 * says whether the phone's settings were copied.
 */
suspend fun copyProfileSettings(
    sourceProfileId: Int,
    targetProfileId: Int,
    copyProviderCredentials: Boolean,
    copyLiveTv: Boolean = true,
    keepMatched: Boolean = false,
): Result<Unit> {
    if (copyLiveTv || keepMatched) copyLiveTvChoices(sourceProfileId, targetProfileId, keepMatched)
    return ProfileSettingsSync.copyProfileSetup(
        sourceProfileId = sourceProfileId,
        targetProfileId = targetProfileId,
        copyProviderCredentials = copyProviderCredentials,
    )
}

/** Live TV's own per-profile choices are kept on this phone (and in Live TV's cloud copy). */
fun copyLiveTvChoices(sourceProfileId: Int, targetProfileId: Int, keepMatched: Boolean = false) {
    try {
        if (keepMatched) {
            LiveTvPreferences.matchProfiles(sourceProfileId, targetProfileId)
        } else {
            LiveTvPreferences.copyProfileChoices(sourceProfileId, targetProfileId)
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        log.e(error) { "Failed to copy Live TV choices from $sourceProfileId to $targetProfileId" }
    }
}
