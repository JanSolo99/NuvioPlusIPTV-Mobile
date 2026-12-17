package com.nuvio.app.core.sync
import kotlinx.serialization.json.*


import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.core.storage.ProfileScopedKey
import com.nuvio.app.features.collection.CollectionMobileSettingsRepository
import com.nuvio.app.features.collection.CollectionMobileSettingsStorage
import com.nuvio.app.features.debrid.DebridProviders
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.debrid.DebridSettingsStorage
import com.nuvio.app.features.details.MetaScreenSettingsStorage
import com.nuvio.app.features.details.MetaScreenSettingsRepository
import com.nuvio.app.features.mdblist.MdbListMetadataService
import com.nuvio.app.features.mdblist.MdbListSettingsStorage
import com.nuvio.app.features.mdblist.MdbListSettingsRepository
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.notifications.EpisodeReleaseNotificationsRepository
import com.nuvio.app.features.notifications.EpisodeReleaseNotificationsStorage
import com.nuvio.app.features.notifications.StoredEpisodeReleaseNotificationsPayload
import com.nuvio.app.features.player.PlayerSettingsStorage
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.core.ui.CardDepthStyleRepository
import com.nuvio.app.core.ui.CardDepthStyleStorage
import com.nuvio.app.core.ui.PosterCardStyleRepository
import com.nuvio.app.core.poster.CustomPosterUrlRepository
import com.nuvio.app.core.poster.CustomPosterUrlStorage
import com.nuvio.app.core.ui.PosterCardStyleStorage
import com.nuvio.app.features.settings.ThemeSettingsStorage
import com.nuvio.app.features.settings.ThemeSettingsRepository
import com.nuvio.app.features.streams.StreamBadgeSettingsRepository
import com.nuvio.app.features.streams.StreamBadgeSettingsStorage
import com.nuvio.app.features.tmdb.TmdbSettingsStorage
import com.nuvio.app.features.tmdb.TmdbSettingsRepository
import com.nuvio.app.features.trakt.TraktCommentsStorage
import com.nuvio.app.features.trakt.TraktCommentsSettings
import com.nuvio.app.features.trakt.TraktSettingsStorage
import com.nuvio.app.features.tracking.TrackingSettingsRepository
import com.nuvio.app.features.watchprogress.ContinueWatchingPreferencesStorage
import com.nuvio.app.features.watchprogress.ContinueWatchingPreferencesRepository
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

private const val PUSH_DEBOUNCE_MS = 1500L
private const val MIRROR_DEBOUNCE_MS = 4000L

