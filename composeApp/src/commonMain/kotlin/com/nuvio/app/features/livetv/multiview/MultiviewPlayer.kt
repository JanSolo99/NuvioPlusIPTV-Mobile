package com.nuvio.app.features.livetv.multiview

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.nuvio.app.features.livetv.model.LiveChannel
import kotlinx.coroutines.flow.StateFlow

/** Native pane playback is currently available on Android only. */
expect val isMultiviewSupported: Boolean

/** A pane owns its decoder and connection. Implementations start muted and release idempotently. */
interface MultiviewPlayer {
    val state: StateFlow<MultiviewTileState>
    fun play(channel: LiveChannel)
    fun setMuted(muted: Boolean)
    fun setPaused(paused: Boolean)
    /** The pane is shown full size (expanded): an HDR picture can then use the phone's video window. */
    fun setExpanded(expanded: Boolean) {}
    fun release()
    suspend fun releaseAndJoin() = release()
}

data class MultiviewTileState(
    val isLoading: Boolean = false,
    val isPlaying: Boolean = false,
    /** Only a fixed, credential-free description may cross this boundary. */
    val error: String? = null,
    /** The stream dropped and is being reconnected (no spinner; a quiet mark if it takes a while). */
    val isReconnecting: Boolean = false,
    /** The channel itself wouldn't play (not a pause for a call or another app): a backup may be tried. */
    val failed: Boolean = false,
    val hasRenderedVideoFrame: Boolean = false,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val videoFrameRate: Float = 0f,
)

@Composable
expect fun rememberMultiviewPlayer(
    mayPlayChannel: ((LiveChannel) -> Boolean)? = null,
    beforePrepare: (suspend (LiveChannel) -> Boolean)? = null,
): MultiviewPlayer

@Composable
expect fun PlatformMultiviewSurface(player: MultiviewPlayer, modifier: Modifier = Modifier)
