package com.nuvio.app.features.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.core.ui.NuvioSectionLabel
import com.nuvio.app.core.ui.PlatformBackHandler
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.livetv.sync.SyncParts
import com.nuvio.app.features.livetv.ui.LiveTvSettingsBody
import com.nuvio.app.features.livetv.ui.syncPartLabel
import com.nuvio.app.features.sharing.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

private typealias Txt = @Composable () -> String

/** Sections of Profiles & Sync; "sync" is also what Live TV's Sync & backups row opens. */
internal const val SHARING_PROFILES = "profiles"
internal const val SHARING_SYNC = "sync"
internal const val SHARING_BACKUPS = "backups"
internal const val SHARING_CHOICES = "choices"

/**
 * Profiles & Sync: profiles, sync to your other devices and backups on one page. Sections open
 * in place; one setting's choices open in a dialog. Only the copy steps are pages of their own.
 */
internal class SharingUiState(val scope:CoroutineScope) {
 var field by mutableStateOf<SharingField?>(null)
 var copy by mutableStateOf(false);var source by mutableIntStateOf(SharingController.activeProfile)
 var targets by mutableStateOf(setOf<Int>());var selected by mutableStateOf(setOf<String>())
 var preview by mutableStateOf<SharingCopyPreview?>(null);var picker by mutableStateOf<String?>(null)
 var open by mutableStateOf(setOf<String>());var openCategories by mutableStateOf(setOf<SharingCategory>())
 var copyCategories by mutableStateOf(setOf<SharingCategory>())
 var profiles by mutableStateOf(listOf<SharingProfile>());var rules by mutableStateOf(SharingPolicy.current)
 var busy by mutableStateOf(false);var message by mutableStateOf<String?>(null)
 val route get()="$copy:$picker:${preview!=null}"
 @Composable fun title():String=when {
  picker=="source"->stringResource(Res.string.sharing_copy_from)
  picker=="targets"->stringResource(Res.string.sharing_copy_to)
  preview!=null->stringResource(Res.string.sharing_review_title)
  copy->stringResource(Res.string.sharing_copy_title)
  else->stringResource(Res.string.settings_sharing_title)
 }
 val canBack get()=picker!=null || preview!=null || copy
 fun back() { when {picker!=null->picker=null;preview!=null->preview=null;copy->copy=false} }
 fun toggle(key:String) { open=if(key in open) open-key else open+key }
 fun startCopy() { source=1;targets=emptySet();selected=emptySet();copyCategories=emptySet();preview=null;copy=true }
 fun run(mutates:Boolean=true,action:suspend ()->Unit) {scope.launch {SharingController.run(mutates,action)}}
}
@Composable
internal fun rememberSharingUiState(active:Boolean):SharingUiState {
 val scope=rememberCoroutineScope();val state=remember {SharingUiState(scope)}
 val rules by SharingController.rules.collectAsState();val busy by SharingController.busy.collectAsState();val message by SharingController.message.collectAsState()
 SideEffect {state.rules=rules;state.busy=busy;state.message=message}
 LaunchedEffect(active) {if(active) state.profiles=SharingController.profiles()}
 val openSection by SharingLaunch.openSection.collectAsState()
 LaunchedEffect(active,openSection) {
  val key=openSection ?: return@LaunchedEffect
  if(active) {SharingLaunch.openSection.value=null;state.copy=false;state.preview=null;state.picker=null;state.open=state.open+key}
 }
 PlatformBackHandler(enabled=active && (state.canBack || busy)) {if(!busy) state.back()}
 if(active) state.field?.let {f-> SettingChoicesDialog(state,f) }
 return state
}

@Composable private fun label(f:SharingField)=stringResource(SharingStrings.label(f))
@Composable private fun section(f:SharingField)=stringResource(SharingStrings.section(f.section))
@Composable private fun count(n:Int)=pluralStringResource(Res.plurals.sharing_settings_count,n,n)
@Composable private fun scopeValue(f:SharingField,rules:SharingRules,active:Int)=stringResource(if(!f.profiled || rules.scope(f,active)==SharingScope.ALL_PROFILES) Res.string.sharing_all_profiles else Res.string.sharing_this_profile)
@Composable private fun syncValue(f:SharingField,rules:SharingRules,active:Int)=stringResource(if(rules.canSync(f,active)) Res.string.sharing_syncs else Res.string.sharing_no_sync)

