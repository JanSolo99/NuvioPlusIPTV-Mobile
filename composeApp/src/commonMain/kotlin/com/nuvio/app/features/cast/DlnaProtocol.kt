package com.nuvio.app.features.cast

/**
 * The text side of DLNA / UPnP casting: finding renderers (SSDP), reading their descriptions and
 * the AVTransport SOAP calls. Networking is left to the platform.
 */
object DlnaProtocol {
    const val SSDP_ADDRESS = "239.255.255.250"
    const val SSDP_PORT = 1900
    const val MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
    const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"

    fun searchRequest(searchTarget: String, mxSeconds: Int = 2): String =
        "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: $mxSeconds\r\n" +
            "ST: $searchTarget\r\n" +
            "USER-AGENT: Android UPnP/1.1 Nuvio/1.0\r\n" +
            "\r\n"

    data class SsdpResponse(val location: String, val usn: String?, val server: String?)

    /** Reads a search response or NOTIFY; null when it has no description address. */
    fun parseSsdpResponse(message: String): SsdpResponse? {
        val headers = message.split("\r\n", "\n").drop(1).mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) null else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
        }.toMap()
        val location = headers["location"]?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return null
        return SsdpResponse(location = location, usn = headers["usn"], server = headers["server"])
    }

    data class RendererDescription(
        val udn: String?,
        val friendlyName: String,
        val manufacturer: String?,
        val modelName: String?,
        val avTransportType: String,
        val avTransportControlUrl: String,
    )

    /**
     * Reads a device description from [location]. Null when the device has no AVTransport service
     * (it can't be sent a video).
     */
    fun parseDescription(xml: String, location: String): RendererDescription? {
        val service = serviceBlocks(xml).firstOrNull { block ->
            tag(block, "serviceType")?.startsWith("urn:schemas-upnp-org:service:AVTransport:") == true
        } ?: return null
        val controlUrl = tag(service, "controlURL") ?: return null
        val base = tag(xml, "URLBase")?.takeIf { it.isNotBlank() } ?: location
        return RendererDescription(
            udn = tag(xml, "UDN"),
            friendlyName = tag(xml, "friendlyName")?.takeIf { it.isNotBlank() } ?: hostOf(location),
            manufacturer = tag(xml, "manufacturer"),
            modelName = tag(xml, "modelName"),
            avTransportType = tag(service, "serviceType")!!,
            avTransportControlUrl = resolveUrl(base, controlUrl),
        )
    }

    private fun serviceBlocks(xml: String): List<String> =
        Regex("<(?:[\\w-]+:)?service>(.*?)</(?:[\\w-]+:)?service>", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml).map { it.groupValues[1] }.toList()

    /** The first [name] element's text, unescaped; namespace prefixes are ignored. */
    fun tag(xml: String, name: String): String? =
        Regex("<(?:[\\w-]+:)?$name(?:\\s[^>]*)?>(.*?)</(?:[\\w-]+:)?$name>", RegexOption.DOT_MATCHES_ALL)
            .find(xml)?.groupValues?.get(1)?.trim()?.let(::unescapeXml)

    private fun hostOf(url: String): String = url.substringAfter("://").substringBefore('/').substringBefore(':')

    fun resolveUrl(base: String, path: String): String {
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        val origin = base.substringBefore("://") + "://" + base.substringAfter("://").substringBefore('/')
        if (path.startsWith("/")) return origin + path
        val baseDir = base.substringBefore('?').let { b ->
            val afterOrigin = b.removePrefix(origin)
            origin + afterOrigin.substringBeforeLast('/', "") + "/"
        }
        return baseDir + path
    }

    fun escapeXml(text: String): String = buildString(text.length) {
        text.forEach { c ->
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(c)
            }
        }
    }

    fun unescapeXml(text: String): String =
        text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&")

    /** DIDL-Lite item describing [media], as most renderers want it next to the address. */
    fun didlMetadata(media: CastMedia): String = buildString {
        append("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" ")
        append("xmlns:dc=\"http://purl.org/dc/elements/1.1/\" ")
        append("xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">")
        append("<item id=\"0\" parentID=\"-1\" restricted=\"1\">")
        append("<dc:title>").append(escapeXml(media.title)).append("</dc:title>")
        append("<upnp:class>object.item.videoItem</upnp:class>")
        media.posterUrl?.takeIf { it.isNotBlank() }?.let {
            append("<upnp:albumArtURI>").append(escapeXml(it)).append("</upnp:albumArtURI>")
        }
        append("<res protocolInfo=\"http-get:*:").append(media.mimeType).append(":*\">")
        append(escapeXml(media.url))
        append("</res></item></DIDL-Lite>")
    }

    data class SoapCall(val soapAction: String, val body: String)

    private fun soap(serviceType: String, action: String, arguments: List<Pair<String, String>>): SoapCall {
        val body = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
            append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>")
            append("<u:").append(action).append(" xmlns:u=\"").append(serviceType).append("\">")
            arguments.forEach { (name, value) ->
                append('<').append(name).append('>').append(escapeXml(value)).append("</").append(name).append('>')
            }
            append("</u:").append(action).append("></s:Body></s:Envelope>")
        }
        return SoapCall(soapAction = "\"$serviceType#$action\"", body = body)
    }

    fun setAvTransportUri(serviceType: String, media: CastMedia): SoapCall = soap(
        serviceType, "SetAVTransportURI",
        listOf("InstanceID" to "0", "CurrentURI" to media.url, "CurrentURIMetaData" to didlMetadata(media)),
    )

    fun play(serviceType: String) = soap(serviceType, "Play", listOf("InstanceID" to "0", "Speed" to "1"))
    fun pause(serviceType: String) = soap(serviceType, "Pause", listOf("InstanceID" to "0"))
    fun stop(serviceType: String) = soap(serviceType, "Stop", listOf("InstanceID" to "0"))
    fun seek(serviceType: String, positionMs: Long) = soap(
        serviceType, "Seek",
        listOf("InstanceID" to "0", "Unit" to "REL_TIME", "Target" to formatTime(positionMs)),
    )
    fun getPositionInfo(serviceType: String) = soap(serviceType, "GetPositionInfo", listOf("InstanceID" to "0"))
    fun getTransportInfo(serviceType: String) = soap(serviceType, "GetTransportInfo", listOf("InstanceID" to "0"))

    /** UPnP time, H+:MM:SS. */
    fun formatTime(positionMs: Long): String {
        val totalSeconds = (positionMs.coerceAtLeast(0L)) / 1000L
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return "$hours:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
    }

    /** Reads H+:MM:SS(.fff); null for NOT_IMPLEMENTED and other non-times. */
    fun parseTime(value: String?): Long? {
        val parts = value?.trim()?.split(':') ?: return null
        if (parts.size != 3) return null
        val hours = parts[0].toLongOrNull() ?: return null
        val minutes = parts[1].toLongOrNull() ?: return null
        val secondParts = parts[2].split('.')
        val seconds = secondParts[0].toLongOrNull() ?: return null
        val fraction = secondParts.getOrNull(1)?.take(3)?.padEnd(3, '0')?.toLongOrNull() ?: 0L
        return ((hours * 3600 + minutes * 60 + seconds) * 1000L) + fraction
    }

    data class PositionInfo(val positionMs: Long?, val durationMs: Long?)

    fun parsePositionInfo(xml: String) = PositionInfo(
        positionMs = parseTime(tag(xml, "RelTime")),
        durationMs = parseTime(tag(xml, "TrackDuration"))?.takeIf { it > 0L },
    )

    /** PLAYING, PAUSED_PLAYBACK, STOPPED, TRANSITIONING or NO_MEDIA_PRESENT. */
    fun parseTransportState(xml: String): String? = tag(xml, "CurrentTransportState")
}
