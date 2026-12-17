package com.nuvio.app.features.livetv.data

import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/** Bounded memo of decoded guide hashes. Writers invalidate staging files and remember commits. */
internal class DecodedContentStamp(private val persist: (File) -> Boolean = { true }) {
    private data class Entry(val size: Long, val modified: Long, val hash: String)
    private val entries = object : LinkedHashMap<String, Entry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > 32
    }

    @Synchronized fun forget(file: File) {
        entries.remove(file.absolutePath)
        if (persist(file)) runCatching { sidecar(file).delete() }
    }

    private fun sidecar(file: File) = File(file.parentFile, file.name + ".sha256")

    @Synchronized fun remember(file: File, hash: String) {
        val entry = Entry(file.length(), file.lastModified(), hash)
        entries[file.absolutePath] = entry
        // Optional cache only. A failed/truncated write costs a hash next time, never an update.
        if (persist(file) && !file.name.endsWith(".tmp")) runCatching {
            sidecar(file).writeText("${entry.size}:${entry.modified}:$hash")
        }
    }

    @Synchronized fun stamp(file: File): String {
        if (!file.isFile) return "missing"
        entries[file.absolutePath]?.let {
            if (it.size == file.length() && it.modified == file.lastModified()) return it.hash
        }
        // Avoid unzipping large unchanged guides just to validate the cache after every launch.
        val saved = if (persist(file) && !file.name.endsWith(".tmp")) runCatching {
            val metadata = sidecar(file).takeIf { it.length() in 1..256 }?.readText()?.split(':')
            metadata?.takeIf { it.size == 3 && it[0].toLongOrNull() == file.length() &&
                it[1].toLongOrNull() == file.lastModified() && it[2].length == 64 &&
                it[2].all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }?.get(2)
        }.getOrNull() else null
        if (saved != null) {
            entries[file.absolutePath] = Entry(file.length(), file.lastModified(), saved)
            return saved
        }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(64 * 1024).use { input ->
            input.mark(2)
            val gzip = input.read() == 0x1f && input.read() == 0x8b
            input.reset()
            val decoded = if (gzip) GZIPInputStream(input, 64 * 1024) else input
            decoded.use { stream ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        remember(file, hash)
        return hash
    }
}
