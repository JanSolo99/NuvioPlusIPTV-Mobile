package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import co.touchlab.kermit.Logger
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.cast.CastAudio
import com.nuvio.app.features.cast.CastDevice
import com.nuvio.app.features.cast.CastFailure
import com.nuvio.app.features.cast.CastMedia
import com.nuvio.app.features.cast.CastMediaSupport
import com.nuvio.app.features.cast.CastState
import com.nuvio.app.features.cast.CastSubtitle
import com.nuvio.app.features.cast.CastTrackSelection
import com.nuvio.app.features.cast.CastVideoHint
import com.nuvio.app.features.cast.isCasting
import com.nuvio.app.features.servers.ServerStreams
import com.nuvio.app.features.tracking.TrackingScrobbleAction
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

private val castLog = Logger.withTag("PlayerCast")

/** The address that actually plays: a torrent's local stream rather than its placeholder. */
internal val PlayerScreenRuntime.castSourceUrl: String?
    get() = if (activeTorrentInfoHash != null) p2pResolvedSourceUrl else activeSourceUrl

/** What the TV would be sent for the source now playing; null when it can't be cast. */
internal fun PlayerScreenRuntime.currentCastMedia(startPositionMs: Long = currentPlaybackPositionMs()): CastMedia? {
    // Portal and server sources need the app's own player; a separate audio file can't be joined on the TV.
    if (activeStalkerMediaPolicy != null || ServerStreams.isServerSourceId(activeProviderAddonId)) return null
    if (!activeSourceAudioUrl.isNullOrBlank()) return null
    val url = castSourceUrl
    if (url == null || !CastMediaSupport.isCastableUrl(url)) return null
    val live = isContinuousLivePlayback
    val season = activeSeasonNumber
    val episode = activeEpisodeNumber
    val episodeLabel = if (season != null && episode != null) {
        buildString {
            append("S").append(season.toString().padStart(2, '0'))
            append("E").append(episode.toString().padStart(2, '0'))
            activeEpisodeTitle?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
        }
    } else {
        null
    }
    return CastMedia(
        url = url,
        title = liveTitleOr(title),
        subtitle = episodeLabel ?: activeStreamTitle.takeIf { it.isNotBlank() && !isLiveTv },
        posterUrl = ((if (isLiveTv) liveLogoOr(logo) else null) ?: poster ?: background)?.takeIf { it.startsWith("http") },
        headers = activeSourceHeaders,
        startPositionMs = if (live) 0L else startPositionMs.coerceAtLeast(0L),
        isLive = live,
        videoHint = if (live || castHoldsPlayback) null else streamMediaInfo.run {
            CastVideoHint(
                playbackSnapshot.durationMs, videoHeight ?: 0, videoFrameRate ?: 0f,
                videoBitrate?.toLong() ?: 0L, hdr.isNotEmpty() || (bitDepth ?: 0) > 8,
            )
        },
        tracks = castTrackSelection(),
    )
}

/** The phone's audio track and subtitle, so the TV plays the same ones. */
private fun PlayerScreenRuntime.castTrackSelection(): CastTrackSelection {
    val audio = audioTracks
    val audioIndex = audio.indexOfFirst { it.index == selectedAudioIndex }
        .takeIf { it >= 0 } ?: audio.indexOfFirst { it.isSelected }
    val selectedAddon = selectedAddonSubtitle
    val addon = (listOfNotNull(selectedAddon) + visibleAddonSubtitles)
        .distinctBy { it.url }.take(MAX_CAST_SUBTITLES)
    val embedded = if (selectedAddon == null) subtitleTracks.firstOrNull { it.index == selectedSubtitleIndex } else null
    return CastTrackSelection(
        audio = audio.map { CastAudio(it.label, it.language) },
        audioIndex = audioIndex,
        subtitles = addon.map { CastSubtitle(it.label ?: it.display, it.language, it.url) },
        subtitleIndex = selectedAddon?.let { selected -> addon.indexOfFirst { it.url == selected.url } } ?: -1,
        captionLanguage = embedded?.language?.takeIf { it.isNotBlank() },
    )
}

/** A TV load request with many sideloaded tracks is slow to answer; the first ones are the useful ones. */
private const val MAX_CAST_SUBTITLES = 30