object ProfileSettingsSync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val log = Logger.withTag("ProfileSettingsSync")
    private val syncMutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var isApplyingRemoteBlob: Boolean = false

    @Volatile
    private var isServerSyncInFlight: Boolean = false

    @Volatile
    private var skipNextPushSignature: String? = null

    private var observeJob: Job? = null

    private var mirrorJob: Job? = null

    fun startObserving() {
        if (observeJob?.isActive == true) return
        ensureRepositoriesLoaded()
        ProviderCredentialSync.startObserving()
        MediaServerSync.startObserving()
        observeLocalChangesAndPush()
        startMatchMirroring()
    }

    fun clearAccountState() {
        observeJob?.cancel()
        observeJob = null
        mirrorJob?.cancel()
        mirrorJob = null
        skipNextPushSignature = null
        ProviderCredentialSync.clearAccountState()
        MediaServerSync.clearAccountState()
    }

    fun onProfileChanged() {
        if (observeJob?.isActive != true) return
        skipNextPushSignature = currentObservedStateSignature()
        ProviderCredentialSync.onProfileChanged()
    }

    suspend fun pull(profileId: Int): Boolean {
        ensureRepositoriesLoaded()
        return syncMutex.withLock {
            if (ProfileRepository.activeProfileId != profileId) {
                log.d { "pull(profileId=$profileId) — skipped because profile is no longer active" }
                return@withLock false
            }
            isServerSyncInFlight = true
            try {
                val localBlob = exportSettingsBlob()
                if (ProfileRepository.activeProfileId != profileId) return@withLock false
                val localSignature = buildSignature(localBlob)

                val params = buildJsonObject {
                    put("p_profile_id", profileId)
                    put("p_platform", MOBILE_SYNC_PLATFORM)
                }
                val result = SupabaseProvider.client.postgrest.rpc("sync_pull_profile_settings_blob", params)
                if (ProfileRepository.activeProfileId != profileId) return@withLock false
                val response = result.decodeList<SettingsBlobResponse>().firstOrNull()
                val remoteJson = response?.settingsJson

                if (remoteJson == null) {
                    log.i { "pull(profileId=$profileId) — no remote settings blob found" }
                    return@withLock false
                }

                isApplyingRemoteBlob = true
                try {
                    val remoteBlob = runCatching {
                        json.decodeFromJsonElement(MobileProfileSettingsBlob.serializer(), remoteJson)
                    }.getOrElse { error ->
                        log.e(error) { "pull(profileId=$profileId) — failed to decode remote settings blob" }
                        return@withLock false
                    }
                    val remoteSignature = buildSignature(remoteBlob)
                    if (remoteSignature == localSignature) {
                        log.d { "pull(profileId=$profileId) — remote matches local" }
                        return@withLock false
                    }

                    if (ProfileRepository.activeProfileId != profileId) return@withLock false
                    applyRemoteBlob(remoteBlob)
                    skipNextPushSignature = currentObservedStateSignature()
                } finally {
                    isApplyingRemoteBlob = false
                }

                log.i { "pull(profileId=$profileId) — applied remote settings blob" }
                true
            } catch (error: Exception) {
                log.e(error) { "pull(profileId=$profileId) — FAILED" }
                false
            } finally {
                isServerSyncInFlight = false
            }
        }
    }

    suspend fun pushCurrentProfileToRemote(): Boolean {
        ensureRepositoriesLoaded()
        return syncMutex.withLock {
            runCatching {
                val profileId = ProfileRepository.activeProfileId
                val blob = exportSettingsBlob()
                if (ProfileRepository.activeProfileId != profileId) return@runCatching false
                pushToRemoteLocked(profileId, blob)
                true
            }.onFailure { error ->
                log.e(error) { "pushCurrentProfileToRemote() — FAILED" }
            }.getOrDefault(false)
        }
    }

    /**
     * Copies one profile's phone settings to another profile, once. Signed in, the server does
     * the copy (the same call the TV app makes, for the phone's settings instead of the TV's)
     * and the result is applied here; signed out, the copy happens on this phone. API keys are
     * only copied when [copyProviderCredentials] is on, and only ones the target doesn't have
     * yet. What stays unchanged is the same as what a settings sync leaves alone (see
     * [exportSettingsBlob] and [ProfileSettingsCredentialPolicy]).
     */
    suspend fun copyProfileSetup(
        sourceProfileId: Int,
        targetProfileId: Int,
        copyProviderCredentials: Boolean = false,
        matchOnly: Boolean = false,
    ): Result<Unit> {
        ensureRepositoriesLoaded()
        return syncMutex.withLock {
            try {
                require(sourceProfileId != targetProfileId)
                val profiles = ProfileRepository.state.value.profiles
                require(profiles.any { it.profileIndex == sourceProfileId })
                require(profiles.any { it.profileIndex == targetProfileId })

                val authState = AuthRepository.state.value
                val signedIn = authState is AuthState.Authenticated && !authState.isAnonymous

                if(matchOnly) {
                    val account=AuthRepository.state.value
                    val source=exportSettingsBlobFor(sourceProfileId)
                    check(account==AuthRepository.state.value) { "The account changed during matching." }
                    applyBlobToStorageFor(targetProfileId,source,sourceProfileId)
                    if(ProfileRepository.activeProfileId==targetProfileId) com.nuvio.app.features.sharing.SharingController.reloadActive()
                    LiveTvPreferences.platformSettingsChanged()
                    if(signedIn) pushToRemoteLocked(targetProfileId,source,sourceProfileId)
                    return@withLock Result.success(Unit)
                }

                val targetBlob = if (signedIn) {
                    isServerSyncInFlight = true
                    try {
                        if (
                            copyProviderCredentials &&
                            ProfileRepository.activeProfileId in setOf(sourceProfileId, targetProfileId)
                        ) {
                            ProviderCredentialSync.syncFromRemote(ProfileRepository.activeProfileId)
                        }
                        // Make sure the server has the source's settings to copy from.
                        if (sourceProfileId == ProfileRepository.activeProfileId) {
                            pushToRemoteLocked(sourceProfileId, exportSettingsBlob())
                        } else if (pullBlobFromRemote(sourceProfileId) == null) {
                            pushToRemoteLocked(sourceProfileId, exportSettingsBlobFor(sourceProfileId))
                        }

                        val params = buildJsonObject {
                            put("p_source_profile_id", sourceProfileId)
                            put("p_target_profile_id", targetProfileId)
                            put("p_copy_tv", false)
                            put("p_copy_mobile", true)
                            put("p_copy_desktop", false)
                            put("p_copy_provider_credentials", copyProviderCredentials)
                            put("p_replace_provider_credentials", false)
                            putSyncOriginClientId()
                        }
                        val response = SupabaseProvider.client.postgrest.rpc("sync_copy_profile_setup", params)
                        val copyResult = response.decodeList<ProfileSetupCopyResponse>().firstOrNull()
                            ?: error("Profile settings copy returned no result")
                        check(copyResult.sourceProfileId == sourceProfileId)
                        check(copyResult.targetProfileId == targetProfileId)
                        check(copyResult.mobileStatus == "copied" || copyResult.mobileStatus == "unchanged")
                        if (copyProviderCredentials) {
                            check(
                                copyResult.providerCredentialsStatus in setOf(
                                    "copied",
                                    "copied_partial",
                                    "kept_existing",
                                    "unchanged",
                                    "source_missing",
                                )
                            )
                        }
                        pullBlobFromRemote(targetProfileId) ?: error("Copied settings are unavailable")
                    } finally {
                        isServerSyncInFlight = false
                    }
                } else {
                    exportSettingsBlobFor(sourceProfileId)
                }

                if (targetProfileId == ProfileRepository.activeProfileId) {
                    isApplyingRemoteBlob = true
                    try {
                        applyRemoteBlob(targetBlob)
                        skipNextPushSignature = currentObservedStateSignature()
                    } finally {
                        isApplyingRemoteBlob = false
                    }
                } else {
                    applyBlobToStorageFor(targetProfileId, targetBlob)
                }

                if (copyProviderCredentials) {
                    if (signedIn) {
                        if (ProfileRepository.activeProfileId == targetProfileId) {
                            ProviderCredentialSync.syncFromRemote(targetProfileId)
                        }
                    } else {
                        copyProviderCredentialsLocally(sourceProfileId, targetProfileId)
                    }
                }
                log.i { "Copied profile setup from $sourceProfileId to $targetProfileId" }
                Result.success(Unit)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.e(error) { "Failed to copy profile setup from $sourceProfileId to $targetProfileId" }
                Result.failure(error)
            }
        }
    }

    private suspend fun pullBlobFromRemote(profileId: Int): MobileProfileSettingsBlob? {
        val params = buildJsonObject {
            put("p_profile_id", profileId)
            put("p_platform", MOBILE_SYNC_PLATFORM)
        }
        val result = SupabaseProvider.client.postgrest.rpc("sync_pull_profile_settings_blob", params)
        val remoteJson = result.decodeList<SettingsBlobResponse>().firstOrNull()?.settingsJson ?: return null
        return json.decodeFromJsonElement(MobileProfileSettingsBlob.serializer(), remoteJson)
    }

    /** [profileId]'s settings as a copyable blob, whichever profile is in use right now. */
    private fun exportSettingsBlobFor(profileId: Int): MobileProfileSettingsBlob =
        if (profileId == ProfileRepository.activeProfileId) {
            exportSettingsBlob()
        } else {
            ProfileScopedKey.withProfile(profileId) { exportSettingsBlobFromStorage() }
        }

    /**
     * The same blob [exportSettingsBlob] builds, read from storage only: the repositories hold
     * the profile in use, so reading another profile must not touch them.
     */
    private fun exportSettingsBlobFromStorage(): MobileProfileSettingsBlob =
        MobileProfileSettingsBlob(
            features = MobileProfileSettingsFeatures(
                themeSettings = ThemeSettingsStorage.exportToSyncPayload(),
                posterCardStyleSettingsPayload = PosterCardStyleStorage.loadPayload().orEmpty().trim(),
                customPosterUrlPattern = CustomPosterUrlStorage.loadPattern().orEmpty().trim(),
                customPosterEnabledScreens = CustomPosterUrlStorage.loadEnabledScreens()
                    ?.joinToString(",").orEmpty(),
                cardDepthStyleSettingsPayload = CardDepthStyleStorage.loadPayload().orEmpty().trim(),
                playerSettings = withoutProfileCredentials(
                    PROFILE_PLAYER_SETTINGS_FEATURE,
                    PlayerSettingsStorage.exportToSyncPayload(),
                ),
                streamBadgeSettings = StreamBadgeSettingsStorage.exportToSyncPayload(),
                debridSettings = withoutProfileCredentials(
                    PROFILE_DEBRID_SETTINGS_FEATURE,
                    DebridSettingsStorage.exportToSyncPayload(),
                ),
                tmdbSettings = withoutProfileCredentials(
                    PROFILE_TMDB_SETTINGS_FEATURE,
                    TmdbSettingsStorage.exportToSyncPayload(),
                ),
                mdbListSettings = withoutProfileCredentials(
                    PROFILE_MDBLIST_SETTINGS_FEATURE,
                    MdbListSettingsStorage.exportToSyncPayload(),
                ),
                metaScreenSettingsPayload = MetaScreenSettingsStorage.loadPayload().orEmpty().trim(),
                collectionMobileSettingsPayload = CollectionMobileSettingsStorage.loadPayload().orEmpty().trim(),
                continueWatchingSettingsPayload = ContinueWatchingPreferencesStorage.loadPayload().orEmpty().trim(),
                traktSettingsPayload = TraktSettingsStorage.loadPayload().orEmpty().trim(),
                traktCommentsSettings = TraktCommentsStorage.exportToSyncPayload(),
                notificationsSettings = NotificationsSettingsPayload(
                    episodeReleaseAlertsEnabled = storedEpisodeReleaseAlertsEnabled(),
                ),
            ),
        )

    private fun storedEpisodeReleaseAlertsEnabled(): Boolean {
        val payload = EpisodeReleaseNotificationsStorage.loadPayload().orEmpty().trim()
        if (payload.isEmpty()) return false
        return runCatching {
            json.decodeFromString(StoredEpisodeReleaseNotificationsPayload.serializer(), payload).enabled
        }.getOrDefault(false)
    }

    /**
     * Writes [blob] into [profileId]'s stored settings without touching the profile in use.
     * The repositories pick the new settings up when that profile is next used. This is the
     * storage half of [applyRemoteBlob], which also reloads the live repositories.
     */
    private fun applyBlobToStorageFor(profileId:Int,incoming:MobileProfileSettingsBlob,matchSource:Int?=null) {
        val transaction=com.nuvio.app.features.sharing.SharingTransactions.begin()
        try { ProfileScopedKey.withProfile(profileId) {
            val remote=json.encodeToJsonElement(MobileProfileSettingsBlob.serializer(),incoming).jsonObject
            val local=json.encodeToJsonElement(MobileProfileSettingsBlob.serializer(),exportSettingsBlobFromStorage()).jsonObject
            val filtered=JsonObject(remote+("features" to com.nuvio.app.features.sharing.SharingTransfer.core(remote.getValue("features").jsonObject,local.getValue("features").jsonObject,profileId,sourceProfile=matchSource,respectDeviceSync=matchSource==null)))
            val blob=json.decodeFromJsonElement(MobileProfileSettingsBlob.serializer(),filtered)
            ThemeSettingsStorage.replaceFromSyncPayload(blob.features.themeSettings)

            PosterCardStyleStorage.savePayload(blob.features.posterCardStyleSettingsPayload)

            CustomPosterUrlStorage.savePattern(blob.features.customPosterUrlPattern.ifBlank { null })
            val remoteScreenKeys = blob.features.customPosterEnabledScreens
                .takeIf { it.isNotBlank() }
                ?.split(",")
                ?.toSet()
            CustomPosterUrlStorage.saveEnabledScreens(remoteScreenKeys)

            CardDepthStyleStorage.savePayload(blob.features.cardDepthStyleSettingsPayload)

            val localPlayerSettings = PlayerSettingsStorage.exportToSyncPayload()
            val localIntroDbApiKey = PlayerSettingsStorage.loadIntroDbApiKey()
            PlayerSettingsStorage.replaceFromSyncPayload(
                preservingLocalProfileCredentials(
                    PROFILE_PLAYER_SETTINGS_FEATURE,
                    blob.features.playerSettings,
                    localPlayerSettings,
                ),
            )
            localIntroDbApiKey?.let(PlayerSettingsStorage::saveIntroDbApiKey)

            StreamBadgeSettingsStorage.replaceFromSyncPayload(blob.features.streamBadgeSettings)

            DebridSettingsStorage.replaceFromSyncPayload(
                preservingLocalProfileCredentials(
                    PROFILE_DEBRID_SETTINGS_FEATURE,
                    blob.features.debridSettings,
                    DebridSettingsStorage.exportToSyncPayload(),
                ),
            )

            TmdbSettingsStorage.replaceFromSyncPayload(
                preservingLocalProfileCredentials(
                    PROFILE_TMDB_SETTINGS_FEATURE,
                    blob.features.tmdbSettings,
                    TmdbSettingsStorage.exportToSyncPayload(),
                ),
            )

            MdbListSettingsStorage.replaceFromSyncPayload(
                preservingLocalProfileCredentials(
                    PROFILE_MDBLIST_SETTINGS_FEATURE,
                    blob.features.mdbListSettings,
                    MdbListSettingsStorage.exportToSyncPayload(),
                ),
            )

            MetaScreenSettingsStorage.savePayload(blob.features.metaScreenSettingsPayload)

            CollectionMobileSettingsStorage.savePayload(blob.features.collectionMobileSettingsPayload)

            ContinueWatchingPreferencesStorage.savePayload(blob.features.continueWatchingSettingsPayload)

            TraktSettingsStorage.savePayload(blob.features.traktSettingsPayload)

            TraktCommentsStorage.replaceFromSyncPayload(blob.features.traktCommentsSettings)

            // Only the on/off travels in the settings copy; the shows this profile follows
            // stay its own.
            val currentPayload = EpisodeReleaseNotificationsStorage.loadPayload().orEmpty().trim()
            val stored = currentPayload.takeIf { it.isNotEmpty() }?.let { raw ->
                runCatching {
                    json.decodeFromString(StoredEpisodeReleaseNotificationsPayload.serializer(), raw)
                }.getOrNull()
            }
            EpisodeReleaseNotificationsStorage.savePayload(
                json.encodeToString(
                    StoredEpisodeReleaseNotificationsPayload.serializer(),
                    (stored ?: StoredEpisodeReleaseNotificationsPayload()).copy(
                        enabled = blob.features.notificationsSettings.episodeReleaseAlertsEnabled,
                    ),
                ),
            )
        } } finally { com.nuvio.app.features.sharing.SharingTransactions.finish(transaction) }
    }

    /** Copies API keys the target doesn't have yet (signed-out copy; signed in, the server does this). */
    private fun copyProviderCredentialsLocally(sourceProfileId: Int, targetProfileId: Int) {
        fun copyMissing(read: () -> String?, write: (String) -> Unit) {
            val sourceValue = ProfileScopedKey.withProfile(sourceProfileId) { read() }?.trim().orEmpty()
            if (sourceValue.isEmpty()) return
            val targetValue = ProfileScopedKey.withProfile(targetProfileId) { read() }?.trim().orEmpty()
            if (targetValue.isEmpty()) {
                ProfileScopedKey.withProfile(targetProfileId) { write(sourceValue) }
            }
        }
        DebridProviders.all().forEach { provider ->
            copyMissing(
                read = { DebridSettingsStorage.loadProviderApiKey(provider.id) },
                write = { DebridSettingsStorage.saveProviderApiKey(provider.id, it) },
            )
        }
        copyMissing(
            read = { TmdbSettingsStorage.loadApiKey() },
            write = { TmdbSettingsStorage.saveApiKey(it) },
        )
        copyMissing(
            read = { MdbListSettingsStorage.loadApiKey() },
            write = { MdbListSettingsStorage.saveApiKey(it) },
        )
        copyMissing(
            read = { PlayerSettingsStorage.loadAnimeSkipClientId() },
            write = { PlayerSettingsStorage.saveAnimeSkipClientId(it) },
        )
        copyMissing(
            read = { PlayerSettingsStorage.loadIntroDbApiKey() },
            write = { PlayerSettingsStorage.saveIntroDbApiKey(it) },
        )
    }

    /**
     * Matched profiles ("Keep Matched"): when this profile's settings change, the profiles it
     * is matched with get the same settings. Each matched profile keeps its own copy (the phone
     * app and other devices read each profile's own), so a change is copied to them, without
     * API keys. Live TV's choices need none of this: a matched group already shares one copy.
     */
    @OptIn(FlowPreview::class)
    private fun startMatchMirroring() {
        if (mirrorJob?.isActive == true) return
        mirrorJob = scope.launch {
            val lastSignatureByProfile = mutableMapOf<Int, String>()
            combine(observedSignatureFlows()) {
                ProfileRepository.activeProfileId to currentObservedStateSignature()
            }
                .distinctUntilChanged()
                .debounce(MIRROR_DEBOUNCE_MS)
                .collect { (profileId, signature) ->
                    // The first value seen for a profile is what it already had, not a change.
                    val previous = lastSignatureByProfile.put(profileId, signature)
                    if (previous == null || previous == signature) return@collect
                    if (isApplyingRemoteBlob || isServerSyncInFlight) return@collect
                    if (signature != currentObservedStateSignature()) return@collect
                    if (ProfileRepository.activeProfileId != profileId) return@collect
                    val group = runCatching { LiveTvPreferences.profileMatchGroups.first() }.getOrNull()
                        ?.firstOrNull { profileId in it } ?: return@collect
                    (group - profileId).forEach { other ->
                        copyProfileSetup(profileId, other, copyProviderCredentials = false, matchOnly = true)
                            .onFailure { error ->
                                log.w(error) { "Could not match profile $other to $profileId" }
                            }
                    }
                }
        }
    }

    private fun observedSignatureFlows(): List<Flow<String>> = listOf(
        ThemeSettingsRepository.selectedThemePreference.map { "theme" },
        ThemeSettingsRepository.customThemePreference.map { "custom_theme_colors" },
        ThemeSettingsRepository.amoledEnabled.map { "amoled" },
        ThemeSettingsRepository.liquidGlassNativeTabBarEnabled.map { "liquid_glass_tab_bar" },
        ThemeSettingsRepository.navBarGlowEnabled.map { "nav_bar_glow_enabled" },
        ThemeSettingsRepository.navBarStyle.map { "nav_bar_style" },
        PosterCardStyleRepository.uiState.map { "poster_card_style" },
        CustomPosterUrlRepository.pattern.map { "custom_poster_url" },
        CustomPosterUrlRepository.enabledScreens.map { "custom_poster_screens" },
        CardDepthStyleRepository.uiState.map { "card_depth_style" },
        PlayerSettingsRepository.uiState.map { "player" },
        StreamBadgeSettingsRepository.uiState.map { "stream_badges" },
        DebridSettingsRepository.uiState.map { "debrid" },
        TmdbSettingsRepository.uiState.map { "tmdb" },
        MdbListSettingsRepository.uiState.map { "mdblist" },
        MetaScreenSettingsRepository.uiState.map { "meta" },
        CollectionMobileSettingsRepository.uiState.map { "collection_mobile_settings" },
        ContinueWatchingPreferencesRepository.uiState.map { "continue_watching" },
        TrackingSettingsRepository.uiState.map { "trakt_settings" },
        TraktCommentsSettings.enabled.map { "trakt_comments" },
        EpisodeReleaseNotificationsRepository.uiState.map { "episode_release_alerts" },
    )

    @OptIn(FlowPreview::class)
    private fun observeLocalChangesAndPush() {
        observeJob = scope.launch {
            combine(observedSignatureFlows()) { currentObservedStateSignature() }
                .distinctUntilChanged()
                .drop(1)
                .debounce(PUSH_DEBOUNCE_MS)
                .collect { signature ->
                    val authState = AuthRepository.state.value
                    if (authState !is AuthState.Authenticated || authState.isAnonymous) return@collect
                    if (isApplyingRemoteBlob || isServerSyncInFlight) return@collect
                    if (signature != currentObservedStateSignature()) return@collect
                    if (signature == skipNextPushSignature) {
                        skipNextPushSignature = null
                        return@collect
                    }
                    pushCurrentProfileToRemote()
                }
        }
    }

    private suspend fun pushToRemoteLocked(profileId: Int, blob: MobileProfileSettingsBlob,matchSource:Int?=null) {
        val sharingStamp=com.nuvio.app.features.sharing.SharingTransactions.snapshot()
        val policyRevision=com.nuvio.app.features.sharing.SharingPolicy.current.revision
        val account=com.nuvio.app.core.auth.AuthRepository.state.value
        val pullParams=buildJsonObject { put("p_profile_id",profileId); put("p_platform",MOBILE_SYNC_PLATFORM) }
        val previous=SupabaseProvider.client.postgrest.rpc("sync_pull_profile_settings_blob",pullParams).decodeList<SettingsBlobResponse>().firstOrNull()?.settingsJson
        check(policyRevision==com.nuvio.app.features.sharing.SharingPolicy.current.revision && account==com.nuvio.app.core.auth.AuthRepository.state.value) { "Sharing choices changed during sync." }
        val local=json.encodeToJsonElement(MobileProfileSettingsBlob.serializer(),blob).jsonObject
        val merged=JsonObject((previous.orEmpty()+local)+( "features" to com.nuvio.app.features.sharing.SharingTransfer.core(local.getValue("features").jsonObject,previous?.get("features")?.jsonObject ?: JsonObject(emptyMap()),profileId,true,sourceProfile=matchSource)))
        com.nuvio.app.features.sharing.SharingTransactions.verify(sharingStamp)
        val params = buildJsonObject {
            put("p_profile_id", profileId)
            put("p_platform", MOBILE_SYNC_PLATFORM)
            put("p_settings_json", merged)
            putSyncOriginClientId()
        }
        SupabaseProvider.client.postgrest.rpc("sync_push_profile_settings_blob", params)
        log.d { "pushToRemoteLocked(profileId=$profileId) — success" }
    }

    private fun exportSettingsBlob(): MobileProfileSettingsBlob {
        ensureRepositoriesLoaded()
        return MobileProfileSettingsBlob(
            features = MobileProfileSettingsFeatures(
                themeSettings = ThemeSettingsStorage.exportToSyncPayload(),
                posterCardStyleSettingsPayload = PosterCardStyleStorage.loadPayload().orEmpty().trim(),
                customPosterUrlPattern = CustomPosterUrlStorage.loadPattern().orEmpty().trim(),
                customPosterEnabledScreens = CustomPosterUrlStorage.loadEnabledScreens()
                    ?.joinToString(",").orEmpty(),
                cardDepthStyleSettingsPayload = CardDepthStyleStorage.loadPayload().orEmpty().trim(),
                playerSettings = withoutProfileCredentials(
                    PROFILE_PLAYER_SETTINGS_FEATURE,
                    PlayerSettingsStorage.exportToSyncPayload(),
                ),
                streamBadgeSettings = StreamBadgeSettingsStorage.exportToSyncPayload(),
                debridSettings = withoutProfileCredentials(
                    PROFILE_DEBRID_SETTINGS_FEATURE,
                    DebridSettingsStorage.exportToSyncPayload(),
                ),
                tmdbSettings = withoutProfileCredentials(
                    PROFILE_TMDB_SETTINGS_FEATURE,
                    TmdbSettingsStorage.exportToSyncPayload(),
                ),
                mdbListSettings = withoutProfileCredentials(
                    PROFILE_MDBLIST_SETTINGS_FEATURE,
                    MdbListSettingsStorage.exportToSyncPayload(),
                ),
                metaScreenSettingsPayload = MetaScreenSettingsStorage.loadPayload().orEmpty().trim(),
                collectionMobileSettingsPayload = CollectionMobileSettingsStorage.loadPayload().orEmpty().trim(),
                continueWatchingSettingsPayload = ContinueWatchingPreferencesStorage.loadPayload().orEmpty().trim(),
                traktSettingsPayload = TraktSettingsStorage.loadPayload().orEmpty().trim(),
                traktCommentsSettings = TraktCommentsStorage.exportToSyncPayload(),
                notificationsSettings = NotificationsSettingsPayload(
                    episodeReleaseAlertsEnabled = EpisodeReleaseNotificationsRepository.uiState.value.isEnabled,
                ),
            ),
        )
    }

    private fun applyRemoteBlob(incoming: MobileProfileSettingsBlob) {
        val sharingTransaction=com.nuvio.app.features.sharing.SharingTransactions.begin()
        try {

        val current=json.encodeToJsonElement(MobileProfileSettingsBlob.serializer(),exportSettingsBlob()).jsonObject
        val remote=json.encodeToJsonElement(MobileProfileSettingsBlob.serializer(),incoming).jsonObject
        val filtered=JsonObject(remote+ ("features" to com.nuvio.app.features.sharing.SharingTransfer.core(remote.getValue("features").jsonObject,current.getValue("features").jsonObject,ProfileRepository.activeProfileId)))
        val blob=json.decodeFromJsonElement(MobileProfileSettingsBlob.serializer(),filtered)
        ThemeSettingsStorage.replaceFromSyncPayload(blob.features.themeSettings)
        ThemeSettingsRepository.onProfileChanged()

        PosterCardStyleStorage.savePayload(blob.features.posterCardStyleSettingsPayload)
        PosterCardStyleRepository.onProfileChanged()

        CustomPosterUrlStorage.savePattern(blob.features.customPosterUrlPattern.ifBlank { null })
        val remoteScreenKeys = blob.features.customPosterEnabledScreens
            .takeIf { it.isNotBlank() }
            ?.split(",")
            ?.toSet()
        CustomPosterUrlStorage.saveEnabledScreens(remoteScreenKeys)
        CustomPosterUrlRepository.onProfileChanged()
        com.nuvio.app.features.home.HomeRepository.applyCurrentSettings()

        CardDepthStyleStorage.savePayload(blob.features.cardDepthStyleSettingsPayload)
        CardDepthStyleRepository.onProfileChanged()

        val localPlayerSettings = PlayerSettingsStorage.exportToSyncPayload()
        val localIntroDbApiKey = PlayerSettingsStorage.loadIntroDbApiKey()
        PlayerSettingsStorage.replaceFromSyncPayload(
            preservingLocalProfileCredentials(
                PROFILE_PLAYER_SETTINGS_FEATURE,
                blob.features.playerSettings,
                localPlayerSettings,
            ),
        )
        localIntroDbApiKey?.let(PlayerSettingsStorage::saveIntroDbApiKey)
        PlayerSettingsRepository.onProfileChanged()

        StreamBadgeSettingsStorage.replaceFromSyncPayload(blob.features.streamBadgeSettings)
        StreamBadgeSettingsRepository.onProfileChanged()

        DebridSettingsStorage.replaceFromSyncPayload(
            preservingLocalProfileCredentials(
                PROFILE_DEBRID_SETTINGS_FEATURE,
                blob.features.debridSettings,
                DebridSettingsStorage.exportToSyncPayload(),
            ),
        )
        DebridSettingsRepository.onProfileChanged()

        TmdbSettingsStorage.replaceFromSyncPayload(
            preservingLocalProfileCredentials(
                PROFILE_TMDB_SETTINGS_FEATURE,
                blob.features.tmdbSettings,
                TmdbSettingsStorage.exportToSyncPayload(),
            ),
        )
        TmdbSettingsRepository.onProfileChanged()

        MdbListSettingsStorage.replaceFromSyncPayload(
            preservingLocalProfileCredentials(
                PROFILE_MDBLIST_SETTINGS_FEATURE,
                blob.features.mdbListSettings,
                MdbListSettingsStorage.exportToSyncPayload(),
            ),
        )
        MdbListMetadataService.clearCache()
        MdbListSettingsRepository.onProfileChanged()

        MetaScreenSettingsStorage.savePayload(blob.features.metaScreenSettingsPayload)
        MetaScreenSettingsRepository.onProfileChanged()

        CollectionMobileSettingsStorage.savePayload(blob.features.collectionMobileSettingsPayload)
        CollectionMobileSettingsRepository.onProfileChanged()

        ContinueWatchingPreferencesStorage.savePayload(blob.features.continueWatchingSettingsPayload)
        ContinueWatchingPreferencesRepository.onProfileChanged()

        TraktSettingsStorage.savePayload(blob.features.traktSettingsPayload)
        TrackingSettingsRepository.onProfileChanged()

        TraktCommentsStorage.replaceFromSyncPayload(blob.features.traktCommentsSettings)
        TraktCommentsSettings.onProfileChanged()

        EpisodeReleaseNotificationsRepository.applyFromSyncEnabled(blob.features.notificationsSettings.episodeReleaseAlertsEnabled)

        } finally { com.nuvio.app.features.sharing.SharingTransactions.finish(sharingTransaction) }
    }

    private fun ensureRepositoriesLoaded() {
        ThemeSettingsRepository.ensureLoaded()
        PosterCardStyleRepository.ensureLoaded()
        CustomPosterUrlRepository.ensureLoaded()
        CardDepthStyleRepository.ensureLoaded()
        PlayerSettingsRepository.ensureLoaded()
        StreamBadgeSettingsRepository.ensureLoaded()
        DebridSettingsRepository.ensureLoaded()
        TmdbSettingsRepository.ensureLoaded()
        MdbListSettingsRepository.ensureLoaded()
        MetaScreenSettingsRepository.ensureLoaded()
        CollectionMobileSettingsRepository.ensureLoaded()
        ContinueWatchingPreferencesRepository.ensureLoaded()
        TrackingSettingsRepository.ensureLoaded()
        TraktCommentsSettings.ensureLoaded()
        EpisodeReleaseNotificationsRepository.ensureLoaded()
    }

    private fun buildSignature(blob: MobileProfileSettingsBlob): String =
        json.encodeToString(MobileProfileSettingsBlob.serializer(), blob)

    private fun currentObservedStateSignature(): String = buildSignature(exportSettingsBlob())

}

