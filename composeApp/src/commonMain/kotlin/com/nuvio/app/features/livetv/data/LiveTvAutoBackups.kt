package com.nuvio.app.features.livetv.data

import com.nuvio.app.features.livetv.model.LiveTvClock
import com.nuvio.app.features.livetv.model.LiveTvLoadReport

/**
 * Automatic backups of this phone's Live TV setup, made by Setup Sync just before a change that
 * could lose something (taking out groups or favorites, using or combining with the saved setup,
 * restoring the earlier copy, the first sync after an update). Kept in the app's own storage,
 * newest few only; restored from Profiles & Sync › Backups like a backup file.
 */
internal object LiveTvAutoBackups {
    private const val DIR = "autobackups"
    private const val PREFIX = "auto_"
    private const val SUFFIX = ".json"
    private const val KEEP = 3

    class Saved(val name: String, val savedAtMs: Long)

    /** Saves one now; false when it couldn't. Older automatic backups past the newest [KEEP] go. */
    fun save(reason: String, nowMs: Long = LiveTvClock.nowMs()): Boolean {
        val ok = runCatching {
            LiveTvFiles.writeText(DIR, "$PREFIX$nowMs$SUFFIX", exportBackupFileText(nowMs = nowMs))
            list().drop(KEEP).forEach { LiveTvFiles.delete(DIR, it.name) }
            true
        }.getOrDefault(false)
        LiveTvLoadReport.add("Setup Sync: ${if (ok) "saved a backup" else "couldn't save a backup"} before $reason")
        return ok
    }

    /** Newest first. */
    fun list(): List<Saved> = runCatching {
        LiveTvFiles.list(DIR).mapNotNull { name ->
            val ms = name.removePrefix(PREFIX).removeSuffix(SUFFIX).toLongOrNull()
            if (!name.startsWith(PREFIX) || ms == null) null else Saved(name, ms)
        }.sortedByDescending { it.savedAtMs }
    }.getOrDefault(emptyList())

    /** The backup's text (the same as a backup file), or null when it can't be read. */
    fun read(saved: Saved): String? = runCatching {
        LiveTvFiles.readChunks(DIR, saved.name) { chunks -> chunks.joinToString("") }
    }.getOrNull()
}
