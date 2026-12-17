package com.nuvio.app.features.livetv.player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.datasource.DataSource
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.model.LiveTvLoadReport
import com.nuvio.app.features.livetv.sports.probe.LiveChannelProbeLease
import com.nuvio.app.features.player.LiveTimeshiftState
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.livetv_pause_buffer_channel_stopped
import org.jetbrains.compose.resources.getString

/** Owns only this full-screen built-in Live TV source. Unsupported media keeps native controls.
 * No file or provider request is made until a local option actually admits a capture. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AndroidLiveTimeshift(
    context: Context,
    private val player: ExoPlayer,
    private val upstream: DataSource.Factory,
    private val nativeReads: () -> LiveBufferNativeReads,
    private val sourceUrl: String,
    private val headers: Map<String, String>,
    private val continuous: Boolean,
    private val separateAudio: Boolean,
    private val setDirect: (MediaItem, Long?) -> Unit,
    private val setLocal: (File, Boolean, Long) -> Unit,
    private val preferredAudioLanguage: () -> String? = { null },
    private val setLive: ((LiveBufferTsFeed) -> Unit)? = null,
) {
    private val base by lazy { File(context.cacheDir, "live-timeshift") }
    private val profile = LiveTvPreferences.activeProfile.value
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var original: MediaItem? = null
    private var capture: LiveBufferCapture? = null
    private var job: Job? = null
    @Volatile private var generation = 0
    private var local = false
    private var fastLive = false
    private var fastPausePosition: Long? = null
    private var historyFile: File? = null
    private var resumeHistory: Job? = null
    @Volatile private var released = false
    @Volatile private var blocked = false
    @Volatile private var foreground = true
    private var failed = false
    private var desiredPlay = false
    private var restoreOnStop = false
    private var restorePosition: Long? = null
    private var replayResumed = false
    private var stopping = false
    private var pendingNativeRestore = false
    private val catchup get() = LiveTvPlayback.isCatchup(sourceUrl)
    private fun options() = LiveTvPreferences.settings.value.let {
        LiveBufferOptions(it.timeshiftEnabled, it.rewindAlways, it.catchupCache, it.timeshiftMinutes)
    }
    private fun sameSource(): Boolean = !released && !blocked && LiveTvPreferences.activeProfile.value == profile &&
        LiveTvPlayback.bufferChannel(sourceUrl) != null
    private fun eligible(item: MediaItem): Boolean {
        val source = LiveTvPlayback.bufferChannel(sourceUrl) ?: return false
        val mime = item.localConfiguration?.mimeType
        val hls = mime == MimeTypes.APPLICATION_M3U8 || sourceUrl.substringBefore('?').endsWith(".m3u8", true)
        return sameSource() && !separateAudio && source.drm == null && item.localConfiguration?.drmConfiguration == null &&
            sourceUrl.substringBefore(':').lowercase() in setOf("http", "https") && (continuous || catchup) &&
            mime != MimeTypes.APPLICATION_MPD && !sourceUrl.substringBefore('?').endsWith(".mpd", true) &&
            (mime == null || mime == MimeTypes.VIDEO_MP2T || hls) && (!catchup || !hls)
    }

    init {
        if (continuous || catchup) scope.launch {
            LiveTvPreferences.activeProfile.collect { if (it != profile) {
                blocked = true; stopCapture(restore = false); player.stop()
            } }
        }
    }

    fun prepare(item: MediaItem, startPositionMs: Long?, play: Boolean) {
        generation++
        stopCapture(restore = false)
        capture = null
        local = false
        fastLive = false
        fastPausePosition = null
        historyFile = null
        original = item
        pendingNativeRestore = false
        desiredPlay = play
        replayResumed = catchup && (startPositionMs ?: 0) > 0
        // A replay resumed at an arbitrary offset keeps its native transport until its own
        // next launch. The cache must never claim to contain preceding programme material.
        if (!failed && foreground && eligible(item) && (startPositionMs ?: 0) == 0L && options().startsAtTune(continuous, catchup)) {
            begin(leadMs = null)
        } else {
            setDirect(item, startPositionMs)
            player.prepare()
        }
    }

    fun play() {
        desiredPlay = true
        if (fastLive) {
            val current = capture ?: return
            if (current.fastFeed?.bytes?.liveReaderViable == true && player.playerError == null && player.playbackState != androidx.media3.common.Player.STATE_ENDED) {
                current.fastFeed?.bytes?.setPaused(false)
                fastPausePosition = null
                player.playWhenReady = true; player.play()
            } else resumeFastHistory(current)
            return
        }
        if (pendingNativeRestore && sameSource()) restoreNative()
        else if (local || capture == null) { player.playWhenReady = true; player.play() }
    }
    fun pause() {
        desiredPlay = false
        player.pause()
        if (fastLive) {
            if (fastPausePosition == null) fastPausePosition = player.currentPosition.coerceAtLeast(0)
            capture?.fastFeed?.bytes?.setPaused(true)
            return
        }
        val item = original ?: return
        if (capture == null && !failed && foreground && continuous && options().pause && eligible(item)) {
            begin(player.currentLiveOffset.takeIf { it != C.TIME_UNSET && it > 0 })
        }
    }
    fun seekTo(position: Long): Boolean {
        if (fastLive) {
            capture?.let { current -> switchHistory(position + current.trimmedMs, desiredPlay) }
            return true
        }
        if (local) {
            player.seekTo(position.coerceIn(0, player.duration.takeIf { it > 0 } ?: 0))
            return true
        }
        // Ordinary replay/VOD native seek behavior is unchanged. Continuous live has no
        // fabricated timeline when a platform, codec or setting cannot supply a buffer.
        return capture != null || (continuous && !player.isCurrentMediaItemSeekable)
    }
    private fun historyReady(current: LiveBufferCapture) = historyFile != null && current.historyAvailable && current.savedMs - current.trimmedMs >= 2_000
    fun state(): LiveTimeshiftState? = capture?.let {
        if (fastLive) LiveTimeshiftState(false, historyReady(it), fastPausePosition != null)
        else LiveTimeshiftState(!local, local, local && continuous)
    }
    fun goLive(): Boolean {
        if (fastLive) {
            val current = capture ?: return false
            val latest = (current.savedMs - 2_000).coerceAtLeast(current.trimmedMs)
            if (fastPausePosition != null && historyReady(current) && latest > fastPausePosition!!) switchHistory(latest, true)
            else play()
            return true
        }
        if (!local || !continuous) return false
        if (options().rewind) {
            player.seekTo((player.duration - 2_000).coerceAtLeast(0))
            play()
        } else {
            desiredPlay = true
            stopCapture(restore = true)
        }
        return true
    }
    fun snapshot(value: PlayerPlaybackSnapshot): PlayerPlaybackSnapshot {
        val current = capture ?: return value
        if ((continuous && !options().pause) || (!continuous && !options().replay)) stopCapture(restore = true)
        current.playheadMs = (value.positionMs + current.trimmedMs).coerceAtLeast(0)
        if (fastLive) {
            val absolute = fastPausePosition ?: value.positionMs.coerceAtLeast(0)
            val end = maxOf(current.savedMs, absolute)
            return value.copy(positionMs = (absolute - current.trimmedMs).coerceAtLeast(0),
                durationMs = (end - current.trimmedMs).coerceAtLeast(0), isSeekable = historyReady(current))
        }
        return if (local) value.copy(isSeekable = value.durationMs > 0) else value.copy(isLoading = true, isSeekable = false)
    }
    fun setForeground(value: Boolean, play: Boolean? = null) {
        if (play != null) desiredPlay = play
        foreground = value
        if (!value && capture != null) stopCapture(restore = true)
        // Returning to the player starts a fresh window; background time is never captured.
        if (value && capture == null) {
            if (!failed && !replayResumed && original?.let(::eligible) == true && options().startsAtTune(continuous, catchup)) begin(null)
            else if (pendingNativeRestore && sameSource()) restoreNative()
        }
    }
    fun discard() { blocked = true; stopCapture(restore = false) }
    /**
     * Play reached the end of the pause buffer after its channel stopped sending: go back to
     * live and say why. False when this end isn't that (the caller handles it as before).
     */
    fun playedToEnd(): Boolean {
        val current = capture ?: return false
        if (!local || !continuous || !current.stoppedSending) return false
        desiredPlay = true
        stopCapture(restore = true)
        LiveTvLoadReport.add("Pause buffer: the channel stopped sending; back to live")
        scope.launch {
            runCatching { NuvioToastController.show(getString(Res.string.livetv_pause_buffer_channel_stopped)) }
        }
        return true
    }
    fun recoverLocalFailure(): Boolean {
        if (capture == null) return false
        failed = true
        stopCapture(restore = true)
        return true
    }
    fun retry(): Boolean {
        if (capture == null) return false
        desiredPlay = true
        if (local) { player.prepare(); player.playWhenReady = true }
        return true
    }
    fun release() { released = true; stopCapture(restore = false); scope.cancel() }

    private fun switchHistory(absolutePosition: Long, play: Boolean): Boolean {
        val current = capture ?: return false
        val file = historyFile ?: return false
        if (!fastLive || !historyReady(current) || !sameSource() || !foreground) return false
        val position = absolutePosition.coerceIn(current.trimmedMs, (current.savedMs - 1_000).coerceAtLeast(current.trimmedMs)) - current.trimmedMs
        resumeHistory?.cancel(); resumeHistory = null
        current.fastFeed?.bytes?.setPaused(true)
        fastLive = false; fastPausePosition = null
        setLocal(file, true, position)
        local = true
        desiredPlay = play
        player.prepare(); player.playWhenReady = play
        return true
    }

    private fun resumeFastHistory(current: LiveBufferCapture) {
        val position = fastPausePosition ?: player.currentPosition.coerceAtLeast(0)
        resumeHistory?.cancel()
        resumeHistory = scope.launch {
            var waited = 0
            while (capture === current && fastLive && current.historyAvailable &&
                (!historyReady(current) || current.savedMs < position + 1_000) && waited < 15_000) {
                delay(100); waited += 100
            }
            if (capture !== current || !fastLive || !sameSource() || !foreground) return@launch
            resumeHistory = null
            if (!switchHistory(position, true)) { failed = true; stopCapture(restore = true) }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun begin(leadMs: Long?) {
        if (capture != null || !sameSource()) return
        val version = ++generation
        val item = original ?: return
        val mime = item.localConfiguration?.mimeType
        val hls = mime == MimeTypes.APPLICATION_M3U8 || sourceUrl.substringBefore('?').endsWith(".m3u8", true)
        val fast = setLive != null && continuous && !catchup && options().rewind && !hls &&
            !sourceUrl.contains("m3u8", true) && !sourceUrl.substringBefore('?').contains("/hls/", true) &&
            (mime == MimeTypes.VIDEO_MP2T || (mime == null && (sourceUrl.substringBefore('?').endsWith(".ts", true) ||
                sourceUrl.substringAfter('?', "").substringBefore('#').split('&').any { it.equals("output=ts", true) })))
        val language = player.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }?.let { group ->
            (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let { group.getTrackFormat(it).language }
        } ?: preferredAudioLanguage()
        // HLS: saved in the quality being watched, so it keeps up as well as playing did.
        val watching = runCatching { player.videoFormat }.getOrNull()?.let { f ->
            LiveBufferHls.Watching(bitrate = f.bitrate.coerceAtLeast(0), height = f.height.coerceAtLeast(0))
        }?.takeIf { it.bitrate > 0 || it.height > 0 }
        player.stop() // The provider is handed off, never mirrored by a second decoder reader.
        local = false
        restoreOnStop = false
        stopping = false
        pendingNativeRestore = false
        val current = LiveBufferCapture(LiveBufferDisk(base), upstream, sourceUrl, headers, continuous, hls, options(), leadMs, language,
            sourceValid = { sameSource() && foreground && generation == version },
            onReady = { file, ts, start -> withContext(Dispatchers.Main.immediate) {
                if (generation == version && sameSource() && foreground) {
                    if (fast) historyFile = file else {
                        setLocal(file, ts, start)
                        local = true
                        player.prepare()
                        player.playWhenReady = desiredPlay
                    }
                }
            } }, onLive = if (!fast) null else { feed -> withContext(Dispatchers.Main.immediate) {
                if (generation == version && sameSource() && foreground) {
                    fastLive = true
                    fastPausePosition = null
                    setLive?.invoke(feed)
                    player.prepare()
                    player.playWhenReady = desiredPlay
                }
            } })
        current.watching = watching
        capture = current
        // Enter the retirement lifetime even if cancellation wins the IO dispatch race.
        job = scope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
            var failure = false
            LiveChannelProbeLease.beginMediaOpen()
            try {
                // Awaiting a previous check is part of this capture's owned lifetime too.
                LiveChannelProbeLease.awaitClosure()
                nativeReads().closeAll()
                current.run()
                // A completed replay remains seekable until its owner goes away.
                if (!continuous && current.published) kotlinx.coroutines.awaitCancellation()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) { failure = current.valid } finally {
                // Keep the whole retirement non-cancellable. A separate Main cleanup hop
                // could otherwise return to the cancelled producer and skip the later IO
                // deletion because dispatcher return resumes cancellation promptly.
                try { withContext(NonCancellable + Dispatchers.IO) {
                    current.revoke()
                    current.closeConnections()
                    try {
                        withContext(Dispatchers.Main.immediate) {
                            if (capture === current) {
                                capture = null
                                val resume = !released && !blocked && sameSource() && generation == version && (failure || restoreOnStop)
                                if (local || fastLive) player.stop()
                                local = false
                                fastLive = false; fastPausePosition = null; historyFile = null
                                resumeHistory?.cancel(); resumeHistory = null
                                if (failure) failed = true // No retry loop or repeated cache admission for this tune.
                                if (resume) {
                                    if (!foreground && !desiredPlay) pendingNativeRestore = true
                                    else if (foreground && continuous && !failure && !failed && options().startsAtTune(true, false)) begin(null)
                                    else restoreNative()
                                }
                            }
                        }
                    } finally {
                        runCatching { current.deleteOwned() }
                    }
                } } finally { LiveChannelProbeLease.endMediaOpen() }
            }
        }
        scope.launch {
            delay(12_000)
            if (capture === current && !local && current.fastFeed?.receivedBytes != true) { failed = true; stopCapture(restore = true) }
        }
    }

    private fun restoreNative() {
        pendingNativeRestore = false
        original?.let { setDirect(it, restorePosition); player.prepare(); player.playWhenReady = desiredPlay }
    }

    private fun stopCapture(restore: Boolean) {
        val current = capture ?: return
        if (stopping) { if (!restore) restoreOnStop = false; return }
        stopping = true
        restoreOnStop = restore
        resumeHistory?.cancel(); resumeHistory = null
        restorePosition = if (catchup && local) player.currentPosition + current.trimmedMs else null
        if ((restorePosition ?: 0) > 0) replayResumed = true
        current.revoke()
        if (local || fastLive) player.stop()
        job?.cancel()
        // Cancellation alone doesn't interrupt all blocking Java transports. Close on IO;
        // the provider lease is retained until that read has actually unwound.
        CoroutineScope(Dispatchers.IO).launch { current.closeConnections() }
    }
}
