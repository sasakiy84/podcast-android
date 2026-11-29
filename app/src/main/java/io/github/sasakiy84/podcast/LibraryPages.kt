@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.github.sasakiy84.podcast

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun PodcastLibrary(
    library: Library,
    sort: PodcastSort,
    open: (Podcast) -> Unit,
    add: () -> Unit,
): Unit {
    val podcasts =
        remember(library.podcasts, library.latestEpisodes, sort) { sortedPodcasts(library, sort) }
    val grid = rememberLazyGridState()
    var appliedSort by rememberSaveable { mutableStateOf(sort) }
    LaunchedEffect(sort) {
        if (appliedSort != sort) {
            grid.scrollToItem(0)
            appliedSort = sort
        }
    }
    if (podcasts.isEmpty()) {
        EmptyState("ポッドキャストを追加", "", "番組を探す", add)
        return
    }
    LazyVerticalGrid(
        GridCells.Adaptive(100.dp),
        state = grid,
        contentPadding = PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(podcasts, key = { it.feedUrl }) { podcast ->
            Box(
                Modifier.clip(RoundedCornerShape(5.dp))
                    .clickable { open(podcast) }
                    .semantics { contentDescription = podcast.title }
            ) {
                Cover(podcast.artwork, podcast.title, Modifier.fillMaxWidth().aspectRatio(1f))
            }
        }
    }
}

