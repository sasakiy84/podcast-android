package io.github.sasakiy84.podcast

import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlaybackCommandsTest {
    private val context
        get() = RuntimeEnvironment.getApplication()

    private val show = Podcast("https://example.org/feed", "番組")
    private val first =
        Episode("one", show.feedUrl, "第一回", "https://example.org/one.mp3", durationMs = 600_000)
    private val second = first.copy(id = "two", title = "第二回")
    private lateinit var repository: PodcastRepository
    private lateinit var player: ExoPlayer
    private lateinit var commands: PlaybackCommands

    @Before
    fun open(): Unit = runBlocking {
        context.deleteDatabase("podcasts.db")
        context.getSharedPreferences("playback", 0).edit().clear().commit()
        repository = PodcastRepository(context)
        repository.store.saveFeed(PodcastFeed(show, listOf(first, second)))
        repository.load()
        player = ExoPlayer.Builder(context).build()
        commands =
            PlaybackCommands(repository, { PodcastUiState(library = repository.library.value) }) {
                operation ->
                runBlocking { operation() }
            }
    }

    @After
    fun close(): Unit {
        player.release()
        repository.store.close()
        context.deleteDatabase("podcasts.db")
    }

    @Test
    fun periodicPositionIsSavedWithoutReloadingTheLibraryOrWritingHistory(): Unit = runBlocking {
        val library = repository.library.value

        repository.savePlaybackPosition(first.id, 30_000, first.durationMs)

        assertEquals(ListeningProgress(30_000, first.durationMs), repository.store.progress(first.id))
        assertSame(library, repository.library.value)
        assertTrue(repository.store.library().historyIds.isEmpty())
    }

    @Test
    fun downloadedEpisodeStartsAtItsExistingQueuePosition(): Unit = runBlocking {
        val third = first.copy(id = "three", title = "第三回")
        repository.store.saveFeed(PodcastFeed(show, listOf(third)))
        repository.saveQueue("existing", "登録済み", second.id)
        repository.setQueueMembership("existing", first.id, true)
        repository.setQueueMembership("existing", third.id, true)
        repository.saveQueue("feed", "番組")
        repository.saveRule(QueueRule("feed", show.feedUrl), false)
        repository.updateProgress(first.id, ListeningProgress(48_000, first.durationMs))

        commands.playDownloaded(player, first)

        assertEquals("existing", repository.preferences.getString("active_queue", null))
        assertEquals(first.id, player.currentMediaItem?.mediaId)
        assertEquals(1, player.currentMediaItemIndex)
        assertEquals(48_000L, player.currentPosition)
        assertEquals(third.id, player.getMediaItemAt(player.nextMediaItemIndex).mediaId)
        assertEquals(listOf(second.id, first.id, third.id), repository.store.queueEpisodeIds("existing"))
    }

    @Test
    fun unqueuedDownloadedEpisodePlaysBeforeTheFeedQueueAndIsRestoredOnReopen(): Unit = runBlocking {
        repository.saveQueue("news", "番組", second.id)
        repository.saveRule(QueueRule("news", show.feedUrl), false)
        repository.updateProgress(first.id, ListeningProgress(31_000, first.durationMs))

        commands.playDownloaded(player, first)
        synchronizePlaybackQueue(player, repository, repository.library.value)

        assertEquals("news", repository.preferences.getString("active_queue", null))
        assertEquals(first.id, player.currentMediaItem?.mediaId)
        assertEquals(second.id, player.getMediaItemAt(player.nextMediaItemIndex).mediaId)
        assertEquals(listOf(second.id), repository.store.queueEpisodeIds("news"))

        val service = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            val restored = ReflectionHelpers.getField<MediaSession>(service.get(), "session").player
            assertEquals(first.id, restored.currentMediaItem?.mediaId)
            assertEquals(31_000L, restored.currentPosition)
            assertEquals(second.id, restored.getMediaItemAt(restored.nextMediaItemIndex).mediaId)
            assertFalse(restored.playWhenReady)
        } finally {
            service.destroy()
        }
    }

    @Test
    fun replayingACompletedDownloadUsesTheConfiguredDefaultQueue(): Unit = runBlocking {
        repository.saveQueue("chosen", "既定", second.id)
        repository.saveQueue("disabled", "無効")
        repository.saveRule(QueueRule("disabled", show.feedUrl, enabled = false), false)
        repository.settings.setDefaultQueue("chosen")
        repository.settings.setOptions(show.feedUrl, PodcastOptions(skipStartSeconds = 45))
        repository.updateProgress(first.id, ListeningProgress(first.durationMs, first.durationMs, true))

        commands.playDownloaded(player, first)

        assertEquals("chosen", repository.preferences.getString("active_queue", null))
        assertEquals(first.id, player.currentMediaItem?.mediaId)
        assertEquals(45_000L, player.currentPosition)
        assertFalse(repository.store.progress(first.id).completed)
        assertEquals(second.id, player.getMediaItemAt(player.nextMediaItemIndex).mediaId)
    }

    @Test
    fun clearingTheCurrentFeedStopsPlaybackAndKeepsItsPosition(): Unit = runBlocking {
        repository.saveQueue("news", "ニュース", first.id)
        commands.playQueue(player, "news", first.id)
        player.seekTo(12_000)

        commands.clearFeedAndDownloads(player, show.feedUrl)

        assertFalse(player.playWhenReady)
        assertEquals(0, player.mediaItemCount)
        assertFalse(repository.preferences.contains("active_queue"))
        assertEquals(12_000L, repository.store.progress(first.id).positionMs)
        assertTrue(repository.store.queueEpisodeIds("news").isEmpty())
    }

    @Test
    fun clearingAnotherFeedKeepsTheCurrentPlaybackAndRemovesItsQueueItems(): Unit = runBlocking {
        val otherShow = Podcast("https://example.org/other", "別の番組")
        val other = first.copy(id = "other", feedUrl = otherShow.feedUrl)
        repository.store.saveFeed(PodcastFeed(otherShow, listOf(other)))
        repository.saveQueue("mixed", "いろいろ", first.id)
        repository.setQueueMembership("mixed", other.id, true)
        repository.setQueueMembership("mixed", second.id, true)
        commands.playQueue(player, "mixed", other.id)
        player.seekTo(23_000)

        commands.clearFeedAndDownloads(player, show.feedUrl)

        assertEquals(other.id, player.currentMediaItem?.mediaId)
        assertEquals(23_000L, player.currentPosition)
        assertTrue(player.playWhenReady)
        assertEquals(1, player.mediaItemCount)
        assertEquals("mixed", repository.preferences.getString("active_queue", null))
        assertEquals(listOf(other.id), repository.store.queueEpisodeIds("mixed"))
    }

    @Test
    fun queueCompletionUsesDefaultThenOtherQueuesAndStopsWithoutReplaying(): Unit = runBlocking {
        val third = first.copy(id = "three", title = "第三回")
        val fourth = first.copy(id = "four", title = "第四回")
        repository.store.saveFeed(PodcastFeed(show, listOf(third, fourth)))
        for (id in listOf("news", "other", "default")) repository.store.saveQueue(id, id)
        repository.store.addToQueue("news", first.id)
        repository.store.addToQueue("other", first.id)
        repository.store.addToQueue("other", third.id)
        repository.store.addToQueue("other", fourth.id)
        repository.store.addToQueue("default", second.id)
        repository.settings.setOptions(show.feedUrl, PodcastOptions(skipStartSeconds = 45))
        repository.updateProgress(second.id, ListeningProgress(80_000, second.durationMs))
        repository.load()
        commands.playQueue(player, "news", null)
        suspend fun finish(episode: Episode) {
            repository.updateProgress(
                episode.id,
                ListeningProgress(episode.durationMs, episode.durationMs, true),
                finished = true,
            )
            if (episode.id == first.id)
                repository.savePlaybackPosition(second.id, 90_000, second.durationMs)
            synchronizePlaybackQueue(player, repository, repository.library.value)
        }
        finish(first)
        assertEquals("default", repository.preferences.getString("active_queue", null))
        assertEquals(second.id, player.currentMediaItem?.mediaId)
        assertEquals(90_000L, player.currentPosition)
        assertTrue(player.playWhenReady)
        synchronizePlaybackQueue(player, repository, repository.library.value)
        assertEquals(second.id, player.currentMediaItem?.mediaId)
        finish(second)
        assertEquals("other", repository.preferences.getString("active_queue", null))
        assertEquals(third.id, player.currentMediaItem?.mediaId)
        assertEquals(45_000L, player.currentPosition)
        finish(third)
        assertEquals(fourth.id, player.currentMediaItem?.mediaId)
        finish(fourth)
        assertFalse(player.playWhenReady)
        assertFalse(repository.preferences.contains("active_queue"))
        synchronizePlaybackQueue(player, repository, repository.library.value)
        assertEquals(fourth.id, player.currentMediaItem?.mediaId)
        assertTrue(repository.store.queues().all { it.episodeIds.isEmpty() })
    }

    @Test
    fun deletingTheActiveQueueKeepsItsAudioUntilCompletionThenUsesAnotherQueue(): Unit =
        runBlocking {
            repository.store.saveQueue("news", "ニュース")
            repository.store.saveQueue("other", "技術")
            repository.store.addToQueue("news", first.id)
            repository.store.addToQueue("other", second.id)
            repository.settings.setDefaultQueue("missing")
            repository.load()
            commands.playQueue(player, "news", null)
            player.seekTo(30_000)
            repository.deleteQueue("news")
            synchronizePlaybackQueue(player, repository, repository.library.value)
            assertEquals(first.id, player.currentMediaItem?.mediaId)
            assertEquals(30_000L, player.currentPosition)
            assertTrue(player.playWhenReady)
            repository.updateProgress(
                first.id,
                ListeningProgress(600_000, 600_000, true),
                finished = true,
            )
            synchronizePlaybackQueue(player, repository, repository.library.value)
            assertEquals(second.id, player.currentMediaItem?.mediaId)
            assertEquals("other", repository.preferences.getString("active_queue", null))
            assertTrue(player.playWhenReady)
        }

    @Test
    fun pausedCompletionDoesNotStartTheDefaultQueue(): Unit = runBlocking {
        repository.store.saveQueue("news", "ニュース")
        repository.store.saveQueue("default", "あとで聴く")
        repository.store.addToQueue("news", first.id)
        repository.store.addToQueue("default", second.id)
        repository.load()
        commands.playQueue(player, "news", null)
        player.pause()
        repository.updateProgress(first.id, ListeningProgress(completed = true))
        synchronizePlaybackQueue(player, repository, repository.library.value)
        assertEquals(first.id, player.currentMediaItem?.mediaId)
        assertFalse(player.playWhenReady)
    }

    @Test
    fun standaloneReplayResetsCompletionAppliesStartSkipAndLeavesTheQueue(): Unit = runBlocking {
        repository.store.saveFeed(
            PodcastFeed(
                show,
                (1..1005).map { first.copy(id = "recent-$it", published = it.toLong()) },
            )
        )
        repository.load()
        assertFalse(repository.library.value.episodes.any { it.id == first.id })
        repository.settings.setOptions(show.feedUrl, PodcastOptions(skipStartSeconds = 45))
        repository.updateProgress(first.id, ListeningProgress(600_000, 600_000, true))
        repository.preferences.edit().putString("active_queue", "news").commit()
        commands.play(player, first)
        assertEquals(first.id, player.currentMediaItem?.mediaId)
        assertEquals(45_000L, player.currentPosition)
        assertTrue(player.playWhenReady)
        assertFalse(repository.store.progress(first.id).completed)
        assertFalse(repository.preferences.contains("active_queue"))
        assertTrue(repository.library.value.episodes.any { it.id == first.id })
    }

    @Test
    fun queueResumePreservesPositionAndSelectingItsCurrentEpisodeTogglesPause(): Unit =
        runBlocking {
            repository.store.saveQueue("news", "ニュース")
            repository.store.addToQueue("news", first.id)
            repository.store.addToQueue("news", second.id)
            repository.load()
            player.setMediaItem(first.mediaItem(repository), 90_000)
            repository.preferences.edit().putString("active_queue", "news").commit()
            commands.playQueue(player, "news", null)
            assertEquals(
                listOf(first.id, second.id),
                (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId },
            )
            assertEquals(90_000L, player.currentPosition)
            assertTrue(player.playWhenReady)
            commands.playQueue(player, "news", first.id)
            assertFalse(player.playWhenReady)
            commands.playQueue(player, "news", second.id)
            assertEquals(second.id, player.currentMediaItem?.mediaId)
            assertEquals(0L, player.currentPosition)
            assertTrue(player.playWhenReady)
            repository.updateProgress(first.id, ListeningProgress(90_000, first.durationMs))
            commands.previous(player)
            assertEquals(first.id, player.currentMediaItem?.mediaId)
            assertEquals(0L, player.currentPosition)
            assertEquals(0L, repository.store.progress(first.id).positionMs)
            assertTrue(player.playWhenReady)
        }

    @Test
    fun explicitChaptersPreservePauseAndOverrideStartSkipWhenChangingEpisode(): Unit = runBlocking {
        repository.settings.setOptions(show.feedUrl, PodcastOptions(skipStartSeconds = 45))
        player.setMediaItem(first.mediaItem(repository), 90_000)
        var observedPosition = -1L
        commands.playChapter(player, first, 12_000) { observedPosition = player.currentPosition }
        assertEquals(12_000L, observedPosition)
        assertEquals(12_000L, player.currentPosition)
        assertFalse(player.playWhenReady)
        assertNotEquals(androidx.media3.common.Player.STATE_IDLE, player.playbackState)

        repository.updateProgress(second.id, ListeningProgress(600_000, 600_000, true))
        repository.preferences.edit().putString("active_queue", "news").commit()
        commands.playChapter(player, second, 10_000) {}
        assertEquals(second.id, player.currentMediaItem?.mediaId)
        assertEquals(10_000L, player.currentPosition)
        assertTrue(player.playWhenReady)
        assertFalse(repository.store.progress(second.id).completed)
        assertFalse(repository.preferences.contains("active_queue"))
        assertFalse(player.currentMediaItem!!.mediaMetadata.extras!!.getBoolean("apply_start_skip"))
        assertEquals(second.id, repository.preferences.getString("current", null))
    }

    @Test
    fun clearingTheActiveQueueStopsPlaybackWithoutLosingProgressOrOtherMemberships(): Unit =
        runBlocking {
            repository.store.saveQueue("news", "ニュース")
            repository.store.saveQueue("other", "技術")
            repository.store.addToQueue("news", first.id)
            repository.store.addToQueue("other", first.id)
            repository.load()
            commands.playQueue(player, "news", null)
            player.seekTo(12_000)
            commands.clearQueueAndDownloads(player, "news")
            synchronizePlaybackQueue(player, repository, repository.library.value)
            assertEquals(0, player.mediaItemCount)
            assertFalse(player.playWhenReady)
            assertFalse(repository.preferences.contains("active_queue"))
            assertFalse(repository.preferences.contains("current"))
            assertEquals(12_000L, repository.store.progress(first.id).positionMs)
            assertFalse(repository.store.progress(first.id).completed)
            assertTrue(repository.store.queueEpisodeIds("news").isEmpty())
            assertEquals(listOf(first.id), repository.store.queueEpisodeIds("other"))
            assertEquals("ニュース", repository.store.queues().first { it.id == "news" }.name)
        }

    @Test
    fun removingCurrentAudioKeepsTheQueuePositionAndExplicitChapterPolicy(): Unit = runBlocking {
        repository.download(first)
        val manager = context.getSystemService(android.app.DownloadManager::class.java)
        val request =
            org.robolectric.Shadows.shadowOf(manager)
                .getRequest(requireNotNull(repository.store.downloadId(first.id)))
        val shadow =
            org.robolectric.shadow.api.Shadow.extract<
                org.robolectric.shadows.ShadowDownloadManager.ShadowRequest
            >(
                request
            )
        shadow.setStatus(android.app.DownloadManager.STATUS_SUCCESSFUL)
        val file =
            java.io.File(
                context.getExternalFilesDir(android.os.Environment.DIRECTORY_PODCASTS),
                "${first.id}.audio",
            )
        file.parentFile?.mkdirs()
        file.writeBytes(byteArrayOf(1, 2, 3))
        repository.load()
        player.setMediaItems(
            listOf(
                first.mediaItem(repository, applyStartSkip = false),
                second.mediaItem(repository),
            ),
            0,
            123_000,
        )
        commands.removeDownload(player, first)
        assertEquals(2, player.mediaItemCount)
        assertEquals(first.audioUrl, player.currentMediaItem!!.localConfiguration!!.uri.toString())
        assertEquals(123_000L, player.currentPosition)
        assertFalse(player.playWhenReady)
        assertFalse(player.currentMediaItem!!.mediaMetadata.extras!!.getBoolean("apply_start_skip"))
        assertFalse(file.exists())
        assertTrue(repository.store.downloadIds().isEmpty())
    }
}
