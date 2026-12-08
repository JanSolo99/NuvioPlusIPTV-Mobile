package com.nuvio.app.features.cast

object CastMediaSupport {
    /**
     * Whether a TV can open [url] by itself: a web address that isn't on the phone. Sources the
     * phone serves to itself (downloads, torrents, recordings on the phone, local proxies) can't be cast.
     */
    fun isCastableUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val scheme = url.substringBefore("://", missingDelimiterValue = "").lowercase()
        if (scheme != "http" && scheme != "https") return false
        val host = hostOf(url) ?: return false
        return !isLoopbackHost(host)
    }

    internal fun hostOf(url: String): String? {
        val authority = url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            .substringAfterLast('@')
        if (authority.isBlank()) return null
        val host = if (authority.startsWith("[")) {
            authority.substringAfter('[').substringBefore(']')
        } else {
            authority.substringBefore(':')
        }
        return host.lowercase().takeIf { it.isNotBlank() }
    }

    private fun isLoopbackHost(host: String): Boolean =
        host == "localhost" || host.endsWith(".localhost") ||
            host.startsWith("127.") || host == "0.0.0.0" || host == "::1" || host == "0:0:0:0:0:0:0:1"

    /** The content type the TV is told; TVs pick their player from it. */
    fun guessMimeType(url: String, isLive: Boolean): String {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        val query = url.substringAfter('?', "").lowercase()
        val extension = path.substringAfterLast('/').substringAfterLast('.', "")
        return when {
            extension == "m3u8" || extension == "m3u" || "m3u8" in query || "type=hls" in query ||
                "output=hls" in query || "extension=m3u8" in query -> "application/x-mpegURL"
            extension == "mpd" || "type=dash" in query -> "application/dash+xml"
            extension == "mp4" || extension == "m4v" -> "video/mp4"
            extension == "mkv" -> "video/x-matroska"
            extension == "webm" -> "video/webm"
            extension == "ts" || extension == "m2ts" || "output=ts" in query || "extension=ts" in query -> "video/mp2t"
            extension == "avi" -> "video/x-msvideo"
            extension == "mov" -> "video/quicktime"
            extension == "flv" -> "video/x-flv"
            isLive -> "video/mp2t"
            else -> "video/mp4"
        }
    }
}
