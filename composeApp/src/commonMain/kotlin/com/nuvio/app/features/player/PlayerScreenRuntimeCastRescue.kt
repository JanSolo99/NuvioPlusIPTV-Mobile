package com.nuvio.app.features.player

import co.touchlab.kermit.Logger
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.cast.CastFailure
import com.nuvio.app.features.cast.CastFriendliness
import com.nuvio.app.features.cast.CastMediaSupport
import com.nuvio.app.features.cast.CastState
import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.servers.ServerStreams
import com.nuvio.app.features.streams.StreamItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString

private val rescueLog = Logger.withTag("PlayerCastRescue")

/** Versions of one film or episode tried on the TV after the first, at most. */
private const val CAST_RESCUE_MAX_ATTEMPTS = 3
private const val CAST_RESCUE_POLL_COUNT = 30
private const val CAST_RESCUE_POLL_INTERVAL_MS = 500L

/** How well [stream] should play on a Chromecast; see [CastFriendliness]. */
internal fun castFriendlinessOf(stream: StreamItem): Int = CastFriendliness.score(
    stream.name,
    stream.title,
    stream.description,
    stream.behaviorHints.filename,
    stream.playableDirectUrl?.substringBefore('?')?.substringAfterLast('/'),
)

/**
 * The versions to try on a TV that couldn't play one scoring [failedScore], best first: only
 * ones more likely to play, each copy once, and only ones the TV can be sent. Ties keep the
 * order the sources came in (the user's add-on and quality preferences).
 */
internal fun castRescueCandidates(
    streams: List<StreamItem>,
    failedScore: Int,
    triedKeys: Set<String>,
    failedUrl: String?,
): List<StreamItem> = streams
    .asSequence()
    .filter { it.stalkerStream == null && it.serverTarget == null && it.externalUrl == null && it.ytId == null }
    .filter { stream -> stream.playerSourceIdentityKey()?.let { it !in triedKeys } ?: true }
    .filter { it.playableDirectUrl == null || it.playableDirectUrl != failedUrl }
    .map { it to castFriendlinessOf(it) }
    .filter { (_, score) -> score > failedScore }
    .sortedByDescending { (_, score) -> score }
    .map { (stream, _) -> stream }
    .distinctBy { it.playerSourceIdentityKey() ?: it.playableDirectUrl ?: it.hashCode().toString() }
    .toList()

/**
 * A TV that couldn't play the source (it refused it, or it never got going) gets the version of
 * the film or episode most likely to play there instead: the source list is searched again,
 * versions are ranked by [CastFriendliness], and the best is resolved and sent, resuming where
 * the TV was. Up to [CAST_RESCUE_MAX_ATTEMPTS] versions are tried before the phone takes over.
 *
 * Returns false when there is nothing to try (a live channel, a source with no alternatives),
 * leaving the failure to be shown.
 */