private const val PODCAST_EPISODE_FILTERS_KEY = "podcast-episode-filters"

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun PodcastDetails(
    podcast: Podcast,
    state: PodcastUiState,
    action: (PodcastAction) -> Unit,
    queue: (Episode) -> Unit,
    details: (Episode) -> Unit,
): Unit {
    val library = state.library
    var savedOnly by rememberSaveable(podcast.feedUrl) { mutableStateOf(false) }
    var playedOnly by rememberSaveable(podcast.feedUrl) { mutableStateOf(false) }
    var favoritesOnly by rememberSaveable(podcast.feedUrl) { mutableStateOf(false) }
    val hasFilters = savedOnly || playedOnly || favoritesOnly
    // The library already includes every saved or favorited episode, even outside the first page.
    val useLibrary = savedOnly || favoritesOnly
    val query = if (useLibrary) null else PodcastEpisodeQuery(podcast.feedUrl, playedOnly)
    val page = query?.let(state.podcastPages::get)
    val libraryEpisodes = remember(podcast.feedUrl, library.episodes) {
        library.episodes.filter { it.feedUrl == podcast.feedUrl }
    }
    val episodes = page?.episodes ?: if (query?.playedOnly == true) emptyList() else libraryEpisodes
    val visibleEpisodes = remember(
        episodes, savedOnly, playedOnly, favoritesOnly,
        library.downloads.takeIf { savedOnly },
        library.progress.takeIf { playedOnly },
        library.favorites.takeIf { favoritesOnly },
    ) {
        if (hasFilters) episodes.filter {
            (!savedOnly || library.downloads[it.id]?.status == DownloadStatus.Complete) &&
                (!playedOnly || library.progress[it.id]?.completed == true) &&
                (!favoritesOnly || it.id in library.favorites)
        } else episodes
    }
    val completedIds = if (query?.playedOnly == true) remember(library.progress) {
        library.progress.asSequence().filter { it.value.completed }.map { it.key }.toSet()
    } else emptySet()
    val swipes = remember { EpisodeSwipeState() }
    val list = rememberLazyListState()
    var settingsMenu by remember { mutableStateOf(false) }
    var automation by remember { mutableStateOf(false) }
    var sourceMenu by remember { mutableStateOf(false) }
    var speedMenu by remember { mutableStateOf(false) }
    var clearing by rememberSaveable(podcast.feedUrl) { mutableStateOf(false) }
    val canClear = remember(libraryEpisodes, library.queues, library.downloads.keys) {
        val feedEpisodeIds = libraryEpisodes.mapTo(hashSetOf()) { it.id }
        library.downloads.keys.any { it in feedEpisodeIds } ||
            library.queues.any { queue -> queue.episodeIds.any { it in feedEpisodeIds } }
    }
    val episodeCount = library.episodeCounts[podcast.feedUrl]
    LaunchedEffect(
        query, episodeCount, library.latestEpisodes[podcast.feedUrl], completedIds,
    ) {
        if (query != null) action(PodcastAction.LoadPodcast(query))
    }
    LaunchedEffect(list.isScrollInProgress) { if (list.isScrollInProgress) swipes.openId = null }
    fun returnToFirstResult(): Unit {
        swipes.openId = null
        val header = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == PODCAST_EPISODE_FILTERS_KEY }
        if (header != null && list.firstVisibleItemIndex > header.index)
            list.requestScrollToItem(header.index)
    }
    LazyColumn(
        modifier = Modifier.testTag("podcast-episodes-list"),
        state = list,
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            PodcastHeader(
                podcast,
                episodeCount ?: state.podcastPages[PodcastEpisodeQuery(podcast.feedUrl)]?.total
                    ?: libraryEpisodes.size,
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { speedMenu = true }) {
                    Text("再生速度 ${state.podcastSpeeds[podcast.feedUrl] ?: state.globalSpeed}×")
                }
                TextButton(onClick = { sourceMenu = true }) { Text("購読元") }
                IconButton(onClick = { settingsMenu = true }) { Icon(AppIcons.Settings, "番組の設定") }
            }
        }
        item {
            TextButton(onClick = { clearing = true }, enabled = canClear) {
                Text("すべてのキューから外して保存音声を削除")
            }
        }
        if (podcast.description.isNotBlank()) item { CollapsibleDescription(podcast.description) }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("新着を自動ダウンロード", style = MaterialTheme.typography.titleSmall)
                }
                Switch(
                    checked = podcast.feedUrl in state.library.autoDownloadFeeds,
                    onCheckedChange = {
                        action(PodcastAction.AutoDownloadFeed(podcast.feedUrl, it))
                    },
                )
            }
        }
        item { TextButton(onClick = { automation = true }) { Text("キューへの自動追加") } }
        stickyHeader(key = PODCAST_EPISODE_FILTERS_KEY) {
            Column(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
                    .testTag(PODCAST_EPISODE_FILTERS_KEY),
            ) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "エピソード",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    if (hasFilters) TextButton(onClick = {
                        returnToFirstResult()
                        savedOnly = false
                        playedOnly = false
                        favoritesOnly = false
                    }) {
                        Text("解除", Modifier.clearAndSetSemantics { contentDescription = "絞り込みを解除" })
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PodcastFilterChip("保存済み", savedOnly, AppIcons.DownloadDone) {
                        returnToFirstResult()
                        savedOnly = !savedOnly
                    }
                    PodcastFilterChip("再生済み", playedOnly, AppIcons.PlayCircleOutline) {
                        returnToFirstResult()
                        playedOnly = !playedOnly
                    }
                    PodcastFilterChip("お気に入り", favoritesOnly, AppIcons.StarBorder) {
                        returnToFirstResult()
                        favoritesOnly = !favoritesOnly
                    }
                }
            }
        }
        if (visibleEpisodes.isEmpty()) item {
            Text(
                when {
                    query?.playedOnly == true && page == null -> "エピソードを読み込み中…"
                    hasFilters -> "条件に合うエピソードはありません。"
                    else -> "公開されている音声エピソードはありません。"
                },
            )
        }
        items(visibleEpisodes, key = { it.id }) {
            EpisodeCard(
                it,
                podcast,
                state,
                action,
                details,
                onQueue = queue,
                swipes = swipes,
                showPodcastTitle = false,
            )
        }
        if (query != null && page != null && page.episodes.size < page.total)
            item {
                TextButton(
                    onClick = { action(PodcastAction.LoadPodcast(query, more = true)) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("さらに表示")
                }
            }
    }
    if (clearing)
        ConfirmationSheet(
            "番組の保存音声とキュー登録を削除しますか？",
            "「${podcast.title}」のエピソードをすべてのキューから外し、保存音声を削除します。この番組を再生中の場合は停止します。",
            "削除",
            onDismiss = { clearing = false },
            onConfirm = {
                action(PodcastAction.ClearFeedAndDownloads(podcast.feedUrl))
                clearing = false
            },
        )
    if (automation) PodcastAutomationSheet(podcast, state, action) { automation = false }
    if (settingsMenu) PodcastSettingsSheet(podcast, state, action) { settingsMenu = false }
    if (sourceMenu) PodcastSourceSheet(podcast) { sourceMenu = false }
    if (speedMenu)
        PlaybackSpeedSheet(
            state,
            podcast.feedUrl,
            podcastScope = true,
            action = action,
            dismiss = { speedMenu = false },
        )
}

