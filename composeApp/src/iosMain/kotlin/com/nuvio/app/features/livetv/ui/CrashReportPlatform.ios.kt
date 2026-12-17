package com.nuvio.app.features.livetv.ui

internal actual object CrashReportPlatform {
    actual val supported: Boolean = false
    actual suspend fun load(): String? = null
}
