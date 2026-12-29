package com.nuvio.app.features.player

import android.app.Application
import android.content.Context
import androidx.compose.ui.Modifier
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** An audio track picked on the TV is used for the next episode and when the phone takes over. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlayerCastAudioChoiceTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val italian = AudioTrack(0, "1", "Italian", "it", isSelected = true)
    private val english = AudioTrack(1, "2", "English", "en")

    @Before
    fun initialize() {
        val context = RuntimeEnvironment.getApplication()
        listOf("nuvio_player_track_preferences", "nuvio_watch_progress", "nuvio_player_settings").forEach {
            context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }
        PlayerTrackPreferenceStorage.initialize(context)
        PlayerSettingsStorage.initialize(context)
        WatchProgressStorage.initialize(context)
        WatchProgressRepository.clearLocalState()
    }

    @After
    fun cleanup() {
        scope.cancel()
        WatchProgressRepository.clearLocalState()
    }

    @Test
    fun nextEpisodeIsCastWithTheAudioPickedOnTheTv() {
        val runtime = castingRuntime()
        runtime.saveCastAudioChoice(1)

        runtime.switchToEpisodeStream(
            StreamItem(url = "https://example.com/episode-2.mkv", addonName = "Test", addonId = "test"),
            MetaVideo(id = "tt2026:1:2", title = "Episode 2", season = 1, episode = 2),
        )
        runtime.resetIdentityStateIfNeeded()

        val media = checkNotNull(runtime.currentCastMedia(startPositionMs = 0L))
        assertEquals("https://example.com/episode-2.mkv", media.url)
        // Episode 2 lists its tracks the other way round.
        assertEquals(0, media.tracks.matchAudio(listOf("eng", "ita")))
    }

    @Test
    fun phoneTakesOverWithTheAudioPickedOnTheTv() {
        val runtime = castingRuntime()
        runtime.saveCastAudioChoice(1)

        assertEquals(1, takeOver(runtime).audioSelections.lastOrNull())
        assertEquals(1, runtime.selectedAudioIndex)
    }

    @Test
    fun phoneTakesOverWithItsOwnEarlierPickWhenTheTvDidNotChangeIt() {
        val runtime = castingRuntime(beforeCast = { it.persistAudioPreference(english) })

        assertEquals(1, takeOver(runtime).audioSelections.lastOrNull())
    }

    @Test
    fun anUnknownTrackIsNotSaved() {
        val runtime = castingRuntime()
        runtime.saveCastAudioChoice(5)

        assertEquals(0, runtime.selectedAudioIndex)
        assertEquals(null, PlayerTrackPreferenceStorage.load("tt2026")?.audioLanguage)
    }

    private fun takeOver(runtime: PlayerScreenRuntime): FileDefaultController {
        runtime.restoreLocalPlaybackAfterCast(resumeAtMs = 60_000L, play = true)
        val controller = FileDefaultController()
        runtime.playerController = controller
        runtime.playerControllerSourceUrl = runtime.activeSourceUrl
        runtime.playbackSnapshot = PlayerPlaybackSnapshot(isLoading = false)
        runtime.refreshTracks()
        return controller
    }

    /** A phone player that has read its tracks and then handed over to the TV. */
    private fun castingRuntime(beforeCast: (PlayerScreenRuntime) -> Unit = {}): PlayerScreenRuntime {
        val runtime = runtime()
        runtime.playerController = FileDefaultController()
        runtime.playbackSnapshot = PlayerPlaybackSnapshot(isLoading = false)
        runtime.refreshTracks()
        beforeCast(runtime)
        runtime.releaseLocalPlaybackForCast(checkNotNull(runtime.currentCastMedia(startPositionMs = 0L)))
        return runtime
    }

    private fun runtime() = PlayerScreenRuntime(
        PlayerScreenArgs(
            profileId = 1,
            title = "Series",
            sourceUrl = "https://example.com/episode-1.mkv",
            sourceAudioUrl = null,
            sourceHeaders = emptyMap(),
            sourceResponseHeaders = emptyMap(),
            streamType = null,
            providerName = "Test",
            streamTitle = "Episode 1",
            streamSubtitle = null,
            initialBingeGroup = null,
            pauseDescription = null,
            onBack = {},
            onOpenInExternalPlayer = null,
            onOpenExternalUrl = null,
            modifier = Modifier,
            logo = null,
            poster = null,
            background = null,
            seasonNumber = 1,
            episodeNumber = 1,
            episodeTitle = "Episode 1",
            episodeThumbnail = null,
            contentType = "series",
            videoId = "tt2026:1:1",
            parentMetaId = "tt2026",
            parentMetaType = "series",
            providerAddonId = "test",
            torrentInfoHash = null,
            torrentFileIdx = null,
            torrentFilename = null,
            torrentTrackers = emptyList(),
            initialPositionMs = 0L,
            initialProgressFraction = null,
        ),
    ).apply {
        scope = this@PlayerCastAudioChoiceTest.scope
        resetIdentityStateIfNeeded()
    }

    /** A new player: it starts on the file's default (first) track until told otherwise. */
    private inner class FileDefaultController : PlayerEngineController {
        val audioSelections = mutableListOf<Int>()

        override fun getAudioTracks() = listOf(italian, english)
        override fun selectAudioTrack(index: Int) {
            audioSelections += index
        }

        override fun getSubtitleTracks() = emptyList<SubtitleTrack>()
        override fun play() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun seekBy(offsetMs: Long) = Unit
        override fun retry() = Unit
        override fun setPlaybackSpeed(speed: Float) = Unit
        override fun applyAudioLanguagePreferences(languages: List<String>) = Unit
        override fun selectSubtitleTrack(index: Int) = Unit
        override fun setSubtitleUri(url: String) = Unit
        override fun clearExternalSubtitle() = Unit
        override fun clearExternalSubtitleAndSelect(trackIndex: Int) = Unit
    }
}
