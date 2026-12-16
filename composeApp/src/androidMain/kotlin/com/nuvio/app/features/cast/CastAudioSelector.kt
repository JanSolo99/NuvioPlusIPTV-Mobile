package com.nuvio.app.features.cast

import android.content.Context
import android.util.Pair
import androidx.media3.common.C
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.ExoTrackSelection

/** Transformer normally picks the highest bitrate track, which can be a different dub.
 * Resolve the phone selection against the actual groups on every export, including seeks. */
internal class CastAudioSelector(context: Context, private val choice: CastTrackSelection) :
    DefaultTrackSelector(context) {
    init {
        setParameters(buildUponParameters().setForceHighestSupportedBitrate(true)
            .setConstrainAudioChannelCountToDeviceCapabilities(false))
    }

    override fun selectAudioTrack(
        mappedTrackInfo: MappedTrackInfo,
        rendererFormatSupports: Array<Array<IntArray>>,
        rendererMixedMimeTypeAdaptationSupports: IntArray,
        params: Parameters,
    ): Pair<ExoTrackSelection.Definition, Int>? {
        for (renderer in 0 until mappedTrackInfo.rendererCount) {
            if (mappedTrackInfo.getRendererType(renderer) != C.TRACK_TYPE_AUDIO) continue
            val groups = mappedTrackInfo.getTrackGroups(renderer)
            val index = choice.matchAudio(List(groups.length) { groups[it].getFormat(0).language })
            if (index >= 0) return Pair(ExoTrackSelection.Definition(groups[index], 0), renderer)
        }
        return super.selectAudioTrack(mappedTrackInfo, rendererFormatSupports, rendererMixedMimeTypeAdaptationSupports, params)
    }
}