@Serializable
private data class MobileProfileSettingsBlob(
    val version: Int = 4,
    val features: MobileProfileSettingsFeatures = MobileProfileSettingsFeatures(),
)

@Serializable
private data class MobileProfileSettingsFeatures(
    @SerialName("theme_settings") val themeSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("poster_card_style_settings_payload") val posterCardStyleSettingsPayload: String = "",
    @SerialName("custom_poster_url_pattern") val customPosterUrlPattern: String = "",
    @SerialName("custom_poster_enabled_screens") val customPosterEnabledScreens: String = "",
    @SerialName("card_depth_style_settings_payload") val cardDepthStyleSettingsPayload: String = "",
    @SerialName("player_settings") val playerSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("stream_badge_settings") val streamBadgeSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("debrid_settings") val debridSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("tmdb_settings") val tmdbSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("mdblist_settings") val mdbListSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("meta_screen_settings_payload") val metaScreenSettingsPayload: String = "",
    @SerialName("collection_mobile_settings_payload") val collectionMobileSettingsPayload: String = "",
    @SerialName("continue_watching_settings_payload") val continueWatchingSettingsPayload: String = "",
    @SerialName("trakt_settings_payload") val traktSettingsPayload: String = "",
    @SerialName("trakt_comments_settings") val traktCommentsSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("notifications_settings") val notificationsSettings: NotificationsSettingsPayload = NotificationsSettingsPayload(),
)

@Serializable
private data class NotificationsSettingsPayload(
    @SerialName("episode_release_alerts_enabled") val episodeReleaseAlertsEnabled: Boolean = false,
)

@Serializable
private data class SettingsBlobResponse(
    @SerialName("profile_id") val profileId: Int = 0,
    @SerialName("settings_json") val settingsJson: JsonObject? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)

/** What the server reports after copying one profile's settings to another (same answer the TV app reads). */
@Serializable
private data class ProfileSetupCopyResponse(
    @SerialName("source_profile_id") val sourceProfileId: Int = 0,
    @SerialName("target_profile_id") val targetProfileId: Int = 0,
    @SerialName("tv_status") val tvStatus: String = "",
    @SerialName("mobile_status") val mobileStatus: String = "",
    @SerialName("desktop_status") val desktopStatus: String = "",
    @SerialName("provider_credentials_status") val providerCredentialsStatus: String = "",
)
