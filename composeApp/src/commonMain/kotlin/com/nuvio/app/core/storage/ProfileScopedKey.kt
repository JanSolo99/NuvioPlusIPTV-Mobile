package com.nuvio.app.core.storage

import com.nuvio.app.features.profiles.ProfileRepository
import kotlin.concurrent.Volatile


object ProfileScopedKey {
    /**
     * While set, [of] names this profile's keys instead of the active profile's. Only
     * "Copy Settings" uses it, for the brief moment it reads or writes another profile's
     * stored settings (see [withProfile]); it is never held across a network call.
     */
    @Volatile
    private var overrideProfileId: Int? = null

    fun of(baseKey: String): String = "${baseKey}_${overrideProfileId ?: ProfileRepository.activeProfileId}"
    fun of(baseKey: String, profileId: Int): String = "${baseKey}_$profileId"

    /** Runs [block] with [of] naming [profileId]'s keys, then puts the previous naming back. */
    fun <T> withProfile(profileId: Int, block: () -> T): T {
        val previous = overrideProfileId
        overrideProfileId = profileId
        try {
            return block()
        } finally {
            overrideProfileId = previous
        }
    }
}
