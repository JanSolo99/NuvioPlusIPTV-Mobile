package com.nuvio.app.features.cast

object CastMediaSupport {
    const val HLS = "application/x-mpegURL"
    const val DASH = "application/dash+xml"
    const val MP4 = "video/mp4"
    const val MKV = "video/x-matroska"
    const val WEBM = "video/webm"
    const val MPEG_TS = "video/mp2t"

    /**
     * Whether a source can be cast at all: a web address, or something the phone serves itself
     * (a download, a torrent, a local proxy). The latter go through the phone's cast relay.
     */
    fun isCastableUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return when (schemeOf(url)) {
            "http", "https" -> hostOf(url) != null
            "file", "content" -> true
            else -> false
        }
    }

    /** A source the TV can't reach by itself: on the phone (file, content, loopback). */
    fun isOnPhone(url: String): Boolean = when (schemeOf(url)) {
        "file", "content" -> true
        "http", "https" -> hostOf(url)?.let(::isLoopbackHost) ?: true
        else -> true
    }

    private fun schemeOf(url: String): String = url.substringBefore("://", missingDelimiterValue = "").lowercase()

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

    /**
     * Request headers a TV can't send by itself. Everyday ones that servers rarely insist on (a
     * browser user agent, Accept) don't count; anything else (cookies, tokens, Referer, Origin…)
     * makes the cast go through the phone's relay.
     */
    fun needsHeaders(headers: Map<String, String>): Boolean = headers.any { (name, value) ->
        value.isNotBlank() && name.lowercase() !in ignorableHeaders
    }

    private val ignorableHeaders = setOf("user-agent", "accept", "accept-language", "accept-encoding", "connection")

    private fun pathOf(url: String): String =
        url.substringAfter("://", url).let { rest -> rest.substring(rest.indexOf('/').takeIf { it >= 0 } ?: rest.length) }
            .substringBefore('?').substringBefore('#')

    private fun extensionOf(url: String): String =
        pathOf(url).substringAfterLast('/').substringAfterLast('.', "").lowercase()

    /** Whether the address says what it is, so no server probe is needed. */
    fun hasKnownType(url: String): Boolean = guessFromAddress(url) != null

    private fun guessFromAddress(url: String): String? {
        val query = url.substringAfter('?', "").substringBefore('#').lowercase()
        return when (extensionOf(url)) {
            "m3u8", "m3u" -> HLS
            "mpd" -> DASH
            "mp4", "m4v" -> MP4
            "mkv" -> MKV
            "webm" -> WEBM
            "ts", "m2ts" -> MPEG_TS
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "flv" -> "video/x-flv"
            else -> when {
                "m3u8" in query || "type=hls" in query || "output=hls" in query -> HLS
                "type=dash" in query -> DASH
                "output=ts" in query || "extension=ts" in query -> MPEG_TS
                else -> null
            }
        }
    }

    /** The content type the TV is told; TVs pick their player from it. */
    fun guessMimeType(url: String, isLive: Boolean): String =
        guessFromAddress(url) ?: if (isLive) MPEG_TS else MP4

    /** A server's Content-Type, as one of the types above; null when it says nothing useful. */
    fun mimeFromContentType(contentType: String?): String? {
        val type = contentType?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        return when {
            "mpegurl" in type -> HLS
            "dash" in type -> DASH
            "matroska" in type || type.endsWith("/mkv") -> MKV
            "webm" in type -> WEBM
            "mp2t" in type || type == "video/mpeg" -> MPEG_TS
            type == "video/mp4" || type == "audio/mp4" || "m4v" in type -> MP4
            type.startsWith("video/") -> type
            else -> null
        }
    }

    /**
     * The HLS address of an Xtream Codes live channel (`…/live/user/pass/123.ts` or `…/user/pass/123`),
     * which Chromecast can play where the endless .ts stream it can't. Null for other addresses.
     */
    fun xtreamHlsVariant(url: String): String? {
        val schemeAndHost = url.substringBefore("://") + "://" + url.substringAfter("://").substringBefore('/')
        val query = url.substringAfter('?', "").takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
        val segments = pathOf(url).trim('/').split('/')
        val (user, pass, last) = when {
            segments.size == 4 && segments[0] == "live" -> Triple(segments[1], segments[2], segments[3])
            segments.size == 3 -> Triple(segments[0], segments[1], segments[2])
            else -> return null
        }
        val id = last.substringBeforeLast('.')
        val extension = last.substringAfterLast('.', "").lowercase()
        if (id.isEmpty() || !id.all { it.isDigit() }) return null
        if (extension != "" && extension != "ts") return null
        if (user.isBlank() || pass.isBlank()) return null
        return "$schemeAndHost/live/$user/$pass/$id.m3u8$query"
    }

    /**
     * The ways to try a source on a TV, best first. Chromecast plays HLS, DASH, MP4 and WebM but
     * not an endless MPEG-TS stream, so live channels try their HLS form first there; a file that
     * fails under one content type is tried under another. DLNA TVs read most containers
     * themselves, so they get the source as it is.
     */
    fun attempts(media: CastMedia, protocol: CastProtocol): List<CastMedia> {
        val type = media.mimeType
        val list = mutableListOf<CastMedia>()
        when (protocol) {
            CastProtocol.GoogleCast -> {
                if (type == MPEG_TS) {
                    xtreamHlsVariant(media.url)?.let { list += media.copy(url = it, mimeOverride = HLS) }
                }
                list += media
                when (type) {
                    MKV -> list += media.copy(mimeOverride = MP4)
                    MP4 -> if (!hasKnownType(media.url)) {
                        list += media.copy(mimeOverride = HLS)
                    }
                    // A live address that doesn't say what it is may well be HLS.
                    MPEG_TS -> if (list.size == 1 && !hasKnownType(media.url)) list += media.copy(mimeOverride = HLS)
                }
            }
            CastProtocol.Dlna -> {
                list += media
                if (type == MPEG_TS) xtreamHlsVariant(media.url)?.let { list += media.copy(url = it, mimeOverride = HLS) }
            }
        }
        return list.distinctBy { it.url to it.mimeType }
    }
}
