package com.nuvio.app.features.livetv.record

import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.data.PrefValue
import com.nuvio.app.features.livetv.data.VideoPlaying
import com.nuvio.app.features.livetv.data.XtreamClient
import com.nuvio.app.features.livetv.data.parseObject
import com.nuvio.app.features.livetv.model.ChannelPlacement
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.model.LiveTvClock
import com.nuvio.app.features.livetv.model.LiveTvSettings
import com.nuvio.app.features.livetv.stalker.StalkerGateway
import com.nuvio.app.features.livetv.player.LivePlayRequest
import com.nuvio.stalker.StalkerStreamRef
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import com.nuvio.app.features.livetv.record.documents.RecordingDocumentIds
import com.nuvio.app.features.livetv.record.documents.RecordingDocumentCapturePlatform
import com.nuvio.app.features.livetv.record.documents.RecordingDocumentStateAccess

/**
 * Records Live TV channels to the device, and keeps the list of recordings. Each recording is a
 * folder with one video file and an `info.json`:
 *  - TS channels are copied straight to a .ts file; a dropped connection is retried until the
 *    stop time and the stream appended, so playback carries on across the gap;
 *  - HLS channels' pieces are saved as they appear and appended to one file (.ts, or .mp4 when
 *    the stream is fragmented MP4 with an init part).
 * A catch-up "save" is a finite download of a whole show from the provider's archive.
 * While anything is recording, the platform keeps the app running in the background.
 */
internal object LiveTvRecorder {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = SynchronizedObject()
    private val jobs = HashMap<String, Job>()
    private val writers = HashSet<Job>()
    private val _writerCount = MutableStateFlow(0)
    internal val writerCount: StateFlow<Int> = _writerCount.asStateFlow()
    private val stopRequested = HashSet<String>()
    /** Deleted by hand while recording: when their job ends, their folder isn't written again. */
    private val deletedIds = HashSet<String>()
    /** Ended here because the job didn't stop in time: when the job does end, it just goes quietly. */
    private val forced = HashMap<String, Job>()
    /** Catch-up downloads going on: recording id -> the provider (playlist) it's from. */
    private val catchupSources = HashMap<String, String>()

    /**
     * A catch-up download from this provider is going on. Most accounts allow one connection at
     * a time, so a second one would make the provider close the first part way through.
     */
    fun catchupBusy(sourceId: String?): Boolean = sourceId != null && synchronized(lock) { sourceId in catchupSources.values }

    private val _recordings = MutableStateFlow<List<LiveTvRecording>>(emptyList())
    /** Every recording, newest first. */
    val recordings: StateFlow<List<LiveTvRecording>> = _recordings.asStateFlow()

    private var loaded = false
    private var retentionStarted = false
    private val _retentionDays = MutableStateFlow(0)
    /** Effective age policy: an inherited preference never authorizes deletion on this phone. */
    val retentionDays: StateFlow<Int> = _retentionDays.asStateFlow()
    private data class RetentionPlayback(val dir: String, val startedAtMs: Long, val url: String, val openedAtMs: Long, var completed: Boolean = false)
    private val retentionPlayback = HashMap<String, RetentionPlayback>()

    /** Reads the recordings on the device once (and keeps the space rule up to date). */
    fun ensureLoaded() {
        if (loaded) return
        loaded = true
        scope.launch { runCatching { load() }; startRetention() }
    }

    /** Called only by the local settings picker, separately from sync or preference import. */
    fun configureRetention(days: Int) {
        val value = RecordingRetention.normalizedDays(days)
        RecordingRetention.configure(LiveTvPreferences, value)
        _retentionDays.value = effectiveRetentionDays()
        ensureLoaded()
        if (value > 0) scope.launch { sweepRetention() }
    }

    private fun effectiveRetentionDays(): Int = RecordingRetention.effectiveDays(settings().recordingKeepDays,
        (LiveTvPreferences.rawDevice.value[RecordingRetention.CONFIRMED_DAYS_KEY] as? PrefValue.Int)?.value)

    private fun startRetention() {
        synchronized(lock) { if (retentionStarted) return; retentionStarted = true }
        scope.launch {
            combine(LiveTvPreferences.settings, LiveTvPreferences.rawDevice) { settings, device ->
                RecordingRetention.effectiveDays(settings.recordingKeepDays,
                    (device[RecordingRetention.CONFIRMED_DAYS_KEY] as? PrefValue.Int)?.value)
            }.distinctUntilChanged().collect { days ->
                _retentionDays.value = days
                if (days > 0) sweepRetention()
            }
        }
        scope.launch { while (isActive) { delay(12 * 60 * 60_000L); sweepRetention() } }
    }

    private fun settings(): LiveTvSettings = LiveTvPreferences.currentSettings()

    /** The recording running on [channelKey], if any. */
    fun activeFor(channelKey: String): LiveTvRecording? =
        _recordings.value.firstOrNull { it.channelKey == ChannelPlacement.baseKeyOf(channelKey) && it.isRecording }

    fun anyRecording(): Boolean = _recordings.value.any { it.isRecording }

    fun filePath(rec: LiveTvRecording): String = rec.dir + "/" + rec.fileName

    /** A link the player can open. */
    fun playUrl(rec: LiveTvRecording): String = synchronized(lock) {
        RecordingMoves.cancel()
        RecordingOptimization.playbackOpening()
        val fromNetwork = NetworkLibrary.isNetwork(rec)
        val owned = !fromNetwork && RecordingPlatform.ownsRecordingDirectory(rec.dir, rec.id)
        val local = _recordings.value.firstOrNull { it.id == rec.id && it.dir == rec.dir && it.startedAtMs == rec.startedAtMs }
        check(!owned || local != null) { RecordingRename.CHANGED }
        // A TV's recording on the network folder: played from there through this phone.
        val url = if (fromNetwork) NetworkLibrary.playUrl(rec) else RecordingPlatform.playUrl(filePath(local ?: rec))
        if (owned && local != null) {
            // Reserve before handing a URL to the player; unknown/partial playback stays protected.
            retentionPlayback[local.id] = RetentionPlayback(local.dir, local.startedAtMs, url, LiveTvClock.nowMs())
            val marker = RecordingRetention.playback(local)
            val saved = runCatching {
                RecordingPlatform.writeText("${local.dir}/${RecordingRetention.PLAYBACK_FILE}", marker)
                check(RecordingPlatform.readText("${local.dir}/${RecordingRetention.PLAYBACK_FILE}") == marker)
            }.isSuccess
            // With deletion enabled, never open a recording whose protection cannot survive restart.
            check(saved || effectiveRetentionDays() == 0) { "The recording's playback protection couldn't be saved" }
        }
        url.also { com.nuvio.app.features.livetv.player.LiveTvPlayback.noteRecording(it) }
    }

    /** Recording-only progress never enters Continue Watching or account/provider watch history. */
    internal fun openedRecording(videoId: String?, sourceUrl: String): LiveTvRecording? = synchronized(lock) {
        val id = videoId?.takeIf { it.startsWith("recording:") }?.removePrefix("recording:") ?: return@synchronized null
        val opened = retentionPlayback[id]?.takeIf { it.url == sourceUrl } ?: return@synchronized null
        _recordings.value.firstOrNull { it.id == id && it.dir == opened.dir && it.startedAtMs == opened.startedAtMs && it.status == RecordingStatus.DONE }
    }

    /** Document preparation persisted its protection on IO before publishing this URL. */
    internal fun registerDocumentPlayback(expected: LiveTvRecording, url: String) = synchronized(lock) {
        check(_recordings.value.any { it.id == expected.id && it.dir == expected.dir &&
            it.startedAtMs == expected.startedAtMs && it.fileName == expected.fileName && it.status == RecordingStatus.DONE }) {
            RecordingRename.CHANGED
        }
        retentionPlayback[expected.id] = RetentionPlayback(expected.dir, expected.startedAtMs, url, LiveTvClock.nowMs())
        com.nuvio.app.features.livetv.player.LiveTvPlayback.noteRecording(url)
    }

