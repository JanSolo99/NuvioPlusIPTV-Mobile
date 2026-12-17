package com.nuvio.app.features.sharing

import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.userId
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonElement
import com.nuvio.app.features.settings.ThemeSettingsRepository
import com.nuvio.app.core.ui.PosterCardStyleRepository
import com.nuvio.app.core.ui.CardDepthStyleRepository
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.streams.StreamBadgeSettingsRepository
import com.nuvio.app.features.p2p.P2pSettingsRepository
import com.nuvio.app.features.home.HomeCatalogSettingsRepository
import com.nuvio.app.features.details.MetaScreenSettingsRepository
import com.nuvio.app.features.watchprogress.ContinueWatchingPreferencesRepository
import com.nuvio.app.features.notifications.EpisodeReleaseNotificationsRepository
import com.nuvio.app.features.tmdb.TmdbSettingsRepository
import com.nuvio.app.features.mdblist.MdbListSettingsRepository
import com.nuvio.app.features.collection.CollectionMobileSettingsRepository
import com.nuvio.app.features.library.LibraryDisplaySettingsRepository
import com.nuvio.app.core.poster.CustomPosterUrlRepository
import com.nuvio.app.features.tracking.TrackingSettingsRepository

internal object SharingController: SharingValues {
    val rules=SharingPolicy.state
    val busy=MutableStateFlow(false)
    val message=MutableStateFlow<String?>(null)
    private val mutex=Mutex()
    val copier=SharingCopy(this)
    val activeProfile: Int get()=ProfileRepository.activeProfileId
    override suspend fun profiles()=ProfileRepository.state.value.profiles.map { SharingProfile(it.profileIndex,it.name,it.id) }.ifEmpty { listOf(SharingProfile(1,"Main profile")) }
    override fun profileIdentity(profile:Int)=ProfileRepository.state.value.profiles.firstOrNull {it.profileIndex==profile}?.id.orEmpty()
    override fun accountIdentity()=AuthRepository.state.value.userId.orEmpty()
    override suspend fun read(profile:Int,fields:List<SharingField>) = SharingPlatform.read(profile,fields.filter { it.owner!="live" })+LiveTvPreferences.sharingRead(profile,fields.filter { it.owner=="live" })
    override suspend fun write(profile:Int,fields:List<SharingField>,values:Map<String,JsonElement>,guard:()->Unit) {
        guard()
        check(activeProfile==1 || profile==activeProfile) { "Open the main profile to change other profiles." }
        check(profiles().any { it.id==profile }) { "This profile was removed." }
        SharingPlatform.write(profile,fields.filter { it.owner!="live" },values,guard)
        LiveTvPreferences.sharingWrite(profile,fields.filter { it.owner=="live" },values,guard)
    }
    override suspend fun refresh(profile:Int) { if(profile==activeProfile) reloadActive() }
    fun reloadActive() {
        com.nuvio.app.features.autosync.AutoSyncPreferencesRepository.reloadAfterRestore()
        ThemeSettingsRepository.onProfileChanged()
        PosterCardStyleRepository.onProfileChanged()
        CardDepthStyleRepository.onProfileChanged()
        PlayerSettingsRepository.onProfileChanged()
        StreamBadgeSettingsRepository.onProfileChanged()
        P2pSettingsRepository.onProfileChanged()
        HomeCatalogSettingsRepository.reloadSettings()
        MetaScreenSettingsRepository.onProfileChanged()
        ContinueWatchingPreferencesRepository.onProfileChanged()
        EpisodeReleaseNotificationsRepository.onProfileChanged()
        TmdbSettingsRepository.onProfileChanged()
        MdbListSettingsRepository.onProfileChanged()
        CollectionMobileSettingsRepository.onProfileChanged()
        LibraryDisplaySettingsRepository.onProfileChanged()
        CustomPosterUrlRepository.onProfileChanged()
        TrackingSettingsRepository.onProfileChanged()
    }
    suspend fun run(mutates:Boolean=true,action:suspend ()->Unit) {
        if(!mutex.tryLock()) return
        busy.value=true; message.value=null
        var transaction:Long?=null
        try {transaction=SharingTransactions.begin();kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {action()} } catch(e:kotlinx.coroutines.CancellationException) {throw e} catch(e:Exception) { message.value=e.message ?: "Settings could not be saved." }
        finally {transaction?.let(SharingTransactions::finish);busy.value=false;mutex.unlock();if(mutates) LiveTvPreferences.platformSettingsChanged()}
    }
    suspend fun setScope(field:SharingField,scope:SharingScope) {
        require(field.canCopy)
        check(scope==SharingScope.THIS_PROFILE || activeProfile==1 || field.id in SharingPolicy.current.allProfiles) { "Open the main profile to share with all profiles." }
        val account=accountIdentity();val profile=activeProfile
        val before=SharingPolicy.current
        if(scope==SharingScope.ALL_PROFILES && activeProfile!=1) {
            check(accountIdentity()==account && activeProfile==profile) {"The profile changed. Try again."}
            SharingPolicy.save(before.join(field,profile),before.revision)
            reloadActive();return
        }
        val values=read(activeProfile,listOf(field))
        val guard={check(accountIdentity()==account && activeProfile==profile) { "The profile changed. Try again." }}
        if(field.owner=="live") LiveTvPreferences.sharingWrite(profile,listOf(field),values,guard,scope==SharingScope.ALL_PROFILES)
        else SharingPlatform.write(profile,listOf(field),values,guard,scope==SharingScope.ALL_PROFILES)
        SharingPolicy.save(before.withScope(field,activeProfile,scope).manage(field,activeProfile),before.revision)
        reloadActive()
    }
    suspend fun setSync(field:SharingField,on:Boolean) {
        val before=SharingPolicy.current
        SharingPolicy.save(before.withSync(field,activeProfile,on).manage(field,activeProfile),before.revision)
        LiveTvPreferences.platformSettingsChanged()
    }
    suspend fun apply(preview:SharingCopyPreview) {
        check(activeProfile==1) {"Open the main profile to copy settings."}
        var expected=SharingPolicy.current.revision
        copier.apply(preview,SharingPolicy.current) { next -> SharingPolicy.save(next,expected); expected=SharingPolicy.current.revision }
        message.value=SharingMessages.COPIED
    }
}
