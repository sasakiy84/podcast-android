package io.github.sasakiy84.podcast

import android.app.Application
import android.content.ComponentName
import android.net.ConnectivityManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class PodcastsViewModel(application: Application) : AndroidViewModel(application) {
    private val podcastApplication = application as PodcastApplication
    private val repository = podcastApplication.repository
    private val mobileDataPlayback = podcastApplication.mobileDataPlayback
    private val mutableState = MutableStateFlow(PodcastUiState())
    val state: StateFlow<PodcastUiState> = mutableState
    private var controller: MediaController? = null
    private var connection: ListenableFuture<MediaController>? = null
    private val playbackCommands = PlaybackCommands(repository, { state.value }, ::launchOperation)
    private var episodeSearchJob: Job? = null
    private var episodeSearchGeneration = 0L
    private var episodeSearchActive = false
    private var episodeSearchLimit = 150
    private var pendingUndo: Pair<UndoNotice, LibraryUndo>? = null
    private var undoTimer: Job? = null
    private var managementJob: Job? = null
    private var searchJob: Job? = null
    private var previewJob: Job? = null
    private val podcastLoads = mutableMapOf<PodcastEpisodeQuery, Job>()
    private var searchGeneration: Long = 0
    private val preferenceListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (
                key in
                    setOf(
                        "wifi_only",
                        "warn_on_mobile_playback",
                        "auto_download_charging",
                        "auto_download_storage",
                        "auto_download_limit",
                        "refresh_hours",
                        "default_queue",
                        "normalize_volume",
                        "louder_volume",
                    ) ||
                    key?.startsWith("option:") == true ||
                    key == "speed" ||
                    key == "podcast_sort" ||
                    key?.startsWith("speed_for:") == true
            )
                updatePreferences()
        }
    init {
        repository.settings.listen(preferenceListener)
        viewModelScope.launch {
            mobileDataPlayback.request.collect { request ->
                mutableState.update { it.copy(mobileDataPlaybackRequest = request) }
            }
        }
        viewModelScope.launch {
            podcastApplication.playbackErrors.collect {
                mutableState.update {
                    it.copy(message = "音声を再生できませんでした。接続状態や配信元を確認し、再試行してください。")
                }
            }
        }
        viewModelScope.launch {
            repository.library.collect { library ->
                mutableState.update {
                    it.copy(library = library).withPreferences(repository.settings)
                }
            }
        }
        viewModelScope.launch {
            runOperation {
                repository.load()
                repository.configureBackgroundSync()
                repository.processAutomaticDownloads()
            }
        }
        connectPlayback()
    }

    private fun connectPlayback(): Unit {
        if (connection != null) return
        val future = MediaController.Builder(
            podcastApplication,
            SessionToken(podcastApplication, ComponentName(podcastApplication, PlaybackService::class.java)),
        ).buildAsync()
        connection = future
        future.addListener(
            {
                if (connection !== future) return@addListener
                try {
                    controller = future.get()
                    controller?.addListener(
                        object : Player.Listener {
                            override fun onEvents(player: Player, events: Player.Events): Unit {
                                updatePlayback()
                            }

                        }
                    )
                    updatePlayback()
                } catch (_: java.util.concurrent.ExecutionException) {
                    mutableState.update { it.copy(message = "プレーヤーに接続できません。アプリを開き直してください。") }
                } catch (_: CancellationException) {
                    /* The ViewModel has already been cleared. */
                }
            },
            ContextCompat.getMainExecutor(podcastApplication),
        )
    }

    private fun disconnectPlayback(): Unit {
        val pending = connection ?: return
        connection = null
        controller = null
        MediaController.releaseFuture(pending)
        mutableState.update { it.copy(playback = it.playback.copy(connected = false)) }
    }

    internal suspend fun observeVisibleScreen(): Unit = coroutineScope {
        launch {
            connectPlayback()
            try {
                awaitCancellation()
            } finally {
                disconnectPlayback()
            }
        }
        launch {
            runOperation { repository.refreshDownloadProgress() }
            repository.library.map { library ->
                when {
                    library.downloads.values.any { it.status == DownloadStatus.Running } -> 2_000L
                    library.downloads.values.any {
                        it.managerId >= 0 && it.status == DownloadStatus.Waiting
                    } -> 5_000L
                    else -> null
                }
            }.distinctUntilChanged().collectLatest { interval ->
                if (interval == null) return@collectLatest
                while (true) {
                    delay(interval)
                    runOperation { repository.refreshDownloadProgress() }
                }
            }
        }
        launch {
            updatePlayback()
            state.map { it.playback.playing && !it.playback.buffering }
                .distinctUntilChanged().collectLatest { playing ->
                    if (!playing) return@collectLatest
                    while (true) {
                        delay(1_000)
                        updatePlayback()
                    }
                }
        }
    }

    internal suspend fun refreshOnOpen(): Unit {
        if (podcastApplication.getSystemService(ConnectivityManager::class.java).activeNetwork == null) return
        val hours = repository.settings.refreshHours.takeIf { it > 0 } ?: DEFAULT_REFRESH_HOURS
        runOperation(showError = false) { repository.refreshIfDue(TimeUnit.HOURS.toMillis(hours.toLong())) }
    }

    fun dispatch(action: PodcastAction): Unit {
        when (action) {
            is PodcastAction.SearchEpisodes -> searchEpisodes(action.query, action.filter)
            PodcastAction.SuspendEpisodeSearch -> {
                episodeSearchActive = false
                episodeSearchJob?.cancel()
            }
            PodcastAction.MoreSearchEpisodes -> {
                if (
                    !state.value.episodeSearch.loading && state.value.episodeSearch.result.hasMore
                ) {
                    episodeSearchLimit += 150
                    searchEpisodes(
                        state.value.episodeSearch.query,
                        state.value.episodeSearch.filter,
                        refresh = true,
                    )
                }
            }
            is PodcastAction.PlaceQueueEpisode ->
                launchOperation {
                    repository.placeQueueEpisode(action.queueId, action.episodeId, action.beforeId)
                }
            is PodcastAction.Undo ->
                launchOperation {
                    val undo =
                        pendingUndo?.takeIf {
                            it.first.id == action.id &&
                                android.os.SystemClock.elapsedRealtime() < it.first.expiresAt
                        } ?: return@launchOperation
                    clearUndo(action.id)
                    val changed = repository.undo(undo.second)
                    mutableState.update {
                        it.copy(message = if (changed) "元に戻しました。" else "再生状態などが変わったため取り消せませんでした。")
                    }
                }
            is PodcastAction.DismissUndo -> clearUndo(action.id)
            is PodcastAction.RetryFeed -> retryFeed(action.feedUrl)
            is PodcastAction.RetryDownload ->
                launchOperation { repository.download(action.episode) }
            PodcastAction.LoadManagement -> loadManagement()
            PodcastAction.ClearArtworkCache ->
                launchOperation {
                    repository.clearArtworkCache()
                    loadManagement()
                }
            PodcastAction.RemoveCompletedDownloads ->
                launchOperation {
                    val library = state.value.library
                    library.episodes
                        .filter {
                            it.id in library.downloads && library.progress[it.id]?.completed == true
                        }
                        .forEach { playbackCommands.removeDownload(controller, it) }
                    loadManagement()
                }

            is PodcastAction.QuickQueue ->
                launchOperation {
                    repository.quickQueue(action.episodeId)
                    val name =
                        repository.library.value.queues
                            .firstOrNull { it.id == repository.settings.defaultQueue }
                            ?.name
                            .orEmpty()
                    mutableState.update { it.copy(message = "「$name」に追加しました。") }
                }
            is PodcastAction.DefaultQueue -> {
                repository.settings.setDefaultQueue(action.id)
                updatePreferences()
            }
            is PodcastAction.WifiOnly ->
                launchOperation {
                    repository.setWifiOnly(action.enabled)
                    updatePreferences()
                }
            is PodcastAction.WarnOnMobilePlayback -> repository.settings.setWarnOnMobilePlayback(action.enabled)
            is PodcastAction.RespondToMobilePlayback -> {
                val request = mobileDataPlayback.request.value
                val player = controller
                if (!action.allow) mobileDataPlayback.respond(action.requestId, false)
                else if (request != null && player?.currentMediaItem?.mediaId == request.episodeId &&
                    mobileDataPlayback.respond(action.requestId, true)
                ) {
                    player.prepare()
                    player.play()
                }
            }
            is PodcastAction.AutoDownloadChargingOnly -> launchOperation {
                repository.settings.setAutoDownloadChargingOnly(action.enabled)
                repository.processAutomaticDownloads()
            }
            is PodcastAction.AutoDownloadRequireStorage -> launchOperation {
                repository.settings.setAutoDownloadRequireStorage(action.enabled)
                repository.processAutomaticDownloads()
            }
            is PodcastAction.AutoDownloadLimit -> repository.settings.setAutoDownloadLimit(action.count)
            is PodcastAction.RefreshInterval ->
                launchOperation {
                    repository.settings.setRefreshHours(action.hours)
                    repository.configureBackgroundSync()
                    updatePreferences()
                }
            is PodcastAction.NormalizeVolume -> {
                repository.setVolumeNormalization(action.enabled)
                updatePreferences()
            }
            is PodcastAction.LouderVolume -> {
                repository.settings.setLouderVolume(action.enabled)
                updatePreferences()
            }
            PodcastAction.PreviousEpisode -> controller?.let(playbackCommands::previous) ?: Unit
            PodcastAction.NextEpisode -> controller?.let(playbackCommands::next) ?: Unit
            is PodcastAction.Search -> search(action.query, false)
            is PodcastAction.Resolve -> search(action.url, true)
            is PodcastAction.PreviewPodcast -> previewPodcast(action.feedUrl, action.retry)
            is PodcastAction.Subscribe -> {
                val feed = action.candidate.podcast.feedUrl
                if (feed in state.value.busyFeeds) return
                mutableState.update { it.copy(busyFeeds = it.busyFeeds + feed) }
                viewModelScope.launch {
                    try {
                        runOperation {
                            repository.subscribe(action.candidate)
                            mutableState.update { it.copy(message = "ポッドキャストを登録しました。") }
                        }
                    } finally {
                        mutableState.update { it.copy(busyFeeds = it.busyFeeds - feed) }
                    }
                }
            }
            is PodcastAction.Unsubscribe ->
                viewModelScope
                    .launch {
                        runOperation {
                            if (
                                state.value.library.episodes.any {
                                    it.feedUrl == action.podcast.feedUrl &&
                                        it.id == controller?.currentMediaItem?.mediaId
                                }
                            )
                                controller?.clearMediaItems()
                            repository.unsubscribe(action.podcast)
                        }
                    }
                    .let {}
            is PodcastAction.SaveQueue ->
                launchOperation { repository.saveQueue(action.id, action.name, action.episodeId) }
            is PodcastAction.DeleteQueue -> launchOperation { repository.deleteQueue(action.id) }
            is PodcastAction.ClearQueueAndDownloads ->
                launchOperation {
                    pendingUndo?.first?.id?.let(::clearUndo)
                    playbackCommands.clearQueueAndDownloads(controller, action.id)
                }
            is PodcastAction.ClearFeedAndDownloads ->
                launchOperation {
                    pendingUndo?.first?.id?.let(::clearUndo)
                    playbackCommands.clearFeedAndDownloads(controller, action.feedUrl)
                }
            is PodcastAction.QueueMembership ->
                launchOperation {
                    if (action.included)
                        repository.setQueueMembership(action.queueId, action.episodeId, true)
                    else
                        repository.removeFromQueueWithUndo(action.queueId, action.episodeId)?.let {
                            offerUndo(it, "キューから外しました。")
                        }
                }
            is PodcastAction.MoveQueueEpisode ->
                launchOperation {
                    repository.moveInQueue(action.queueId, action.episodeId, action.direction)
                }
            is PodcastAction.SaveQueueRule ->
                launchOperation { repository.saveRule(action.rule, action.applyExisting) }
            is PodcastAction.DeleteQueueRule ->
                launchOperation { repository.deleteRule(action.queueId, action.feedUrl) }
            is PodcastAction.AutoDownloadFeed ->
                launchOperation { repository.setAutoDownload(action.feedUrl, action.enabled) }
            is PodcastAction.PlayQueue ->
                controller?.let { playbackCommands.playQueue(it, action.queueId, action.episodeId) }
                    ?: Unit
            is PodcastAction.Play ->
                controller?.let {
                    if (action.fromDownloads) playbackCommands.playDownloaded(it, action.episode)
                    else playbackCommands.play(it, action.episode)
                } ?: Unit
            is PodcastAction.Seek ->
                controller?.let {
                    seekPlayback(it, action.positionMs)
                    updatePlayback()
                } ?: Unit
            is PodcastAction.Skip ->
                controller?.let {
                    seekPlayback(it, it.currentPosition + action.milliseconds)
                    updatePlayback()
                } ?: Unit
            is PodcastAction.Speed -> {
                repository.settings.setSpeed(action.speed, action.feedUrl)
                updatePreferences()
            }
            is PodcastAction.UseGlobalSpeed -> {
                repository.settings.useGlobal(action.feedUrl)
                updatePreferences()
            }
            is PodcastAction.SortPodcasts -> {
                repository.settings.setSort(action.sort)
                updatePreferences()
            }
            is PodcastAction.Favorite ->
                launchOperation { repository.setFavorite(action.episodeId, action.favorite) }
            is PodcastAction.LoadPodcast -> loadPodcast(action.query, action.more)
            is PodcastAction.LoadDescription ->
                if (action.episodeId !in state.value.descriptions)
                    viewModelScope
                        .launch {
                            runOperation {
                                val description = repository.episodeDescription(action.episodeId)
                                mutableState.update {
                                    it.copy(
                                        descriptions =
                                            (it.descriptions - action.episodeId +
                                                    (action.episodeId to description))
                                                .entries
                                                .toList()
                                                .takeLast(24)
                                                .associate { entry -> entry.toPair() }
                                    )
                                }
                            }
                        }
                        .let {}
            is PodcastAction.SetPodcastOptions ->
                launchOperation {
                    repository.setPodcastOptions(action.feedUrl, action.options)
                    updatePreferences()
                }
            PodcastAction.LoadMoreHistory -> launchOperation { repository.loadMoreHistory() }
            is PodcastAction.LoadChapters -> loadChapters(action.episodeId, action.retry)
            is PodcastAction.PlayChapter ->
                controller?.let {
                    if (action.fromDownloads && it.currentMediaItem?.mediaId != action.episode.id)
                        playbackCommands.playDownloaded(it, action.episode, action.positionMs)
                    else playbackCommands.playChapter(it, action.episode, action.positionMs, ::updatePlayback)
                } ?: Unit
            PodcastAction.LoadMoreEpisodes -> launchOperation { repository.loadMoreEpisodes() }
            is PodcastAction.Download -> launchOperation { repository.download(action.episode) }
            is PodcastAction.RemoveDownload ->
                launchOperation {
                    playbackCommands.removeDownload(controller, action.episode)
                    if (state.value.management != null) loadManagement()
                }
            is PodcastAction.MarkPlayed ->
                launchOperation {
                    repository.markPlayedWithUndo(action.episode.id, action.completed)?.let {
                        offerUndo(it, if (action.completed) "再生済みにしました。" else "未再生に戻しました。")
                    }
                }
            PodcastAction.Refresh ->
                if (!state.value.refreshing) viewModelScope.launch { refresh() }.let {}
            PodcastAction.TogglePlayback -> controller?.let(playbackCommands::toggle) ?: Unit
            PodcastAction.ClearMessage -> mutableState.update { it.copy(message = null) }
        }
    }

    private fun offerUndo(change: LibraryUndo, message: String): Unit {
        val notice =
            UndoNotice(
                java.util.UUID.randomUUID().toString(),
                message,
                android.os.SystemClock.elapsedRealtime() + 10_000,
            )
        undoTimer?.cancel()
        pendingUndo = notice to change
        mutableState.update { it.copy(undo = notice, message = null) }
        undoTimer =
            viewModelScope.launch {
                delay(10_000)
                clearUndo(notice.id)
            }
    }

    private fun clearUndo(id: String): Unit {
        if (pendingUndo?.first?.id == id) {
            pendingUndo = null
            mutableState.update { it.copy(undo = null) }
        }
    }

    private fun retryFeed(feed: String): Unit {
        if (feed in state.value.busyFeeds || state.value.refreshing) return
        mutableState.update { it.copy(busyFeeds = it.busyFeeds + feed) }
        viewModelScope.launch {
            try {
                runOperation {
                    repository.refresh(feed)
                    loadManagement()
                }
            } finally {
                mutableState.update { it.copy(busyFeeds = it.busyFeeds - feed) }
            }
        }
    }

    private fun loadManagement(): Unit {
        managementJob?.cancel()
        managementJob = viewModelScope.launch {
            mutableState.update { it.copy(managementLoading = true, managementError = null) }
            try {
                val failure = runOperation(showError = false) {
                    val snapshot = repository.management()
                    mutableState.update { it.copy(management = snapshot) }
                }
                if (failure != null) mutableState.update { it.copy(managementError = failure) }
            } finally {
                if (kotlinx.coroutines.currentCoroutineContext()[Job]?.isCancelled != true)
                    mutableState.update { it.copy(managementLoading = false) }
            }
        }
    }

    private fun searchEpisodes(
        query: String,
        filter: EpisodeFilter,
        refresh: Boolean = false,
    ): Unit {
        val old = state.value.episodeSearch
        val resume = !episodeSearchActive
        episodeSearchActive = true
        val clean = query.take(200)
        if (!refresh && !resume && old.query == clean && old.filter == filter && old.error == null)
            return
        if (old.query != clean || old.filter != filter) episodeSearchLimit = 150
        val generation = ++episodeSearchGeneration
        episodeSearchJob?.cancel()
        val changed = old.query != clean || old.filter != filter
        mutableState.update {
            it.copy(
                episodeSearch =
                    EpisodeSearchState(
                        clean,
                        filter,
                        if (changed) EpisodeSearchResult() else old.result,
                        clean.isNotBlank(),
                    )
            )
        }
        if (clean.isBlank()) return
        episodeSearchJob =
            viewModelScope.launch {
                try {
                    if (!refresh) delay(300)
                    val failure = runOperation {
                        val result = repository.searchEpisodes(clean, filter, episodeSearchLimit)
                        if (generation == episodeSearchGeneration)
                            mutableState.update {
                                it.copy(episodeSearch = it.episodeSearch.copy(result = result))
                            }
                    }
                    if (failure != null && generation == episodeSearchGeneration)
                        mutableState.update {
                            it.copy(episodeSearch = it.episodeSearch.copy(error = failure))
                        }
                } finally {
                    if (generation == episodeSearchGeneration)
                        mutableState.update {
                            it.copy(episodeSearch = it.episodeSearch.copy(loading = false))
                        }
                }
            }
    }

    fun importOpml(uri: android.net.Uri): Unit {
        if (state.value.opmlBusy) return
        mutableState.update { it.copy(opmlBusy = true) }
        viewModelScope.launch {
            var added = 0
            try {
                runOperation {
                    val result = repository.importOpml(uri)
                    added = result.added
                    val skipped = result.skipped
                    val message =
                        when {
                            added == 0 && skipped == 0 -> "OPML に番組が含まれていません。"
                            skipped > 0 -> "${added}番組をインポートしました（${skipped}件スキップ）。"
                            else -> "${added}番組をインポートしました。"
                        }
                    mutableState.update { it.copy(message = message) }
                }
            } finally {
                mutableState.update { it.copy(opmlBusy = false) }
            }
            if (added > 0 && !state.value.refreshing) refresh()
        }
    }

    fun exportOpml(uri: android.net.Uri): Unit {
        if (state.value.opmlBusy) return
        mutableState.update { it.copy(opmlBusy = true) }
        viewModelScope.launch {
            try {
                runOperation {
                    repository.exportOpml(uri)
                    mutableState.update { it.copy(message = "OPML をエクスポートしました。") }
                }
            } finally {
                mutableState.update { it.copy(opmlBusy = false) }
            }
        }
    }

    private fun search(input: String, url: Boolean): Unit {
        val generation = ++searchGeneration
        searchJob?.cancel()
        if (input.isBlank()) return
        searchJob =
            viewModelScope.launch {
                mutableState.update {
                    it.copy(
                        searching = true,
                        searched = true,
                        results = emptyList(),
                        searchError = null,
                    )
                }
                try {
                    val failure = runOperation {
                        val results =
                            if (url) repository.resolve(input) else repository.search(input)
                        mutableState.update { it.copy(results = results) }
                    }
                    if (failure != null) mutableState.update { it.copy(searchError = failure) }
                } finally {
                    if (generation == searchGeneration)
                        mutableState.update { it.copy(searching = false) }
                }
            }
    }

    private fun previewPodcast(feedUrl: String, retry: Boolean): Unit {
        if (!retry && state.value.podcastPreview?.feedUrl == feedUrl) return
        previewJob?.cancel()
        mutableState.update { it.copy(podcastPreview = PodcastPreview(feedUrl)) }
        previewJob =
            viewModelScope.launch {
                val failure =
                    runOperation(showError = false) {
                        val feed = repository.previewPodcast(feedUrl)
                        mutableState.update {
                            it.copy(
                                podcastPreview =
                                    PodcastPreview(
                                        feedUrl,
                                        feed.copy(
                                            episodes =
                                                feed.episodes
                                                    .sortedByDescending(Episode::published)
                                                    .take(50)
                                        ),
                                        feed.episodes.size,
                                        loading = false,
                                    )
                            )
                        }
                    }
                if (failure != null)
                    mutableState.update {
                        it.copy(
                            podcastPreview =
                                PodcastPreview(feedUrl, loading = false, error = failure)
                        )
                    }
            }
    }

    private suspend fun refresh(): Unit {
        mutableState.update { it.copy(refreshing = true, refreshCompleted = 0, refreshTotal = 0) }
        try {
            runOperation {
                val failed =
                    repository.refresh { done, total ->
                        mutableState.update {
                            it.copy(
                                refreshCompleted = maxOf(it.refreshCompleted, done),
                                refreshTotal = total,
                            )
                        }
                    }
                if (failed.isNotEmpty())
                    mutableState.update { it.copy(message = "${failed.size}番組を更新できませんでした。") }
            }
        } finally {
            mutableState.update { it.copy(refreshing = false) }
        }
    }

    private fun updatePreferences(): Unit {
        mutableState.update { it.withPreferences(repository.settings) }
    }

    private fun launchOperation(block: suspend () -> Unit): Unit {
        viewModelScope.launch { runOperation(block = block) }
    }

    private fun loadChapters(id: String, retry: Boolean): Unit {
        if (
            id in state.value.chaptersLoading ||
                (!retry && (id in state.value.chapters || id in state.value.chapterErrors))
        )
            return
        mutableState.update {
            it.copy(
                chaptersLoading = it.chaptersLoading + id,
                chapterErrors = it.chapterErrors - id,
            )
        }
        viewModelScope.launch {
            try {
                val failure = runOperation {
                    val chapters = repository.loadChapters(id)
                    mutableState.update {
                        it.copy(
                            chapters =
                                (it.chapters + (id to chapters))
                                    .entries
                                    .toList()
                                    .takeLast(24)
                                    .associate { e -> e.toPair() }
                        )
                    }
                }
                if (failure != null)
                    mutableState.update {
                        it.copy(chapterErrors = it.chapterErrors + (id to failure))
                    }
            } finally {
                mutableState.update { it.copy(chaptersLoading = it.chaptersLoading - id) }
            }
        }
    }

    private fun loadPodcast(query: PodcastEpisodeQuery, more: Boolean): Unit {
        val pending = podcastLoads[query]
        if (more && pending?.isActive == true) return
        pending?.cancel()
        val load = viewModelScope.launch(start = CoroutineStart.LAZY) {
            runOperation {
                val loaded = state.value.podcastPages[query]?.episodes?.size ?: 0
                val limit = if (more) loaded + 150 else maxOf(loaded, 150)
                val page = repository.podcastEpisodes(query, limit)
                mutableState.update { it.copy(podcastPages = it.podcastPages + (query to page)) }
            }
        }
        podcastLoads[query] = load
        load.invokeOnCompletion { podcastLoads.remove(query, load) }
        load.start()
    }

    private fun updatePlayback(): Unit {
        val player = controller ?: return
        val id = player.currentMediaItem?.mediaId
        mutableState.update {
            it.copy(
                playback =
                    PlaybackUi(
                        id,
                        player.playWhenReady && player.playbackState != Player.STATE_ENDED,
                        player.playbackState == Player.STATE_BUFFERING,
                        player.currentPosition.coerceAtLeast(0),
                        player.duration.coerceAtLeast(0),
                        player.playbackParameters.speed,
                        true,
                        player.hasPreviousMediaItem(),
                        player.hasNextMediaItem(),
                    )
            )
        }
    }

    private suspend fun runOperation(
        showError: Boolean = true,
        block: suspend () -> Unit,
    ): String? {
        val failure =
            try {
                block()
                null
            } catch (error: CancellationException) {
                throw error
            } catch (error: java.io.IOException) {
                error.message ?: "通信できませんでした。接続状態を確認してください。"
            } catch (_: org.json.JSONException) {
                "配信元の情報を読み取れませんでした。時間を置いて再試行してください。"
            } catch (_: android.database.SQLException) {
                "端末への保存に失敗しました。空き容量を確認してください。"
            } catch (error: IllegalArgumentException) {
                error.message ?: "入力内容を確認してください。"
            } catch (_: SecurityException) {
                "ダウンロードを開始できません。端末のストレージ設定を確認してください。"
            }
        if (showError && failure != null) mutableState.update { it.copy(message = failure) }
        return failure
    }

    override fun onCleared(): Unit {
        repository.settings.unlisten(preferenceListener)
        disconnectPlayback()
        super.onCleared()
    }
}
