package com.nuvio.app.features.livetv.player

import androidx.media3.datasource.DataSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class LiveBufferOptions(val pause: Boolean, val rewind: Boolean, val replay: Boolean, val minutes: Int) {
    val windowSeconds: Double get() = minutes.coerceIn(1, 30) * 60.0
    fun startsAtTune(continuous: Boolean, catchup: Boolean): Boolean =
        if (continuous) pause && rewind else catchup && replay
}

/** App-owned, disposable cache only. A partial segment is charged before every disk write. */
internal class LiveBufferDisk(
    private val base: File,
    private val freeBytes: () -> Long = { base.usableSpace },
    private val byteLimit: Long = MAX_BYTES,
) {
    val id: String = UUID.randomUUID().toString()
    val dir = File(base, id)
    var limit: Long = 0
        private set
    private var charged = 0L
    private var sinceProbe = 0L
    private var lastFree = 0L
    fun create() {
        if (!base.exists() && !base.mkdirs()) throw IOException("Live buffer storage unavailable")
        synchronized(active) {
            // A process death can leave disposable cache behind. Only clean marked sessions
            // from an earlier owner, and never another still-live player or an unknown file.
            base.listFiles()?.filter { it.isDirectory && it.canonicalFile.parentFile == base.canonicalFile && it.name !in active }
                ?.forEach { old ->
                    if (runCatching { UUID.fromString(old.name) }.isSuccess &&
                        File(old, ".owner").takeIf { it.isFile }?.readText() == old.name) old.deleteRecursively()
                }
            active += id
        }
        val free = freeBytes()
        limit = minOf(byteLimit, (free - FREE_FLOOR) / 2)
        if (limit < MIN_BYTES || !dir.mkdir()) throw IOException("Insufficient live buffer storage")
        File(dir, ".owner").writeText(id)
        refresh()
    }
    fun beforeWrite(bytes: Int) {
        require(bytes >= 0)
        if (sinceProbe >= 64 * 1024) { lastFree = freeBytes(); sinceProbe = 0 }
        // Reserve space for atomic playlists and filesystem metadata as well as media bytes.
        if (charged + bytes > limit - 4 * 1024 * 1024 || lastFree - sinceProbe - bytes < FREE_FLOOR) {
            throw IOException("Live buffer storage limit")
        }
        charged += bytes
        sinceProbe += bytes
    }
    fun refresh() {
        val files = dir.listFiles() ?: throw IOException("Live buffer storage unavailable")
        if (files.size > 2048) throw IOException("Live buffer file limit")
        charged = files.sumOf { it.length() }
        lastFree = freeBytes()
        sinceProbe = 0
        if (lastFree < FREE_FLOOR || charged > limit) throw IOException("Live buffer storage limit")
    }
    fun deleteOwned() {
        // Never follow a supplied path or a sibling's session on cancellation.
        if (dir.canonicalFile.parentFile == base.canonicalFile && dir.canonicalFile.name == id &&
            File(dir, ".owner").takeIf { it.isFile }?.readText() == id) dir.deleteRecursively()
        synchronized(active) { active -= id }
    }
    companion object {
        const val MAX_BYTES = 256L * 1024 * 1024
        const val FREE_FLOOR = 128L * 1024 * 1024
        const val MIN_BYTES = 32L * 1024 * 1024
        private val active = HashSet<String>()
    }
}

