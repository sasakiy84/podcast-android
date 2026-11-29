package io.github.sasakiy84.podcast

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PodcastStoreTest {
    private lateinit var store: PodcastStore
    private val podcast = Podcast("https://example.org/rss", "番組", "配信者")
    private val episode = Episode("one", podcast.feedUrl, "最初の回", "https://example.org/one.mp3")

    @Before fun open(): Unit { RuntimeEnvironment.getApplication().deleteDatabase("store-test.db"); store = PodcastStore(RuntimeEnvironment.getApplication(), "store-test.db") }
    @After fun close(): Unit { store.close(); RuntimeEnvironment.getApplication().deleteDatabase("store-test.db") }

    @Test
    fun unsubscribeRemovesOnlyThatShowsLocalData(): Unit {
        store.saveFeed(PodcastFeed(podcast, listOf(episode)))
        store.saveFeed(PodcastFeed(podcast.copy(feedUrl = "https://example.org/other"), listOf(episode.copy(id = "other", feedUrl = "https://example.org/other"))))
        store.saveProgress(episode.id, ListeningProgress(10))
        store.saveDownload(episode.id, 42)
        store.setFavorite(episode.id, true)
        store.setFavorite("other", true)
        store.unsubscribe(podcast.feedUrl)
        assertEquals(listOf("other"), store.library().episodes.map { it.id })
        assertFalse(store.library().progress.containsKey(episode.id))
        assertTrue(store.downloadIds().isEmpty())
        assertEquals(setOf("other"), store.library().favorites)
    }
}
