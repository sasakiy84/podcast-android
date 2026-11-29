package io.github.sasakiy84.podcast

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PodcastOpmlTest {
    private fun read(xml: String): OpmlSubscriptions = PodcastOpml.read(xml.byteInputStream())

    @Test fun importsNestedFoldersAndSkipsRepeatedFeeds(): Unit {
        val result = read("""<?xml version="1.0"?><opml version="1.0"><head><title>番組</title></head><body>
          <outline text="ニュース"><outline text="朝 &amp; 夜" type="rss" xmlUrl="https://example.org/feed?a=1&amp;b=2"/>
            <outline text="技術"><outline title="技術の話" xmlUrl="https://example.org/tech"/></outline></outline>
          <outline text="重複" xmlUrl="https://example.org/tech"/>
          <outline text="サイト" type="link" url="https://example.org/"/>
        </body></opml>""")
        assertEquals(listOf("朝 & 夜", "技術の話"), result.podcasts.map { it.title })
        assertEquals("https://example.org/feed?a=1&b=2", result.podcasts.first().feedUrl)
        assertEquals(1, result.skipped)
    }

    @Test fun rejectsUnsupportedAndRelativeUrlsButKeepsOtherSubscriptions(): Unit {
        val result = read("""<opml><body>
          <outline xmlUrl="file:///tmp/secret"/>
          <outline xmlUrl="not-a-url"/>
          <outline xmlUrl="https://user:password@example.org/rss"/>
          <outline xmlurl=" https://example.org/rss "/>
        </body></opml>""")
        assertEquals(listOf(Podcast("https://example.org/rss", "example.org")), result.podcasts)
        assertEquals(3, result.skipped)
    }

    @Test fun rejectsXmlFromOtherDocumentTypes(): Unit {
        assertThrows(PodcastException::class.java) { read("<rss/>") }
    }

    @Test fun rejectsDoctypeAndExternalEntities(): Unit {
        assertThrows(PodcastException::class.java) {
            read("""<!DOCTYPE opml [<!ENTITY external SYSTEM "file:///tmp/not-readable-by-opml">]><opml><body><outline text="&external;" xmlUrl="https://example.org/rss"/></body></opml>""")
        }
    }

    @Test fun boundsFileSizeAndXmlDepth(): Unit {
        val tooLarge = assertThrows(PodcastException::class.java) {
            PodcastOpml.read(ByteArray(5 * 1024 * 1024 + 1).inputStream())
        }
        assertTrue(tooLarge.message.orEmpty().contains("最大5MB"))
        assertThrows(PodcastException::class.java) { read("<opml><body>" + "<outline>".repeat(70) + "</outline>".repeat(70) + "</body></opml>") }
    }

    @Test fun documentProviderRoundTripPreservesSubscriptionsAndExistingListeningData(): Unit {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("podcasts.db")
        val repository = PodcastRepository(context)
        val resolver = org.robolectric.Shadows.shadowOf(context.contentResolver)
        val input = android.net.Uri.parse("content://test.documents/subscriptions.opml")
        val output = android.net.Uri.parse("content://test.documents/export.opml")
        val existing = Podcast("https://example.org/rss", "元の番組名", "配信者")
        val episode = Episode("one", existing.feedUrl, "最初の回", "https://example.org/one.mp3")
        val xml = """<opml><body>
          <outline text="OPML の番組名" xmlUrl="https://example.org/rss"/>
          <outline text="日本語 &amp; &lt;朝&gt;" xmlUrl="https://example.org/日本語?a=1&amp;b=2" htmlUrl="https://example.org/site"/>
          <outline xmlUrl="https://example.org/rss"/>
        </body></opml>"""
        try {
            repository.store.saveFeed(PodcastFeed(existing, listOf(episode)))
            repository.store.saveProgress(episode.id, ListeningProgress(123, 600))
            repository.store.saveDownload(episode.id, 42)
            repository.store.saveQueue("news", "ニュース")
            repository.store.addToQueue("news", episode.id)
            repository.store.setAutoDownload(existing.feedUrl, true)
            resolver.registerInputStream(input, xml.byteInputStream())
            assertEquals(OpmlImportResult(1, 2), kotlinx.coroutines.runBlocking { repository.importOpml(input) })
            resolver.registerInputStream(input, xml.byteInputStream())
            assertEquals(OpmlImportResult(0, 3), kotlinx.coroutines.runBlocking { repository.importOpml(input) })
            assertEquals(existing, repository.store.podcast(existing.feedUrl))
            assertEquals(episode, repository.store.episode(episode.id))
            assertEquals(123L, repository.store.progress(episode.id).positionMs)
            assertEquals(42L, repository.store.downloadId(episode.id))
            assertEquals(listOf(episode.id), repository.store.queueEpisodeIds("news"))
            assertEquals(setOf(existing.feedUrl), repository.library.value.autoDownloadFeeds)
            val bytes = ByteArrayOutputStream()
            resolver.registerOutputStream(output, bytes)
            kotlinx.coroutines.runBlocking { repository.exportOpml(output) }
            assertTrue(bytes.toString("UTF-8").contains("version=\"2.0\""))
            assertTrue(bytes.toString("UTF-8").contains("type=\"rss\""))
            val restored = PodcastOpml.read(bytes.toByteArray().inputStream())
            assertEquals(
                setOf(
                    Podcast(existing.feedUrl, existing.title),
                    Podcast("https://example.org/%E6%97%A5%E6%9C%AC%E8%AA%9E?a=1&b=2",
                        "日本語 & <朝>", website = "https://example.org/site"),
                ),
                restored.podcasts.toSet(),
            )
        } finally { repository.store.close(); context.deleteDatabase("podcasts.db") }
    }

    @Test fun malformedDocumentDoesNotPartiallyImportSubscriptions(): Unit {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("podcasts.db")
        val repository = PodcastRepository(context)
        try {
            repository.store.saveFeed(PodcastFeed(Podcast("https://example.org/existing", "登録済み"), emptyList()))
            val uri = android.net.Uri.parse("content://test.documents/broken.opml")
            org.robolectric.Shadows.shadowOf(context.contentResolver).registerInputStream(uri,
                """<opml><body><outline text="追加しない" xmlUrl="https://example.org/new"/>""".byteInputStream())
            assertThrows(PodcastException::class.java) { kotlinx.coroutines.runBlocking { repository.importOpml(uri) } }
            assertEquals(listOf("登録済み"), repository.store.library().podcasts.map { it.title })
        } finally { repository.store.close(); context.deleteDatabase("podcasts.db") }
    }

}