    /** Called on IO under NetworkUploads.withStorageLock. Patch fresh raw metadata before the
     * exact current model changes; a stale scan cannot clobber title/retention/future fields. */
    internal suspend fun publishCommercials(expected: LiveTvRecording, publication: RecordingCommercialPublication,
        stillCurrent: () -> Boolean): Boolean {
        val current = synchronized(lock) {
            _recordings.value.firstOrNull { it == expected && it.status == RecordingStatus.DONE && writers.isEmpty() && stillCurrent() }
        } ?: return false
        fun unchanged() = synchronized(lock) { stillCurrent() && writers.isEmpty() && _recordings.value.any { it === current } }
        if (!RecordingCommercialPlatform.commit(current, publication, ::unchanged)) return false
        return synchronized(lock) {
        if (!unchanged()) return@synchronized false
        val info = publication.info
        _recordings.value = _recordings.value.map { if (it === current) it.copy(commercialScanPending = info.scanPending,
            detectedCommercials = info.detectedEdl, commercialBreakCount = info.breakCount, commercialScanFailed = info.scanFailed,
            commercialScanMedia = current.fileName) else it }
        true
        }
    }

    fun noteRetentionPlayback(videoId: String?, sourceUrl: String?, positionMs: Long, durationMs: Long, ended: Boolean): Job? {
        if (videoId?.startsWith("recording:") != true || !RecordingRetention.completed(positionMs, durationMs, ended)) return null
        val id = videoId.removePrefix("recording:")
        return scope.launch {
            NetworkUploads.withStorageLock {
                val document = synchronized(lock) {
                    val opened = retentionPlayback[id]?.takeIf { it.url == sourceUrl && !it.completed }
                    val current = opened?.let { entry -> _recordings.value.firstOrNull { it.id == id &&
                        it.dir == entry.dir && it.startedAtMs == entry.startedAtMs && it.dir.startsWith("doc-") } }
                    if (opened != null && current != null) opened to current else null
                }
                if (document != null) {
                    val (opened, current) = document
                    if (!com.nuvio.app.features.livetv.record.documents.RecordingDocumentPlayback.owns(sourceUrl.orEmpty())) return@withStorageLock
                    val marker = RecordingRetention.playback(current, positionMs, durationMs, ended)
                    val saved = runCatching {
                        RecordingPlatform.writeText("${current.dir}/${RecordingRetention.PLAYBACK_FILE}", marker)
                        RecordingPlatform.readText("${current.dir}/${RecordingRetention.PLAYBACK_FILE}") == marker
                    }.getOrDefault(false)
                    synchronized(lock) {
                        if (saved && retentionPlayback[id] === opened && _recordings.value.any { it === current } &&
                            com.nuvio.app.features.livetv.record.documents.RecordingDocumentPlayback.owns(sourceUrl.orEmpty())) opened.completed = true
                    }
                    return@withStorageLock
                }
                synchronized(lock) {
                    val opened = retentionPlayback[id] ?: return@synchronized
                    if (opened.url != sourceUrl || opened.completed) return@synchronized
                    val current = _recordings.value.firstOrNull { it.id == id && it.dir == opened.dir && it.startedAtMs == opened.startedAtMs }
                        ?: return@synchronized
                    if (!RecordingPlatform.ownsRecordingDirectory(current.dir, current.id)) return@synchronized
                    val saved = runCatching { RecordingPlatform.writeText("${current.dir}/${RecordingRetention.PLAYBACK_FILE}",
                        RecordingRetention.playback(current, positionMs, durationMs, ended)) }.isSuccess
                    if (saved) opened.completed = true
                }
            }
        }
    }

    /** Roughly how much room there is where recordings go. */
    fun freeBytes(): Long = RecordingPlatform.usableSpace()

