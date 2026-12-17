package com.nuvio.app.features.sharing
import kotlinx.serialization.json.*
/** The shared Home catalogue transport also respects the same per-setting policy. */
internal object SharingHomeTransfer {
 private fun allowed(key:String,profile:Int):Boolean {
  if(!SharingPolicy.initialized) return true
  val fields=SharingCatalog.byOwner["native:nuvio_home_catalog_settings"].orEmpty().filter { it.path==listOf(key) }
  return fields.all { !SharingPolicy.current.isManaged(it,profile) && SharingPolicy.current.canSync(it,profile) }
 }
 fun mask(view:JsonObject,from:JsonObject,profile:Int):JsonObject {
  val out=view.toMutableMap()
  for((key,wire) in mapOf("showCatalogType" to "show_catalog_type","hideUnreleasedContent" to "hide_unreleased_content")) if(!allowed(key,profile)) { if(wire in from) out[wire]=from.getValue(wire) else out.remove(wire) }
  if(!allowed("items",profile)) { if("items" in from) out["items"]=from.getValue("items") else out.remove("items") }
  return JsonObject(out)
 }
}
