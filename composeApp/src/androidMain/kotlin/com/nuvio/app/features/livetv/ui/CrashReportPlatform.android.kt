package com.nuvio.app.features.livetv.ui

import com.nuvio.app.core.diagnostics.LocalCrashReports
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal actual object CrashReportPlatform {
    actual val supported: Boolean = true
    actual suspend fun load(): String? = withContext(Dispatchers.IO) {
        LocalCrashReports.load()
    }
}