@Composable
private fun PodcastFilterChip(
    label: String,
    selected: Boolean,
    icon: ImageVector,
    onClick: () -> Unit,
): Unit {
    val colors = MaterialTheme.colorScheme
    Surface(
        selected = selected,
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = if (selected) colors.secondaryContainer else colors.background,
        contentColor = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
        border = if (selected) null else BorderStroke(1.dp, colors.outline),
    ) {
        Row(
            Modifier.heightIn(min = 32.dp).padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(if (selected) AppIcons.Check else icon, null, Modifier.size(16.dp))
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
internal fun EpisodesPage(
    state: PodcastUiState,
    action: (PodcastAction) -> Unit,
    queue: (Episode) -> Unit,
    backEnabled: Boolean = true,
    details: (Episode, Boolean) -> Unit,
): Unit {
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var focusSearch by remember { mutableStateOf(false) }
    val searchFocusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(searching, focusSearch) {
        if (searching && focusSearch) {
            searchFocusRequester.requestFocus()
            focusSearch = false
        }
    }
    var filter by rememberSaveable { mutableStateOf(EpisodeFilter.Downloaded) }
    val swipes = remember { EpisodeSwipeState() }
    val list = rememberLazyListState()
    val searchList = rememberLazyListState()
    var appliedQuery by rememberSaveable { mutableStateOf(query) }
    var appliedFilter by rememberSaveable { mutableStateOf(filter) }
    val visibleList = if (query.isNotBlank()) searchList else list
    LaunchedEffect(visibleList.isScrollInProgress) {
        if (visibleList.isScrollInProgress) swipes.openId = null
    }
    LaunchedEffect(query, filter) {
        if (appliedQuery != query || appliedFilter != filter) {
            searchList.requestScrollToItem(0)
            appliedQuery = query
            appliedFilter = filter
        }
        action(PodcastAction.SearchEpisodes(query, filter))
    }
    DisposableEffect(Unit) { onDispose { action(PodcastAction.SuspendEpisodeSearch) } }
    androidx.activity.compose.BackHandler(enabled = backEnabled && searching) {
        searching = false
        query = ""
    }
    val searchFocus = LocalFocusManager.current
    val localSearch = state.episodeSearch
    val queryReady = localSearch.query == query && localSearch.filter == filter
    val sourceEpisodes =
        if (query.isNotBlank()) {
            if (queryReady) localSearch.result.episodes else emptyList()
        } else if (filter == EpisodeFilter.History)
            state.library.historyIds.mapNotNull { id ->
                state.library.episodes.firstOrNull { it.id == id }
            }
        else state.library.episodes
    val episodes =
        sourceEpisodes
            .filter { episode ->
                when (filter) {
                    EpisodeFilter.All,
                    EpisodeFilter.History -> true
                    EpisodeFilter.Unplayed -> state.library.progress[episode.id]?.completed != true
                    EpisodeFilter.Downloaded -> state.library.downloads.containsKey(episode.id)
                    EpisodeFilter.Favorites -> episode.id in state.library.favorites
                }
            }
            .let { episodes ->
                if (filter == EpisodeFilter.Downloaded)
                    episodes.sortedByDescending {
                        state.library.downloads[it.id]?.downloadOrder ?: Long.MIN_VALUE
                    }
                else episodes
            }
    Column {
        if (searching)
            OutlinedTextField(
                query,
                { query = it.take(200) },
                label = { Text("タイトル・説明を検索") },
                singleLine = true,
                modifier =
                    Modifier.fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .focusRequester(searchFocusRequester),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions =
                    KeyboardActions(
                        onSearch = {
                            searchFocus.clearFocus()
                            action(PodcastAction.SearchEpisodes(query, filter))
                        }
                    ),
                trailingIcon = {
                    IconButton(
                        onClick = {
                            searching = false
                            query = ""
                        }
                    ) {
                        Icon(AppIcons.Close, "検索を閉じる")
                    }
                },
            )
        Row(verticalAlignment = Alignment.CenterVertically) {
            LazyRow(
                modifier = Modifier.weight(1f).testTag("episode-filters"),
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(EpisodeFilter.entries, key = { it.name }) { item ->
                    FilterChip(
                        selected = filter == item,
                        onClick = { filter = item },
                        label = { Text(item.label) },
                    )
                }
            }
            if (!searching)
                IconButton(
                    onClick = {
                        searching = true
                        focusSearch = true
                    }
                ) {
                    Icon(AppIcons.Search, "エピソードを検索")
                }
        }
        if (query.isNotBlank() && (localSearch.loading || !queryReady))
            LinearProgressIndicator(Modifier.fillMaxWidth())
        if (query.isNotBlank() && queryReady && localSearch.error != null)
            Text(
                localSearch.error,
                Modifier.padding(16.dp),
                color = MaterialTheme.colorScheme.error,
            )
        if (query.isNotBlank() && (localSearch.loading || !queryReady) && episodes.isEmpty()) {
            Spacer(Modifier.weight(1f))
        } else if (query.isNotBlank() && queryReady && localSearch.error != null) {
            EmptyState("検索できませんでした", "", "再試行") {
                action(PodcastAction.SearchEpisodes(query, filter))
            }
        } else if (episodes.isEmpty()) {
            EmptyState(
                if (query.isNotBlank()) {
                    if (localSearch.loading || !queryReady) "検索中" else "エピソードが見つかりませんでした"
                } else
                    when (filter) {
                        EpisodeFilter.Downloaded -> "ダウンロードはまだありません"
                        EpisodeFilter.Favorites -> "お気に入りはまだありません"
                        EpisodeFilter.History -> "再生履歴はまだありません"
                        else -> "エピソードはまだありません"
                    },
                "",
            )
        } else
            LazyColumn(
                modifier = Modifier.testTag("episodes-list"),
                state = visibleList,
                contentPadding = PaddingValues(horizontal = 16.dp),
            ) {
                items(episodes, key = { it.id }) { episode ->
                    val fromDownloads = filter == EpisodeFilter.Downloaded
                    EpisodeCard(
                        episode,
                        state.library.podcasts.firstOrNull { it.feedUrl == episode.feedUrl },
                        state,
                        { event ->
                            if (fromDownloads && event is PodcastAction.Play)
                                action(event.copy(fromDownloads = true))
                            else action(event)
                        },
                        { details(it, fromDownloads) },
                        onQueue = queue,
                        swipes = swipes,
                    )
                }
                if (query.isNotBlank() && queryReady && localSearch.result.hasMore)
                    item {
                        TextButton(
                            onClick = { action(PodcastAction.MoreSearchEpisodes) },
                            enabled = !localSearch.loading,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("さらに表示")
                        }
                    }
                if (
                    query.isBlank() &&
                        filter == EpisodeFilter.History &&
                        state.library.hasMoreHistory
                )
                    item {
                        TextButton(
                            onClick = { action(PodcastAction.LoadMoreHistory) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("さらに表示")
                        }
                    }
                if (
                    query.isBlank() &&
                        state.library.hasMoreEpisodes &&
                        filter in listOf(EpisodeFilter.All, EpisodeFilter.Unplayed)
                )
                    item {
                        TextButton(
                            onClick = { action(PodcastAction.LoadMoreEpisodes) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("さらに表示")
                        }
                    }
            }
    }
}

@Composable
internal fun EpisodeCard(
    episode: Episode,
    podcast: Podcast?,
    state: PodcastUiState,
    action: (PodcastAction) -> Unit,
    details: (Episode) -> Unit,
    onQueue: (Episode) -> Unit = {},
    swipes: EpisodeSwipeState = remember { EpisodeSwipeState() },
    removeFromQueue: (() -> Unit)? = null,
    showPodcastTitle: Boolean = true,
    extra: @Composable (() -> Unit) -> Unit = {},
): Unit {
    val progress = state.library.progress[episode.id]
    var contextMenu by remember(episode.id) { mutableStateOf(false) }
    val share = rememberEpisodeSharing(episode, state)
    val context = LocalContext.current
    fun copyTitle() {
        context
            .getSystemService(android.content.ClipboardManager::class.java)
            .setPrimaryClip(android.content.ClipData.newPlainText("エピソード", episode.title))
    }
    val playback = state.playback.takeIf { it.episodeId == episode.id && it.playing }
    val playing = playback != null
    EpisodeSwipeActions(episode, state, action, swipes, remove = removeFromQueue) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth()
                    .combinedClickable(
                        onClick = {
                            swipes.openId = null
                            details(episode)
                        },
                        onLongClick = { contextMenu = true },
                    )
                    .semantics { contentDescription = "エピソード詳細: ${episode.title}" }
                    .padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showPodcastTitle)
                    Cover(
                        podcast?.artwork.orEmpty(),
                        podcast?.title ?: episode.title,
                        Modifier.size(48.dp).semantics {
                            contentDescription = "番組画像: ${podcast?.title.orEmpty()}"
                        },
                    )
                Column(
                    Modifier.weight(1f).alpha(if (progress?.completed == true) 0.55f else 1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (episode.published > 0)
                        Text(
                            DateTimeFormatter.ofPattern("M月d日")
                                .withZone(ZoneId.systemDefault())
                                .format(Instant.ofEpochMilli(episode.published)),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    Text(
                        episode.title,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (showPodcastTitle && podcast != null)
                            Text(
                                podcast.title,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        if (episode.id in state.library.favorites)
                            Icon(
                                AppIcons.Star,
                                "お気に入り",
                                Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        val duration = playback?.durationMs?.takeIf { it > 0 }
                            ?: progress?.durationMs?.takeIf { it > 0 }
                            ?: episode.durationMs
                        val position = playback?.positionMs ?: progress?.positionMs ?: 0
                        val time =
                            when {
                                progress?.completed == true -> "再生済み"
                                position > 0 && duration > 0 ->
                                    "残り${formatDuration(duration - position)}"
                                duration > 0 -> formatDuration(duration)
                                else -> ""
                            }
                        Text(
                            time,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        state.library.downloads[episode.id]?.let { download ->
                            Icon(
                                when (download.status) {
                                    DownloadStatus.Complete -> AppIcons.DownloadDone
                                    DownloadStatus.Failed -> AppIcons.ErrorOutline
                                    else -> AppIcons.Downloading
                                },
                                when (download.status) {
                                    DownloadStatus.Complete -> "ダウンロード済み"
                                    DownloadStatus.Failed -> "ダウンロード失敗"
                                    else -> "ダウンロード中"
                                },
                                Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = {
                                swipes.openId = null
                                action(PodcastAction.Play(episode))
                            },
                            enabled = state.playback.connected,
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(
                                if (playing) AppIcons.PauseCircleOutline
                                else AppIcons.PlayCircleOutline,
                                if (playing) "一時停止: ${episode.title}" else "再生: ${episode.title}",
                                Modifier.size(30.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
            DropdownMenu(expanded = contextMenu, onDismissRequest = { contextMenu = false }) {
                DropdownMenuItem(
                    text = { Text("デフォルトキューに追加") },
                    enabled = progress?.completed != true,
                    onClick = {
                        contextMenu = false
                        action(PodcastAction.QuickQueue(episode.id))
                    },
                )
                DropdownMenuItem(
                    text = { Text("キューに追加・編集") },
                    onClick = {
                        contextMenu = false
                        onQueue(episode)
                    },
                )
                val downloaded =
                    state.library.downloads[episode.id]?.status in
                        listOf(
                            DownloadStatus.Complete,
                            DownloadStatus.Running,
                            DownloadStatus.Waiting,
                        )
                DropdownMenuItem(
                    text = { Text(if (downloaded) "ダウンロードを削除" else "ダウンロード") },
                    onClick = {
                        contextMenu = false
                        action(
                            if (downloaded) PodcastAction.RemoveDownload(episode)
                            else PodcastAction.Download(episode)
                        )
                    },
                )
                DropdownMenuItem(
                    text = {
                        Text(if (episode.id in state.library.favorites) "お気に入りを解除" else "お気に入りに追加")
                    },
                    onClick = {
                        contextMenu = false
                        action(
                            PodcastAction.Favorite(
                                episode.id,
                                episode.id !in state.library.favorites,
                            )
                        )
                    },
                )
                DropdownMenuItem(
                    text = { Text(if (progress?.completed == true) "未再生に戻す" else "再生済みにする") },
                    onClick = {
                        contextMenu = false
                        action(PodcastAction.MarkPlayed(episode, progress?.completed != true))
                    },
                )
                DropdownMenuItem(
                    text = { Text("タイトルをコピー") },
                    onClick = {
                        contextMenu = false
                        copyTitle()
                    },
                )
                DropdownMenuItem(
                    text = { Text("共有・コピー") },
                    onClick = {
                        contextMenu = false
                        share()
                    },
                )
                extra { contextMenu = false }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        }
    }
}

@Composable
internal fun SearchPage(
    state: PodcastUiState,
    action: (PodcastAction) -> Unit,
    open: (PodcastCandidate) -> Unit,
    subscribe: (PodcastCandidate) -> Unit,
): Unit {
    var input by rememberSaveable { mutableStateOf("") }
    var byUrl by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    fun submit(): Unit {
        focus.clearFocus()
        action(if (byUrl) PodcastAction.Resolve(input) else PodcastAction.Search(input))
    }
    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier.padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !byUrl, onClick = { byUrl = false }, label = { Text("番組名") })
                FilterChip(
                    selected = byUrl,
                    onClick = { byUrl = true },
                    label = { Text("URLから登録") },
                )
            }
            OutlinedTextField(
                value = input,
                onValueChange = {
                    input = it
                    if (it.startsWith("https://") || it.startsWith("http://")) byUrl = true
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(if (byUrl) "番組URL・RSS URL" else "番組名・キーワード") },
                keyboardOptions =
                    KeyboardOptions(
                        keyboardType = if (byUrl) KeyboardType.Uri else KeyboardType.Text,
                        imeAction = ImeAction.Search,
                    ),
                keyboardActions =
                    KeyboardActions(
                        onSearch = { if (input.isNotBlank() && !state.searching) submit() }
                    ),
            )
            Button(
                onClick = { submit() },
                shape = RoundedCornerShape(8.dp),
                enabled = input.isNotBlank() && !state.searching,
                modifier = Modifier.align(Alignment.End),
            ) {
                if (state.searching)
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Icon(AppIcons.Search, null)
                Spacer(Modifier.width(8.dp))
                Text(if (byUrl) "番組を確認" else "検索する")
            }
            if (!byUrl)
                Text(
                    "Apple Podcasts",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
        }
        if (state.searching)
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        else if (state.searchError != null) {
            EmptyState("検索できませんでした", state.searchError)
        } else if (state.results.isEmpty()) {
            if (state.searched) EmptyState("番組が見つかりませんでした", "別の番組名で検索してください。")
        } else
            LazyColumn(
                modifier = Modifier.testTag("podcast-search-results"),
                contentPadding = PaddingValues(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state.results.any { it.source.contains("候補") })
                    item {
                        Text("番組名・配信者を確認して登録してください。", style = MaterialTheme.typography.bodyMedium)
                    }
                items(state.results, key = { it.podcast.feedUrl }) { candidate ->
                    val p = candidate.podcast
                    val subscribed = state.library.podcasts.any { it.feedUrl == p.feedUrl }
                    Column {
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { open(candidate) }
                                .semantics { contentDescription = "番組を開く: ${p.title}" }
                                .padding(vertical = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Cover(p.artwork, p.title, Modifier.size(64.dp))
                            Column(
                                Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    p.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    p.author,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    candidate.source,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(
                                onClick = {
                                    if (subscribed) open(candidate) else subscribe(candidate)
                                },
                                enabled = p.feedUrl !in state.busyFeeds,
                            ) {
                                Text(
                                    if (subscribed) "開く"
                                    else if (p.feedUrl in state.busyFeeds) "登録中…" else "登録する"
                                )
                            }
                        }
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        )
                    }
                }
            }
    }
}
