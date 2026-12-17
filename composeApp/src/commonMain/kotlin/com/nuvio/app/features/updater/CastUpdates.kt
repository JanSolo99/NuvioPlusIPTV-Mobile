package com.nuvio.app.features.updater

/** Only the personal Cast workflow publishes these versions and split APKs. */
internal object CastUpdates {
    const val repo = "JanSolo99/NuvioPlusIPTV-Mobile"
    private val suffix = Regex("-cast[.]([1-9][0-9]*)$")

    fun code(version: String?): Int? =
        version?.let { suffix.find(it)?.groupValues?.get(1)?.toIntOrNull() }

    fun select(releases: List<GitHubReleaseDto>, abis: List<String>): AppUpdate? {
        val arch = abis.firstNotNullOfOrNull {
            when (it) {
                "arm64-v8a" -> "arm64"
                "armeabi-v7a" -> "armv7"
                else -> null
            }
        } ?: return null
        return releases.mapNotNull { release ->
            val version = release.name?.removePrefix("Cast to TV test ") ?: return@mapNotNull null
            val number = code(version) ?: return@mapNotNull null
            val tag = "cast-test-$number"
            if (release.draft || release.tagName != tag || VersionUtils.parse(version) == null) return@mapNotNull null
            val file = "Nuvio-IPTV-Mobile-Cast-Test-$number-$arch.apk"
            val url = "https://github.com/$repo/releases/download/$tag/$file"
            val asset = release.assets.singleOrNull { it.name == file && it.browserDownloadUrl == url }
                ?: return@mapNotNull null
            val digest = UpdateChecksum.fromDigest(asset.digest) ?: return@mapNotNull null
            AppUpdate(version, version, release.body.orEmpty(), "https://github.com/$repo/releases/tag/$tag",
                file, url, asset.size, digest)
        }.maxByOrNull { code(it.tag)!! }
    }
}
