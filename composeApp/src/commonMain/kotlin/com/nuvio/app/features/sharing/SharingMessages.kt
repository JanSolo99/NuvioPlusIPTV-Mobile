package com.nuvio.app.features.sharing

import com.nuvio.app.features.livetv.sync.SyncPart
import com.nuvio.app.features.livetv.sync.SyncParts
import kotlinx.coroutines.flow.MutableStateFlow
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource

/** Messages on the Profiles & Sync page are shown translated; unknown errors get the general one. */
internal object SharingMessages {
    const val COPIED = "Settings copied. Other settings and watch history were kept."
    private val known: Map<String, StringResource> by lazy { mapOf(
        "Open the main profile to change other profiles." to Res.string.sharing_err_main_profile_change,
        "This profile was removed." to Res.string.sharing_err_profile_removed,
        "Settings could not be saved." to Res.string.sharing_err_not_saved,
        "Open the main profile to share with all profiles." to Res.string.sharing_err_main_profile_share,
        "The profile changed. Try again." to Res.string.sharing_err_profile_changed,
        "Open the main profile to copy settings." to Res.string.sharing_err_main_profile_copy,
        COPIED to Res.string.sharing_msg_copied,
        "The source profile is no longer available. Choose it again." to Res.string.sharing_err_source_gone,
        "A destination profile was removed. Choose the destinations again." to Res.string.sharing_err_review_again,
        "A profile changed. Review the copy again." to Res.string.sharing_err_review_again,
        "Sharing choices changed. Review the copy again." to Res.string.sharing_err_review_again,
        "Settings are being copied. Sync will retry." to Res.string.sharing_err_busy,
        "Settings changed while preparing sync. Sync will retry." to Res.string.sharing_err_busy,
        "Sharing choices changed. Try again." to Res.string.sharing_err_try_again,
    ) }
    fun of(message: String): StringResource = known[message] ?: Res.string.sharing_err_not_saved

    /** The Setup Sync switch a setting follows until it gets its own choice. */
    fun partOf(field: SharingField): SyncPart? = SharingTransfer.legacyWire(field)?.let { SyncParts.partOf(it) }
}

/** Asks Settings to open Profiles & Sync (from Live TV settings). */
internal object SharingLaunch {
    val pending = MutableStateFlow(false)
    /** The Profiles & Sync section to open when it's shown (e.g. "sync" from Live TV's Sync & backups). */
    val openSection = MutableStateFlow<String?>(null)
}
