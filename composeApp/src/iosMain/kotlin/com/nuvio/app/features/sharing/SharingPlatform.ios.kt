package com.nuvio.app.features.sharing
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
internal actual object SharingPlatform {
 actual val available=false
 actual val changes: StateFlow<Long> = MutableStateFlow(0L)
 actual fun read(profile:Int,fields:List<SharingField>):Map<String,JsonElement> = error("Sharing controls are not available on this platform yet.")
 actual fun write(profile:Int,fields:List<SharingField>,values:Map<String,JsonElement>,guard:()->Unit,shared:Boolean) { error("Sharing controls are not available on this platform yet.") }
 actual fun export(backup:Boolean)=JsonObject(emptyMap())
 actual fun restore(data:JsonObject,backup:Boolean) {}
}