/** Switches the TV to audio track [index]: the phone repackages the video with it and reloads where the TV was. */
internal fun PlayerScreenRuntime.castSelectAudio(index: Int) {
    val engine = castEngine ?: return
    val active = engine.state.value as? CastState.Active ?: return
    val tracks = active.media.tracks
    if (!active.audioSelectable || index == tracks.audioIndex || index !in tracks.audio.indices) return
    if (active.isBuffering) return
    castLog.i { "Switching cast audio to track ${index + 1} of ${tracks.audio.size} at ${active.positionMs} ms" }
    engine.replaceMedia(
        active.media.copy(
            startPositionMs = active.positionMs,
            startPaused = !active.isPlaying,
            tracks = tracks.switchAudio(index, active.activeCaption, active.captions),
        ),
    )
    saveCastAudioChoice(index)
}

/**
 * Saves the TV's audio track like a pick on the phone, so the next episode and the phone's own player
 * use it too. While casting there is no phone player to refresh [PlayerScreenRuntime.audioTracks], so
 * it is still the list the cast was started with and [index] is a position in it.
 */
internal fun PlayerScreenRuntime.saveCastAudioChoice(index: Int) {
    val track = audioTracks.getOrNull(index) ?: return
    selectedAudioIndex = track.index
    persistAudioPreference(track)
}

internal fun PlayerScreenRuntime.showCastToast(message: StringResource, vararg args: Any) {
    scope.launch { NuvioToastController.show(getString(message, *args)) }
}

/** The player's Cast button. */
internal fun PlayerScreenRuntime.openCastPanel() {
    val engine = castEngine ?: return
    // A watch party keeps the phone's own player in step with the others.
    if (!engine.state.value.isCasting && isPartySynced) {
        showCastToast(Res.string.cast_party_active)
        return
    }
    if (!engine.state.value.isCasting && currentCastMedia() == null) {
        showCastToast(Res.string.cast_source_not_castable)
        return
    }
    showCastPanel = true
    controlsVisible = true
}

internal fun PlayerScreenRuntime.castTo(device: CastDevice) {
    val engine = castEngine ?: return
    val media = currentCastMedia()
    if (media == null) {
        showCastToast(Res.string.cast_source_not_castable)
        return
    }
    showCastPanel = false
    finishCastRescue(playing = false)
    castLog.i {
        "Cast ${if (media.isLive) "live" else "from ${media.startPositionMs} ms"} to ${device.name} (${device.protocol}); " +
            "source ${media.mimeType}, ${streamMediaInfo.videoCodec ?: "?"} ${streamMediaInfo.videoHeight ?: "?"}p / " +
            "${streamMediaInfo.audioCodec ?: "?"}, version score ${activeStream?.let(::castFriendlinessOf) ?: "?"}"
    }
    releaseLocalPlaybackForCast(media)
    engine.cast(device, media)
}

/**
 * Hands playback to the TV: notes where the phone was, then releases its player so it stops
 * decoding and drops its connection (many IPTV providers allow only one at a time).
 */
internal fun PlayerScreenRuntime.releaseLocalPlaybackForCast(media: CastMedia) {
    if (castHoldsPlayback) return
    flushWatchProgress(TrackingScrobbleAction.PAUSE)
    cancelLiveEndReconnect()
    if (!media.isLive && initialSeekApplied) {
        activeInitialPositionMs = media.startPositionMs
        activeInitialProgressFraction = null
    }
    lastCastPositionMs = media.startPositionMs.takeIf { !media.isLive }
    shouldPlay = false
    playerController?.discardLiveTimeshift()
    playerController?.pause()
    castHoldsPlayback = true
    playerController = null
    playerControllerSourceUrl = null
    playbackSnapshot = playbackSnapshot.copy(isPlaying = false, isLoading = false)
}

/** Brings the phone's player back, at [resumeAtMs] for a film or episode (live just rejoins). */
internal fun PlayerScreenRuntime.restoreLocalPlaybackAfterCast(resumeAtMs: Long?, play: Boolean) {
    if (!castHoldsPlayback) return
    val live = isContinuousLivePlayback
    if (live) {
        activeInitialPositionMs = 0L
    } else if (resumeAtMs != null && resumeAtMs > 0L) {
        activeInitialPositionMs = resumeAtMs
        activeInitialProgressFraction = null
        initialSeekApplied = false
    } else if (activeInitialPositionMs > 0L) {
        initialSeekApplied = false
    }
    castLog.i { "Back on the phone${if (!live && resumeAtMs != null) " at $resumeAtMs ms" else ""}${if (play) "" else ", paused"}" }
    playbackSnapshot = PlayerPlaybackSnapshot()
    shouldPlay = play
    // The phone gets a new player, which starts on the file's default audio: apply the saved choice again.
    if (!live) {
        trackPreferenceRestoreApplied = false
        preferredAudioSelectionApplied = false
        isUserExplicitAudioSelection = false
    }
    castHoldsPlayback = false
    controlsVisible = true
}

