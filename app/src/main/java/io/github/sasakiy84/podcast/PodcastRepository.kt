package io.github.sasakiy84.podcast

import android.content.Context
import android.net.Uri
import androidx.core.database.sqlite.transaction
import coil.imageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class PodcastRepository(
    private val context: Context,
    private val directory: PodcastDirectory = PodcastDirectory(),
    private val fetchFeed: ((String) -> PodcastFeed)? = null,
) {
    val store: PodcastStore = PodcastStore(context)
    val preferences: android.content.SharedPreferences =
        context.getSharedPreferences("playback", Context.MODE_PRIVATE)
    val settings = PlaybackPreferences(preferences)
    internal val loudnessProfiles = LoudnessProfiles(context, settings)
    private var episodeLimit = 1000
    private var historyLimit = 150
    private val notifications = PodcastNotifications(context)
    private val refreshPermits = kotlinx.coroutines.sync.Semaphore(3)
    private val feedRefreshLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private val downloadStorage = PodcastDownloadStorage(context, store, loudnessProfiles)
    private val analysisMutex = Mutex()
    private val mutex = Mutex()
    private val mutableLibrary = MutableStateFlow(Library())
    val library: StateFlow<Library> = mutableLibrary

    suspend fun load(): Unit = withContext(Dispatchers.IO) { mutex.withLock { publish() } }

    fun setVolumeNormalization(enabled: Boolean): Unit {
        settings.setNormalizeVolume(enabled)
        AudioAnalysisJob.schedule(context)
    }

    /** One worker, one file at a time. Deletion/re-download wins over an in-flight analysis. */
    internal suspend fun analyzeDownloadedAudio(): Boolean =
        withContext(Dispatchers.IO) {
            analysisMutex.withLock analysis@{
                val deadline = android.os.SystemClock.elapsedRealtime() + 120_000
                val candidates = mutex.withLock { pendingAudioAnalyses() }
                for (candidate in candidates) {
                    coroutineContext.ensureActive()
                    if (!settings.normalizeVolume) return@analysis false
                    if (android.os.SystemClock.elapsedRealtime() >= deadline) return@analysis true
                    val valid =
                        mutex.withLock {
                            store.downloadId(candidate.id) == candidate.managerId &&
                                candidate.file.isFile &&
                                candidate.file.length() == candidate.size &&
                                candidate.file.lastModified() == candidate.modified
                        }
                    if (!valid) continue
                    val level =
                        try {
                            kotlinx.coroutines.withTimeoutOrNull(120_000) {
                                analyzeSavedAudio(candidate.file)
                            }
                        } catch (error: kotlinx.coroutines.CancellationException) {
                            throw error
                        } catch (error: android.media.MediaCodec.CodecException) {
                            if (error.isTransient || error.isRecoverable) return@analysis true
                            null
                        } catch (_: java.io.IOException) {
                            null
                        } catch (_: SecurityException) {
                            null
                        } catch (_: IllegalArgumentException) {
                            null
                        } catch (_: IllegalStateException) {
                            null
                        }
                    mutex.withLock {
                        if (
                            store.downloadId(candidate.id) == candidate.managerId &&
                                candidate.file.isFile &&
                                candidate.file.length() == candidate.size &&
                                candidate.file.lastModified() == candidate.modified
                        ) {
                            loudnessProfiles.save(candidate.id, candidate.file, level)
                        }
                    }
                }
                mutex.withLock { pendingAudioAnalyses().isNotEmpty() }
            }
        }

    private data class AnalysisCandidate(
        val id: String,
        val managerId: Long,
        val file: java.io.File,
        val size: Long,
        val modified: Long,
    )

    private fun pendingAudioAnalyses(): List<AnalysisCandidate> =
        downloads().mapNotNull { (id, info) ->
            val file = downloadStorage.downloadFile(id)
            if (
                info.status == DownloadStatus.Complete &&
                    file != null &&
                    loudnessProfiles.needsAnalysis(id, file)
            ) {
                AnalysisCandidate(id, info.managerId, file, file.length(), file.lastModified())
            } else null
        }

    suspend fun search(query: String): List<PodcastCandidate> =
        withContext(Dispatchers.IO) { directory.search(query) }

    suspend fun resolve(url: String): List<PodcastCandidate> =
        withContext(Dispatchers.IO) { directory.resolve(url) }

    /** Reading a search result must not subscribe, notify, or enqueue downloads. */
    suspend fun previewPodcast(feedUrl: String): PodcastFeed =
        withContext(Dispatchers.IO) { requireNotNull(fetch(feedUrl, FeedValidators()).feed) }

    suspend fun importOpml(uri: Uri): OpmlImportResult =
        withContext(Dispatchers.IO) {
            val subscriptions =
                try {
                    val input =
                        context.contentResolver.openInputStream(uri)
                            ?: throw PodcastException("OPML ファイルを開けませんでした。")
                    input.use(PodcastOpml::read)
                } catch (error: PodcastException) {
                    throw error
                } catch (_: java.io.IOException) {
                    throw PodcastException("OPML ファイルを開けませんでした。")
                } catch (_: SecurityException) {
                    throw PodcastException("OPML ファイルにアクセスできませんでした。")
                }
            val result = mutex.withLock {
                val added = store.importSubscriptions(subscriptions.podcasts).size
                publish()
                OpmlImportResult(added, subscriptions.skipped + subscriptions.podcasts.size - added)
            }
            if (result.added > 0) configureBackgroundSync()
            result
        }

    suspend fun exportOpml(uri: Uri): Unit =
        withContext(Dispatchers.IO) {
            val podcasts = mutex.withLock { store.podcasts() }
            try {
                val output =
                    context.contentResolver.openOutputStream(uri, "wt")
                        ?: throw PodcastException("OPML ファイルに保存できませんでした。")
                output.use { PodcastOpml.write(podcasts, it) }
            } catch (_: java.io.IOException) {
                throw PodcastException("OPML ファイルに保存できませんでした。")
            } catch (_: SecurityException) {
                throw PodcastException("OPML ファイルにアクセスできませんでした。")
            }
        }

    suspend fun subscribe(candidate: PodcastCandidate): Unit =
        withContext(Dispatchers.IO) {
            val result = fetch(candidate.podcast.feedUrl, FeedValidators())
            val feed = requireNotNull(result.feed)
            mutex.withLock {
                store.writableDatabase.transaction {
                    store.saveFeed(feed, settings.autoDownloadLimit)
                    store.recordFeedUpdate(
                        feed.podcast.feedUrl,
                        result.validators,
                        System.currentTimeMillis(),
                    )
                }
                publish()
            }
            configureBackgroundSync()
            processAutomaticDownloads()
        }

    suspend fun refresh(
        feedUrl: String? = null,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): List<String> = refreshFeeds(feedUrl, 0, onProgress)

    internal suspend fun refreshIfDue(minimumAgeMs: Long): Unit {
        refreshFeeds(null, minimumAgeMs) { _, _ -> }
    }

    private suspend fun refreshFeeds(
        feedUrl: String?,
        minimumAgeMs: Long,
        onProgress: (Int, Int) -> Unit,
    ): List<String> =
        withContext(Dispatchers.IO) {
            val podcasts =
                mutex.withLock {
                    val checks = if (minimumAgeMs > 0) store.feedUpdates() else emptyMap()
                    val now = System.currentTimeMillis()
                    store.podcasts().filter {
                        (feedUrl == null || it.feedUrl == feedUrl) &&
                            isFeedDue(checks[it.feedUrl]?.checkedMs ?: 0L, now, minimumAgeMs)
                    }
                }
            if (podcasts.isEmpty() && minimumAgeMs > 0) return@withContext emptyList()
            val completed = java.util.concurrent.atomic.AtomicInteger()
            val permits = refreshPermits
            var lastPublish = 0L
            val failed =
                kotlinx.coroutines.coroutineScope {
                    podcasts
                        .map { podcast ->
                            async {
                                feedRefreshLocks
                                    .getOrPut(podcast.feedUrl) { Mutex() }
                                    .withLock {
                                        permits.withPermit {
                                            try {
                                                val validators =
                                                    mutex.withLock {
                                                        if (minimumAgeMs > 0 && !isFeedDue(
                                                                store.lastFeedCheck(podcast.feedUrl),
                                                                System.currentTimeMillis(),
                                                                minimumAgeMs,
                                                            )
                                                        ) null else store.feedValidators(podcast.feedUrl)
                                                    } ?: return@withPermit null
                                                val result = fetch(podcast.feedUrl, validators)
                                                coroutineContext.ensureActive()
                                                val feed = result.feed
                                                mutex.withLock {
                                                    if (store.podcast(podcast.feedUrl) != null) {
                                                        val newEpisodes =
                                                            store.writableDatabase.transaction {
                                                                val saved = feed?.let {
                                                                    store.saveFeed(it, settings.autoDownloadLimit)
                                                                }.orEmpty()
                                                                store.recordFeedUpdate(
                                                                    podcast.feedUrl,
                                                                    result.validators,
                                                                    System.currentTimeMillis(),
                                                                )
                                                                saved
                                                            }
                                                        if (
                                                            feed != null &&
                                                                settings
                                                                    .options(podcast.feedUrl)
                                                                    .notifications
                                                        )
                                                            notifications.newEpisodes(
                                                                feed.podcast,
                                                                newEpisodes,
                                                            )
                                                        val now =
                                                            android.os.SystemClock.elapsedRealtime()
                                                        if (now - lastPublish >= 750) {
                                                            publish()
                                                            lastPublish = now
                                                        }
                                                    }
                                                }
                                                null
                                            } catch (
                                                error: kotlinx.coroutines.CancellationException) {
                                                throw error
                                            } catch (error: java.io.IOException) {
                                                recordRefreshFailure(podcast, error)
                                            } catch (error: IllegalArgumentException) {
                                                recordRefreshFailure(podcast, error)
                                            } catch (error: android.database.SQLException) {
                                                recordRefreshFailure(podcast, error)
                                            } finally {
                                                onProgress(
                                                    completed.incrementAndGet(),
                                                    podcasts.size,
                                                )
                                            }
                                        }
                                    }
                            }
                        }
                        .awaitAll()
                        .filterNotNull()
                }
            mutex.withLock { publish() }
            processAutomaticDownloads()
            failed
        }

    private fun isFeedDue(checkedMs: Long, now: Long, minimumAgeMs: Long): Boolean =
        minimumAgeMs == 0L || checkedMs == 0L || checkedMs <= now - minimumAgeMs || checkedMs > now

    private fun fetch(url: String, validators: FeedValidators): FeedFetchResult =
        fetchFeed?.let { FeedFetchResult(it(url), FeedValidators()) }
            ?: directory.fetchFeed(url, validators)

    private suspend fun recordRefreshFailure(podcast: Podcast, error: Exception): String {
        mutex.withLock {
            try {
                store.recordFeedUpdate(
                    podcast.feedUrl,
                    null,
                    System.currentTimeMillis(),
                    error.message ?: "更新できませんでした。",
                )
            } catch (_: android.database.SQLException) {
                /* A storage failure must not abort other subscriptions. */
            }
        }
        return podcast.title
    }

    suspend fun searchEpisodes(
        query: String,
        filter: EpisodeFilter,
        limit: Int,
    ): EpisodeSearchResult =
        withContext(Dispatchers.IO) { store.searchEpisodes(query, filter, limit) }

    internal suspend fun markPlayedWithUndo(id: String, completed: Boolean): LibraryUndo? =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val change = store.markPlayedWithUndo(id, completed)
                publish()
                change
            }
        }

    internal suspend fun removeFromQueueWithUndo(queueId: String, id: String): LibraryUndo? =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val change = store.removeFromQueueWithUndo(queueId, id)
                publish()
                change
            }
        }

    internal suspend fun undo(change: LibraryUndo): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val changed = store.undo(change)
                publish()
                changed
            }
        }

    suspend fun placeQueueEpisode(queueId: String, id: String, beforeId: String?): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                store.placeQueueEpisode(queueId, id, beforeId)
                publish()
            }
        }

    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    suspend fun management(): LibraryManagement =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                publishDownloads()
                val library = mutableLibrary.value
                fun size(file: java.io.File?): Long =
                    file
                        ?.takeIf { it.exists() }
                        ?.walkTopDown()
                        ?.filter { it.isFile }
                        ?.sumOf { it.length() } ?: 0
                LibraryManagement(
                    StorageUsage(
                        size(
                            context.getExternalFilesDir(android.os.Environment.DIRECTORY_PODCASTS)
                        ),
                        (context.imageLoader.diskCache?.size ?: 0),
                        availableAudioBytes(),
                    ),
                    library.downloads
                        .mapNotNull { (id, download) ->
                            store.episode(id)?.let {
                                ManagedDownload(
                                    it,
                                    library.podcasts
                                        .firstOrNull { p -> p.feedUrl == it.feedUrl }
                                        ?.title
                                        .orEmpty(),
                                    download,
                                )
                            }
                        }
                        .sortedWith(
                            compareBy<ManagedDownload> {
                                    it.download.status == DownloadStatus.Complete
                                }
                                .thenByDescending { it.download.downloadOrder }
                        ),
                )
            }
        }

    private fun availableAudioBytes(): Long {
        val directory =
            context.getExternalFilesDir(android.os.Environment.DIRECTORY_PODCASTS)
                ?: context.filesDir
        // Report the actual volume's free space. DownloadManager owns allocation/reclaim policy.
        return android.os.StatFs(directory.path).availableBytes
    }

    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    suspend fun clearArtworkCache(): Unit =
        withContext(Dispatchers.IO) {
            context.imageLoader.memoryCache?.clear()
            context.imageLoader.diskCache?.clear()
        }

    suspend fun setWifiOnly(enabled: Boolean): Unit {
        settings.setWifiOnly(enabled)
        processAutomaticDownloads()
    }

    suspend fun quickQueue(id: String): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val queueId =
                    settings.defaultQueue.takeIf { id -> store.queues().any { it.id == id } }
                        ?: "default"
                settings.setDefaultQueue(queueId)
                if (store.queues().none { it.id == queueId }) store.saveQueue(queueId, "あとで聴く")
                require(!store.progress(id).completed) { "未再生に戻してから追加してください。" }
                store.addToQueue(queueId, id)
                publish()
            }
        }

    suspend fun loadMoreHistory(): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                historyLimit += 150
                publish()
            }
        }

    suspend fun loadChapters(id: String): List<EpisodeChapter> =
        withContext(Dispatchers.IO) {
            val episode = mutex.withLock { store.episode(id) } ?: return@withContext emptyList()
            if (episode.chapters.isNotEmpty() || episode.chaptersUrl.isBlank()) episode.chapters
            else
                EpisodeChapters.decode(
                    PodcastHttp().get(episode.chaptersUrl).body,
                    episode.chaptersUrl,
                )
        }

    suspend fun setPodcastOptions(feed: String, value: PodcastOptions): Unit {
        settings.setOptions(feed, value)
        configureBackgroundSync()
    }

    suspend fun loadMoreEpisodes(): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                episodeLimit += 500
                publish()
            }
        }

    suspend fun podcastEpisodes(query: PodcastEpisodeQuery, limit: Int): PodcastEpisodePage =
        withContext(Dispatchers.IO) {
            mutex.withLock { store.podcastEpisodes(query.feedUrl, limit, query.playedOnly) }
        }

    suspend fun episodeDescription(id: String): String =
        withContext(Dispatchers.IO) { mutex.withLock { store.episode(id)?.description.orEmpty() } }

    suspend fun setFavorite(id: String, favorite: Boolean): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                store.setFavorite(id, favorite)
                publish()
            }
        }

    suspend fun unsubscribe(podcast: Podcast): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                for (episode in store.library().episodes.filter { it.feedUrl == podcast.feedUrl }) {
                    downloadStorage.remove(episode.id)
                }
                store.unsubscribe(podcast.feedUrl)
                cancelEmptyAutomaticDownloadJob()
                publish()
            }
            configureBackgroundSync()
        }

    suspend fun download(episode: Episode): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val existing = downloads()[episode.id]
                if (existing != null && existing.status != DownloadStatus.Failed &&
                    !existing.canStartManually) return@withLock
                downloadStorage.enqueue(store.episode(episode.id) ?: episode)
                cancelAutomaticDownload(episode.id)
                publishDownloads()
            }
        }

    suspend fun removeDownload(episode: Episode): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                cancelAutomaticDownload(episode.id)
                downloadStorage.remove(episode.id)
                publishDownloads()
            }
        }

    internal suspend fun savePlaybackPosition(id: String, positionMs: Long, durationMs: Long): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock { store.saveProgress(id, ListeningProgress(positionMs, durationMs)) }
        }

    suspend fun updateProgress(
        id: String,
        progress: ListeningProgress,
        resetCompletion: Boolean = false,
        listened: Boolean = false,
        finished: Boolean = false,
    ): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                store.saveProgress(id, progress, resetCompletion, listened)
                if (finished && progress.completed && !store.isFavorite(id)) {
                    cancelAutomaticDownload(id)
                    downloadStorage.remove(id)
                }
                publish()
            }
        }

    suspend fun saveQueue(id: String, name: String, episodeId: String? = null): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (episodeId != null)
                    require(!store.progress(episodeId).completed) {
                        "再生済みのエピソードは、未再生に戻してから追加してください。"
                    }
                store.saveQueue(id, name)
                if (episodeId != null) store.addToQueue(id, episodeId)
                publish()
            }
        }

    suspend fun deleteQueue(id: String): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                store.deleteQueue(id)
                publish()
            }
            configureBackgroundSync()
        }

    suspend fun clearQueueAndDownloads(id: String): Set<String> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val episodes = store.queueEpisodeIds(id).toSet()
                removeDownloads(episodes)
                store.clearQueue(id)
                publish()
                episodes
            }
        }

    internal suspend fun clearFeedAndDownloads(feedUrl: String): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val episodes = store.feedCleanupEpisodeIds(feedUrl)
                try {
                    removeDownloads(episodes)
                    store.clearFeedQueueEntries(feedUrl)
                } finally {
                    publish()
                }
            }
        }

    private fun removeDownloads(episodeIds: Iterable<String>): Unit {
        for (id in episodeIds) {
            store.cancelAutomaticDownload(id)
            downloadStorage.remove(id)
        }
        cancelEmptyAutomaticDownloadJob()
    }

    suspend fun setQueueMembership(queueId: String, episodeId: String, included: Boolean): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (included) {
                    require(!store.progress(episodeId).completed) {
                        "再生済みのエピソードは、未再生に戻してから追加してください。"
                    }
                    store.addToQueue(queueId, episodeId)
                } else store.removeFromQueue(queueId, episodeId)
                publish()
            }
        }

    suspend fun moveInQueue(queueId: String, episodeId: String, direction: Int): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                store.moveInQueue(queueId, episodeId, direction)
                publish()
            }
        }

    suspend fun saveRule(rule: QueueRule, applyExisting: Boolean): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (rule.queueId == "default" && store.queues().none { it.id == "default" })
                    store.saveQueue("default", "あとで聴く")
                store.saveRule(rule, applyExisting)
                publish()
            }
            configureBackgroundSync()
            processAutomaticDownloads()
        }

    suspend fun deleteRule(queueId: String, feedUrl: String): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                store.deleteRule(queueId, feedUrl)
                publish()
            }
            configureBackgroundSync()
            processAutomaticDownloads()
        }

    suspend fun setAutoDownload(feedUrl: String, enabled: Boolean): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                store.setAutoDownload(feedUrl, enabled)
                publish()
            }
            configureBackgroundSync()
            processAutomaticDownloads()
        }

    suspend fun configureBackgroundSync(): Unit =
        withContext(Dispatchers.IO) {
            PodcastSyncJob.schedule(
                context,
                store.podcasts().isNotEmpty(),
                settings.refreshHours,
            )
        }

    internal suspend fun processAutomaticDownloads(): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val pending = store.automaticDownloadIds()
                if (pending.isEmpty()) return@withLock false
                val queueEpisodes = store.queues().associate { it.id to it.episodeIds.toHashSet() }
                val rules = store.rules().filter { it.enabled && it.autoDownload }
                val autoDownloadFeeds = store.autoDownloadFeeds()
                val submitted = store.downloadIds()
                val waitingReason by lazy { AutomaticDownloadJob.waitingReason(context, settings) }
                var blocked = false
                try {
                    for (id in pending) {
                        coroutineContext.ensureActive()
                        val episode = if (id in submitted) null else store.episode(id)
                        if (
                            episode != null && !store.progress(id).completed &&
                                (episode.feedUrl in autoDownloadFeeds ||
                                    rules.any { rule ->
                                        queueEpisodes[rule.queueId]?.contains(id) == true &&
                                            rule.matches(episode)
                                    })
                        ) {
                            if (waitingReason != null) {
                                blocked = true
                                continue
                            }
                            downloadStorage.enqueue(episode, unmetered = settings.wifiOnly)
                        }
                        // A started or failed request is now represented in downloads.
                        store.cancelAutomaticDownload(id)
                    }
                } finally {
                    publishDownloads()
                }
                AutomaticDownloadJob.schedule(context, settings, blocked)
                blocked
            }
        }

    private fun cancelAutomaticDownload(id: String): Unit {
        if (store.cancelAutomaticDownload(id)) cancelEmptyAutomaticDownloadJob()
    }

    private fun cancelEmptyAutomaticDownloadJob(): Unit {
        if (store.automaticDownloadIds().isEmpty()) AutomaticDownloadJob.schedule(context, settings, false)
    }

    fun audioUri(episode: Episode): Uri = downloadStorage.audioUri(episode, mutableLibrary.value)

    internal suspend fun refreshDownloadCompletion(managerId: Long): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (managerId in store.downloadIds().values) {
                    publishDownloads()
                    if (mutableLibrary.value.downloads.values.any {
                        it.managerId == managerId && it.status == DownloadStatus.Complete
                    }) AudioAnalysisJob.schedule(context)
                }
            }
        }

    internal suspend fun refreshDownloadProgress(): Unit =
        withContext(Dispatchers.IO) { mutex.withLock { publishDownloads() } }

    private fun publishDownloads(): Unit {
        mutableLibrary.value = mutableLibrary.value.copy(downloads = downloads())
    }

    private fun publish(): Unit {
        mutableLibrary.value =
            store
                .library(episodeLimit, preferences.getString("current", null), historyLimit)
                .copy(downloads = downloads())
        if (
            settings.normalizeVolume &&
                mutableLibrary.value.downloads.any { (id, info) ->
                    info.status == DownloadStatus.Complete &&
                        downloadStorage.downloadFile(id)?.let {
                            loudnessProfiles.needsAnalysis(id, it)
                        } == true
                }
        )
            AudioAnalysisJob.schedule(context)
    }

    private fun downloads(): Map<String, EpisodeDownload> {
        val registered = downloadStorage.downloads()
        val pending = store.automaticDownloadIds().filterNot { it in registered }
        if (pending.isEmpty()) return registered
        val reason = AutomaticDownloadJob.waitingReason(context, settings) ?: "開始待ち"
        return registered + pending.mapIndexed { index, id ->
            id to EpisodeDownload(NO_DOWNLOAD_REQUEST, DownloadStatus.Waiting, reason = reason,
                downloadOrder = registered.size.toLong() + index, canStartManually = true)
        }
    }
}
