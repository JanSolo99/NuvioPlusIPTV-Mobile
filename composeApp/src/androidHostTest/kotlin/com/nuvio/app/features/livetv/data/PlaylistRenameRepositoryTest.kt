package com.nuvio.app.features.livetv.data

import android.app.Application
import com.nuvio.app.features.livetv.model.EpgSource
import com.nuvio.app.features.livetv.model.LiveTvSettings
import com.nuvio.app.features.livetv.model.PlaylistSource
import com.nuvio.app.features.livetv.stalker.StalkerGateway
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
import kotlin.test.*

/** Actual repository update/refresh scheduling; only local rebuild and network/file facade IO
 * are controlled. Network requests are counted at the same download facade used by both feeds. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlaylistRenameRepositoryTest {
    private val edited = PlaylistSource("provider", "Original", "https://provider.example.invalid/list?user=old",
        userAgent = "Test player", useEmbeddedEpg = false)
    private var saved = listOf(edited.copy(lastUpdatedMs = 123, channelCount = 100,
        fallbackUserAgent = "Learned", serverTimezone = "UTC", lastError = "Prior update"))
    private var cacheExists = false
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()
    private val rebuildStarted = CompletableDeferred<Unit>()
    private val releaseRebuild = CompletableDeferred<Unit>()
    private lateinit var scope: CoroutineScope
    private var operationStarted = false
    private var baselineJobs = emptySet<Job>()

    @Before fun setup() {
        mockkObject(LiveTvPreferences, LiveTvFiles, StalkerGateway, EpgStore)
        every { LiveTvPreferences.currentPlaylists() } answers { saved }
        every { LiveTvPreferences.currentEpgSources() } returns listOf(EpgSource("guide", "Guide", "https://guide.example.invalid/guide.xml"))
        every { LiveTvPreferences.currentSettings() } returns LiveTvSettings(playlistRefreshHours = 1, epgRefreshHours = 1)
        every { LiveTvPreferences.updatePlaylists(any()) } answers { saved = firstArg<(List<PlaylistSource>) -> List<PlaylistSource>>().invoke(saved) }
        every { LiveTvPreferences.updateEpgSources(any()) } just Runs
        coEvery { StalkerGateway.sourceChanged(any()) } just Runs
        every { LiveTvFiles.exists(any(), any()) } answers { cacheExists }
        every { LiveTvFiles.lastModified(any(), any()) } returns 0L // expired even when present
        every { LiveTvFiles.list(any()) } returns emptyList()
        every { LiveTvFiles.readChunks<Any?>(any(), any(), any()) } returns null
        coEvery { LiveTvFiles.download(any(), any(), any(), any(), any(), any()) } answers {
            requests += firstArg<String>() to secondArg<String>()
            false
        }
        every { EpgStore.fingerprint() } returns null
        mockkObject(LiveTvRepository, recordPrivateCalls = true)
        coEvery { LiveTvRepository["rebuildLocked"](any<Boolean>()) } coAnswers {
            rebuildStarted.complete(Unit); releaseRebuild.await()
        }
        coEvery { LiveTvRepository["buildChannels"](any<String>()) } returns Unit
        coEvery { LiveTvRepository["buildPrograms"](any<LiveTvSettings>(), any<List<Any>>()) } returns Unit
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
        } finally { unmockkObject(LiveTvRepository, StalkerGateway, LiveTvFiles, LiveTvPreferences, EpgStore) }
    }

    private fun updateAndRetireWork(source: PlaylistSource) = runBlocking {
        baselineJobs = scope.coroutineContext[Job]!!.children.toSet()
        operationStarted = true
        LiveTvRepository.updatePlaylist(source)
        withTimeout(3_000) {
            rebuildStarted.await()
            val jobs = scope.coroutineContext[Job]!!.children.filter { it !in baselineJobs }.toList()
            assertTrue(jobs.isNotEmpty(), "Observed the actual update job before releasing local rebuild")
            releaseRebuild.complete(Unit)
            jobs.joinAll() // includes any refresh after rebuild; zero assertions cannot race it
        }
    }

    @Test fun nameOnlyEditWithMissingCachesNeverRequestsProviderOrGuideAndKeepsCurrentStatus() {
        val before = saved.single()
        updateAndRetireWork(edited.copy(name = "New"))
        assertEquals(before.copy(name = "New"), saved.single())
        assertTrue(requests.isEmpty())
        coVerify(exactly = 0) { StalkerGateway.sourceChanged(any()) }
    }

    @Test fun nameOnlyEditWithExpiredCachesNeverUsesRenameAsAnUpdateTrigger() {
        cacheExists = true
        val before = saved.single()
        updateAndRetireWork(edited.copy(name = "New"))
        assertEquals(before.copy(name = "New"), saved.single())
        assertTrue(requests.isEmpty())
    }

    @Test fun realConnectionEditStillRequestsItsProviderAndExpiredGuideNormally() {
        cacheExists = true
        val replacement = edited.copy(url = "https://provider.example.invalid/list?user=new")
        updateAndRetireWork(replacement)
        assertEquals(listOf(replacement.url to LiveTvDirs.PLAYLISTS,
            "https://guide.example.invalid/guide.xml" to LiveTvDirs.EPG), requests.toList())
        coVerify(exactly = 1) { StalkerGateway.sourceChanged("provider") }
    }

    @Test fun aGuideSettingEditWithANewNameStillUsesTheNormalRefreshPath() {
        cacheExists = true
        updateAndRetireWork(edited.copy(name = "New", guideShiftMinutes = 30))
        assertEquals(30, saved.single().guideShiftMinutes)
        assertEquals(listOf(edited.url to LiveTvDirs.PLAYLISTS,
            "https://guide.example.invalid/guide.xml" to LiveTvDirs.EPG), requests.toList())
        coVerify(exactly = 0) { StalkerGateway.sourceChanged(any()) }
    }
}