/** Ends the cast and carries on playing on the phone from where the TV was. */
internal fun PlayerScreenRuntime.stopCasting() {
    val engine = castEngine ?: return
    val resumeAtMs = (engine.state.value as? CastState.Active)
        ?.takeIf { !it.media.isLive && it.positionMs > 0L }
        ?.positionMs
        ?: lastCastPositionMs
    // Stopped while a stand-in version was still being tried: the phone gets back the user's pick.
    if (castRescueDevice != null) restoreOriginalCastSource()
    finishCastRescue(playing = false)
    engine.stop()
    showCastPanel = false
    restoreLocalPlaybackAfterCast(resumeAtMs, play = true)
}

internal fun PlayerScreenRuntime.toggleCastPlayback() {
    val engine = castEngine ?: return
    val active = engine.state.value as? CastState.Active ?: return
    if (active.isPlaying) engine.pause() else engine.play()
}

/**
 * Follows source and channel changes to the TV, reports failures (and brings the phone back),
 * notices a cast ended from the TV's side, and ends the cast when the player closes.
 */
@Composable
internal fun PlayerScreenRuntime.CastRuntimeEffects() {
    val engine = castEngine ?: return
    // Only changes of kind recompose here, not the TV's position every second.
    val casting by remember(engine) { engine.state.map { it.isCasting }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(engine.state.value.isCasting)
    val failure by remember(engine) { engine.state.map { it as? CastState.Failed }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(null)

    LaunchedEffect(engine) {
        engine.state.collect { state ->
            if (state is CastState.Active && !state.media.isLive) lastCastPositionMs = state.positionMs
        }
    }

    // A replacement version that plays ends the search for one.
    val tvPlaying by remember(engine) {
        engine.state.map { it is CastState.Active && it.isPlaying && !it.isBuffering }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(false)
    LaunchedEffect(tvPlaying) {
        if (tvPlaying && castRescueDevice != null) finishCastRescue(playing = true)
    }

    // A new source or channel picked on the phone goes to the TV.
    LaunchedEffect(castSourceUrl, casting) {
        if (!casting) return@LaunchedEffect
        val sending = when (val state = engine.state.value) {
            is CastState.Active -> state.media
            else -> return@LaunchedEffect
        }
        if (sending.url == castSourceUrl) return@LaunchedEffect
        val media = currentCastMedia(startPositionMs = 0L)
        if (media != null) {
            castLog.i { "Source changed while casting; sending the new one" }
            engine.replaceMedia(media)
        } else {
            showCastToast(Res.string.cast_source_not_castable)
            stopCasting()
        }
    }

    LaunchedEffect(failure) {
        val failed = failure ?: return@LaunchedEffect
        castLog.w { "Cast failed (${failed.failure}): ${failed.detail}" }
        // A version the TV can play may be among the other sources: try that before giving up.
        val rescuing = tryCastRescue(failed)
        engine.clearFailure()
        if (rescuing) return@LaunchedEffect
        val name = failed.device?.name ?: getString(Res.string.cast_unknown_device)
        val message = when (failed.failure) {
            CastFailure.Connection -> Res.string.cast_failed_connection
            CastFailure.Load -> Res.string.cast_failed_load
            CastFailure.Stalled -> Res.string.cast_failed_stalled
            CastFailure.Lost -> Res.string.cast_failed_lost
        }
        NuvioToastController.show(getString(message, name), durationMillis = 5000L)
        endCastAfterFailure()
    }

    // Ended on the TV's side (its remote, another phone): the phone takes over, paused.
    LaunchedEffect(casting) {
        if (!casting && castHoldsPlayback && engine.state.value !is CastState.Failed && castRescueDevice == null) {
            showCastToast(Res.string.cast_ended_on_tv)
            restoreLocalPlaybackAfterCast(lastCastPositionMs, play = false)
        }
    }

    LaunchedEffect(showCastPanel) {
        if (showCastPanel) engine.startDiscovery() else engine.stopDiscovery()
    }

    DisposableEffect(engine) {
        onDispose {
            castRescueJob?.cancel()
            engine.stopDiscovery()
            if (engine.state.value.isCasting) engine.stop()
        }
    }
}