    /**
     * Starts recording [channel] from [url] until [stopAtMs]. Returns the new recording, or the
     * one already running on that channel.
     */
    fun start(
        channel: LiveChannel,
        url: String,
        title: String,
        episode: String?,
        description: String?,
        programStartMs: Long,
        programStopMs: Long,
        stopAtMs: Long,
        /** A catch-up download: it ends by itself (end of file / end of playlist); no reconnecting. */
        finite: Boolean = false,
        /** Other links to try if the first doesn't work (catch-up variants). */
        fallbacks: List<String> = emptyList(),
        /** Called once it's finished (done or failed). */
        onFinished: (LiveTvRecording) -> Unit = {},
        seriesId: String? = null,
        /**
         * Catch-up only: the link for the rest of the show, from this far in (ms). A download that
         * gets cut off carries on from there instead of stopping with part of the show.
         */
        resumeFrom: ((doneMs: Long) -> String?)? = null,
        /** Stable original provider reference; each connection gets a new create_link result. */
        portalRef: StalkerStreamRef? = channel.stalker,
    ): LiveTvRecording {
        RecordingMoves.cancel()
        ensureLoaded()
        if (!finite) activeFor(channel.key)?.let { return it }
        val now = LiveTvClock.nowMs()
        val id = "rec$now"
        val root = RecordingPlatform.recordingsRoot()
        val requestedStorage = RecordingStorageSelection.normalize(settings().recordingStorage)
        val documentRequested = RecordingDocumentIds.root(requestedStorage)
        val dir = if (documentRequested) "doc-pending:$id" else "$root/$id"
        if (!documentRequested && requestedStorage.isNotEmpty() && requestedStorage != RecordingStorageSelection.NETWORK &&
            RecordingPlatform.storageChoices().none { it.id == requestedStorage }) {
            RecordingNotices.show("The selected recording drive is unavailable; saving to this device")
            com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Recording destination unavailable; using this device for $title")
        }
        val rec = LiveTvRecording(
            id = id,
            channelKey = ChannelPlacement.baseKeyOf(channel.key),
            channelName = channel.name,
            channelLogo = channel.logo,
            title = title,
            episode = episode,
            description = description,
            programStartMs = programStartMs,
            programStopMs = programStopMs,
            startedAtMs = now,
            stopAtMs = stopAtMs,
            dir = dir,
            seriesId = seriesId,
            fromCatchup = finite,
        )
        if (!RecordingPlatform.available || root.isBlank()) {
            val failed = rec.copy(status = RecordingStatus.FAILED, endedAtMs = now, problem = "Recording isn't available on this device")
            com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Recording \"$title\" on ${channel.name}: recording isn't available on this device")
            update(failed)
            runCatching { onFinished(failed) }
            return failed
        }
        // Not enough room to start: make room (if allowed) or say so.
        if (!documentRequested && !ensureSpace(protect = id, directory = dir)) {
            val failed = rec.copy(status = RecordingStatus.FAILED, endedAtMs = now, problem = "Not enough storage space to record")
            com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Recording \"$title\" on ${channel.name}: not enough storage space (${RecordingPlatform.usableSpace() / (1024 * 1024)} MB free)")
            save(failed); update(failed)
            RecordingNotices.show("Not enough storage space to record \"$title\"")
            runCatching { onFinished(failed) }
            return failed
        }
        if (!documentRequested) save(rec)
        // Storage set to the network folder: recorded here, then copied there once it finishes.
        if (!documentRequested && NetworkUploads.wanted()) NetworkUploads.mark(dir)
        update(rec)
        if (!documentRequested) RecordingCommercialDetection.started(rec)
        com.nuvio.app.features.livetv.model.LiveTvLoadReport.add(
            (if (finite) "Saving catch-up \"$title\" on ${channel.name}" else "Recording \"$title\" on ${channel.name} until ${com.nuvio.app.core.format.formatLocalTime(stopAtMs)}") +
                (if (fallbacks.isNotEmpty()) " (${fallbacks.size} other link(s) to try)" else "")
        )
        RecordingPlatform.keepAlive(true)
        if (finite) synchronized(lock) { catchupSources[id] = channel.sourceId }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var prepared = rec
            var recordingEntered = false
            try {
                if (documentRequested) {
                    prepared = RecordingDocumentCapturePlatform.prepare(rec, requestedStorage) {
                        !stopping(rec.id) && _recordings.value.any { it.id == rec.id && it.startedAtMs == rec.startedAtMs && it.isRecording }
                    }
                    update(prepared)
                    check(save(prepared)) { "The recording metadata could not be prepared; no source connection was opened" }
                    RecordingDocumentCapturePlatform.check(prepared.dir)
                    if (!ensureSpace(rec.id, prepared.dir)) error("Not enough storage space to record")
                    RecordingCommercialDetection.started(prepared)
                }
                // An add-on channel: recorded from the link the add-on gives for it now.
                val addonRefresh: suspend () -> LivePlayRequest = {
                    val link = com.nuvio.app.features.livetv.data.AddonChannels.pick(channel)
                    LivePlayRequest(link.url, link.headers, if (link.url.substringBefore('?').lowercase().endsWith(".m3u8")) "hls" else null)
                }
                val refresh: (suspend () -> LivePlayRequest)? = portalRef?.let { ref -> {
                    val resolved = StalkerGateway.resolve(channel.sourceId, ref)
                    LivePlayRequest(resolved.url, resolved.headers, resolved.streamType, resolved.mediaPolicy)
                } } ?: addonRefresh.takeIf { com.nuvio.app.features.livetv.data.AddonChannels.isRef(url) }
                recordingEntered = true
                record(prepared, url, channel.headers, finite, fallbacks, onFinished, resumeFrom, refresh)
            } catch (cancelled: CancellationException) {
                if (documentRequested && !recordingEntered) withContext(NonCancellable) {
                    val ended = RecordingDocumentCapturePlatform.finish(prepared.dir)
                    finish(prepared, filePath(prepared), ended?.problem, onFinished, ended?.complete)
                }
                throw cancelled
            } catch (error: Exception) {
                if (documentRequested && !recordingEntered) withContext(NonCancellable) {
                    val ended = RecordingDocumentCapturePlatform.finish(prepared.dir)
                    finish(prepared, filePath(prepared), ended?.problem ?: error.message, onFinished, ended?.complete)
                } else throw error
            } finally {
                synchronized(lock) { catchupSources.remove(id) }
            }
        }
        synchronized(lock) { jobs[id] = job; writers += job; _writerCount.value = writers.size }
        job.invokeOnCompletion {
            synchronized(lock) { writers.remove(job); _writerCount.value = writers.size }
            stopServiceIfIdle()
        }
        job.start()
        return rec
    }

    /** Stops a recording now (what's recorded is kept). */
    fun stop(id: String) {
        val job = synchronized(lock) { stopRequested += id; jobs[id] }
        _recordings.value.firstOrNull { it.id == id }?.let { RecordingDocumentCapturePlatform.stopWrites(it.dir) }
        _recordings.value.firstOrNull { it.id == id }?.let { com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Recording \"${it.title}\": stopped by hand") }
        job?.cancel()
        // A recording stuck waiting on a dead connection can ignore the stop: if it is still
        // "recording" a few seconds later, end it here.
        scope.launch {
            delay(4_000)
            if (_recordings.value.firstOrNull { it.id == id }?.isRecording == true) forceFinish(id)
        }
    }

    private fun forceFinish(id: String) {
        val latest = _recordings.value.firstOrNull { it.id == id } ?: return
        if (latest.dir.startsWith("doc-")) {
            // The real writer/finalizer owns its descriptors until retirement. Do not declare
            // unresolved SAF bytes complete, or interrupt a healthy final fsync after four seconds.
            if (!RecordingDocumentCapturePlatform.isFinalizing(latest.dir))
                RecordingDocumentCapturePlatform.stopWrites(latest.dir, forced = true)
            return
        }
        val hasVideo = RecordingPlatform.fileSize(filePath(latest)) > 0
        val done = latest.copy(
            status = if (hasVideo) RecordingStatus.DONE else RecordingStatus.FAILED,
            endedAtMs = LiveTvClock.nowMs(),
            sizeBytes = RecordingPlatform.dirSize(latest.dir),
            problem = if (hasVideo) null else "Stopped before anything was recorded"
        )
        save(done); update(done)
        RecordingOptimization.finished(done)
        RecordingCommercialDetection.finished(done)
        NetworkUploads.finished(done)
        com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Recording \"${done.title}\" was stuck; ended by hand: ${done.status}")
        synchronized(lock) {
            val writer = jobs.remove(id) ?: forced[id]
            if (writer != null && !writer.isCompleted) {
                if (forced[id] !== writer) {
                    forced[id] = writer
                    // Completion runs even when cancellation prevented the coroutine body from
                    // starting, or its blocking download outlived the forced finish.
                    writer.invokeOnCompletion {
                        synchronized(lock) { if (forced[id] === writer) forced.remove(id) }
                    }
                }
                writer.cancel()
            } else forced.remove(id)
            catchupSources.remove(id)
            stopRequested.remove(id)
        }
        stopServiceIfIdle()
    }

    /** Deletes a recording (stopping it first if it's still going). */
    fun delete(id: String) {
        val documentRead = _recordings.value.firstOrNull { it.id == id }?.let {
            com.nuvio.app.features.livetv.record.documents.RecordingDocumentPlayback.protects(it.dir)
        } == true
        if (documentRead) { RecordingNotices.show("Stop this recording's playback before deleting"); return }
        val document = _recordings.value.firstOrNull { it.id == id && it.dir.startsWith("doc-") }
        if (document != null) { deleteDocument(document); return }
        RecordingCommercialDetection.cancel(id)
        if (!RecordingMoves.editWhenIdle {
        val rec = synchronized(lock) {
            val current = _recordings.value.firstOrNull { it.id == id }
            if (jobs.containsKey(id)) deletedIds += id
            if (current?.isRecording == true) stop(id)
            _recordings.value = _recordings.value.filterNot { it.id == id }
            retentionPlayback.remove(id)
            current
        }
        rec?.let { r -> scope.launch {
            RecordingOptimization.cancelAndJoin(id)
            NetworkUploads.withStorageLock { runCatching { RecordingPlatform.deleteDir(r.dir) } }
            RecordingOptimization.forget(id)
        } }
        stopServiceIfIdle()
        }) RecordingNotices.show("Stop moving recordings before deleting")
    }

    /** Explicit SAF deletion waits for actual writer/converter retirement, then proves bytes
     * under the shared storage boundary. A failed proof keeps the current list row. */
    private fun deleteDocument(expected: LiveTvRecording) {
        val retire = RecordingMoves.reserveDocumentDelete()
            ?: run { RecordingNotices.show("Stop moving recordings before deleting"); return }
        val writer = synchronized(lock) { jobs[expected.id] ?: forced[expected.id] }
        if (expected.isRecording) stop(expected.id)
        scope.launch {
            try {
                writer?.cancelAndJoin()
                RecordingOptimization.cancelAndJoin(expected.id)
                if (expected.dir.startsWith("doc-pending:")) {
                    synchronized(lock) {
                        _recordings.value = _recordings.value.filterNot { it.id == expected.id &&
                            it.startedAtMs == expected.startedAtMs && it.dir == expected.dir && !it.isRecording }
                    }
                    return@launch // no opaque pending path ever authorizes a filesystem deletion
                }
                RecordingCommercialDetection.beginMediaOpen()
                try {
                    RecordingCommercialDetection.awaitClosure()
                    NetworkUploads.withStorageLock {
                        val current = _recordings.value.firstOrNull { it.id == expected.id && it.dir == expected.dir &&
                            it.startedAtMs == expected.startedAtMs && !it.isRecording } ?: return@withStorageLock
                        fun admitted() = _recordings.value.any { it === current } &&
                            !com.nuvio.app.features.livetv.record.documents.RecordingDocumentPlayback.protects(current.dir)
                        if (RecordingDocumentStateAccess.deleteExplicit(current, ::admitted)) {
                            synchronized(lock) {
                                _recordings.value = _recordings.value.filterNot { it === current }
                                retentionPlayback.remove(current.id)
                            }
                            RecordingOptimization.forget(current.id)
                        } else RecordingNotices.show("The recording could not be fully removed; remaining files were kept")
                    }
                } finally { RecordingCommercialDetection.endMediaOpen() }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { RecordingNotices.show("The recording could not be fully removed; check its folder before retrying") }
            finally { retire(); stopServiceIfIdle() }
        }
    }

    /** Renames a finished recording after saving its metadata successfully. */
    suspend fun rename(expected: LiveTvRecording, input: String): String? = withContext(Dispatchers.Default) {
        try {
            check(RecordingPlatform.available) { "Recording isn't available on this device" }
            NetworkUploads.editWhenIdle {
                synchronized(lock) {
                    val current = _recordings.value.firstOrNull { it.id == expected.id }
                    check(current != null && RecordingRename.sameRecording(current, expected)) { RecordingRename.CHANGED }
                    check(current.id !in forced && jobs[current.id]?.isCompleted != false) { "This recording is still finishing. Try again shortly" }
                    val path = "${current.dir}/info.json"
                    val before = checkNotNull(RecordingPlatform.readText(path)) { "The recording's details couldn't be read" }
                    val renamed = RecordingRename.info(before, current, input)
                    RecordingPlatform.replaceText(path, before, renamed)
                    _recordings.value = _recordings.value.map { if (it.id == current.id) it.copy(title = RecordingRename.title(input)!!) else it }
                    null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: "The recording's title couldn't be saved"
        }
    }

    /** The choice belongs only to a finished recording owned by this phone. */
    suspend fun setKeepForever(expected: LiveTvRecording, keep: Boolean): String? = withContext(Dispatchers.Default) {
        try {
            NetworkUploads.editWhenIdle {
                synchronized(lock) {
                    val current = _recordings.value.firstOrNull { it.id == expected.id }
                    check(current != null && RecordingRename.sameRecording(current, expected) && current.keepForever == expected.keepForever) { RecordingRename.CHANGED }
                    check(RecordingPlatform.ownsRecordingDirectory(current.dir, current.id) && !NetworkLibrary.isNetwork(current)) { "This recording isn't owned by this phone" }
                    check(current.id !in forced && jobs[current.id]?.isCompleted != false) { "This recording is still finishing. Try again shortly" }
                    val path = "${current.dir}/info.json"
                    val before = checkNotNull(RecordingPlatform.readText(path)) { "The recording's details couldn't be read" }
                    RecordingPlatform.replaceText(path, before, RecordingRetention.keepInfo(before, current, keep))
                    _recordings.value = _recordings.value.map { if (it === current) it.copy(keepForever = keep) else it }
                    null
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { e.message ?: "The recording's keep choice couldn't be saved" }
    }

    /** Rechecks under both publication locks; no queued/manual delete or replacement is reused. */
    internal suspend fun sweepRetention(nowMs: Long = LiveTvClock.nowMs()): Int = withContext(Dispatchers.Default) {
        if (effectiveRetentionDays() <= 0 || !RecordingPlatform.available) return@withContext 0
        var removed = 0
        val retire = RecordingMoves.reserveDocumentDelete() ?: return@withContext 0
        RecordingCommercialDetection.beginMediaOpen()
        try {
        RecordingCommercialDetection.awaitClosure()
        NetworkUploads.withStorageLock {
            // Document hashes/resolver/fsync work stays outside the recorder monitor.
            for (recording in _recordings.value.filter { it.dir.startsWith("doc-") }) {
                val days = effectiveRetentionDays()
                val generation = LiveTvPreferences.activeProfileGeneration
                fun admitted(): Boolean = synchronized(lock) {
                    val opened = retentionPlayback[recording.id]?.takeIf { it.dir == recording.dir && it.startedAtMs == recording.startedAtMs }
                    days > 0 && recording.status == RecordingStatus.DONE && effectiveRetentionDays() == days && LiveTvPreferences.activeProfileGeneration == generation &&
                        _recordings.value.any { it === recording } && RecordingRetention.expired(recording, days, nowMs) &&
                        writers.isEmpty() && jobs.values.all { it.isCompleted } && forced.isEmpty() &&
                        VideoPlaying.open.value == 0 && OfflineRecordings.state.value.progress.isEmpty() &&
                        !RecordingOptimization.busy && !NetworkUploads.busy && !RecordingMoves.busy &&
                        !RecordingOptimization.pending(recording) && !NetworkUploads.isPending(recording) &&
                        (opened == null || opened.completed && nowMs - opened.openedAtMs >= 30_000)
                }
                if (!admitted()) continue
                val deleted = runCatching { RecordingDocumentStateAccess.deleteAutomatic(recording, ::admitted) }.getOrDefault(false)
                if (deleted) synchronized(lock) {
                    _recordings.value = _recordings.value.filterNot { it === recording }
                    retentionPlayback.remove(recording.id)
                    RecordingOptimization.forget(recording.id)
                    removed++
                }
            }
            synchronized(lock) {
                for (recording in _recordings.value.toList()) {
                    if (recording.dir.startsWith("doc-")) continue
                    if (recording.status != RecordingStatus.DONE) continue
                    val days = effectiveRetentionDays()
                    if (days <= 0 || writers.isNotEmpty() || jobs.values.any { !it.isCompleted } || forced.isNotEmpty() ||
                        VideoPlaying.open.value > 0 || OfflineRecordings.state.value.progress.isNotEmpty() ||
                        RecordingOptimization.busy || NetworkUploads.busy || RecordingMoves.busy) break
                    if (!RecordingRetention.expired(recording, days, nowMs) || NetworkLibrary.isNetwork(recording) ||
                        !RecordingPlatform.ownsRecordingDirectory(recording.dir, recording.id) || NetworkUploads.isPending(recording) ||
                        RecordingOptimization.pending(recording) || RecordingPlatform.exists("${recording.dir}/hevc.transaction.json") ||
                        RecordingPlatform.fileSize(filePath(recording)) <= 0L) continue
                    val opened = retentionPlayback[recording.id]?.takeIf { it.dir == recording.dir && it.startedAtMs == recording.startedAtMs }
                    if (opened != null && (!opened.completed || nowMs - opened.openedAtMs < 30_000L)) continue
                    val metadata = RecordingPlatform.readText("${recording.dir}/info.json") ?: continue
                    val playbackPath = "${recording.dir}/${RecordingRetention.PLAYBACK_FILE}"
                    val playback = RecordingPlatform.readText(playbackPath)
                    if (!RecordingRetention.metadataMatches(metadata, recording) ||
                        (playback == null && RecordingPlatform.exists(playbackPath)) ||
                        RecordingRetention.protectsPlayback(recording, playback)) continue
                    // The exact current identity is still listed; manual delete never gets queued here.
                    if (_recordings.value.none { it === recording }) continue
                    runCatching { RecordingPlatform.deleteDir(recording.dir) }
                    if (!RecordingPlatform.exists(recording.dir)) {
                        _recordings.value = _recordings.value.filterNot { it === recording }
                        retentionPlayback.remove(recording.id)
                        RecordingOptimization.forget(recording.id)
                        removed++
                        com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Deleted old recording \"${recording.title}\": older than $days days")
                    }
                }
            }
        }
        } finally { RecordingCommercialDetection.endMediaOpen(); retire() }
        removed
    }

    /** Changes when a running recording stops. */
    fun extend(id: String, stopAtMs: Long) {
        val rec = _recordings.value.firstOrNull { it.id == id } ?: return
        val r = rec.copy(stopAtMs = stopAtMs)
        save(r); update(r)
    }

    // ------------------------------------------------------------------ recording

    private fun stopping(id: String): Boolean = synchronized(lock) { id in stopRequested }

    private suspend fun record(
        start: LiveTvRecording,
        firstUrl: String,
        headers: Map<String, String>,
        finite: Boolean,
        fallbacks: List<String>,
        onFinished: (LiveTvRecording) -> Unit,
        resumeFrom: ((doneMs: Long) -> String?)?,
        refresh: (suspend () -> LivePlayRequest)?,
    ) {
        val links = ArrayDeque((listOf(firstUrl) + fallbacks).distinct())
        var url = links.removeFirst()
        var rec = start
        var problem: String? = null
        val path = filePath(rec)
        var hdrs = withUserAgent(if (refresh == null) headers else emptyMap())
        var mediaPolicy: com.nuvio.app.features.livetv.stalker.StalkerMediaPolicy? = null
        var resolvedStreamType: String? = null
        fun looksHls(link: String) = link.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
        // What's in the file so far is thrown away when the next download starts (a catch-up HLS
        // replay that sent nothing but a cut-off piece, before switching to its TS link).
        var discardFile = false
        try {
            RecordingDocumentCapturePlatform.check(rec.dir)
            refresh?.invoke()?.let { url = it.url; hdrs = withUserAgent(it.headers); mediaPolicy = it.mediaPolicy; resolvedStreamType = it.streamType }
            check(!StalkerGateway.isLocator(url)) { "The provider link could not be resolved." }
            val isHls = looksHls(url) || resolvedStreamType == "hls"
            var hls = isHls
            // Catch-up saved as HLS: the plain (TS) form to switch to if the HLS one sends nothing,
            // as the player does when watching (some providers' HLS replays never deliver).
            val tsLink = if (finite && isHls) links.firstOrNull { !looksHls(it) && it.contains("/timeshift/") } else null
            if (hls) {
                problem = try {
                    recordHls(rec, url, hdrs, finite, canGiveUp = tsLink != null, refresh = refresh, initialMediaPolicy = mediaPolicy) { secs, size -> rec = progress(rec, secs, size) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (tsLink == null) throw e
                    HLS_SENT_NOTHING
                }
                if (problem == HLS_SENT_NOTHING && tsLink != null && !stopping(rec.id)) {
                    com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Recording \"${rec.title}\": the HLS replay sent nothing in ${HLS_GIVE_UP_MS / 1000} s; saving the TS one instead")
                    links.remove(tsLink)
                    url = tsLink
                    hls = false
                    problem = null
                    discardFile = true
                    // Back to the plain .ts file (an HLS replay in MP4 pieces had switched it).
                    val latest = _recordings.value.firstOrNull { it.id == rec.id } ?: rec
                    rec = latest.copy(fileName = start.fileName, problem = null)
                    save(rec); update(rec)
                }
                // Some providers refuse the pieces of their .m3u8 stream but give the plain stream:
                // if nothing was saved, try the same link as .ts once.
                val plain = url.substringBefore('?').removeSuffix(".m3u8").takeIf { it != url.substringBefore('?') }
                    ?.let { it + ".ts" + url.substringAfter('?', "").let { q -> if (q.isEmpty()) "" else "?$q" } }
                if (refresh == null && !finite && plain != null && RecordingPlatform.dirSize(rec.dir) <= 2_048L && !stopping(rec.id) && LiveTvClock.nowMs() < currentStop(rec.id)) {
                    url = plain
                    hls = false
                    problem = null
                    rec = noteProblem(rec, null)
                }
            }
            if (!hls) {
                var first = true
                var tries = 0
                var recordedMs = 0L
                while (scope.isActive && !stopping(rec.id) && LiveTvClock.nowMs() < currentStop(rec.id)) {
                    if (!first) {
                        RecordingDocumentCapturePlatform.check(rec.dir)
                        if (finite) {
                            // A catch-up download that got cut off carries on from where it got to
                            // (a new link starting there); one that never started gets a few tries.
                            if (++tries > (if (recordedMs > 0) 10 else 3)) break
                            if (recordedMs > 0) url = resumeFrom?.invoke(recordedMs) ?: break
                            delay(3_000L * tries.coerceAtMost(5))
                        } else {
                            // A live recording reconnects until its end.
                            delay(3_000)
                            refresh?.invoke()?.let { url = it.url; hdrs = withUserAgent(it.headers); mediaPolicy = it.mediaPolicy; resolvedStreamType = it.streamType }
                        }
                    }
                    first = false
                    val segmentStart = LiveTvClock.nowMs()
                    try {
                        val append = !discardFile && RecordingPlatform.fileSize(path) > 0
                        discardFile = false
                        var lastSave = 0L
                        val before = if (append) RecordingPlatform.fileSize(path) else 0L
                        var got = 0L
                        RecordingPlatform.download(url, hdrs, path, append, shouldStop = { stopping(rec.id) || LiveTvClock.nowMs() >= currentStop(rec.id) }, mediaPolicy = mediaPolicy) { total ->
                            got = total - before
                            val now = LiveTvClock.nowMs()
                            if (now - lastSave > 5_000) {
                                lastSave = now
                                val secs = (recordedMs + (now - segmentStart)) / 1000.0
                                rec = progress(rec, secs, RecordingPlatform.dirSize(rec.dir))
                                if (!ensureSpace(protect = rec.id)) {
                                    problem = "Storage ran out, so it stopped early"
                                    synchronized(lock) { stopRequested += rec.id }
                                }
                            }
                        }
                        if (got > 0L) {
                            recordedMs += LiveTvClock.nowMs() - segmentStart
                            problem = null
                        } else if (!stopping(rec.id)) {
                            // Connected without an error but no video came: say so instead of staying silent.
                            problem = NO_VIDEO
                            rec = noteProblem(rec, problem)
                        }
                        if (finite) break // the whole show has come in
                    } catch (response: RecordingHlsResponse) {
                        // An extensionless or redirected URL supplied a playlist. Its first
                        // response is already open/read, so do not spend another provider open.
                        hls = true
                        problem = recordHls(rec, response.finalUrl, hdrs, finite, refresh = refresh,
                            initialMediaPolicy = mediaPolicy, initialPlaylist = response.text to response.finalUrl) { secs, size ->
                            rec = progress(rec, secs, size)
                        }
                        break
                    } catch (e: RecordingContentError) {
                        problem = e.message
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: RecordingHttpError) {
                        problem = "The provider answered HTTP ${e.code}"
                        rec = noteProblem(rec, problem)
                        // Catch-up: try the other link forms.
                        if (finite && links.isNotEmpty()) url = links.removeFirst()
                    } catch (e: Exception) {
                        recordedMs += LiveTvClock.nowMs() - segmentStart
                        problem = if (refresh != null) "The provider stream disconnected; it reconnected where it could" else "The connection dropped (${e.message ?: "unknown error"}); it reconnected where it could"
                        rec = noteProblem(rec, problem)
                    }
                }
                if (!hls) rec = progress(rec, recordedMs / 1000.0, RecordingPlatform.dirSize(rec.dir))
            }
        } catch (e: CancellationException) {
            // Stopped by hand: finish below.
        } catch (e: Exception) {
            problem = if (refresh != null) "The Stalker stream could not be recorded. Check the source and VPN settings." else e.message ?: "unknown error"
        } finally {
            withContext(NonCancellable) {
                val document = RecordingDocumentCapturePlatform.finish(rec.dir)
                finish(rec, path, document?.problem ?: problem, onFinished, document?.complete)
            }
        }
    }

    /** The end of [record]: the recording marked done or failed, and [onFinished] told. */
    private fun finish(rec: LiveTvRecording, startPath: String, problem: String?, onFinished: (LiveTvRecording) -> Unit,
        documentComplete: Boolean? = null) {
        // Already ended by [forceFinish] (and maybe deleted since): nothing more to do.
        if (synchronized(lock) { rec.id in forced }) {
            synchronized(lock) { stopRequested.remove(rec.id) }
            stopServiceIfIdle()
            return
        }
        run {
            val byHand = stopping(rec.id)
            val latest = _recordings.value.firstOrNull { it.id == rec.id } ?: rec
            val path = latest.dir + "/" + latest.fileName
            val hasVideo = documentComplete != false && (RecordingPlatform.fileSize(path) > 0 || (path != startPath && RecordingPlatform.fileSize(startPath) > 0))
            val expectedSec = (latest.stopAtMs - latest.startedAtMs) / 1000.0
            var done = latest.copy(
                status = if (hasVideo) RecordingStatus.DONE else RecordingStatus.FAILED,
                endedAtMs = LiveTvClock.nowMs(),
                sizeBytes = RecordingPlatform.dirSize(latest.dir),
                problem = if (hasVideo) problem?.takeIf { latest.durationSec < expectedSec * 0.9 }
                else if (byHand) "Stopped before anything was recorded"
                else (problem ?: latest.problem ?: "Nothing could be recorded from this channel ($NO_VIDEO_SHORT)")
            )
            // Its final state is written whenever its folder is still there, even if the list lost
            // it while it recorded: skipping that left info.json saying "recording", and the next
            // start treated it as cut off. A recording deleted by hand stays gone. (Plain folders
            // only; storage-picker recordings keep their own checks.)
            val listed = _recordings.value.any { it.id == done.id }
            val deleted = synchronized(lock) { deletedIds.remove(done.id) }
            val relist = !listed && !deleted && !done.dir.startsWith("doc-") && RecordingPlatform.exists(done.dir)
            if (relist) com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Recording \"${done.title}\" had dropped out of the list while it recorded: its final state is saved and it's listed again")
            if ((listed && !deleted) || relist) {
                val saved = save(done)
                if (done.dir.startsWith("doc-") && !saved) {
                    done = done.copy(status = RecordingStatus.FAILED,
                        problem = "The recording metadata could not be finalized; written parts were preserved")
                    save(done)
                }
                update(done); RecordingOptimization.finished(done); RecordingCommercialDetection.finished(done); NetworkUploads.finished(done)
            }
            com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Recording \"${done.title}\" finished: ${done.status}, ${(latest.durationSec / 60).toInt()} of ${(expectedSec / 60).toInt()} min" +
                (if (byHand) ", stopped by hand" else "") + (done.problem?.let { " ($it)" } ?: ""))
            synchronized(lock) { jobs.remove(rec.id); stopRequested.remove(rec.id) }
            stopServiceIfIdle()
            // Stopped by hand before anything came in: not a failure to try again later.
            if (!(byHand && done.status == RecordingStatus.FAILED)) runCatching { onFinished(done) }
        }
    }

    private fun withUserAgent(headers: Map<String, String>): Map<String, String> =
        if (headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) headers else headers + ("User-Agent" to XtreamClient.DEFAULT_UA)

    private fun currentStop(id: String): Long = _recordings.value.firstOrNull { it.id == id }?.stopAtMs ?: 0L

    /** Shows what's going wrong while it's still recording (Recordings shows it under the title). */
    private fun noteProblem(rec: LiveTvRecording, problem: String?): LiveTvRecording {
        val latest = _recordings.value.firstOrNull { it.id == rec.id } ?: rec
        if (problem != null && problem != latest.problem) com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Recording \"${latest.title}\": $problem")
        val r = latest.copy(problem = problem)
        update(r)
        return r
    }

    private fun progress(rec: LiveTvRecording, durationSec: Double, size: Long): LiveTvRecording {
        val latest = _recordings.value.firstOrNull { it.id == rec.id } ?: rec
        val r = latest.copy(durationSec = durationSec, sizeBytes = size, problem = if (durationSec > latest.durationSec) null else latest.problem)
        save(r); update(r)
        return r
    }

    private val STREAM_INF = Regex("""#EXT-X-STREAM-INF""")
    private val BANDWIDTH = Regex("""BANDWIDTH=(\d+)""")
    private val MEDIA_SEQUENCE = Regex("""#EXT-X-MEDIA-SEQUENCE:(\d+)""")
    private val TARGET_DURATION = Regex("""#EXT-X-TARGETDURATION:(\d+)""")
    private val MAP_URI = Regex("""#EXT-X-MAP:URI="([^"]+)"""")

    /**
     * HLS channel: saves each piece as it appears, appended to one file: a live channel from its
     * newest pieces (a short lead-in, not its whole look-back window, which can be hours), a
     * catch-up show all of it. Returns a problem, or null. [canGiveUp]: there's a TS link to
     * switch to, so a catch-up replay that has saved nothing after [HLS_GIVE_UP_MS] stops with
     * [HLS_SENT_NOTHING].
     */
    private suspend fun recordHls(
        rec: LiveTvRecording,
        url: String,
        headers: Map<String, String>,
        finite: Boolean,
        canGiveUp: Boolean = false,
        refresh: (suspend () -> LivePlayRequest)? = null,
        initialMediaPolicy: com.nuvio.app.features.livetv.stalker.StalkerMediaPolicy? = null,
        initialPlaylist: Pair<String, String>? = null,
        onProgress: (Double, Long) -> Unit,
    ): String? {
        val began = LiveTvClock.nowMs()
        var total = 0.0
        fun nothingYet() = canGiveUp && total <= 0.0 && LiveTvClock.nowMs() - began > HLS_GIVE_UP_MS
        var hdrs = headers
        var mediaPolicy = initialMediaPolicy
        var refreshNeeded = false
        var mediaUrl = url
        suspend fun checkedPlaylist(): Pair<String, String> {
            RecordingDocumentCapturePlatform.check(rec.dir)
            return RecordingPlatform.fetchTextAt(mediaUrl, hdrs, mediaPolicy)
        }
        var text = (initialPlaylist ?: checkedPlaylist()).let { (t, at) -> mediaUrl = at; t }
        if (!text.removePrefix("\uFEFF").trimStart().startsWith("#EXTM3U")) return "The provider returned an invalid HLS playlist"
        if (STREAM_INF.containsMatchIn(text)) {
            mediaUrl = resolve(mediaUrl, pickVariant(text) ?: return "This channel's stream couldn't be read")
            text = checkedPlaylist().let { (t, at) -> mediaUrl = at; t }
        }
        if (text.contains("#EXT-X-KEY") && !text.contains("METHOD=NONE")) return "This channel is encrypted and can't be recorded"
        var path = filePath(rec)
        var lastSeq = -1L
        var target = 6
        var problem: String? = null
        var mapDone = false
        var shownAt = LiveTvClock.nowMs()
        while (scope.isActive && !stopping(rec.id) && LiveTvClock.nowMs() < currentStop(rec.id)) {
            RecordingDocumentCapturePlatform.check(rec.dir)
            if (nothingYet()) return HLS_SENT_NOTHING
            val lines = text.lines()
            var seq = MEDIA_SEQUENCE.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            target = TARGET_DURATION.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: target
            // A live channel (first time, or after a reconnect): start a short lead-in before its
            // newest piece, the way players do, instead of at the start of its look-back window.
            if (!finite && lastSeq < 0) lastSeq = liveStartSeq(text, seq, target)
            if (!mapDone) {
                val m = MAP_URI.find(text)?.groupValues?.get(1)
                if (m == null) mapDone = true
                else {
                    // Fragmented MP4: the init part first, then the pieces, all in one .mp4.
                    path = rec.dir + "/recording.mp4"
                    val withMp4 = (_recordings.value.firstOrNull { it.id == rec.id } ?: rec).copy(fileName = "recording.mp4")
                    save(withMp4); update(withMp4)
                    for (t in 1..3) {
                        mapDone = runCatching {
                            RecordingPlatform.download(resolve(mediaUrl, m), hdrs, path, append = false, shouldStop = { false }, mediaPolicy = mediaPolicy) {}
                        }.isSuccess && RecordingPlatform.fileSize(path) > 0
                        if (mapDone || stopping(rec.id)) break
                        if (t < 3) delay(1_000L * t)
                    }
                    // Without its start piece nothing saved after it can play: save nothing yet
                    // and try again on the next read of the channel's list.
                }
            }
            var dur = 0.0
            if (mapDone) for (l in lines) {
                when {
                    l.startsWith("#EXTINF:") -> dur = l.removePrefix("#EXTINF:").substringBefore(',').toDoubleOrNull() ?: target.toDouble()
                    l.isNotBlank() && !l.startsWith("#") -> {
                        if (seq > lastSeq) {
                            var failure: String? = null
                            var tries = 0
                            while (true) {
                                val sizeBefore = RecordingPlatform.fileSize(path)
                                failure = try {
                                    // A stop (or an HLS replay that's sent nothing) cuts a piece part way
                                    // instead of waiting for it: some providers send a whole show as one
                                    // long piece, at viewing speed. What came in of it is kept.
                                    RecordingPlatform.download(resolve(mediaUrl, l), hdrs, path, append = sizeBefore > 0, shouldStop = { stopping(rec.id) || nothingYet() }, mediaPolicy = mediaPolicy) {}
                                    null
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: RecordingHttpError) {
                                    "The provider answered HTTP ${e.code} for the video pieces"
                                } catch (e: Exception) {
                                    if (refresh != null) "The provider stream disconnected" else e.message ?: "unknown error"
                                }
                                // A catch-up show's list has every piece at once and isn't read again:
                                // a piece that failed before any of it was saved gets a few more tries.
                                if (failure == null || !finite || ++tries >= 3 || stopping(rec.id) ||
                                    RecordingPlatform.fileSize(path) != sizeBefore) break
                                delay(1_000L * tries)
                            }
                            if (failure == null) {
                                total += dur
                                lastSeq = seq
                                // The saved part shows as it comes in, not only once the whole list is done.
                                if (finite && LiveTvClock.nowMs() - shownAt > 5_000) {
                                    shownAt = LiveTvClock.nowMs()
                                    onProgress(total, RecordingPlatform.dirSize(rec.dir))
                                }
                            } else if (total <= 0.0 || refresh != null) {
                                problem = failure
                                noteProblem(rec, failure) // kept even if a stop cancels this loop
                            }
                            if (failure != null && refresh != null) refreshNeeded = true
                        }
                        seq++
                    }
                }
            }
            if (nothingYet()) return HLS_SENT_NOTHING
            onProgress(total, RecordingPlatform.dirSize(rec.dir))
            if (!ensureSpace(protect = rec.id)) return "Storage ran out, so it stopped early"
            if (finite && refresh != null && refreshNeeded)
                return "The provider archive was interrupted; the saved recording is incomplete"
            // A finished playlist (a catch-up show): everything's saved.
            if (finite && mapDone && text.contains("#EXT-X-ENDLIST")) break
            delay((target * 1000L / 2).coerceIn(1_000L, 6_000L))
            text = try {
                if (refreshNeeded && refresh != null) {
                    RecordingDocumentCapturePlatform.check(rec.dir)
                    val renewed = refresh()
                    mediaUrl = renewed.url; hdrs = withUserAgent(renewed.headers); mediaPolicy = renewed.mediaPolicy
                    var renewedText = checkedPlaylist().let { (t, at) -> mediaUrl = at; t }
                    if (STREAM_INF.containsMatchIn(renewedText)) {
                        mediaUrl = resolve(mediaUrl, pickVariant(renewedText) ?: return "This channel's stream couldn't be read")
                        renewedText = checkedPlaylist().let { (t, at) -> mediaUrl = at; t }
                    }
                    if (renewedText.contains("#EXT-X-KEY") && !renewedText.contains("METHOD=NONE"))
                        return "This channel is encrypted and can't be recorded"
                    refreshNeeded = false
                    renewedText
                } else checkedPlaylist().let { (t, at) -> mediaUrl = at; t }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = if (refresh != null) "The provider stream disconnected; it reconnected where it could" else "The connection dropped (${e.message ?: "unknown error"}); it reconnected where it could"
                if (refresh != null) refreshNeeded = true
                // A live channel's list moves on while it's away, so it starts again at the newest
                // pieces. A catch-up show's list is the same one: carry on from the last piece.
                if (!finite) lastSeq = -1L
                delay(3_000)
                continue
            }
        }
        return problem
    }

    /**
     * The variant of a master playlist to save: the best quality (as before), but one with its
     * sound inside its pieces when the channel offers both kinds. Channels that send their sound
     * as a separate stream (ARD, ZDF…) would otherwise save picture only, since a recording here
     * is one file.
     */
    private fun pickVariant(master: String): String? {
        val lines = master.lines().map { it.trim() }
        // Sound groups whose chosen sound has its own link (a separate stream).
        val separate = lines.filter { it.startsWith("#EXT-X-MEDIA:") && attr(it, "TYPE") == "AUDIO" && attr(it, "URI") != null }
            .mapNotNull { attr(it, "GROUP-ID") }.toSet()
        data class Variant(val bw: Long, val uri: String, val ownSound: Boolean)
        val variants = lines.mapIndexedNotNull { i, l ->
            if (!l.startsWith("#EXT-X-STREAM-INF")) return@mapIndexedNotNull null
            val uri = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") } ?: return@mapIndexedNotNull null
            val bw = BANDWIDTH.find(l)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            Variant(bw, uri, attr(l, "AUDIO")?.let { it !in separate } ?: true)
        }
        val pool = variants.filter { it.ownSound }.ifEmpty { variants }
        return pool.maxByOrNull { it.bw }?.uri
    }

    private fun attr(line: String, name: String): String? =
        Regex("""(?:^|[,:])$name=("([^"]*)"|[^,]*)""").find(line)?.let { m -> m.groupValues[2].ifEmpty { m.groupValues[1] } }?.takeIf { it.isNotEmpty() }

    /** The sequence number just before the first piece to save of a live list: about [LIVE_LEAD_MS] before its newest piece. */
    private fun liveStartSeq(text: String, firstSeq: Long, target: Int): Long {
        val durs = ArrayList<Double>()
        var dur = target.toDouble()
        for (raw in text.lines()) {
            val l = raw.trim()
            when {
                l.startsWith("#EXTINF:") -> dur = l.removePrefix("#EXTINF:").substringBefore(',').toDoubleOrNull() ?: target.toDouble()
                l.isNotEmpty() && !l.startsWith("#") -> { durs += dur; dur = target.toDouble() }
            }
        }
        if (durs.isEmpty()) return firstSeq - 1
        var acc = 0.0
        var i = durs.size
        while (i > 0 && acc * 1000 < LIVE_LEAD_MS) { i--; acc += durs[i] }
        return firstSeq + i.coerceIn(0, durs.size - 1) - 1
    }

    private fun resolve(base: String, ref: String): String {
        if (ref.startsWith("http://", true) || ref.startsWith("https://", true)) return ref
        val noQuery = base.substringBefore('?')
        if (ref.startsWith("/")) {
            val schemeEnd = noQuery.indexOf("://") + 3
            val hostEnd = noQuery.indexOf('/', schemeEnd).let { if (it < 0) noQuery.length else it }
            return noQuery.substring(0, hostEnd) + ref
        }
        return noQuery.substringBeforeLast('/') + "/" + ref
    }

    // ------------------------------------------------------------------ list and files

    private fun save(rec: LiveTvRecording): Boolean = runCatching {
        RecordingPlatform.writeText(rec.dir + "/info.json", rec.toJson().toString())
        if (rec.dir.startsWith("doc-")) {
            val stored = RecordingPlatform.readText(rec.dir + "/info.json")?.let { parseObject(it) }
                ?: error("Recording metadata could not be verified")
            check(stored["id"] == kotlinx.serialization.json.JsonPrimitive(rec.id) &&
                stored["status"] == kotlinx.serialization.json.JsonPrimitive(rec.status.name) &&
                stored["fileName"] == kotlinx.serialization.json.JsonPrimitive(rec.fileName))
        }
    }.isSuccess

    private fun update(rec: LiveTvRecording) {
        synchronized(lock) {
            val list = _recordings.value.filterNot { it.id == rec.id } + rec
            _recordings.value = list.sortedByDescending { it.startedAtMs }
        }
    }

    /**
     * Makes sure there's room to keep recording: below 500 MB free, either deletes the oldest
     * finished recordings (if set to) or says no. [protect]: never deleted.
     */
    private fun ensureSpace(protect: String, directory: String? = null): Boolean {
        val location = directory ?: _recordings.value.firstOrNull { it.id == protect }?.dir ?: RecordingPlatform.recordingsRoot()
        fun free() = runCatching { RecordingPlatform.usableSpaceAt(location) }.getOrDefault(0L)
        if (free() >= MIN_FREE) return true
        if (settings().recordingSpaceRule != "DELETE_OLDEST") return false
        val oldest = _recordings.value.filter { it.status == RecordingStatus.DONE && !it.keepForever && it.id != protect && !RecordingOptimization.pending(it) &&
            VideoPlaying.open.value == 0 && !NetworkUploads.isPending(it) &&
            !RecordingRetention.protectsPlayback(it, RecordingPlatform.readText("${it.dir}/${RecordingRetention.PLAYBACK_FILE}")) &&
            !RecordingMoves.protects(it.id) && !RecordingCommercialDetection.protects(it.id) && RecordingPlatform.ownsRecordingDirectory(it.dir, it.id) &&
            RecordingPlatform.sameRecordingStorage(it.dir, location) }.sortedBy { it.startedAtMs }
        for (r in oldest) {
            if (free() >= MIN_FREE) break
            fun admitted() = !stopping(protect) && VideoPlaying.open.value == 0 &&
                _recordings.value.any { it === r && !it.keepForever && it.status == RecordingStatus.DONE } &&
                !NetworkUploads.isPending(r) && !RecordingOptimization.pending(r) && !RecordingMoves.protects(r.id) &&
                !RecordingCommercialDetection.protects(r.id)
            val deleted = runCatching {
                if (!admitted()) false
                else if (r.dir.startsWith("doc-")) RecordingDocumentStateAccess.deleteAutomatic(r, ::admitted)
                else { RecordingPlatform.deleteDir(r.dir); !RecordingPlatform.exists("${r.dir}/info.json") }
            }.getOrDefault(false)
            if (deleted) {
                _recordings.value = _recordings.value.filterNot { it === r }
                RecordingNotices.show("Storage is low: deleted the oldest recording, \"${r.title}\"")
            }
        }
        return free() >= MIN_FREE
    }

    /** Reads the recording folders. Ones that were still recording when the app closed are finished off. */
    private suspend fun load() = withContext(Dispatchers.Default) {
        if (!RecordingPlatform.available || RecordingMoves.busy) return@withContext
        // A refresh that started just before a move must not republish its old directory.
        NetworkUploads.withStorageLock {
        if (RecordingMoves.busy) return@withStorageLock
        val out = ArrayList<LiveTvRecording>()
        RecordingPlatform.listRecordingDirs().forEach { d ->
            val info = RecordingPlatform.readText("$d/info.json") ?: return@forEach
            val rec = runCatching { LiveTvRecording.fromJson(parseObject(info), d) }.getOrNull() ?: return@forEach
            if (!RecordingPlatform.ownsRecordingDirectory(d, rec.id)) return@forEach
            val running = synchronized(lock) { jobs.containsKey(rec.id) }
            if (d.startsWith("doc-") && !running && (!RecordingDocumentStateAccess.completed(d) || rec.isRecording)) {
                // A private interrupted journal is never inferred complete from nonzero bytes.
                // Preserve original metadata/parts; imported pending flags cannot activate work.
                out += rec.copy(status = RecordingStatus.FAILED,
                    problem = "The recording folder was interrupted; its written parts were preserved")
            } else if (rec.isRecording && !running) {
                val hasVideo = RecordingPlatform.fileSize("$d/${rec.fileName}") > 0
                val fixed = if (hasVideo) rec.copy(status = RecordingStatus.DONE, endedAtMs = LiveTvClock.nowMs(), sizeBytes = RecordingPlatform.dirSize(d),
                    problem = "The app closed before it finished, so it stops early")
                else rec.copy(status = RecordingStatus.FAILED, problem = "The app closed before anything was recorded")
                com.nuvio.app.features.livetv.model.LiveTvLoadReport.add("Recording \"${rec.title}\": the app closed while it was recording (${fixed.status})")
                save(fixed)
                out += fixed
            } else out += rec
        }
        synchronized(lock) {
            val running = _recordings.value.filter { it.isRecording }
            val previous = _recordings.value.associate { it.id to it.dir }
            val unique = out.groupBy { it.id }.values.map { copies ->
                val first = copies.first()
                val selected = RecordingDocumentStateAccess.selected(first.id, first.startedAtMs,
                    copies.filter { it.startedAtMs == first.startedAtMs }.map { it.dir })
                copies.firstOrNull { it.dir == selected } ?: copies.firstOrNull { it.dir == previous[it.id] } ?: first
            }
            _recordings.value = (unique.filterNot { o -> running.any { it.id == o.id } } + running).sortedByDescending { it.startedAtMs }
        }
        // Finished ones still waiting for the network folder: try again now.
        RecordingOptimization.restore(_recordings.value)
        NetworkUploads.kick(force = true)
        }
    }

    fun refreshStorage(): Job = scope.launch { load() }

    /** Called by the verified platform transaction under the shared storage-work lock. */
    internal fun publishMove(expected: LiveTvRecording, destination: String): Boolean = synchronized(lock) {
        val current = _recordings.value.firstOrNull { it.id == expected.id } ?: return@synchronized false
        if (current != expected || current.status != RecordingStatus.DONE || writers.isNotEmpty() ||
            VideoPlaying.open.value != 0 || !RecordingMoves.publishAllowed(current.id) ||
            !RecordingPlatform.ownsRecordingDirectory(destination, current.id)) return@synchronized false
        _recordings.value = _recordings.value.map { if (it === current) it.copy(dir = destination) else it }
        retentionPlayback.remove(current.id)
        true
    }

    /** Only the transaction's proved intact source can replace its exact unusable publication. */
    internal fun restoreMoveSource(expected: LiveTvRecording, destination: String): Boolean = synchronized(lock) {
        val current = _recordings.value.firstOrNull { it.id == expected.id } ?: return@synchronized false
        if (current != expected.copy(dir = destination) || writers.isNotEmpty() || VideoPlaying.open.value != 0 ||
            !RecordingMoves.publishAllowed(current.id) || !RecordingPlatform.ownsRecordingDirectory(expected.dir, expected.id)) return@synchronized false
        _recordings.value = _recordings.value.map { if (it === current) expected else it }
        retentionPlayback.remove(current.id)
        true
    }

    fun stopServiceIfIdle() {
        val idle = synchronized(lock) { jobs.isEmpty() } || _recordings.value.none { it.isRecording }
        // Still copying a recording to the network folder: keep going in the background.
        if (idle && !NetworkUploads.busy && !RecordingOptimization.busy) RecordingPlatform.keepAlive(false)
    }

    /** A recording copied to the network folder (and listed from there now): off this phone. */
    fun removeCopied(id: String) {
        val rec = synchronized(lock) {
            val current = _recordings.value.firstOrNull { it.id == id && !it.isRecording } ?: return
            _recordings.value = _recordings.value.filterNot { it.id == id }
            retentionPlayback.remove(id)
            current
        }
        runCatching { RecordingPlatform.deleteDir(rec.dir) }
        RecordingOptimization.forget(id)
    }

    /** Publishes a verified metadata replacement, without changing recording/watch identity. */
    internal fun optimized(expected: LiveTvRecording, fileName: String, sizeBytes: Long, commit: () -> Unit): Boolean = synchronized(lock) {
        val current = _recordings.value.firstOrNull { it.id == expected.id && it.dir == expected.dir } ?: return@synchronized false
        if (current.status != RecordingStatus.DONE || current.fileName != expected.fileName || writers.isNotEmpty()) return@synchronized false
        if (!RecordingOptimization.canRun()) return@synchronized false
        commit()
        _recordings.value = _recordings.value.map { if (it === current) it.copy(fileName = fileName, sizeBytes = sizeBytes) else it }
        true
    }

    /** The document backend already acknowledged its exact metadata pointer on IO. This is
     * only a model CAS; no resolver/fsync/native work may execute under this monitor. */
    internal fun optimizedDocument(expected: LiveTvRecording, fileName: String, sizeBytes: Long): Boolean = synchronized(lock) {
        val current = _recordings.value.firstOrNull { it == expected && it.status == RecordingStatus.DONE }
            ?: return@synchronized false
        _recordings.value = _recordings.value.map { if (it === current) it.copy(fileName = fileName, sizeBytes = sizeBytes) else it }
        true
    }

    private const val NO_VIDEO = "The provider answered but sent no video. If you're watching this channel, your provider may only allow one connection at a time"
    private const val NO_VIDEO_SHORT = "no video came back"

    /** A live HLS recording starts this far before now (the newest pieces), not at the channel's look-back start. */
    private const val LIVE_LEAD_MS = 30_000L
    /** A catch-up HLS replay that's saved nothing after this long: switch to the TS link. */
    private const val HLS_GIVE_UP_MS = 20_000L
    private const val HLS_SENT_NOTHING = "The HLS replay sent nothing"

    /** Below this much free space, recording stops (or the oldest recordings make room). */
    private const val MIN_FREE = 500L * 1024 * 1024
}

/** Short messages about recordings: in the app while it's open, and as a notification. */
internal object RecordingNotices {
    private val _current = MutableStateFlow<String?>(null)
    val current: StateFlow<String?> = _current.asStateFlow()

    fun show(text: String) {
        _current.value = text
        runCatching { RecordingPlatform.notify("notice", "Recordings", text) }
    }

    fun clear() { _current.value = null }
}
