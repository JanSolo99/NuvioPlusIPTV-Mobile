package com.nuvio.app.features.cast

import com.nuvio.app.features.player.PlayerSubtitleCueParser
import com.nuvio.app.features.player.SubtitleLanguageMatching

data class CastAudio(val label: String, val language: String?)
data class CastCaption(val id: Long, val label: String, val language: String?)
class CastSubtitle(val label: String, val language: String, val url: String)

/** Audio ordinals refer to audio tracks only. MPV IDs and Cast receiver IDs are unrelated. */
data class CastTrackSelection(
    val audio: List<CastAudio> = emptyList(),
    val audioIndex: Int = -1,
    val subtitles: List<CastSubtitle> = emptyList(),
    val subtitleIndex: Int = -1,
    /** An embedded subtitle picked on the phone: shown if the TV lists a text track in this language. */
    val captionLanguage: String? = null,
    val explicitAudio: Boolean = false,
) {
    /** A reload changes receiver IDs. Keep the add-on index or match the embedded language again. */
    internal fun switchAudio(index: Int, active: Long?, available: List<CastCaption>): CastTrackSelection {
        val addon = active?.minus(SIDELOADED_CAPTION_BASE)
            ?.takeIf { it >= 0 && it < subtitles.size }?.toInt()
        return copy(
            audioIndex = index,
            explicitAudio = true,
            subtitleIndex = addon ?: -1,
            captionLanguage = if (addon == null) available.firstOrNull { it.id == active }?.language else null,
        )
    }

    val forceAudio: Boolean get() = audioIndex in audio.indices && (explicitAudio || audio.size > 1)
    fun matchAudio(languages: List<String?>): Int {
        val selected = audio.getOrNull(audioIndex) ?: return -1
        val lang = selected.language?.takeUnless { it.isBlank() || it == "und" }
        if (lang != null) {
            val matches = languages.indices.filter { SubtitleLanguageMatching.matchesLanguageCode(languages[it], lang) }
            if (matches.isNotEmpty()) return if (audioIndex in matches) audioIndex else matches.first()
        }
        return audioIndex.takeIf { it in languages.indices } ?: -1
    }
}

/** Caption tracks the phone adds to the load request get IDs from here, clear of the receiver's own. */
internal const val SIDELOADED_CAPTION_BASE = 1000L

internal fun captionTrackIds(active: LongArray, captions: List<CastCaption>, selected: Long?): LongArray {
    val text = captions.map { it.id }.toSet()
    return (active.filterNot { it in text } + listOfNotNull(selected?.takeIf { it in text })).distinct().toLongArray()
}

internal fun castWebVtt(body: String, url: String): ByteArray? {
    fun stamp(time: Long): String {
        fun Long.pad(n: Int = 2) = toString().padStart(n, '0')
        return "${(time / 3600000).pad()}:${(time / 60000 % 60).pad()}:${(time / 1000 % 60).pad()}.${(time % 1000).pad(3)}"
    }
    val cues = PlayerSubtitleCueParser.parse(body, url).filter {
        it.startTimeMs >= 0 && it.endTimeMs > it.startTimeMs && it.text.isNotBlank()
    }
    if (cues.isEmpty()) return null
    return buildString {
        append("WEBVTT\n\n")
        for (cue in cues) {
            appendLine("${stamp(cue.startTimeMs)} --> ${stamp(cue.endTimeMs)}")
            appendLine(cue.text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
            appendLine()
        }
    }.encodeToByteArray()
}
