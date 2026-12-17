package com.nuvio.app.features.livetv.data

import android.content.Context
import android.os.Build
import com.nuvio.app.features.livetv.model.PlaylistSource
import com.nuvio.vpn.android.VpnHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal actual object LiveTvFiles {
    private var appContext: Context? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            // A provider that trickles data forever would otherwise hold up every other update.
            .callTimeout(10, TimeUnit.MINUTES)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .dns(ForkDns.provider)
            .build()
    }

    private val playlistHttp by lazy { VpnHttpClient.wrapForRefresh(http) }

    /** Guide files: a busy provider can take minutes to start sending one (playlists keep 90 s). */
    private val guideHttp by lazy { VpnHttpClient.wrapForRefresh(http.newBuilder().readTimeout(4, TimeUnit.MINUTES).build()) }

    private fun dir(dir: String): File {
        val base = appContext?.filesDir ?: File(System.getProperty("java.io.tmpdir") ?: ".")
        return File(File(base, "livetv"), dir).also { it.mkdirs() }
    }

    private fun file(dir: String, name: String) = File(dir(dir), name)

    actual fun exists(dir: String, name: String): Boolean = file(dir, name).isFile

    actual fun lastModified(dir: String, name: String): Long = file(dir, name).takeIf { it.isFile }?.lastModified() ?: 0L

    actual fun size(dir: String, name: String): Long = file(dir, name).takeIf { it.isFile }?.length() ?: 0L

    private val contentStamps = DecodedContentStamp { it.parentFile?.name == LiveTvDirs.EPG }

    actual fun contentStamp(dir: String, name: String): String = contentStamps.stamp(file(dir, name))

    actual fun delete(dir: String, name: String) {
        contentStamps.forget(file(dir, name))
        file(dir, name).delete()
    }

    actual fun list(dir: String): List<String> = dir(dir).listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty()

    actual fun replace(dir: String, from: String, to: String): Boolean {
        val src = file(dir, from)
        if (!src.isFile) return false
        val dst = file(dir, to)
        contentStamps.forget(dst)
        dst.delete()
        if (src.renameTo(dst)) return true
        return runCatching { src.copyTo(dst, overwrite = true); src.delete(); true }.getOrDefault(false)
    }

    /**
     * A guide file picked on the phone (plain XML or .gz), kept zipped in [dir]/[name] when it
     * looks like a TV guide (XMLTV). False when it couldn't be read, or isn't one.
     */
    fun storeGuideFile(input: InputStream, dir: String, name: String, maxBytes: Long): Boolean {
        val part = file(dir, "$name.part")
        try {
            val buffered = BufferedInputStream(input, 64 * 1024)
            buffered.mark(4)
            val zipped = buffered.read() == 0x1f && buffered.read() == 0x8b
            buffered.reset()
            var read = 0L
            val fileOut = part.outputStream()
            (if (zipped) fileOut else GZIPOutputStream(fileOut, 64 * 1024)).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = buffered.read(buf)
                    if (n < 0) break
                    read += n
                    if (read > maxBytes) throw IllegalStateException("too big")
                    out.write(buf, 0, n)
                }
            }
            val head = GZIPInputStream(part.inputStream()).use { z ->
                val b = ByteArray(8 * 1024); var n = 0
                while (n < b.size) { val r = z.read(b, n, b.size - n); if (r < 0) break; n += r }
                String(b, 0, n, Charsets.UTF_8)
            }
            if (!head.contains("<tv", ignoreCase = true)) { part.delete(); return false }
            val target = file(dir, name)
            target.delete()
            if (!part.renameTo(target)) { part.copyTo(target, overwrite = true); part.delete() }
            return true
        } catch (e: Exception) {
            part.delete()
            return false
        }
    }

    actual suspend fun download(
        url: String,
        dir: String,
        name: String,
        userAgent: String,
        checkPlaylist: Boolean,
        onProgress: ((bytes: Long) -> Unit)?,
    ): Boolean = withContext(Dispatchers.IO) {
        val target = file(dir, name)
        val tmp = File(target.parentFile, "$name.tmp")
        contentStamps.forget(tmp)
        try {
            initializeRefreshVpnProfile()
            val request = Request.Builder()
                .url(PlaylistSource.tidyLink(url))
                .header("User-Agent", userAgent.ifBlank { XtreamClient.DEFAULT_UA })
                .header("Accept", "*/*")
                .header("Accept-Encoding", "gzip")
                .get()
                .build()
            (if (dir == LiveTvDirs.EPG) guideHttp else playlistHttp).newCall(request).execute().use { response ->
                if (checkPlaylist && (response.code == 403 || response.code == 406)) {
                    throw NotAPlaylistException("an error (${XtreamClient.httpError(response.code)})")
                }
                if (!response.isSuccessful) throw HttpStatusException(response.code, XtreamClient.httpError(response.code))
                val body = response.body ?: error("Empty response")
                val raw: InputStream = body.byteStream()
                // Whatever came down (gzip from the server, a .gz file, or plain text) is stored
                // compressed, so reading it back is always the same.
                val input = BufferedInputStream(raw, 64 * 1024)
                // Peeking needs a stream that can go back (a zipped one is wrapped for it).
                val plain = unzipIfNeeded(input).let { if (checkPlaylist && !it.markSupported()) BufferedInputStream(it, 64 * 1024) else it }
                if (checkPlaylist) notAPlaylist(plain)?.let { throw NotAPlaylistException(it) }
                var total = 0L
                GZIPOutputStream(tmp.outputStream().buffered(64 * 1024), 64 * 1024).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = plain.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        out.write(buf, 0, n)
                        total += n
                        onProgress?.invoke(total)
                    }
                }
                if (total == 0L) error("Empty response")
            }
            val changed = !target.isFile || !sameDecoded(target, tmp)
            val stamp = contentStamps.stamp(tmp)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            // Touch it so "last updated" is now even when the content didn't change.
            target.setLastModified(System.currentTimeMillis())
            contentStamps.remember(target, stamp)
            changed
        } catch (e: Exception) {
            tmp.delete()
            if (e is kotlinx.coroutines.CancellationException || e is NotAPlaylistException || e is HttpStatusException) throw e
            throw IllegalStateException(describe(e), e)
        }
    }

    /**
     * Looks at the start of a (plain, unzipped) download, leaving it unread, and says what it is
     * when it's clearly not an M3U: a video or other binary file, or a web page. Anything else,
     * including lists without the usual header, is let through as before.
     */
    private fun notAPlaylist(plain: InputStream): String? {
        val input = if (plain.markSupported()) plain else return null
        val peekSize = 16 * 1024
        input.mark(peekSize + 1)
        val raw = ByteArray(peekSize)
        var n = 0
        while (n < peekSize) {
            val r = input.read(raw, n, peekSize - n)
            if (r < 0) break
            n += r
        }
        input.reset()
        if (n == 0) return null // empty: reported as an empty response as before
        val text = String(raw, 0, n, Charsets.UTF_8)
        if (text.contains("#EXTM3U", ignoreCase = true) || text.contains("#EXTINF", ignoreCase = true)) return null
        val binary = (0 until minOf(n, 1024)).any { val c = raw[it].toInt() and 0xff; c == 0 || c < 0x09 }
        if (binary) return "a video or other file"
        if (text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("<")) return "a web page"
        return null
    }

    private fun describe(e: Exception): String = when (e) {
        // Names the address that wasn't found (as the TV app does): it can differ from the one typed
        // in, when the provider sends the app on to another server.
        is UnknownHostException -> "Couldn't find the provider's server${missingHost(e)}. Check the address, your internet, or try again later."
        is SocketTimeoutException -> "The provider took too long to answer (timeout). It may be busy; try again later."
        is java.net.ConnectException -> "Couldn't connect to the provider's server."
        is javax.net.ssl.SSLException -> "Secure connection to the provider failed."
        is IllegalArgumentException -> "That isn't a valid web address."
        else -> e.message ?: e.javaClass.simpleName
    }

    /** " (cdn.example.com)" from Android's "Unable to resolve host "cdn.example.com": …", or "" when it names none. */
    private fun missingHost(e: Exception): String {
        val message = e.message.orEmpty()
        val host = if ('"' in message) message.substringAfter('"').substringBefore('"') else message.trim()
        return if (host.isNotEmpty() && host.length <= 100 && host.none { it.isWhitespace() }) " ($host)" else ""
    }

    /** A gzip stream is read through; anything else is handed back as is. */
    private fun unzipIfNeeded(input: BufferedInputStream): InputStream {
        input.mark(2)
        val b1 = input.read()
        val b2 = input.read()
        input.reset()
        return if (b1 == 0x1f && b2 == 0x8b) GZIPInputStream(input, 64 * 1024) else input
    }

    private fun sameDecoded(a: File, b: File): Boolean = runCatching {
        contentStamps.stamp(a) == contentStamps.stamp(b)
    }.getOrDefault(false)

    private fun open(f: File): InputStream {
        val input = BufferedInputStream(f.inputStream(), 64 * 1024)
        return unzipIfNeeded(input)
    }

    actual fun writeText(dir: String, name: String, text: String): Boolean {
        val target = file(dir, name)
        val tmp = File(target.parentFile, "$name.tmp")
        contentStamps.forget(tmp)
        GZIPOutputStream(tmp.outputStream().buffered(64 * 1024), 64 * 1024).use { it.write(text.toByteArray()) }
        val changed = !target.isFile || !sameDecoded(target, tmp)
        val stamp = contentStamps.stamp(tmp)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        target.setLastModified(System.currentTimeMillis())
        contentStamps.remember(target, stamp)
        return changed
    }

    actual suspend fun writeTextStream(dir: String, name: String,
        publish: (() -> Unit) -> Unit, producer: suspend ((String) -> Unit) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val target = file(dir, name)
        val tmp = File(target.parentFile, "$name.stalker.tmp")
        contentStamps.forget(tmp)
        try {
            GZIPOutputStream(tmp.outputStream().buffered(64 * 1024), 64 * 1024).bufferedWriter(Charsets.UTF_8).use { writer ->
                producer { writer.write(it) }
            }
            val changed = !target.isFile || !sameDecoded(target, tmp)
            val stamp = contentStamps.stamp(tmp)
            publish {
                // POSIX rename is an atomic replacement on Android; failures leave the previous snapshot intact.
                android.system.Os.rename(tmp.absolutePath, target.absolutePath)
                target.setLastModified(System.currentTimeMillis())
                contentStamps.remember(target, stamp)
            }
            changed
        } finally { tmp.delete() }
    }

    actual fun <T> readChunks(dir: String, name: String, block: (Sequence<String>) -> T): T? {
        val f = file(dir, name)
        if (!f.isFile) return null
        return InputStreamReader(open(f), Charsets.UTF_8).use { reader ->
            val buf = CharArray(256 * 1024)
            val seq = generateSequence {
                val n = reader.read(buf)
                if (n < 0) null else String(buf, 0, n)
            }
            block(seq)
        }
    }

    actual fun readSmall(dir: String, name: String): String? {
        val target = file(dir, name).takeIf { it.isFile } ?: return null
        // Keep protected-cache reads strict; each sync owner handles an unreadable comparison
        // copy as absent without weakening encryption or private preference exports.
        if (name == "cloud_base.json" || name == "drive_base.json") {
            return com.nuvio.vpn.android.VpnBackup.openCache(target.readText())
        }
        return runCatching { target.readText() }.getOrNull()
    }

    actual fun writeSmall(dir: String, name: String, text: String) {
        if (name == "cloud_base.json" || name == "drive_base.json") {
            val stored = com.nuvio.vpn.android.VpnBackup.sealCache(text)
            file(dir, name).writeText(stored)
        } else {
            runCatching { file(dir, name).writeText(text) }
        }
    }

    actual fun readSmallAtomic(dir: String, name: String, maxBytes: Int): String? =
        appContext?.let { LiveTvAtomicSmallFile(it.filesDir).read(dir, name, maxBytes) }

    actual fun writeSmallAtomic(dir: String, name: String, text: String, canCommit: () -> Boolean): Boolean =
        appContext?.let { LiveTvAtomicSmallFile(it.filesDir).write(dir, name, text, canCommit) } ?: false

    actual val deviceName: String
        get() = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android phone"
}
