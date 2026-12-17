package com.nuvio.app.features.livetv.data

import android.app.Application
import com.nuvio.app.features.livetv.model.LiveTvSettings
import com.nuvio.app.features.livetv.model.PlaylistSource
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** Runs the real batch scheduling and refresh body, controlling only file/provider IO and
 * the expensive local rebuild/match, like PlaylistRenameRepositoryTest. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlaylistStreamFormatRepositoryTest {
    private fun provider(id: String) = PlaylistSource(id, id, "", providerKind = "xtream",
        xtreamServer = "https://$id.example.invalid", xtreamUsername = "fixture-$id", xtreamPassword = "fixture")

    private val providers = listOf(provider("one"), provider("two"), provider("three"))
    private val missingAddon = PlaylistSource("missing-addon", "Removed add-on", "https://addon.example.invalid/manifest.json",
        providerKind = "addon", addonType = "tv", addonCatalog = "removed", useEmbeddedEpg = false)
    private var saved = providers + missingAddon
    private var beforeWrite: () -> Unit = {}
    private val providerRequests = CopyOnWriteArrayList<PlaylistSource>()
    private val guideRequests = CopyOnWriteArrayList<String>()
    private val addonRequests = AtomicInteger()
    private val matches = AtomicInteger()
    private var rebuildStarted = CompletableDeferred<Unit>()
    private var releaseRebuild = CompletableDeferred<Unit>()
    private lateinit var scope: CoroutineScope
    private var operationStarted = false
    private var baselineJobs = emptySet<Job>()

    @Before fun setup() {
        mockkObject(LiveTvPreferences, LiveTvFiles, EpgStore)
        every { LiveTvPreferences.currentPlaylists() } answers { saved }
        every { LiveTvPreferences.currentEpgSources() } returns emptyList()
        every { LiveTvPreferences.currentSettings() } returns LiveTvSettings(playlistRefreshHours = 24, epgRefreshHours = 24)
        every { LiveTvPreferences.updatePlaylists(any()) } answers {
            val update = beforeWrite
            beforeWrite = {}
            update()
            saved = firstArg<(List<PlaylistSource>) -> List<PlaylistSource>>().invoke(saved)
        }
        every { LiveTvFiles.exists(any(), any()) } answers { secondArg<String>() != "missing-addon.m3u" }
        every { LiveTvFiles.lastModified(any(), any()) } answers { System.currentTimeMillis() }
        every { LiveTvFiles.list(any()) } returns emptyList()
        coEvery { LiveTvFiles.download(any(), any(), any(), any(), any(), any()) } answers {
            assertEquals(LiveTvDirs.EPG, secondArg<String>(), "Only forced built-in guides need the download facade")
            guideRequests += firstArg<String>()
            false // Successfully checked but unchanged, as in the user's report.
        }
        every { EpgStore.fingerprint() } returns null
        mockkObject(LiveTvRepository, recordPrivateCalls = true)
        coEvery { LiveTvRepository["rebuildLocked"](any<Boolean>()) } coAnswers {
            rebuildStarted.complete(Unit)
            releaseRebuild.await()
        }
        coEvery { LiveTvRepository["downloadXtream"](any<PlaylistSource>(), any<String>()) } coAnswers {
            providerRequests += firstArg<PlaylistSource>()
            false
        }
        coEvery { LiveTvRepository["downloadAddonList"](any<PlaylistSource>(), any<String>()) } coAnswers {
            addonRequests.incrementAndGet()
            throw IllegalStateException("The add-on no longer offers this list")
        }
        coEvery { LiveTvRepository["buildChannels"](any<String>()) } returns Unit
        coEvery { LiveTvRepository["buildPrograms"](any<LiveTvSettings>(), any<List<Any>>()) } coAnswers {
            matches.incrementAndGet()
            Unit
        }
        coEvery { LiveTvRepository["sweepLeftoverFiles"]() } returns Unit
        scope = LiveTvRepository::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(null) as CoroutineScope
    }

    @After fun cleanup() {
        releaseRebuild.complete(Unit)
        try {
            if (operationStarted) runBlocking {
                val owned = scope.coroutineContext[Job]!!.children.filter { it !in baselineJobs }.toList()
                owned.forEach { it.cancel() }
                withTimeout(3_000) { owned.joinAll() }
            }
        } finally { unmockkObject(LiveTvRepository, LiveTvFiles, LiveTvPreferences, EpgStore) }
    }

    private fun changeAndRetire(format: String, afterWrite: () -> Unit = {}) = runBlocking {
        rebuildStarted = CompletableDeferred()
        releaseRebuild = CompletableDeferred()
        baselineJobs = scope.coroutineContext[Job]!!.children.toSet()
        operationStarted = true
        LiveTvRepository.setXtreamStreamFormat(format)
        afterWrite()
        withTimeout(3_000) {
            rebuildStarted.await()
            val owned = scope.coroutineContext[Job]!!.children.filter { it !in baselineJobs }.toList()
            assertEquals(1, owned.size, "One global choice owns one rebuild/refresh job")
            releaseRebuild.complete(Unit)
            owned.joinAll() // Includes the real refresh body; request/match counts cannot race it.
        }
    }

    private fun assertNoLiveWork(format: String) {
        baselineJobs = scope.coroutineContext[Job]!!.children.toSet()
        operationStarted = true
        LiveTvRepository.setXtreamStreamFormat(format)
        assertTrue(scope.coroutineContext[Job]!!.children.none { it !in baselineJobs })
        coVerify(exactly = 0) { LiveTvRepository["rebuildLocked"](any<Boolean>()) }
        assertTrue(providerRequests.isEmpty())
        assertTrue(guideRequests.isEmpty())
        assertEquals(0, addonRequests.get())
        assertEquals(0, matches.get())
    }

    @Test fun oneGlobalChoiceRefreshesThreeProvidersAndMatchesGuidesOnlyOnce() {
        changeAndRetire("m3u8")
        assertEquals(providers.map { it.id }, providerRequests.map { it.id })
        assertTrue(providerRequests.all { it.streamFormat == "m3u8" })
        assertEquals(providers.map { it.copy(streamFormat = "m3u8").xtreamEpgUrl() }, guideRequests.toList())
        assertEquals(1, matches.get())
        assertEquals(1, addonRequests.get(), "A missing add-on is attempted once, not once per provider")
        assertTrue(LiveTvRepository.status.value.error.orEmpty().contains("no longer offers"))
    }

    @Test fun batchCopiesOnlyTheFormatFromTheFreshStoredSources() {
        val plain = PlaylistSource("plain", "M3U", "https://plain.example.invalid/list", useEmbeddedEpg = false)
        // These fields can change after the settings screen rendered, before the locked edit.
        val fresh = providers.map { it.copy(name = "Fresh ${it.id}", xtreamPassword = "new-${it.id}",
            channelCount = 500, lastUpdatedMs = 1234, lastError = "Previous failure",
            fallbackUserAgent = "Learned player", serverTimezone = "UTC", catchupTimezone = "America/New_York",
            catchupNoHlsSince = 5678, guidesOff = setOf("other-guide"), logoSource = "epg") } + missingAddon + plain
        beforeWrite = { saved = fresh }
        changeAndRetire("ts") {
            assertEquals(fresh.map { if (it.isXtream) it.copy(streamFormat = "ts") else it }, saved)
        }
        assertEquals(fresh.filter { it.isXtream }.map { it.copy(streamFormat = "ts") }, providerRequests.toList())
        assertEquals(plain, saved.single { it.id == plain.id })
    }

    @Test fun choosingTheAlreadyStoredFormatDoesNotStartAnyUpdate() {
        assertNoLiveWork("auto")
        assertEquals(providers + missingAddon, saved)
    }

    @Test fun returningToAutoSchedulesOnePassForTheNewChoice() {
        changeAndRetire("ts")
        changeAndRetire("auto")
        assertEquals(listOf("ts", "ts", "ts", "auto", "auto", "auto"), providerRequests.map { it.streamFormat })
        assertEquals(providers.map { it.id } + providers.map { it.id }, providerRequests.map { it.id })
        assertEquals(6, guideRequests.size)
        assertEquals(2, matches.get())
        assertEquals(2, addonRequests.get())
        assertTrue(saved.filter { it.isXtream }.all { it.streamFormat == "auto" })
    }

    @Test fun disabledAndVodOnlyProvidersKeepTheirChoiceWithoutStartingLiveWork() {
        val disabled = provider("disabled").copy(enabled = false)
        val vodOnly = provider("vod").copy(importLive = false)
        saved = listOf(disabled, vodOnly, missingAddon)
        assertNoLiveWork("m3u8")
        assertEquals(listOf(disabled.copy(streamFormat = "m3u8"), vodOnly.copy(streamFormat = "m3u8"), missingAddon), saved)
    }
}