/** One sequential provider reader. Decoder requests use local files once [onReady] publishes.
 * A live source stays open-ended; only a finite replay EOF writes ENDLIST. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class LiveBufferCapture(
    private val disk: LiveBufferDisk,
    factory: DataSource.Factory,
    private val url: String,
    private val headers: Map<String, String>,
    val continuous: Boolean,
    private val hls: Boolean,
    private val options: LiveBufferOptions,
    private val leadMs: Long?,
    private val audioLanguage: String?,
    private val sourceValid: () -> Boolean,
    private val onLive: (suspend (LiveBufferTsFeed) -> Unit)? = null,
    private val onReady: suspend (File, generatedTs: Boolean, startPositionMs: Long) -> Unit,
) {
    /** HLS: the quality the player was showing, saved in that quality rather than the top one. */
    @Volatile var watching: LiveBufferHls.Watching? = null
    private val alive = AtomicBoolean(true)
    val valid: Boolean get() = alive.get() && sourceValid()
    private val connections = LiveBufferConnections(factory) { valid }
    @Volatile var trimmedMs: Long = 0
        private set
    @Volatile var playheadMs: Long = 0
    @Volatile var published: Boolean = false
        private set
    private var segmenter: TsSegmenter? = null
    @Volatile var savedMs: Long = 0
        private set
    /**
     * Live HLS: the channel stopped sending (nothing new for a while, or its list kept failing).
     * What was saved stays playable to its end, then the player goes back to live.
     */
    @Volatile var stoppedSending: Boolean = false
        private set
    private val fast = onLive?.takeIf { continuous && !hls }?.let { live -> LiveBufferFastTs(
        disk, connections, url, headers, options, { valid },
        progress = { trimmed, saved -> trimmedMs = trimmed; savedMs = saved },
        onLive = live, onHistory = { file -> published = true; onReady(file, true, 0) }) }
    val fastFeed: LiveBufferTsFeed? get() = fast?.feed
    val historyAvailable: Boolean get() = fast?.historyAvailable ?: published
    fun revoke() { alive.set(false); fast?.feed?.retire() }
    /** Run on an IO thread: close can unblock a provider's open/read. */
    fun closeConnections() = connections.closeAll()

    suspend fun run() {
        val release = LiveBufferProviderGate.acquire(true) { valid }
        try {
            checkValid()
            if (fast != null) fast.run() else {
                disk.create()
                if (hls) runHls() else runTs()
            }
        } finally {
            connections.closeAll()
            segmenter?.discard()
            release()
        }
    }

    fun deleteOwned() = disk.deleteOwned()
    private suspend fun checkValid() {
        currentCoroutineContext().ensureActive()
        if (!valid) throw IOException("Live buffer cancelled")
    }

    private suspend fun runTs() {
        var ready = false
        val writer = TsSegmenter(disk.dir, keepSec = options.windowSeconds, sharedLive = true,
            maxBytes = disk.limit * 3 / 4,
            beforeWrite = { if (!valid) throw IOException("Live buffer cancelled"); disk.beforeWrite(it) },
            onSegment = { disk.refresh(); trimmedMs = (segmenter!!.trimmedSec * 1000).toLong() })
        segmenter = writer
        val bytes = ByteArray(64 * 1024)
        var failures = 0
        var identified = false
        var inspected = 0
        while (true) {
            checkValid()
            try {
                val response = connections.open(url, headers)
                try {
                    response.inputStream.use { input ->
                        while (true) {
                            checkValid()
                            // Replays may arrive much faster than real time. Don't download a
                            // whole programme ahead of its viewer or trim unplayed history.
                            while (!continuous && (writer.totalSec * 1000 - playheadMs) > minOf(60_000.0, options.windowSeconds * 500)) {
                                checkValid(); delay(100)
                            }
                            val count = input.read(bytes)
                            if (count < 0) break
                            if (!identified) {
                                inspected += count
                                identified = (0 until count - 188).any { bytes[it] == 0x47.toByte() && bytes[it + 188] == 0x47.toByte() }
                                if (!identified && inspected >= 64 * 1024) throw IOException("Not an MPEG transport stream")
                            }
                            writer.write(bytes, 0, count)
                            if (!ready && writer.playlist.isFile) {
                                ready = true; published = true
                                onReady(writer.playlist, true, 0)
                            }
                        }
                    }
                } finally { response.disconnect() }
                if (!continuous) {
                    writer.finish(ended = true)
                    if (!ready && writer.playlist.isFile) { published = true; onReady(writer.playlist, true, 0) }
                    if (!writer.playlist.isFile) throw IOException("Replay has no usable transport segments")
                    return
                }
                throw IOException("Live transport ended")
            } catch (failure: IOException) {
                checkValid()
                if (!continuous || ++failures > 2 || !identified || failure.message?.contains("limit") == true ||
                    failure.message?.contains("Encrypted") == true) throw failure
                writer.reconnected()
                delay(500L * failures)
            }
        }
    }

    private suspend fun readManifest(source: String): Pair<String, String> {
        checkValid()
        val response = connections.open(source, headers)
        try {
            val text = response.inputStream.use { LiveHlsRepair.readPlaylist(it)?.let(LiveHlsRepair::fix) }
                ?: throw IOException("Unsupported HLS cache response")
            if (text.contains("#EXT-X-SESSION-KEY")) throw IOException("Encrypted HLS")
            return (response.url?.toString() ?: source) to text
        } finally { response.disconnect() }
    }

    private suspend fun runHls() {
        val (baseUrl, text) = readManifest(url)
        if (Regex("#EXT-X-MEDIA:.*TYPE=(SUBTITLES|VIDEO)").containsMatchIn(text)) throw IOException("Unsupported HLS rendition layout")
        val choice = if (LiveBufferHls.isMaster(text)) LiveBufferHls.pick(baseUrl, text, audioLanguage, watching)
            ?: throw IOException("HLS variant unavailable") else null
        fun track(source: String, prefix: String) = LiveBufferHls.Track(source, disk.dir, prefix, headers, connections::open).apply {
            stopNow = { !valid }
            beforeWrite = { if (!valid) throw IOException("Live buffer cancelled"); disk.beforeWrite(it) }
            maxBytes = disk.limit * (if (choice?.audioUrl == null) 3 else 1) / 4
        }
        val video = track(choice?.videoUrl ?: baseUrl, "v")
        val audio = choice?.audioUrl?.let { track(it, "a") }
        val videoFile = File(disk.dir, "video.m3u8")
        val audioFile = File(disk.dir, "audio.m3u8")
        val master = File(disk.dir, "index.m3u8")
        if (audio != null) LiveBufferHls.writeMaster(master, choice!!, videoFile.name, audioFile.name)
        var firstVideo: LiveBufferHls.Media? = if (choice == null) LiveBufferHls.parseMedia(text) else null
        var failures = 0
        var firstBatch = true
        // When a new piece last came in, for a channel that keeps answering but sends nothing new.
        var lastNewPiece = android.os.SystemClock.elapsedRealtime()
        // Ends the saved playlists so play reaches their end (and goes back to live) instead of
        // waiting for pieces that will never come; the files stay until the viewer leaves them.
        suspend fun endSaved() {
            stoppedSending = true
            if (videoFile.isFile) video.write(videoFile, ended = true)
            if (audio != null && audioFile.isFile) audio.write(audioFile, ended = true)
            disk.refresh()
            kotlinx.coroutines.awaitCancellation()
        }
        suspend fun publish() {
            if (published || !videoFile.isFile || (audio != null && !audioFile.isFile)) return
            published = true
            val firstPosition = if (leadMs != null) (video.totalSec * 1000 - leadMs).toLong().coerceAtLeast(0) else 0
            onReady(if (audio == null) videoFile else master, false, firstPosition)
        }
        while (true) {
            checkValid()
            try {
                val media = firstVideo?.also { firstVideo = null } ?: video.fetch()
                if (media.encrypted) throw IOException("Encrypted HLS")
                val added = video.saveNew(media, startAt = { LiveBufferHls.startIndex(it.pieces, leadMs ?: 1) }, onPiece = {
                    trimmedMs += (video.trim(options.windowSeconds) * 1000).toLong()
                    video.write(videoFile, ended = false)
                    disk.refresh()
                })
                if (audio != null) {
                    checkValid()
                    val a = audio.fetch()
                    if (a.encrypted) throw IOException("Encrypted HLS")
                    audio.saveNew(a, startAt = { LiveBufferHls.matchingStart(it.pieces, video) }, onPiece = {
                        audio.trim(options.windowSeconds); audio.write(audioFile, ended = false)
                        disk.refresh()
                    })
                }
                // Publish after the first complete video/audio pair; no fixed loading cycle.
                publish()
                firstBatch = false
                if (media.ended) throw IOException("Live HLS ended")
                failures = 0
                val now = android.os.SystemClock.elapsedRealtime()
                if (added > 0.0) lastNewPiece = now
                // Nothing new for 3 piece lengths (at least 30 s): the channel stopped sending.
                else if (continuous && published && now - lastNewPiece > maxOf(video.target * 3_000L, 30_000L)) endSaved()
                delay((video.target * 500L).coerceIn(250, 3000))
            } catch (failure: IOException) {
                checkValid()
                if (firstBatch || failure.message?.contains("Encrypted") == true ||
                    failure.message?.contains("Unsupported") == true || failure.message?.contains("limit") == true) throw failure
                failures++
                // Once something is saved, a live channel's list gets several tries (2, 4, then
                // 8 s apart); after that, what's saved plays to its end and then it goes live.
                if (continuous && published) {
                    if (failures > 5) endSaved()
                    video.restart(); audio?.restart()
                    delay(minOf(2_000L shl (failures - 1), 8_000L))
                    continue
                }
                if (failures > 2) throw failure
                video.restart(); audio?.restart()
                delay(500L * failures)
            }
        }
    }
}
