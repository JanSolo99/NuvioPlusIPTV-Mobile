package com.nuvio.app.features.livetv.data

/**
 * The files Live TV keeps on the device: downloaded playlists and guides (gzip-compressed on
 * disk, like the TV app's), and small per-device state (the Drive sync base copy). Each file is
 * named by an id; the platform decides where they live.
 */
internal expect object LiveTvFiles {
    /** Whether anything is stored under [name] in [dir]. */
    fun exists(dir: String, name: String): Boolean

    /** When the file was last written (epoch ms), or 0 when it doesn't exist. */
    fun lastModified(dir: String, name: String): Long

    /** The file's size on disk, or 0. */
    fun size(dir: String, name: String): Long

    /** Stable decoded content identity; download/check timestamps do not change it. */
    fun contentStamp(dir: String, name: String): String

    /** Deletes the file (no error when it isn't there). */
    fun delete(dir: String, name: String)

    /** Names of the files in [dir]. */
    fun list(dir: String): List<String>

    /** Puts [from] in [to]'s place in [dir] (the old [to] goes). False when it couldn't. */
    fun replace(dir: String, from: String, to: String): Boolean

    /**
     * Downloads [url] into [dir]/[name] (compressed on disk), returning true when the content
     * differs from what was stored before (or there was nothing before). Throws on failure, with
     * a plain-English message; the previous file is kept then. With [checkPlaylist] (M3U links),
     * a reply that is clearly not a channel list (a video, a web page, a "forbidden" answer)
     * throws [NotAPlaylistException] and isn't saved.
     */
    suspend fun download(
        url: String,
        dir: String,
        name: String,
        userAgent: String,
        checkPlaylist: Boolean = false,
        onProgress: ((bytes: Long) -> Unit)? = null,
    ): Boolean

    /**
     * Writes [text] to [dir]/[name] (compressed), returning true when it differs from what was
     * stored before.
     */
    fun writeText(dir: String, name: String, text: String): Boolean

    /** Stages streamed text, then atomically publishes it after [publish] validates its source. */
    suspend fun writeTextStream(dir: String, name: String,
        publish: (() -> Unit) -> Unit = { it() }, producer: suspend ((String) -> Unit) -> Unit): Boolean

    /**
     * Reads the stored file as text, in pieces of a few hundred KB (large guides are 50–200 MB,
     * so they're never held whole). Null when the file doesn't exist.
     */
    fun <T> readChunks(dir: String, name: String, block: (Sequence<String>) -> T): T?

    /** Small plain-text files (sync state); null when missing. */
    fun readSmall(dir: String, name: String): String?
    fun writeSmall(dir: String, name: String, text: String)

    /** Acknowledged private scheduling state; unsupported platforms return null/false. */
    fun readSmallAtomic(dir: String, name: String, maxBytes: Int = 4 * 1024 * 1024): String?
    /** Flush staged bytes, recheck admission before publication, then verify the committed file. */
    fun writeSmallAtomic(dir: String, name: String, text: String, canCommit: () -> Boolean = { true }): Boolean

    /** A name for this device shown in backups ("Pixel 8"). */
    val deviceName: String
}

internal object LiveTvDirs {
    const val PLAYLISTS = "playlists"
    const val EPG = "epg"
    const val STATE = "state"
    /** The Sports hub's saved feeds, tables and channel matches. */
    const val SPORTS = "sports"
    /** Change logo's lists of library logos (kept a week). */
    const val LOGOS = "logos"
    /** The Calendar's saved shows, movie dates and ids. */
    const val CALENDAR = "calendar"
}

/** An M3U link answered with something other than channels; [what] says what came back. */
internal class NotAPlaylistException(val what: String) : Exception(what)

/** The server answered with an error code (same message as before, the code kept for retries). */
internal class HttpStatusException(val code: Int, message: String) : IllegalStateException(message)
