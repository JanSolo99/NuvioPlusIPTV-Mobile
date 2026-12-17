package com.nuvio.app.features.livetv.ui

/** Local diagnostics only: reports and system exit records are never included in setup sync. */
internal expect object CrashReportPlatform {
    val supported: Boolean
    suspend fun load(): String?
}
