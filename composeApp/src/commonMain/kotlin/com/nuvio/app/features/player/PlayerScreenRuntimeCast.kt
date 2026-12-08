package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.cast.CastDevice
import com.nuvio.app.features.cast.CastFailure
import com.nuvio.app.features.cast.CastMedia
import com.nuvio.app.features.cast.CastMediaSupport
import com.nuvio.app.features.cast.CastState
import com.nuvio.app.features.cast.isCasting
import com.nuvio.app.features.servers.ServerStreams
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString

/** What the TV would be sent for the source now playing; null when the source only plays on the phone. */
internal fun PlayerScreenRuntime.currentCastMedia(startPositionMs: Long = currentPlaybackPositionMs()): CastMedia? {
    val url = activeSourceUrl
    if (activeStalkerMediaPolicy != null || ServerStreams.isServerSourceId(activeProviderAddonId)) return null
    // Torrents play from the phone; a separate audio file can't be joined on the TV.
    if (activeTorrentInfoHash != null || !activeSourceAudioUrl.isNullOrBlank()) return null
    if (!CastMediaSupport.isCastableUrl(url)) return null
    val live = isContinuousLivePlayback
    val episodeLabel = if (activeSeasonNumber != null && activeEpisodeNumber != null) {
        buildString {
            append("S").append(activeSeasonNumber.toString().padStart(2, '0'))
            append("E").append(activeEpisodeNumber.toString().padStart(2, '0'))
            activeEpisodeTitle?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
        }
    } else {
        null
    }
    return CastMedia(
        url = url,
        title = liveTitleOr(title),
        subtitle = episodeLabel ?: activeStreamTitle.takeIf { it.isNotBlank() && !isLiveTv },
        posterUrl = (if (isLiveTv) liveLogoOr(logo) else null) ?: poster ?: background,
        headers = activeSourceHeaders,
        startPositionMs = if (live) 0L else startPositionMs.coerceAtLeast(0L),
        isLive = live,
    )
}

internal fun PlayerScreenRuntime.showCastToast(message: org.jetbrains.compose.resources.StringResource, vararg args: Any) {
    scope.launch { NuvioToastController.show(getString(message, *args)) }
}

/** The player's Cast button. */
internal fun PlayerScreenRuntime.openCastPanel() {
    val engine = castEngine ?: return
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
    pauseLocalPlaybackForCast()
    engine.cast(device, media)
}

internal fun PlayerScreenRuntime.pauseLocalPlaybackForCast() {
    shouldPlay = false
    playerController?.pause()
}

/** Ends the cast and carries on playing on the phone from where the TV was. */
internal fun PlayerScreenRuntime.stopCasting() {
    val engine = castEngine ?: return
    val resumeAtMs = (engine.state.value as? CastState.Active)
        ?.takeIf { !it.media.isLive && it.positionMs > 0L }
        ?.positionMs
    engine.stop()
    showCastPanel = false
    resumeLocalPlaybackAfterCast(resumeAtMs)
}

private fun PlayerScreenRuntime.resumeLocalPlaybackAfterCast(resumeAtMs: Long?) {
    if (resumeAtMs != null) playerController?.seekTo(resumeAtMs)
    shouldPlay = true
    playerController?.play()
    controlsVisible = true
}

internal fun PlayerScreenRuntime.toggleCastPlayback() {
    val engine = castEngine ?: return
    val active = engine.state.value as? CastState.Active ?: return
    if (active.isPlaying) engine.pause() else engine.play()
}

/**
 * Keeps the phone quiet while the TV plays, follows source and channel changes to the TV, reports
 * failures, and ends the cast when the player closes.
 */
@Composable
internal fun PlayerScreenRuntime.CastRuntimeEffects() {
    val engine = castEngine ?: return
    val castState by engine.state.collectAsStateWithLifecycle()
    val casting = castState.isCasting

    LaunchedEffect(casting, playerController) {
        if (casting) pauseLocalPlaybackForCast()
    }

    // A new source or channel picked on the phone goes to the TV.
    LaunchedEffect(activeSourceUrl, casting) {
        val active = engine.state.value as? CastState.Active ?: return@LaunchedEffect
        if (active.media.url == activeSourceUrl) return@LaunchedEffect
        val media = currentCastMedia(startPositionMs = 0L)
        if (media != null) {
            engine.replaceMedia(media)
        } else {
            showCastToast(Res.string.cast_source_not_castable)
            stopCasting()
        }
    }

    LaunchedEffect(castState) {
        val failed = castState as? CastState.Failed ?: return@LaunchedEffect
        val name = failed.device?.name ?: getString(Res.string.cast_unknown_device)
        val message = when (failed.failure) {
            CastFailure.Connection -> Res.string.cast_failed_connection
            CastFailure.Load -> Res.string.cast_failed_load
            CastFailure.Lost -> Res.string.cast_failed_lost
        }
        NuvioToastController.show(getString(message, name), durationMillis = 4000L)
        engine.clearFailure()
        resumeLocalPlaybackAfterCast(resumeAtMs = null)
    }

    LaunchedEffect(showCastPanel) {
        if (showCastPanel) engine.startDiscovery() else engine.stopDiscovery()
    }

    val currentEngine by rememberUpdatedState(engine)
    DisposableEffect(Unit) {
        onDispose {
            currentEngine.stopDiscovery()
            if (currentEngine.state.value.isCasting) currentEngine.stop()
        }
    }
}
