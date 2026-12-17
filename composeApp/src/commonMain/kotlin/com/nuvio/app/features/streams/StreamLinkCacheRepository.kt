package com.nuvio.app.features.streams

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class CachedStreamLink(
    val url: String = "",
    val streamName: String,
    val addonName: String,
    val addonId: String,
    val cachedAtMs: Long,
    val requestHeaders: Map<String, String> = emptyMap(),
    val responseHeaders: Map<String, String> = emptyMap(),
    val filename: String? = null,
    val videoHash: String? = null,
    val videoSize: Long? = null,
    val infoHash: String? = null,
    val fileIdx: Int? = null,
    val sources: List<String> = emptyList(),
    val bingeGroup: String? = null,
    val streamType: String? = null,
    val contentLanguage: String? = null,
    val addonLogo: String? = null,
    val streamDescription: String? = null,
    val stalkerSourceId: String? = null,
    val stalkerStreamJson: String? = null,
    val clearKeys: String? = null,
    /** A built-in Usenet release's NZB, kept without its indexer's API key; [url] is then blank. */
    val nzbUrl: String? = null,
    /** The kept release's name, which its binge group and outcome are found by. */
    val releaseTitle: String? = null,
    val publishedAt: Long? = null,
    /** The season and episode the kept release was searched by, when the episode's own numbering differs. */
    val usenetSeason: Int? = null,
    val usenetEpisode: Int? = null,
)

internal expect fun epochMs(): Long

object StreamLinkCacheRepository {
    private val json = Json { ignoreUnknownKeys = true }

    fun contentKey(
        type: String,
        videoId: String,
        parentMetaId: String? = null,
        season: Int? = null,
        episode: Int? = null,
    ): String {
        val normalizedType = type.lowercase()
        return if (!parentMetaId.isNullOrBlank() && season != null && episode != null) {
            "$normalizedType|${parentMetaId.trim()}|s$season|e$episode|$videoId"
        } else {
            "$normalizedType|$videoId"
        }
    }

    fun save(
        contentKey: String,
        url: String,
        streamName: String,
        addonName: String,
        addonId: String,
        requestHeaders: Map<String, String> = emptyMap(),
        responseHeaders: Map<String, String> = emptyMap(),
        filename: String? = null,
        videoHash: String? = null,
        videoSize: Long? = null,
        infoHash: String? = null,
        fileIdx: Int? = null,
        sources: List<String> = emptyList(),
        bingeGroup: String? = null,
        streamType: String? = null,
        contentLanguage: String? = null,
        addonLogo: String? = null,
        streamDescription: String? = null,
        stalkerSourceId: String? = null,
        stalkerStreamJson: String? = null,
        clearKeys: String? = null,
        nzbUrl: String? = null,
        releaseTitle: String? = null,
        publishedAt: Long? = null,
        usenetSeason: Int? = null,
        usenetEpisode: Int? = null,
    ) {
        val portalRef = stalkerStreamJson?.let(com.nuvio.stalker.StalkerStreamRef::decode)
        val isPortal = !stalkerSourceId.isNullOrBlank() && portalRef != null
        if ((stalkerStreamJson != null || stalkerSourceId != null || com.nuvio.app.features.livetv.stalker.StalkerGateway.isLocator(url)) && !isPortal) {
            remove(contentKey)
            return
        }

        val entry = CachedStreamLink(
            url = if (isPortal) com.nuvio.app.features.livetv.stalker.StalkerGateway.locator(stalkerSourceId!!, portalRef!!) else url,
            streamName = streamName,
            addonName = addonName,
            addonId = addonId,
            cachedAtMs = epochMs(),
            requestHeaders = if (isPortal) emptyMap() else requestHeaders,
            responseHeaders = if (isPortal) emptyMap() else responseHeaders,
            filename = filename,
            videoHash = videoHash,
            videoSize = videoSize,
            infoHash = infoHash,
            fileIdx = fileIdx,
            sources = sources,
            bingeGroup = bingeGroup,
            streamType = streamType,
            contentLanguage = contentLanguage,
            addonLogo = addonLogo,
            streamDescription = streamDescription,
            stalkerSourceId = stalkerSourceId.takeIf { isPortal },
            stalkerStreamJson = portalRef?.encode(),
            clearKeys = clearKeys,
            nzbUrl = nzbUrl,
            releaseTitle = releaseTitle,
            publishedAt = publishedAt,
            usenetSeason = usenetSeason,
            usenetEpisode = usenetEpisode,
        )
        val payload = json.encodeToString(CachedStreamLink.serializer(), entry)
        StreamLinkCacheStorage.saveEntry(hashedKey(contentKey), payload)
    }

    fun remove(contentKey: String) {
        StreamLinkCacheStorage.removeEntry(hashedKey(contentKey))
    }

    fun getValid(contentKey: String, maxAgeMs: Long): CachedStreamLink? {
        if (maxAgeMs <= 0L) return null
        val raw = StreamLinkCacheStorage.loadEntry(hashedKey(contentKey)) ?: return null
        val entry = runCatching {
            json.decodeFromString(CachedStreamLink.serializer(), raw)
        }.getOrNull() ?: run {
            StreamLinkCacheStorage.removeEntry(hashedKey(contentKey))
            return null
        }
        val age = epochMs() - entry.cachedAtMs
        if (com.nuvio.app.features.livetv.stalker.StalkerGateway.isLocator(entry.url) &&
            (entry.stalkerSourceId.isNullOrBlank() || entry.stalkerStreamJson?.let(com.nuvio.stalker.StalkerStreamRef::decode) == null)) {
            StreamLinkCacheStorage.removeEntry(hashedKey(contentKey))
            return null
        }
        if (entry.cachedAtMs <= 0L || age > maxAgeMs) {
            StreamLinkCacheStorage.removeEntry(hashedKey(contentKey))
            return null
        }
        if (entry.url.isBlank() && entry.infoHash.isNullOrBlank() && entry.nzbUrl.isNullOrBlank()) {
            StreamLinkCacheStorage.removeEntry(hashedKey(contentKey))
            return null
        }
        return entry
    }

    /**
     * Patches only the videoHash (and optionally videoSize) on an existing cache
     * entry without touching any other fields or resetting cachedAtMs.
     * Does nothing when no entry exists for [contentKey].
     */
    fun updateVideoHash(contentKey: String, videoHash: String?, videoSize: Long?) {
        val hashed = hashedKey(contentKey)
        val raw = StreamLinkCacheStorage.loadEntry(hashed) ?: return
        val existing = runCatching {
            json.decodeFromString(CachedStreamLink.serializer(), raw)
        }.getOrNull() ?: return
        val updated = existing.copy(
            videoHash = videoHash ?: existing.videoHash,
            videoSize = videoSize ?: existing.videoSize,
        )
        val payload = json.encodeToString(CachedStreamLink.serializer(), updated)
        StreamLinkCacheStorage.saveEntry(hashed, payload)
    }

    private fun hashedKey(contentKey: String): String {
        val hash = contentKey.fold(0L) { acc, c -> acc * 31 + c.code }.toULong()
        return "stream_link_$hash"
    }
}