internal fun PlayerScreenRuntime.tryCastRescue(failed: CastState.Failed): Boolean {
    val engine = castEngine ?: return false
    if (failed.failure != CastFailure.Load && failed.failure != CastFailure.Stalled) return false
    val device = failed.device ?: return false
    if (isContinuousLivePlayback || isLiveTv) return false
    if (castRescueAttempts >= CAST_RESCUE_MAX_ATTEMPTS) return false
    val videoId = activeVideoId ?: return false
    if (castRescueJob?.isActive == true) return true

    val failedStream = activeStream
    val failedUrl = castSourceUrl
    failedStream?.playerSourceIdentityKey()?.let(castRescueTriedKeys::add)
    // The name says what the version is; on the first try the phone's player also knows its codecs.
    val failedScore = CastFriendliness.score(
        failedStream?.name, failedStream?.title, failedStream?.description,
        failedStream?.behaviorHints?.filename,
        if (castRescueAttempts == 0) {
            CastFriendliness.mediaInfoText(
                streamMediaInfo.videoCodec, streamMediaInfo.audioCodec, streamMediaInfo.hdr, streamMediaInfo.videoHeight,
            )
        } else {
            null
        },
    )
    val resumeAtMs = lastCastPositionMs ?: 0L
    val season = activeSeasonNumber
    val episode = activeEpisodeNumber

    castRescueDevice = device
    castRescueNote = null
    rescueLog.i { "TV couldn't play the source (${failed.failure}, score $failedScore): looking for one it can" }

    castRescueJob = scope.launch {
        var sent = false
        try {
            castRescueNote = getString(Res.string.cast_rescue_searching)
            PlayerStreamsRepository.loadSources(
                type = contentType ?: parentMetaType,
                videoId = videoId,
                season = season,
                episode = episode,
            )
            // Wait for the search to finish (or enough of it): the best version may come last.
            var polls = 0
            while (polls < CAST_RESCUE_POLL_COUNT) {
                val state = PlayerStreamsRepository.sourceState.value
                if (state.emptyStateReason != null || (!state.isAnyLoading && state.groups.isNotEmpty())) break
                delay(CAST_RESCUE_POLL_INTERVAL_MS)
                polls++
            }
            val candidates = castRescueCandidates(
                streams = PlayerStreamsRepository.sourceState.value.groups.flatMap { it.streams },
                failedScore = failedScore,
                triedKeys = castRescueTriedKeys,
                failedUrl = failedUrl,
            )
            rescueLog.i { "${candidates.size} versions more likely to play on the TV" }
            for (candidate in candidates) {
                if (castRescueAttempts >= CAST_RESCUE_MAX_ATTEMPTS) break
                candidate.playerSourceIdentityKey()?.let(castRescueTriedKeys::add)
                val playable = when (
                    val resolved = DirectDebridPlaybackResolver.resolveToPlayableStream(candidate, season, episode)
                ) {
                    is DirectDebridPlayableResult.Success -> resolved.stream
                    else -> null
                } ?: continue
                val url = playable.playableDirectUrl
                if (url.isNullOrBlank() || url == failedUrl || !CastMediaSupport.isCastableUrl(url)) continue
                if (ServerStreams.isServerSourceId(playable.addonId)) continue

                castRescueAttempts++
                rescueLog.i { "Sending ${playable.streamLabel} from ${playable.addonName} (score ${castFriendlinessOf(playable)})" }
                playReplacementSource(playable, url, videoId)
                activeInitialPositionMs = resumeAtMs
                activeInitialProgressFraction = null
                initialSeekApplied = false
                val media = currentCastMedia(startPositionMs = resumeAtMs) ?: continue
                castRescueNote = getString(Res.string.cast_rescue_trying, playable.streamLabel)
                engine.cast(device, media)
                sent = true
                return@launch
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            rescueLog.w(error) { "Looking for another version failed" }
        } finally {
            PlayerStreamsRepository.stopSourcesLoading()
            if (!sent) {
                castRescueDevice = null
                castRescueNote = null
            }
        }
        // Nothing better to send: say why, and the phone takes over.
        rescueLog.w { "No version the TV can play; back to the phone" }
        NuvioToastController.show(getString(Res.string.cast_rescue_none, device.name), durationMillis = 5000L)
        endCastAfterFailure()
    }
    return true
}

/** A cast that won't play: the TV goes back to its idle screen and the phone plays on. */
internal fun PlayerScreenRuntime.endCastAfterFailure() {
    castRescueDevice = null
    castRescueNote = null
    restoreLocalPlaybackAfterCast(lastCastPositionMs, play = true)
    castEngine?.stop()
}

/** Called when the TV plays, or the cast ends on purpose: the next failure starts a fresh search. */
internal fun PlayerScreenRuntime.finishCastRescue(playing: Boolean) {
    castRescueJob?.cancel()
    castRescueJob = null
    if (playing && castRescueDevice != null) {
        val label = activeStreamTitle.takeIf { it.isNotBlank() }
        rescueLog.i { "TV is playing the replacement version" }
        label?.let { showCastToast(Res.string.cast_rescue_playing, it) }
    }
    castRescueDevice = null
    castRescueNote = null
    if (!playing) {
        castRescueAttempts = 0
        castRescueTriedKeys.clear()
    }
}
