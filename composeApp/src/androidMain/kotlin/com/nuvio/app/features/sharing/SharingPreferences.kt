package com.nuvio.app.features.sharing

import android.content.SharedPreferences
import kotlinx.serialization.json.*

/** JSON-backed preference pages can share individual options without moving their siblings. */
internal class SharingPreferences(private val owner:String,private val raw:SharedPreferences):SharedPreferences by raw {
 private fun routed(key:String?):String? {
  if(key==null) return null
  val profile=key.substringAfterLast('_').toIntOrNull() ?: return key
  val name=key.substringBeforeLast('_')
  val field=SharingPolicy.field(owner,name) ?: return key
  if(!field.canCopy || !SharingPolicy.current.isExplicit(field,profile)) return key
  return if(SharingPolicy.current.scope(field,profile)==SharingScope.ALL_PROFILES) "${name}_all" else key
 }
 override fun getBoolean(key:String?,defValue:Boolean)=raw.getBoolean(routed(key),defValue)
 override fun getInt(key:String?,defValue:Int)=raw.getInt(routed(key),defValue)
 override fun getLong(key:String?,defValue:Long)=raw.getLong(routed(key),defValue)
 override fun getFloat(key:String?,defValue:Float)=raw.getFloat(routed(key),defValue)
 override fun getStringSet(key:String?,defValues:MutableSet<String>?):MutableSet<String>?=raw.getStringSet(routed(key),defValues)
 override fun contains(key:String?)=if(key!=null && selection(key)!=null) raw.contains(key) || raw.contains(key.substringBeforeLast('_')+"_all") else raw.contains(routed(key))
 override fun getAll():MutableMap<String,*> = raw.all.toMutableMap().apply {
  for(field in SharingCatalog.byOwner[owner].orEmpty().filter {it.profiled && !it.ownerManaged}) for(profile in 1..6) {
   val logical="${field.key}_$profile"
   if(SharingPolicy.current.isExplicit(field,profile) && SharingPolicy.current.scope(field,profile)==SharingScope.ALL_PROFILES) {
    if(field.path.isNotEmpty()) getString(logical,null)?.let {put(logical,it)} ?: remove(logical)
    else if(raw.contains(routed(logical))) put(logical,raw.all[routed(logical)]) else remove(logical)
   }
  }
 }
 private fun selection(key:String):Pair<Int,List<SharingField>>? {
  val id=key.substringAfterLast('_').toIntOrNull() ?: return null
  val base=key.substringBeforeLast('_')
  val fields=SharingCatalog.byOwner[owner].orEmpty().filter {it.key==base && it.path.isNotEmpty() && SharingPolicy.current.isExplicit(it,id) && SharingPolicy.current.scope(it,id)==SharingScope.ALL_PROFILES}
  return if(fields.isEmpty()) null else id to fields
 }
 override fun getString(key:String?,defValue:String?):String? {
  if(key==null) return raw.getString(key,defValue)
  val actual=routed(key)
  if(actual!=key) return raw.getString(actual,defValue)
  val (_,fields)=selection(key) ?: return raw.getString(key,defValue)
  val shared=raw.getString(fields.first().key+"_all",null)?.let(SharingValue::encode)
  val own=raw.getString(key,null)?.let(SharingValue::encode)
  val values=fields.mapNotNull {f->SharingSnapshot.read(shared,f)?.let {f.id to it}}.toMap()
  return SharingSnapshot.patch(own,fields,values)?.jsonObject?.get("v")?.jsonPrimitive?.content ?: defValue
 }
 private val listenerAdapters=java.util.concurrent.ConcurrentHashMap<SharedPreferences.OnSharedPreferenceChangeListener,SharedPreferences.OnSharedPreferenceChangeListener>()
 override fun registerOnSharedPreferenceChangeListener(listener:SharedPreferences.OnSharedPreferenceChangeListener) {
  val adapter=SharedPreferences.OnSharedPreferenceChangeListener {_,key ->
   if(key?.endsWith("_all")==true) {
    val name=key.removeSuffix("_all")
    for(profile in 1..6) if(SharingCatalog.byOwner[owner].orEmpty().any {it.key==name && SharingPolicy.current.isExplicit(it,profile) && SharingPolicy.current.scope(it,profile)==SharingScope.ALL_PROFILES}) listener.onSharedPreferenceChanged(this,"${name}_$profile")
   } else listener.onSharedPreferenceChanged(this,key)
  }
  listenerAdapters.putIfAbsent(listener,adapter)?.let {return}
  raw.registerOnSharedPreferenceChangeListener(adapter)
 }
 override fun unregisterOnSharedPreferenceChangeListener(listener:SharedPreferences.OnSharedPreferenceChangeListener) {listenerAdapters.remove(listener)?.let(raw::unregisterOnSharedPreferenceChangeListener)}
 override fun edit():SharedPreferences.Editor=Editor(raw.edit())
 private inner class Editor(private val local:SharedPreferences.Editor):SharedPreferences.Editor {
  private val shared=linkedMapOf<String,String?>()
  override fun putString(key:String?,value:String?):SharedPreferences.Editor=apply {
   val chosen=key?.let(::selection)
   if(chosen==null) local.putString(routed(key),value)
   else {
    val fields=chosen.second;val sharedKey=fields.first().key+"_all"
    val common=(if(sharedKey in shared) shared[sharedKey] else raw.getString(sharedKey,null))?.let(SharingValue::encode)
    val own=raw.getString(key,null)?.let(SharingValue::encode)
    val incoming=value?.let(SharingValue::encode)
    val oldVisible=getString(key,null)?.let(SharingValue::encode)
    val changed=fields.filter {SharingSnapshot.read(oldVisible,it)!=SharingSnapshot.read(incoming,it)}
    val values=changed.mapNotNull {f->SharingSnapshot.read(incoming,f)?.let {f.id to it}}.toMap()
    if(changed.isNotEmpty()) shared[sharedKey]=SharingSnapshot.patch(common,changed,values)?.jsonObject?.get("v")?.jsonPrimitive?.content
    val keep=fields.mapNotNull {f->SharingSnapshot.read(own,f)?.let {f.id to it}}.toMap()
    local.putString(key,SharingSnapshot.patch(incoming,fields,keep)?.jsonObject?.get("v")?.jsonPrimitive?.content)
   }
  }
  override fun putStringSet(key:String?,values:MutableSet<String>?):SharedPreferences.Editor=apply {local.putStringSet(routed(key),values)}
  override fun putInt(key:String?,value:Int):SharedPreferences.Editor=apply {local.putInt(routed(key),value)}
  override fun putLong(key:String?,value:Long):SharedPreferences.Editor=apply {local.putLong(routed(key),value)}
  override fun putFloat(key:String?,value:Float):SharedPreferences.Editor=apply {local.putFloat(routed(key),value)}
  override fun putBoolean(key:String?,value:Boolean):SharedPreferences.Editor=apply {local.putBoolean(routed(key),value)}
  override fun remove(key:String?):SharedPreferences.Editor=apply {if(key!=null && selection(key)!=null) putString(key,null) else local.remove(routed(key))}
  override fun clear():SharedPreferences.Editor=apply {local.clear()}
  private fun flush() {for((key,value) in shared) local.putString(key,value)}
  override fun commit():Boolean {flush();return local.commit()}
  override fun apply() {flush();local.apply()}
 }
}