/** A card heading that opens or closes its section in place. */
@Composable
private fun ExpandHeader(title:String,summary:String?,open:Boolean,isTablet:Boolean,icon:androidx.compose.ui.graphics.vector.ImageVector?=null,onClick:()->Unit) {
 SettingsNavigationRow(title,summary,icon=icon,isTablet=isTablet,
  trailingContent={Icon(if(open) Icons.Default.ExpandMore else Icons.AutoMirrored.Filled.KeyboardArrowRight,contentDescription=null,tint=MaterialTheme.nuvio.colors.textMuted)},
  onClick=onClick)
}

internal fun LazyListScope.sharingSettingsContent(s:SharingUiState,isTablet:Boolean,onSwitchProfile:(()->Unit)?=null) {
 fun row(key:String,title:Txt,description:Txt?,enabled:Boolean=true,onClick:()->Unit) {
  item(key) {SettingsGroup(isTablet) {SettingsNavigationRow(title(),description?.invoke(),isTablet=isTablet,enabled=enabled,onClick=onClick)}}
 }
 val active=SharingController.activeProfile
 s.message?.let {m-> row("sharing-message",{stringResource(SharingMessages.of(m))},{stringResource(Res.string.sharing_dismiss)}) {SharingController.message.value=null} }
 when {
  s.picker!=null -> {
   when(s.picker) {
    "source"->s.profiles.forEach {p->row("source-${p.id}",{p.name},null) {s.source=p.id;s.targets=s.targets-p.id;s.picker=null}}
    "targets"->{
     s.profiles.filter {it.id!=s.source}.forEach {p->item("target-${p.id}") {SettingsGroup(isTablet) {SettingsSwitchRow(p.name,checked=p.id in s.targets,isTablet=isTablet) {on->s.targets=if(on) s.targets+p.id else s.targets-p.id}}}}
     row("targets-done",{stringResource(Res.string.sharing_done)},null) {s.picker=null}
    }
   }
  }
  s.preview!=null -> {
   val p=s.preview!!
   row("summary",{stringResource(Res.string.sharing_copy_direction,p.source.name,p.targets.joinToString {it.name})},{count(p.fields.size)+". "+stringResource(Res.string.sharing_copy_review_note)}) {}
   item("review-list") {SettingsGroup(isTablet) {
    p.fields.forEachIndexed {i,f-> if(i>0) SettingsGroupDivider(isTablet); SettingsNavigationRow(label(f),stringResource(SharingStrings.category(f.category)),isTablet=isTablet,onClick={}) }
   }}
   row("apply",{stringResource(Res.string.sharing_apply_copy)},null,!s.busy) {s.run {SharingController.apply(p);s.preview=null;s.copy=false;s.selected=emptySet()}}
  }
  s.copy -> {
   row("source",{stringResource(Res.string.sharing_copy_from)},{s.profiles.firstOrNull {it.id==s.source}?.name ?: stringResource(Res.string.sharing_main_profile)},!s.busy) {s.picker="source"}
   row("targets",{stringResource(Res.string.sharing_copy_to)},{s.profiles.filter {it.id in s.targets}.joinToString {it.name}.ifEmpty {stringResource(Res.string.sharing_choose_profiles)}},!s.busy) {s.picker="targets"}
   item("copy-label") {NuvioSectionLabel(text=stringResource(Res.string.sharing_copy_choose_label),modifier=Modifier.padding(top=12.dp,bottom=4.dp))}
   SharingCategory.entries.filter {c->SharingCatalog.fields.any {it.category==c && it.canCopy}}.forEach {c->
    item("copy-cat-${c.name}") {SettingsGroup(isTablet) {
     val isOpen=c in s.copyCategories
     ExpandHeader(stringResource(SharingStrings.category(c)),stringResource(Res.string.sharing_selected_count,SharingCatalog.fields.count {it.category==c && it.id in s.selected}),isOpen,isTablet) {
      s.copyCategories=if(isOpen) s.copyCategories-c else s.copyCategories+c
     }
     if(isOpen) SharingCatalog.fields.filter {it.category==c && it.canCopy}.forEach {f->
      SettingsGroupDivider(isTablet)
      SettingsSwitchRow(label(f),section(f),f.id in s.selected,enabled=!s.busy,isTablet=isTablet) {on->s.selected=if(on) s.selected+f.id else s.selected-f.id}
     }
    }}
   }
   row("review",{stringResource(Res.string.sharing_review_title)},{count(s.selected.size)},!s.busy && s.selected.isNotEmpty() && s.targets.isNotEmpty()) {
    s.run(mutates=false) {s.preview=SharingController.copier.preview(s.source,s.targets,s.selected.mapNotNull(SharingCatalog.byId::get),SharingPolicy.current)}
   }
  }
  else -> {
   item("intro") {
    Text(stringResource(Res.string.sharing_page_subtitle),style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
    // A settings search result opens the section it's in.
    val landing=currentSearchLandingTitle
    val inSync=listOf(stringResource(Res.string.livetv_drive_sign_in),stringResource(Res.string.livetv_drive_account),stringResource(Res.string.livetv_drive_auto_sync),
     stringResource(Res.string.livetv_backup_now),stringResource(Res.string.livetv_restore),stringResource(Res.string.livetv_drive_sign_out),
     stringResource(Res.string.livetv_ui_sync_turn_on),stringResource(Res.string.livetv_ui_sync_now))
    val inBackups=listOf(stringResource(Res.string.livetv_import_file),stringResource(Res.string.livetv_export_file))
    val copyTitle=stringResource(Res.string.sharing_copy_title)
    LaunchedEffect(landing) {
     when(landing) {
      null->Unit
      in inSync->s.open=s.open+SHARING_SYNC
      in inBackups->s.open=s.open+SHARING_BACKUPS
      copyTitle->s.open=s.open+SHARING_PROFILES
     }
    }
   }
   // ------------------------------------------------ Profiles
   item("profiles") {SettingsGroup(isTablet) {
    val isOpen=SHARING_PROFILES in s.open
    ExpandHeader(stringResource(Res.string.sharing_section_profiles),stringResource(Res.string.sharing_section_profiles_summary),isOpen,isTablet,Icons.Default.People) {s.toggle(SHARING_PROFILES)}
    if(isOpen) {
     if(onSwitchProfile!=null) {
      SettingsGroupDivider(isTablet)
      SettingsNavigationRow(stringResource(Res.string.compose_settings_root_switch_profile_title),stringResource(Res.string.compose_settings_root_switch_profile_description),isTablet=isTablet,onClick=onSwitchProfile)
     }
     SettingsGroupDivider(isTablet)
     SettingsNavigationRow(stringResource(Res.string.sharing_copy_title),stringResource(if(active==1) Res.string.sharing_copy_row_summary else Res.string.sharing_copy_main_only),isTablet=isTablet,enabled=active==1 && !s.busy,onClick={s.startCopy()})
    }
   }}
   // ------------------------------------------------ Sync to your other devices
   item("sync") {SettingsGroup(isTablet) {
    val isOpen=SHARING_SYNC in s.open
    ExpandHeader(stringResource(Res.string.sharing_group_sync),stringResource(Res.string.sharing_section_sync_summary),isOpen,isTablet,Icons.Default.Sync) {s.toggle(SHARING_SYNC)}
   }}
   if(SHARING_SYNC in s.open) item("sync-body") {LiveTvSettingsBody(isTablet,onlySync=true)}
   // ------------------------------------------------ Backups
   item("backups") {SettingsGroup(isTablet) {
    val isOpen=SHARING_BACKUPS in s.open
    ExpandHeader(stringResource(Res.string.sharing_section_backups),stringResource(Res.string.sharing_section_backups_summary),isOpen,isTablet,Icons.Default.Backup) {s.toggle(SHARING_BACKUPS)}
   }}
   if(SHARING_BACKUPS in s.open) item("backups-body") {LiveTvSettingsBody(isTablet,onlyBackups=true)}
   // ------------------------------------------------ Choices for each setting
   if(!SharingPlatform.available) {row("unsupported",{stringResource(Res.string.sharing_section_choices)},{stringResource(Res.string.sharing_unsupported)}) {};return}
   item("choices") {SettingsGroup(isTablet) {
    val isOpen=SHARING_CHOICES in s.open
    ExpandHeader(stringResource(Res.string.sharing_section_choices),stringResource(Res.string.sharing_section_choices_summary),isOpen,isTablet,Icons.Default.Tune) {s.toggle(SHARING_CHOICES)}
   }}
   if(SHARING_CHOICES in s.open) SharingCategory.entries.filter {c->SharingCatalog.fields.any {it.category==c}}.forEach {c->
    item("cat-${c.name}") {SettingsGroup(isTablet,modifier=Modifier.padding(start=12.dp)) {
     val isOpen=c in s.openCategories
     val fields=SharingCatalog.fields.filter {it.category==c}
     ExpandHeader(stringResource(SharingStrings.category(c)),count(fields.size),isOpen,isTablet) {s.openCategories=if(isOpen) s.openCategories-c else s.openCategories+c}
     if(isOpen) {
      val currentRules by SharingController.rules.collectAsState()
      val partsRevision by SyncParts.revision.collectAsState()
      fields.forEachIndexed {i,f->
       if(i==0 || fields[i-1].section!=f.section) NuvioSectionLabel(text=section(f),modifier=Modifier.padding(start=16.dp,top=12.dp,bottom=4.dp))
       else SettingsGroupDivider(isTablet)
       val value=if(f.ownerManaged) stringResource(Res.string.sharing_managed_separately) else if(f.deviceOnly!=null) stringResource(Res.string.sharing_device_only)
        else remember(partsRevision,currentRules) {currentRules}.let {r->stringResource(Res.string.sharing_value_pair,scopeValue(f,r,active),syncValue(f,r,active))}
       SettingsNavigationRow(label(f),value,isTablet=isTablet,onClick={s.field=f})
      }
     }
    }}
   }
  }
 }
}

/** One setting's choices: which profiles use it and whether it goes to your other devices. */
@Composable
private fun SettingChoicesDialog(s:SharingUiState,f:SharingField) {
 val active=SharingController.activeProfile
 val rules by SharingController.rules.collectAsState()
 val busy by SharingController.busy.collectAsState()
 val partsRevision by SyncParts.revision.collectAsState()
 DialogSurface(onDismissRequest={s.field=null},title=label(f),message=stringResource(SharingStrings.category(f.category))+" › "+section(f)) {
  SettingsGroup(isTablet=false) {
   if(f.ownerManaged) SettingsNavigationRow(stringResource(Res.string.sharing_managed_separately),f.deviceOnly?.let {d->SharingStrings.device(d)}?.let {stringResource(it)},isTablet=false,enabled=false,onClick={})
   else {
    if(!f.profiled) SettingsNavigationRow(stringResource(Res.string.sharing_use_for),stringResource(Res.string.sharing_use_for_device_wide),isTablet=false,enabled=false,onClick={})
    else SharingScope.entries.forEachIndexed {i,value->
     if(i>0) SettingsGroupDivider(false)
     val chosen=rules.scope(f,active)==value
     val allowed=value==SharingScope.THIS_PROFILE || active==1 || f.id in rules.allProfiles
     SettingsNavigationRow(stringResource(if(value==SharingScope.THIS_PROFILE) Res.string.sharing_this_profile else Res.string.sharing_all_profiles),
      stringResource(if(value==SharingScope.ALL_PROFILES) Res.string.sharing_scope_all_note else Res.string.sharing_scope_this_note),
      isTablet=false,enabled=!busy && allowed,
      trailingContent={if(chosen) Icon(Icons.Default.Check,contentDescription=null,tint=MaterialTheme.nuvio.colors.accent)},
      onClick={ if(!chosen) s.run {SharingController.setScope(f,value)} })
    }
    SettingsGroupDivider(false)
    if(f.deviceOnly!=null) SettingsNavigationRow(stringResource(Res.string.sharing_kept_on_device),SharingStrings.device(f.deviceOnly!!)?.let {stringResource(it)},isTablet=false,enabled=false,onClick={})
    else {
     val follows=remember(partsRevision,rules) {SharingMessages.partOf(f)?.takeIf {rules.syncChoice(f,active)==null}}
     val note=when {
      follows!=null->stringResource(Res.string.sharing_sync_follows_part,syncPartLabel(follows))
      f.performance->stringResource(Res.string.sharing_sync_performance_note)
      else->stringResource(Res.string.sharing_sync_note)
     }
     SettingsSwitchRow(stringResource(Res.string.sharing_sync_devices),note,remember(partsRevision,rules) {rules.canSync(f,active)},enabled=!busy,isTablet=false) {on->s.run {SharingController.setSync(f,on)}}
    }
   }
  }
  DialogButtons {DialogButton(text=stringResource(Res.string.sharing_done),onClick={s.field=null},style=DialogButtonStyle.Primary)}
 }
}
