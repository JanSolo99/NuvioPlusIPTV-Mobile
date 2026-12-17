package com.nuvio.app.features.sharing

import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.userId
import kotlinx.coroutines.*
import android.content.Context
import android.content.SharedPreferences
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

internal actual object SharingPlatform {
    private var context: Context?=null
    actual val available: Boolean get()=context!=null
    private val revision=MutableStateFlow(0L)
    actual val changes: StateFlow<Long> = revision
    private val listeners=ArrayList<Pair<SharedPreferences,SharedPreferences.OnSharedPreferenceChangeListener>>()
    fun initialize(context: Context) {
        if(this.context!=null) return
        this.context=context.applicationContext
        val policy=context.getSharedPreferences("settings_sharing",Context.MODE_PRIVATE)
        SharingPolicy.install(policy.getString(SharingPolicy.KEY,null)) { policy.edit().putString(SharingPolicy.KEY,it).commit() }
        SharingPolicy.bindAccount({AuthRepository.state.value.userId.orEmpty()},
            {account -> policy.getString(SharingPolicy.KEY+"_"+account,null)},
            {account,value -> policy.edit().putString(SharingPolicy.KEY+"_"+account,value).commit()})
        SharingTransfer.profileSlot={uuid -> ProfileRepository.state.value.profiles.firstOrNull {it.id==uuid}?.profileIndex}
        SharingPolicy.legacyChoice={field ->
            SharingTransfer.legacyWire(field)?.let { com.nuvio.app.features.livetv.sync.SyncParts.explicitChoice(it) }
        }
        CoroutineScope(SupervisorJob()+Dispatchers.Default).launch {
            AuthRepository.state.collect { SharingPolicy.ensureAccount() }
        }
        CoroutineScope(SupervisorJob()+Dispatchers.Default).launch {
            var lastAttempt:Pair<Int,Int>?=null
            combine(ProfileRepository.state.map {it.profiles.map {p -> p.profileIndex to p.id}}.distinctUntilChanged(),SharingTransactions.changes) {roster,epoch -> roster to epoch}.collect { (roster,epoch) ->
                if(epoch%2L!=0L) return@collect
                val pending=LiveTvPreferences.rawData.value.filterKeys {it.startsWith(SharingTransfer.PREFIX+"mobile_")}
                val attempt=pending.hashCode() to roster.hashCode()
                if(pending.isEmpty() || attempt==lastAttempt) return@collect
                val token=runCatching {SharingTransactions.begin()}.getOrNull() ?: return@collect
                lastAttempt=attempt
                try {restore(com.nuvio.app.features.livetv.data.LiveTvBackup.exportForSync(pending))}
                catch(e:Exception) {com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Settings sharing: deferred restore could not be completed; retry setup sync.")}
                finally {SharingTransactions.finish(token)}
            }
        }
        for(owner in SharingCatalog.byOwner.keys.filter { it.startsWith("native:") }) {
            val prefs=prefs(owner)
            val keys=SharingCatalog.byOwner.getValue(owner).filter { it.deviceOnly==null }.map { it.key }.toSet()
            val listener=SharedPreferences.OnSharedPreferenceChangeListener { _,key ->
                if(key==null || key.replace(Regex("_(?:[1-6]|all)$"),"") in keys) {
                    revision.update { it+1 }; LiveTvPreferences.platformSettingsChanged()
                }
            }
            prefs.registerOnSharedPreferenceChangeListener(listener); listeners+=prefs to listener
        }
    }
    fun forgetProfile(profile:Int) {
        if(context==null) return
        for((owner,fields) in SharingCatalog.fields.filter {it.owner.startsWith("native:") && it.profiled && !it.ownerManaged}.groupBy {it.owner}) {
            val edit=prefs(owner).edit()
            fields.map {key(it,profile)}.distinct().forEach(edit::remove)
            check(edit.commit()) {"The removed profile's settings could not be cleared."}
        }
    }
    private fun prefs(owner: String)=checkNotNull(context).getSharedPreferences(owner.removePrefix("native:"),Context.MODE_PRIVATE)
    private fun key(field: SharingField,profile: Int,shared:Boolean=false)=if(field.profiled) "${field.key}_${if(shared) "all" else profile.toString()}" else field.key
    actual fun read(profile:Int,fields:List<SharingField>):Map<String,JsonElement> = buildMap {
        for((slot,group) in fields.groupBy {it.owner to (it.profiled && SharingPolicy.current.scope(it,profile)==SharingScope.ALL_PROFILES)}) {
            val roots=prefs(slot.first).all
            for((name,leaves) in group.groupBy {key(it,profile,slot.second)})
                putAll(SharingSnapshot.readMany(roots[name]?.let(SharingValue::encode),leaves))
        }
    }
    actual fun write(profile: Int,fields: List<SharingField>,values: Map<String,JsonElement>,guard:()->Unit,shared:Boolean) {
        if(fields.isEmpty()) return
        require(fields.all { it.owner.startsWith("native:") && !it.ownerManaged && SharingCatalog.byId[it.id]==it })
        for((owner,group) in fields.groupBy { it.owner }) {
            guard()
            val prefs=prefs(owner); val edit=prefs.edit()
            var changed=false
            for((key,leaves) in group.groupBy { key(it,profile,shared) }) {
                val old=prefs.all[key]?.let(SharingValue::encode)
                val value=SharingSnapshot.patch(old,leaves,values)
                if(old!=value) {put(edit,key,value);changed=true}
            }
            if(changed) {guard();check(edit.commit()) { "Settings could not be saved." };refresh(owner);revision.update {it+1}}
        }
    }
    actual fun export(backup:Boolean): JsonObject = buildJsonObject {
        if (!available) return@buildJsonObject
        for(profile in ProfileRepository.state.value.profiles.map { it.profileIndex }.ifEmpty { listOf(1) }) {
            val fields=SharingCatalog.fields.filter { (it.profiled || profile==1) && (if(backup) !it.ownerManaged && (it.owner!="live" || it.profiled) else it.canBridge) && (backup || SharingPolicy.current.canSync(it,profile)) &&
                (backup || SharingPolicy.current.isManaged(it,profile) || (it.owner.startsWith("native:") && it.coreFeature in setOf("home_catalog_settings","library_display_settings","torrent_settings","discover_selection","sentry","profile_preferences"))) }
            val values=read(profile,fields.filter { it.owner!="live" })+LiveTvPreferences.sharingRead(profile,fields.filter { it.owner=="live" })
            for(field in fields) put(SharingTransfer.wire(field,profile),SharingTransfer.entry(field,profile,values[field.id],if(field.profiled && SharingPolicy.current.scope(field,profile)!=SharingScope.ALL_PROFILES) ProfileRepository.state.value.profiles.firstOrNull {it.profileIndex==profile}?.id else null))
        }
    }
    actual fun restore(data: JsonObject,backup:Boolean) {
        val entries=data.mapNotNull { (k,v) -> SharingTransfer.incoming(k,v,backup) }
        val profiles=ProfileRepository.state.value.profiles.map { it.profileIndex }.ifEmpty { listOf(1) }.toSet()
        val existing=entries.filter { e -> e.profile in profiles && (!e.field.profiled || e.shared || e.identity!=null && ProfileRepository.state.value.profiles.any {it.profileIndex==e.profile && it.id==e.identity}) }
        if(existing.isEmpty()) return
        // Only reload the open profile when something it uses actually changed (not on every sync).
        val active=ProfileRepository.activeProfileId
        val touched=existing.map {it.field}.distinct()
        val untracked=touched.any {it.owner!="live" && !it.owner.startsWith("native:")}
        fun activeValues()=read(active,touched.filter {it.owner.startsWith("native:")})+LiveTvPreferences.sharingRead(active,touched.filter {it.owner=="live"})
        val activeBefore=activeValues()
        val rulesBefore=SharingPolicy.current.encode()
        var rules=SharingPolicy.current
        val prior=rules
        val pinned=if(backup) emptyList() else existing.filter {it.field.profiled && it.scope==SharingScope.ALL_PROFILES}
            .flatMap {e->prior.privateSyncOverrides(e.field,profiles).map {e.field to it}}.distinct()
        for((field,profile) in pinned) {
            val values=if(field.owner=="live") LiveTvPreferences.sharingRead(profile,listOf(field)) else read(profile,listOf(field))
            if(field.owner=="live") LiveTvPreferences.sharingWrite(profile,listOf(field),values) else write(profile,listOf(field),values)
            rules=rules.withScope(field,profile,SharingScope.THIS_PROFILE).manage(field,profile)
        }
        for(e in existing) if(e.field.profiled) rules=if(e.shared) rules.copy(allProfiles=rules.allProfiles+e.field.id,revision=rules.revision+1) else if(e.scope==SharingScope.ALL_PROFILES) rules.join(e.field,e.profile) else rules.withScope(e.field,e.profile,SharingScope.THIS_PROFILE).manage(e.field,e.profile)
        var refresh=false
        for((slot,group) in existing.groupBy {it.profile to (it.scope==SharingScope.ALL_PROFILES)}) {
            if(slot.first==ProfileRepository.activeProfileId || slot.second) refresh=true
            val values=group.mapNotNull {e->e.value?.let {e.field.id to it}}.toMap()
            val live=group.filter {it.field.owner=="live"}.map {it.field}
            val native=group.filter {it.field.owner!="live"}.map {it.field}
            LiveTvPreferences.sharingWrite(slot.first,live,values,shared=slot.second)
            write(slot.first,native,values,shared=slot.second)
        }
        if(rules.encode()!=SharingPolicy.current.encode()) SharingPolicy.saveNow(rules)
        LiveTvPreferences.edit {p ->
            for(e in existing) {
                val wire=SharingTransfer.wire(e.field,e.profile,e.scope)
                val expected=data[wire]?.jsonObject?.get("v")?.jsonPrimitive?.content
                if((p[wire] as? com.nuvio.app.features.livetv.data.PrefValue.Str)?.value==expected) p.remove(wire)
            }
        }
        if(refresh && (untracked || SharingPolicy.current.encode()!=rulesBefore || activeValues()!=activeBefore)) SharingController.reloadActive()
    }
    private fun refresh(owner:String) {
        val file=owner.removePrefix("native:")
        when(file) {
            "seek_thumbnails" -> com.nuvio.app.features.player.thumbs.SeekThumbsPlatform.reloadSettings()
            "nuvio_autosync_settings" -> com.nuvio.app.features.autosync.AutoSyncPreferencesRepository.reloadAfterRestore()
            "nuvio_sentry_settings" -> com.nuvio.app.features.settings.SentrySettingsRepository.setEnabled(prefs(owner).getBoolean("enabled",true))
            "livetv_dns" -> runCatching {com.nuvio.app.features.livetv.data.DnsChoice.valueOf(prefs(owner).getString("choice",null).orEmpty())}.getOrNull()?.let(com.nuvio.app.features.livetv.data.ForkDns::set)
            else -> com.nuvio.app.features.livetv.data.afterMobileSetupPresentationRestore(file)
        }
    }
    private fun put(edit: SharedPreferences.Editor,key: String,value: JsonElement?) {
        if(value==null) { edit.remove(key); return }
        require(SharingSnapshot.valid(value)); val obj=value.jsonObject; val v=obj.getValue("v")
        when(obj.getValue("t").jsonPrimitive.content) {
            "b" -> edit.putBoolean(key,v.jsonPrimitive.boolean)
            "i" -> edit.putInt(key,v.jsonPrimitive.int)
            "l" -> edit.putLong(key,v.jsonPrimitive.long)
            "f" -> edit.putFloat(key,v.jsonPrimitive.float)
            "str" -> edit.putString(key,v.jsonPrimitive.content)
            "s" -> edit.putStringSet(key,v.jsonArray.map { it.jsonPrimitive.content }.toSet())
            else -> error("Unsupported setting")
        }
    }
}
