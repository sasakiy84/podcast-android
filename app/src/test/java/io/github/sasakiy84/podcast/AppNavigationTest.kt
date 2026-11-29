package io.github.sasakiy84.podcast

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.RuntimeEnvironment
import kotlinx.coroutines.runBlocking

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "ja-w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val show = Podcast("https://example.org/rss", "番組")
    private val episode = Episode("one", show.feedUrl, "第一回", "https://example.org/a.mp3")
    @Test fun quickAddIsIdempotentAndPersistsItsDefaultQueue(): Unit = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("podcasts.db")
        context.getSharedPreferences("playback", 0).edit().clear().commit()
        val repository = PodcastRepository(context)
        try {
            repository.store.saveFeed(PodcastFeed(show, listOf(episode)))
            repository.quickQueue(episode.id); repository.quickQueue(episode.id)
            assertEquals(listOf("one"), repository.store.queues().single().episodeIds)
            repository.store.saveQueue("tech", "技術"); repository.settings.setDefaultQueue("tech")
            repository.quickQueue(episode.id)
            assertEquals(listOf("one"), repository.store.queueEpisodeIds("tech"))
            assertEquals(listOf("one"), repository.store.queueEpisodeIds("default"))
            assertEquals("tech", PlaybackPreferences(context.getSharedPreferences("playback", 0)).defaultQueue)
        } finally { repository.store.close(); context.deleteDatabase("podcasts.db") }
    }
    @Test fun allSubscriptionsAreScheduledAndIntervalChangesAreApplied(): Unit = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("podcasts.db")
        val repository = PodcastRepository(context)
        try {
            repository.store.saveFeed(PodcastFeed(show, listOf(episode)))
            val scheduler = context.getSystemService(android.app.job.JobScheduler::class.java)
            repository.configureBackgroundSync()
            val job = scheduler.allPendingJobs.single()
            assertEquals(6 * 3600_000L, job.intervalMillis)
            assertTrue(job.isPersisted)
            assertTrue(job.isRequireBatteryNotLow)
            assertTrue(job.requiredNetwork?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
            repository.settings.setRefreshHours(0); repository.configureBackgroundSync()
            assertTrue(scheduler.allPendingJobs.isEmpty())
            repository.settings.setRefreshHours(12); repository.configureBackgroundSync()
            assertEquals(12 * 3600_000L, scheduler.allPendingJobs.single().intervalMillis)
            repository.unsubscribe(show)
            assertTrue(scheduler.allPendingJobs.isEmpty())
        } finally { repository.store.close(); context.deleteDatabase("podcasts.db") }
    }
    @Test fun settingsRowsDispatchWifiIntervalAndDefaultQueue(): Unit {
        val events = mutableListOf<PodcastAction>()
        compose.setContent { SettingsPage(PodcastUiState(library = Library(queues = listOf(PlaybackQueue("tech", "技術")))), events::add, {}, {}, {}) }
        compose.onNodeWithText("自動ダウンロード").performClick()
        compose.onNodeWithText("Wi-Fi のみ").performClick()
        assertEquals(PodcastAction.WifiOnly(false), events.last())
        compose.onNodeWithText("充電中のみ開始").performClick()
        assertEquals(PodcastAction.AutoDownloadChargingOnly(true), events.last())
        compose.onNodeWithText("上限なし").performClick()
        assertEquals(PodcastAction.AutoDownloadLimit(Int.MAX_VALUE), events.last())
        compose.onNodeWithContentDescription("設定に戻る").performClick()
        compose.onNodeWithText("オフ").performClick()
        assertEquals(PodcastAction.RefreshInterval(0), events.last())
        compose.onNodeWithText("技術").performClick()
        assertEquals(PodcastAction.DefaultQueue("tech"), events.last())
    }

}
