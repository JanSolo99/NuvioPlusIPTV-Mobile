package com.nuvio.app.features.updater

import kotlin.test.*

class CastUpdatesTest {
    private val abis = listOf("arm64-v8a", "armeabi-v7a")
    private fun release(n: Int) = GitHubReleaseDto(
        tagName = "cast-test-$n", name = "Cast to TV test 1.1.0-beta.3-cast.$n", prerelease = true,
        assets = listOf("armv7", "arm64").map {
            val file = "Nuvio-IPTV-Mobile-Cast-Test-$n-$it.apk"
            GitHubAssetDto(file, "https://github.com/${CastUpdates.repo}/releases/download/cast-test-$n/$file",
                digest = "sha256:" + "a".repeat(64))
        },
    )

    @Test fun picksNewestMatchingSplitAndRequiresDigest() {
        val r = release(11)
        val latest = CastUpdates.select(listOf(release(9), r, release(12).copy(draft = true)), abis)
        assertEquals("Nuvio-IPTV-Mobile-Cast-Test-11-arm64.apk", latest?.assetName)
        assertEquals("a".repeat(64), latest?.sha256)
        assertTrue(CastUpdates.select(listOf(r), abis.drop(1))!!.assetName.endsWith("armv7.apk"))
        assertNull(CastUpdates.select(listOf(r), listOf("x86")))
        assertNull(CastUpdates.select(listOf(r.copy(tagName = "cast-test-12")), abis))
        assertNull(CastUpdates.select(listOf(r.copy(assets = r.assets.map { it.copy(digest = null) })), abis))
        assertNull(CastUpdates.select(listOf(r.copy(assets = r.assets.map { it.copy(browserDownloadUrl = "invalid") })), abis))
    }

    @Test fun comparesAndroidBuildNumbersAcrossUpstreamChanges() {
        val local = "1.1.0-beta.3-cast.99"
        assertTrue(VersionUtils.isRemoteNewer("1.1.0-cast.100", local))
        assertFalse(VersionUtils.isRemoteNewer("1.2.0-cast.98", local))
        assertFalse(VersionUtils.isRemoteNewer("1.2.0", local))
    }
}
