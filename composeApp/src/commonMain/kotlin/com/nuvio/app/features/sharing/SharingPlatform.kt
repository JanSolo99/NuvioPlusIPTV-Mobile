package com.nuvio.app.features.sharing

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.*

internal expect object SharingPlatform {
    val available: Boolean
    val changes: StateFlow<Long>
    fun read(profile: Int,fields: List<SharingField>): Map<String,JsonElement>
    fun write(profile: Int,fields: List<SharingField>,values: Map<String,JsonElement>,guard:()->Unit={},shared:Boolean=false)
    fun export(backup:Boolean=false): JsonObject
    fun restore(data: JsonObject,backup:Boolean=false)
}
