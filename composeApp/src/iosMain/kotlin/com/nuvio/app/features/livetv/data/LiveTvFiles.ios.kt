package com.nuvio.app.features.livetv.data

/** Live TV isn't built for iOS yet: nothing is stored, downloads fail politely. */
internal actual object LiveTvFiles {
    actual fun exists(dir: String, name: String): Boolean = false
    actual fun lastModified(dir: String, name: String): Long = 0L
    actual fun size(dir: String, name: String): Long = 0L
    actual fun contentStamp(dir: String, name: String): String = "missing"
    actual fun delete(dir: String, name: String) {}
    actual fun list(dir: String): List<String> = emptyList()
    actual fun replace(dir: String, from: String, to: String): Boolean = false

    actual suspend fun download(
        url: String,
        dir: String,
        name: String,
        userAgent: String,
        checkPlaylist: Boolean,
        onProgress: ((bytes: Long) -> Unit)?,
    ): Boolean = error("Live TV isn't available on this platform yet")

    actual fun writeText(dir: String, name: String, text: String): Boolean = false
    actual suspend fun writeTextStream(dir: String, name: String,
        publish: (() -> Unit) -> Unit, producer: suspend ((String) -> Unit) -> Unit): Boolean =
        error("Live TV isn't available on this platform yet")
    actual fun <T> readChunks(dir: String, name: String, block: (Sequence<String>) -> T): T? = null
    actual fun readSmall(dir: String, name: String): String? = null
    actual fun writeSmall(dir: String, name: String, text: String) {}
    actual fun readSmallAtomic(dir: String, name: String, maxBytes: Int): String? = null
    actual fun writeSmallAtomic(dir: String, name: String, text: String, canCommit: () -> Boolean): Boolean = false
    actual val deviceName: String get() = "iPhone"
}
