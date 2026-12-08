package com.nuvio.app.features.cast

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Points every address in an HLS playlist (variants, segments, keys, init sections, audio and
 * subtitle renditions) at the relay, so the TV fetches all of it through the phone.
 */
internal object HlsPlaylistRewriter {
    private val uriAttribute = Regex("URI=\"([^\"]*)\"")

    fun looksLikePlaylist(text: String): Boolean = text.trimStart('﻿', ' ', '\r', '\n', '\t').startsWith("#EXTM3U")

    fun rewrite(playlist: String, baseUrl: String, wrap: (String) -> String): String {
        val base = baseUrl.toHttpUrlOrNull()
        fun relay(reference: String): String {
            val trimmed = reference.trim()
            val absolute = base?.resolve(trimmed)?.toString() ?: trimmed
            val scheme = absolute.substringBefore("://", "").lowercase()
            return if (scheme == "http" || scheme == "https") wrap(absolute) else trimmed
        }
        val lineBreak = if ("\r\n" in playlist) "\r\n" else "\n"
        return playlist.split("\r\n", "\n").joinToString(lineBreak) { line ->
            when {
                line.isBlank() -> line
                line.startsWith("#") -> uriAttribute.replace(line) { match -> "URI=\"${relay(match.groupValues[1])}\"" }
                else -> relay(line)
            }
        }
    }
}
