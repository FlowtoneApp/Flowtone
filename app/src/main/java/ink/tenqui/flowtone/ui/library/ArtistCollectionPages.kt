package ink.tenqui.flowtone.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ink.tenqui.flowtone.BuildConfig
import ink.tenqui.flowtone.core.model.LocalAlbum
import ink.tenqui.flowtone.core.model.Song
import ink.tenqui.flowtone.data.online.ProviderAlbum
import ink.tenqui.flowtone.data.online.ProviderPlaylist
import ink.tenqui.flowtone.data.online.ProviderPlaylistSearchItem
import ink.tenqui.flowtone.data.online.ProviderSong
import ink.tenqui.flowtone.data.online.providerScopedArtistAlbums
import ink.tenqui.flowtone.data.online.providerScopedArtistPlaylists
import ink.tenqui.flowtone.data.online.providerScopedArtistSongs
import ink.tenqui.flowtone.data.online.toPresentationSong
import ink.tenqui.flowtone.data.online.toSearchItem
import ink.tenqui.flowtone.ui.components.FlowtoneCollectionArtworkCard
import ink.tenqui.flowtone.ui.components.FlowtoneCollectionArtworkCardSkeleton
import ink.tenqui.flowtone.ui.components.FlowtoneTopBarContentHeight
import ink.tenqui.flowtone.ui.components.PageMotion
import ink.tenqui.flowtone.ui.components.PageTransitionPhase
import ink.tenqui.flowtone.ui.components.PageTransitionScope
import ink.tenqui.flowtone.ui.components.PaginationActionRow
import ink.tenqui.flowtone.ui.components.PaginationLoadingMoreRow
import ink.tenqui.flowtone.ui.components.PaginationNoticeRow
import ink.tenqui.flowtone.ui.components.SongListItem
import ink.tenqui.flowtone.ui.components.SongListItemSkeleton
import ink.tenqui.flowtone.ui.components.rememberGridCardPageMotion
import ink.tenqui.flowtone.ui.components.rightSwipeBackGesture
import ink.tenqui.flowtone.ui.components.shouldTriggerEntityPaginationLoadMore
import ink.tenqui.flowtone.viewmodel.ProviderPaginatedCollectionState
import kotlinx.coroutines.flow.distinctUntilChanged

private val ArtistCollectionHorizontalPadding = 20.dp
private val ArtistCollectionTopGap = 12.dp
private val ArtistCollectionBottomPadding = 28.dp

@Composable
internal fun ArtistSongsPage(
    entryKey: String,
    isPageActive: Boolean = true,
    hasLocalContent: Boolean,
    providerId: String? = null,
    localSongs: List<Song>,
    providerSongsPage: ProviderPaginatedCollectionState<ProviderSong>? = null,
    orderTitle: String?,
    currentSong: Song?,
    onLocalSongClick: (List<Song>, Int) -> Unit,
    onProviderSongClick: (List<ProviderSong>, Int) -> Unit,
    onRetrySongs: () -> Unit = {},
    onLoadMoreSongs: (manual: Boolean) -> Unit = {},
    onBack: () -> Unit,
    pageTransition: PageTransitionScope,
    artistTopBarOcclusionProgress: Float,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    val providerSongs = remember(providerId, providerSongsPage?.items, hasLocalContent) {
        if (!hasLocalContent && providerId != null) {
            providerScopedArtistSongs(providerSongsPage?.items.orEmpty(), providerId)
        } else {
            emptyList()
        }
    }
    val songs = remember(localSongs, providerSongs, hasLocalContent) {
        if (hasLocalContent) localSongs else providerSongs.map(ProviderSong::toPresentationSong)
    }
    val songKeys = remember(songs, providerSongs, hasLocalContent) {
        if (hasLocalContent) {
            songs.mapIndexed { index, song -> "local-song:${song.id}:$index" }
        } else {
            providerSongs.map { song -> "provider-song:${song.identity.stableKey}" }
        }
    }
    val songsPresentation = artistSongsSectionPresentation(
        hasLocalContent = hasLocalContent,
        hasSongs = songs.isNotEmpty(),
        pageState = providerSongsPage
    )
    val footerModel = remember(hasLocalContent, providerSongsPage, songs.isNotEmpty()) {
        if (!hasLocalContent && songs.isNotEmpty()) {
            artistPaginationFooterModel(providerSongsPage)
        } else {
            null
        }
    }
    val displayOrderTitle = orderTitle?.trim()?.takeIf(String::isNotEmpty)
    val headerItemCount = if (displayOrderTitle != null) 1 else 0

    val initialSongKeys = remember(entryKey) { songKeys.toSet() }
    val visibleSongKeys by remember(listState, songKeys, headerItemCount) {
        derivedStateOf {
            providerDynamicRowViewportKeys(
                visibleItemIndices = listState.layoutInfo.visibleItemsInfo.map { it.index },
                headerItemCount = headerItemCount,
                rowKeys = songKeys
            )
        }
    }
    val dynamicEnterScope = rememberProviderRowEnterScope(
        sessionKey = "$entryKey:artist-songs",
        rowKeys = songKeys,
        viewportKeys = visibleSongKeys,
        initiallyEnteredKeys = initialSongKeys,
        phase = pageTransition.phase,
        awaitViewportKeys = false
    )

    ArtistCollectionAutoLoadMoreEffect(
        hasLocalContent = hasLocalContent,
        isPageActive = isPageActive,
        transitionPhase = pageTransition.phase,
        pageState = providerSongsPage,
        nearBottomProvider = {
            shouldTriggerEntityPaginationLoadMore(
                visibleItemIndices = listState.layoutInfo.visibleItemsInfo.map { it.index },
                headerItemCount = headerItemCount,
                entityCount = songs.size,
                prefetchRemainingCount = ArtistSongsPrefetchRemainingCount
            )
        },
        onLoadMore = { onLoadMoreSongs(false) }
    )

    val density = LocalDensity.current
    val topPadding = with(density) { WindowInsets.statusBars.getTop(this).toDp() } +
        FlowtoneTopBarContentHeight + ArtistCollectionTopGap
    if (BuildConfig.DEBUG) {
        val diagnosticSongSamples = listState.layoutInfo.visibleItemsInfo
            .mapNotNull { item ->
                val songIndex = item.index - headerItemCount
                val key = songKeys.getOrNull(songIndex) ?: return@mapNotNull null
                ItemMotionDiagnosticSample(
                    key = key,
                    lazyIndex = item.index,
                    ordinal = songIndex,
                    order = songIndex + 1,
                    orderCount = PageMotion.DefaultOrderCount,
                    motionProgress = pageTransition.progress,
                    layoutXPx = 0,
                    layoutYPx = item.offset,
                    widthPx = listState.layoutInfo.viewportSize.width,
                    heightPx = item.size
                )
            }
            .take(5)
        ItemMotionDiagnostic(
            sessionKey = "artist-songs:${if (hasLocalContent) "local" else "provider"}",
            page = "ArtistSongs",
            transition = pageTransition,
            samples = diagnosticSongSamples,
            snapshotSource = "global-index/default-24"
        )
    }

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(top = topPadding, bottom = ArtistCollectionBottomPadding),
        modifier = modifier
            .fillMaxSize()
            .artistTopBarContentOcclusion(
                topBarHeight = topPadding - ArtistCollectionTopGap,
                progress = artistTopBarOcclusionProgress
            )
            .rightSwipeBackGesture(onBack)
    ) {
        if (displayOrderTitle != null) {
            item(key = "artist-songs-order") {
                Text(
                    text = displayOrderTitle,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Medium,
                    modifier = pageTransition.elementModifier(0)
                        .padding(
                            start = ArtistCollectionHorizontalPadding,
                            end = ArtistCollectionHorizontalPadding,
                            bottom = 8.dp
                        )
                )
            }
        }

        when (songsPresentation) {
            ArtistSectionPresentation.Loading -> {
                items(ArtistLoadingSkeletonCount, key = { index -> "artist-songs-loading-$index" }) { index ->
                    SongListItemSkeleton(
                        modifier = pageTransition.elementModifier(index + 1)
                            .padding(horizontal = 8.dp)
                    )
                }
            }

            ArtistSectionPresentation.Error -> {
                item(key = "artist-songs-error") {
                    ArtistInlineRetryMessage(
                        message = "歌曲加载失败",
                        onRetry = onRetrySongs,
                        modifier = pageTransition.elementModifier(1)
                            .fillMaxWidth()
                            .padding(horizontal = ArtistCollectionHorizontalPadding, vertical = 12.dp)
                    )
                }
            }

            ArtistSectionPresentation.ContinuationPaused -> {
                item(key = "artist-songs-paused") {
                    ArtistInlineRetryMessage(
                        message = "前序分页暂无可展示歌曲",
                        actionText = "继续加载",
                        onRetry = { onLoadMoreSongs(true) },
                        modifier = pageTransition.elementModifier(1)
                            .fillMaxWidth()
                            .padding(horizontal = ArtistCollectionHorizontalPadding, vertical = 12.dp)
                    )
                }
            }

            ArtistSectionPresentation.ProtocolError -> {
                item(key = "artist-songs-protocol-error") {
                    ArtistInlineRetryMessage(
                        message = "歌曲分页游标异常，已停止加载",
                        actionText = "重新加载",
                        onRetry = onRetrySongs,
                        modifier = pageTransition.elementModifier(1)
                            .fillMaxWidth()
                            .padding(horizontal = ArtistCollectionHorizontalPadding, vertical = 12.dp)
                    )
                }
            }

            ArtistSectionPresentation.Hidden -> {
                item(key = "artist-songs-unavailable") {
                    ArtistCollectionEmptyText(
                        text = "当前来源不支持查看歌手歌曲",
                        modifier = pageTransition.elementModifier(1)
                    )
                }
            }

            ArtistSectionPresentation.Empty -> {
                item(key = "artist-songs-empty") {
                    ArtistCollectionEmptyText(
                        text = if (hasLocalContent) "没有找到该艺术家的歌曲" else "暂无歌曲",
                        modifier = pageTransition.elementModifier(1)
                    )
                }
            }

            ArtistSectionPresentation.Ready -> {
                itemsIndexed(
                    items = songs,
                    key = { index, _ -> songKeys[index] }
                ) { index, song ->
                    val songKey = songKeys[index]
                    val order = (index + 1).coerceAtMost(PageMotion.DefaultOrderCount - 1)
                    val transitionModifier = { pageTransition.elementModifier(order) }
                    val rowMotionModifier = when {
                        !hasLocalContent && songKey !in initialSongKeys ->
                            dynamicEnterScope.providerRowFadeModifier(
                                rowKey = songKey,
                                pageTransition = pageTransition,
                                order = order,
                                orderCount = PageMotion.DefaultOrderCount,
                                outgoingModifier = transitionModifier
                            )
                        pageTransition.phase == PageTransitionPhase.Current -> Modifier
                        else -> transitionModifier()
                    }
                    SongListItem(
                        song = song,
                        isCurrentSong = currentSong?.id == song.id || currentSong?.uri == song.uri,
                        onClick = {
                            if (hasLocalContent) onLocalSongClick(localSongs, index)
                            else onProviderSongClick(providerSongs, index)
                        },
                        extensionArtwork = providerSongs.getOrNull(index)?.artwork
                            .takeIf { !hasLocalContent },
                        modifier = rowMotionModifier.padding(horizontal = 8.dp)
                    )
                }
                artistListPaginationFooterItem(
                    key = "artist-songs-pagination-footer",
                    footerModel = footerModel,
                    onManualContinue = { onLoadMoreSongs(true) }
                )
            }
        }
    }
}

@Composable
internal fun ArtistAlbumsPage(
    entryKey: String,
    isPageActive: Boolean = true,
    artistCloudColor: Color,
    hasLocalContent: Boolean,
    providerId: String? = null,
    localAlbums: List<LocalAlbum>,
    providerAlbumsPage: ProviderPaginatedCollectionState<ProviderAlbum>? = null,
    onOpenAlbum: (Long) -> Unit,
    onOpenProviderAlbum: (ProviderAlbum) -> Unit,
    onRetryAlbums: () -> Unit = {},
    onLoadMoreAlbums: (manual: Boolean) -> Unit = {},
    onBack: () -> Unit,
    pageTransition: PageTransitionScope,
    artistTopBarOcclusionProgress: Float,
    modifier: Modifier = Modifier
) {
    val gridState = rememberLazyGridState()
    val providerAlbums = remember(providerId, providerAlbumsPage?.items, hasLocalContent) {
        if (!hasLocalContent && providerId != null) {
            providerScopedArtistAlbums(providerAlbumsPage?.items.orEmpty(), providerId)
        } else {
            emptyList()
        }
    }
    val albumsPresentation = artistAlbumsSectionPresentation(
        hasLocalContent = hasLocalContent,
        hasAlbums = if (hasLocalContent) localAlbums.isNotEmpty() else providerAlbums.isNotEmpty(),
        pageState = providerAlbumsPage
    )
    val footerModel = remember(hasLocalContent, providerAlbumsPage, providerAlbums.isNotEmpty()) {
        if (!hasLocalContent && providerAlbums.isNotEmpty()) {
            artistPaginationFooterModel(providerAlbumsPage)
        } else {
            null
        }
    }
    val providerAlbumKeys = remember(providerAlbums) {
        providerAlbums.map { album -> album.identity.stableKey }
    }
    val initialProviderAlbumKeys = remember(entryKey) { providerAlbumKeys.toSet() }
    val visibleProviderAlbumKeys by remember(gridState, providerAlbumKeys) {
        derivedStateOf {
            providerDynamicRowViewportKeys(
                visibleItemIndices = gridState.layoutInfo.visibleItemsInfo.map { it.index },
                headerItemCount = 0,
                rowKeys = providerAlbumKeys
            )
        }
    }
    val dynamicEnterScope = rememberProviderRowEnterScope(
        sessionKey = "$entryKey:artist-albums-enter",
        rowKeys = providerAlbumKeys,
        viewportKeys = visibleProviderAlbumKeys,
        initiallyEnteredKeys = initialProviderAlbumKeys,
        phase = pageTransition.phase,
        awaitViewportKeys = false
    )
    val gridMotion = rememberGridCardPageMotion(
        sessionKey = entryKey,
        gridState = gridState,
        pageTransition = pageTransition
    )

    ArtistCollectionAutoLoadMoreEffect(
        hasLocalContent = hasLocalContent,
        isPageActive = isPageActive,
        transitionPhase = pageTransition.phase,
        pageState = providerAlbumsPage,
        nearBottomProvider = {
            shouldTriggerEntityPaginationLoadMore(
                visibleItemIndices = gridState.layoutInfo.visibleItemsInfo.map { it.index },
                headerItemCount = 0,
                entityCount = providerAlbums.size,
                prefetchRemainingCount = ArtistGridPrefetchRemainingCount
            )
        },
        onLoadMore = { onLoadMoreAlbums(false) }
    )

    val density = LocalDensity.current
    val topPadding = with(density) { WindowInsets.statusBars.getTop(this).toDp() } +
        FlowtoneTopBarContentHeight + ArtistCollectionTopGap
    if (BuildConfig.DEBUG) {
        val diagnosticAlbumSamples = gridState.layoutInfo.visibleItemsInfo
            .sortedWith(compareBy({ item -> item.offset.y }, { item -> item.offset.x }, { item -> item.index }))
            .mapNotNull { item ->
                val state = gridMotion.diagnosticState(item.key) ?: return@mapNotNull null
                ItemMotionDiagnosticSample(
                    key = item.key,
                    lazyIndex = item.index,
                    ordinal = state.visibleOrdinal,
                    order = state.order,
                    orderCount = state.orderCount,
                    motionProgress = state.pageProgress,
                    layoutXPx = item.offset.x,
                    layoutYPx = item.offset.y,
                    widthPx = item.size.width,
                    heightPx = item.size.height
                )
            }
            .take(5)
        ItemMotionDiagnostic(
            sessionKey = "$entryKey:artist-albums",
            page = "ArtistAlbums",
            transition = pageTransition,
            samples = diagnosticAlbumSamples,
            snapshotSource = gridMotion.diagnosticSnapshotSource(),
            frozenKeys = gridMotion.diagnosticKeys()
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .rightSwipeBackGesture(onBack)
    ) {
        ArtistCloudBackground(accentColor = artistCloudColor)
        when (albumsPresentation) {
            ArtistSectionPresentation.Loading -> {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 140.dp),
                    userScrollEnabled = false,
                    contentPadding = PaddingValues(
                        start = ArtistCollectionHorizontalPadding,
                        top = topPadding,
                        end = ArtistCollectionHorizontalPadding,
                        bottom = ArtistCollectionBottomPadding
                    ),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .artistTopBarContentOcclusion(
                            topBarHeight = topPadding - ArtistCollectionTopGap,
                            progress = artistTopBarOcclusionProgress
                        )
                ) {
                    items(ArtistAlbumLoadingSkeletonCount, key = { index -> "artist-albums-loading-$index" }) { index ->
                        FlowtoneCollectionArtworkCardSkeleton(
                            modifier = pageTransition.elementModifier(index).fillMaxWidth()
                        )
                    }
                }
            }

            ArtistSectionPresentation.Error -> {
                ArtistCollectionTopStateBox(
                    topPadding = topPadding,
                    artistTopBarOcclusionProgress = artistTopBarOcclusionProgress
                ) {
                    ArtistInlineRetryMessage(
                        message = "专辑加载失败",
                        onRetry = onRetryAlbums,
                        modifier = pageTransition.elementModifier(0)
                            .fillMaxWidth()
                            .padding(horizontal = ArtistCollectionHorizontalPadding, vertical = 12.dp)
                    )
                }
            }

            ArtistSectionPresentation.ContinuationPaused -> {
                ArtistCollectionTopStateBox(
                    topPadding = topPadding,
                    artistTopBarOcclusionProgress = artistTopBarOcclusionProgress
                ) {
                    ArtistInlineRetryMessage(
                        message = "前序分页暂无可展示专辑",
                        actionText = "继续加载",
                        onRetry = { onLoadMoreAlbums(true) },
                        modifier = pageTransition.elementModifier(0)
                            .fillMaxWidth()
                            .padding(horizontal = ArtistCollectionHorizontalPadding, vertical = 12.dp)
                    )
                }
            }

            ArtistSectionPresentation.ProtocolError -> {
                ArtistCollectionTopStateBox(
                    topPadding = topPadding,
                    artistTopBarOcclusionProgress = artistTopBarOcclusionProgress
                ) {
                    ArtistInlineRetryMessage(
                        message = "专辑分页游标异常，已停止加载",
                        actionText = "重新加载",
                        onRetry = onRetryAlbums,
                        modifier = pageTransition.elementModifier(0)
                            .fillMaxWidth()
                            .padding(horizontal = ArtistCollectionHorizontalPadding, vertical = 12.dp)
                    )
                }
            }

            ArtistSectionPresentation.Hidden,
            ArtistSectionPresentation.Empty -> {
                ArtistCollectionTopStateBox(
                    topPadding = topPadding,
                    artistTopBarOcclusionProgress = artistTopBarOcclusionProgress
                ) {
                    ArtistCollectionEmptyText(
                        text = when {
                            hasLocalContent -> "没有找到该艺术家的专辑"
                            albumsPresentation == ArtistSectionPresentation.Hidden -> "当前来源不支持查看歌手专辑"
                            else -> "暂无专辑"
                        },
                        modifier = pageTransition.elementModifier(0)
                    )
                }
            }

            ArtistSectionPresentation.Ready -> {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 140.dp),
                    state = gridState,
                    contentPadding = PaddingValues(
                        start = ArtistCollectionHorizontalPadding,
                        top = topPadding,
                        end = ArtistCollectionHorizontalPadding,
                        bottom = ArtistCollectionBottomPadding
                    ),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .artistTopBarContentOcclusion(
                            topBarHeight = topPadding - ArtistCollectionTopGap,
                            progress = artistTopBarOcclusionProgress
                        )
                ) {
                    if (hasLocalContent) {
                        itemsIndexed(localAlbums, key = { _, album -> album.id }) { _, album ->
                            Box(
                                contentAlignment = Alignment.TopCenter,
                                modifier = gridMotion.itemModifier(album.id).fillMaxWidth()
                            ) {
                                FlowtoneCollectionArtworkCard(
                                    title = album.title,
                                    subtitle = "${album.songs.size} 首歌曲",
                                    artworkUri = album.artworkUri,
                                    onClick = { onOpenAlbum(album.id) },
                                    titleMaxLines = 2,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    } else {
                        itemsIndexed(
                            providerAlbums,
                            key = { index, _ -> providerAlbumKeys[index] }
                        ) { index, album ->
                            val cardKey = providerAlbumKeys[index]
                            val cardModifier = if (cardKey !in initialProviderAlbumKeys) {
                                dynamicEnterScope.providerRowFadeModifier(
                                    rowKey = cardKey,
                                    pageTransition = pageTransition,
                                    order = 0,
                                    orderCount = 1,
                                    outgoingModifier = { gridMotion.itemModifier(cardKey) }
                                )
                            } else {
                                gridMotion.itemModifier(cardKey)
                            }
                            Box(
                                contentAlignment = Alignment.TopCenter,
                                modifier = cardModifier.fillMaxWidth()
                            ) {
                                FlowtoneCollectionArtworkCard(
                                    title = album.title,
                                    subtitle = album.songCount?.let { "$it 首歌曲" }
                                        ?: album.artist.ifBlank { "未知艺术家" },
                                    extensionArtwork = album.artwork,
                                    onClick = { onOpenProviderAlbum(album) },
                                    titleMaxLines = 2,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        artistGridPaginationFooterItem(
                            key = "artist-albums-pagination-footer",
                            footerModel = footerModel,
                            onManualContinue = { onLoadMoreAlbums(true) },
                            modifier = gridMotion.itemModifier("artist-albums-pagination-footer")
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ArtistPlaylistsPage(
    entryKey: String,
    isPageActive: Boolean = true,
    artistCloudColor: Color,
    hasLocalContent: Boolean,
    providerId: String? = null,
    providerPlaylistsPage: ProviderPaginatedCollectionState<ProviderPlaylist>? = null,
    onOpenProviderPlaylist: (ProviderPlaylistSearchItem) -> Unit,
    onRetryPlaylists: () -> Unit = {},
    onLoadMorePlaylists: (manual: Boolean) -> Unit = {},
    onBack: () -> Unit,
    pageTransition: PageTransitionScope,
    artistTopBarOcclusionProgress: Float,
    modifier: Modifier = Modifier
) {
    val gridState = rememberLazyGridState()
    val providerPlaylists = remember(providerId, providerPlaylistsPage?.items, hasLocalContent) {
        if (!hasLocalContent && providerId != null) {
            providerScopedArtistPlaylists(providerPlaylistsPage?.items.orEmpty(), providerId)
        } else {
            emptyList()
        }
    }
    val playlistsPresentation = artistPlaylistsSectionPresentation(
        hasLocalContent = hasLocalContent,
        hasPlaylists = providerPlaylists.isNotEmpty(),
        pageState = providerPlaylistsPage
    )
    val footerModel = remember(hasLocalContent, providerPlaylistsPage, providerPlaylists.isNotEmpty()) {
        if (!hasLocalContent && providerPlaylists.isNotEmpty()) {
            artistPaginationFooterModel(providerPlaylistsPage)
        } else {
            null
        }
    }
    val providerPlaylistKeys = remember(providerPlaylists) {
        providerPlaylists.map { playlist -> playlist.identity.stableKey }
    }
    val initialProviderPlaylistKeys = remember(entryKey) { providerPlaylistKeys.toSet() }
    val visibleProviderPlaylistKeys by remember(gridState, providerPlaylistKeys) {
        derivedStateOf {
            providerDynamicRowViewportKeys(
                visibleItemIndices = gridState.layoutInfo.visibleItemsInfo.map { it.index },
                headerItemCount = 0,
                rowKeys = providerPlaylistKeys
            )
        }
    }
    val dynamicEnterScope = rememberProviderRowEnterScope(
        sessionKey = "$entryKey:artist-playlists-enter",
        rowKeys = providerPlaylistKeys,
        viewportKeys = visibleProviderPlaylistKeys,
        initiallyEnteredKeys = initialProviderPlaylistKeys,
        phase = pageTransition.phase,
        awaitViewportKeys = false
    )
    val gridMotion = rememberGridCardPageMotion(
        sessionKey = entryKey,
        gridState = gridState,
        pageTransition = pageTransition
    )

    ArtistCollectionAutoLoadMoreEffect(
        hasLocalContent = hasLocalContent,
        isPageActive = isPageActive,
        transitionPhase = pageTransition.phase,
        pageState = providerPlaylistsPage,
        nearBottomProvider = {
            shouldTriggerEntityPaginationLoadMore(
                visibleItemIndices = gridState.layoutInfo.visibleItemsInfo.map { it.index },
                headerItemCount = 0,
                entityCount = providerPlaylists.size,
                prefetchRemainingCount = ArtistGridPrefetchRemainingCount
            )
        },
        onLoadMore = { onLoadMorePlaylists(false) }
    )

    val density = LocalDensity.current
    val topPadding = with(density) { WindowInsets.statusBars.getTop(this).toDp() } +
        FlowtoneTopBarContentHeight + ArtistCollectionTopGap

    Box(
        modifier = modifier
            .fillMaxSize()
            .rightSwipeBackGesture(onBack)
    ) {
        ArtistCloudBackground(accentColor = artistCloudColor)
        when (playlistsPresentation) {
            ArtistSectionPresentation.Loading -> {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 140.dp),
                    userScrollEnabled = false,
                    contentPadding = PaddingValues(
                        start = ArtistCollectionHorizontalPadding,
                        top = topPadding,
                        end = ArtistCollectionHorizontalPadding,
                        bottom = ArtistCollectionBottomPadding
                    ),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .artistTopBarContentOcclusion(
                            topBarHeight = topPadding - ArtistCollectionTopGap,
                            progress = artistTopBarOcclusionProgress
                        )
                ) {
                    items(
                        ArtistPlaylistLoadingSkeletonCount,
                        key = { index -> "artist-playlists-loading-$index" }
                    ) { index ->
                        FlowtoneCollectionArtworkCardSkeleton(
                            modifier = pageTransition.elementModifier(index).fillMaxWidth()
                        )
                    }
                }
            }

            ArtistSectionPresentation.Error -> {
                ArtistCollectionTopStateBox(
                    topPadding = topPadding,
                    artistTopBarOcclusionProgress = artistTopBarOcclusionProgress
                ) {
                    ArtistInlineRetryMessage(
                        message = "歌单加载失败",
                        onRetry = onRetryPlaylists,
                        modifier = pageTransition.elementModifier(0)
                            .fillMaxWidth()
                            .padding(horizontal = ArtistCollectionHorizontalPadding, vertical = 12.dp)
                    )
                }
            }

            ArtistSectionPresentation.ContinuationPaused -> {
                ArtistCollectionTopStateBox(
                    topPadding = topPadding,
                    artistTopBarOcclusionProgress = artistTopBarOcclusionProgress
                ) {
                    ArtistInlineRetryMessage(
                        message = "前序分页暂无可展示歌单",
                        actionText = "继续加载",
                        onRetry = { onLoadMorePlaylists(true) },
                        modifier = pageTransition.elementModifier(0)
                            .fillMaxWidth()
                            .padding(horizontal = ArtistCollectionHorizontalPadding, vertical = 12.dp)
                    )
                }
            }

            ArtistSectionPresentation.ProtocolError -> {
                ArtistCollectionTopStateBox(
                    topPadding = topPadding,
                    artistTopBarOcclusionProgress = artistTopBarOcclusionProgress
                ) {
                    ArtistInlineRetryMessage(
                        message = "歌单分页游标异常，已停止加载",
                        actionText = "重新加载",
                        onRetry = onRetryPlaylists,
                        modifier = pageTransition.elementModifier(0)
                            .fillMaxWidth()
                            .padding(horizontal = ArtistCollectionHorizontalPadding, vertical = 12.dp)
                    )
                }
            }

            ArtistSectionPresentation.Hidden,
            ArtistSectionPresentation.Empty -> {
                ArtistCollectionTopStateBox(
                    topPadding = topPadding,
                    artistTopBarOcclusionProgress = artistTopBarOcclusionProgress
                ) {
                    ArtistCollectionEmptyText(
                        text = when {
                            hasLocalContent ||
                                playlistsPresentation == ArtistSectionPresentation.Hidden ->
                                "当前来源不支持查看歌手歌单"
                            else -> "暂无歌单"
                        },
                        modifier = pageTransition.elementModifier(0)
                    )
                }
            }

            ArtistSectionPresentation.Ready -> {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 140.dp),
                    state = gridState,
                    contentPadding = PaddingValues(
                        start = ArtistCollectionHorizontalPadding,
                        top = topPadding,
                        end = ArtistCollectionHorizontalPadding,
                        bottom = ArtistCollectionBottomPadding
                    ),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .artistTopBarContentOcclusion(
                            topBarHeight = topPadding - ArtistCollectionTopGap,
                            progress = artistTopBarOcclusionProgress
                        )
                ) {
                    itemsIndexed(
                        providerPlaylists,
                        key = { index, _ -> providerPlaylistKeys[index] }
                    ) { index, playlist ->
                        val cardKey = providerPlaylistKeys[index]
                        val cardModifier = if (cardKey !in initialProviderPlaylistKeys) {
                            dynamicEnterScope.providerRowFadeModifier(
                                rowKey = cardKey,
                                pageTransition = pageTransition,
                                order = 0,
                                orderCount = 1,
                                outgoingModifier = { gridMotion.itemModifier(cardKey) }
                            )
                        } else {
                            gridMotion.itemModifier(cardKey)
                        }
                        Box(
                            contentAlignment = Alignment.TopCenter,
                            modifier = cardModifier.fillMaxWidth()
                        ) {
                            FlowtoneCollectionArtworkCard(
                                title = playlist.title,
                                subtitle = playlist.songCount?.let { "$it 首歌曲" }
                                    ?: playlist.creator.ifBlank { "在线歌单" },
                                extensionArtwork = playlist.artwork,
                                onClick = { onOpenProviderPlaylist(playlist.toSearchItem()) },
                                titleMaxLines = 2,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    artistGridPaginationFooterItem(
                        key = "artist-playlists-pagination-footer",
                        footerModel = footerModel,
                        onManualContinue = { onLoadMorePlaylists(true) },
                        modifier = gridMotion.itemModifier("artist-playlists-pagination-footer")
                    )
                }
            }
        }
    }
}

@Composable
private fun <T> ArtistCollectionAutoLoadMoreEffect(
    hasLocalContent: Boolean,
    isPageActive: Boolean,
    transitionPhase: PageTransitionPhase,
    pageState: ProviderPaginatedCollectionState<T>?,
    nearBottomProvider: () -> Boolean,
    onLoadMore: () -> Unit
) {
    val canAutoLoad = canAutoRequestArtistCollectionMore(
        hasLocalContent = hasLocalContent,
        isPageActive = isPageActive,
        transitionPhase = transitionPhase,
        pageState = pageState,
        nearBottom = true
    )
    val targetCursor = pageState?.nextCursor
    val currentOnLoadMore by rememberUpdatedState(onLoadMore)
    if (!canAutoLoad || targetCursor == null) return

    LaunchedEffect(targetCursor) {
        snapshotFlow { nearBottomProvider() }
            .distinctUntilChanged()
            .collect { nearBottom ->
                if (nearBottom) {
                    currentOnLoadMore()
                }
            }
    }
}

private fun LazyListScope.artistListPaginationFooterItem(
    key: String,
    footerModel: ArtistPaginationFooterModel?,
    onManualContinue: () -> Unit
) {
    footerModel ?: return
    item(key = key) {
        ArtistCollectionPaginationFooter(
            model = footerModel,
            horizontalPadding = ArtistCollectionHorizontalPadding,
            onManualContinue = onManualContinue
        )
    }
}

private fun LazyGridScope.artistGridPaginationFooterItem(
    key: String,
    footerModel: ArtistPaginationFooterModel?,
    onManualContinue: () -> Unit,
    modifier: Modifier = Modifier
) {
    footerModel ?: return
    item(key = key, span = { GridItemSpan(maxLineSpan) }) {
        ArtistCollectionPaginationFooter(
            model = footerModel,
            horizontalPadding = 0.dp,
            onManualContinue = onManualContinue,
            modifier = modifier
        )
    }
}

@Composable
private fun ArtistCollectionPaginationFooter(
    model: ArtistPaginationFooterModel,
    horizontalPadding: androidx.compose.ui.unit.Dp,
    onManualContinue: () -> Unit,
    modifier: Modifier = Modifier
) {
    when (model) {
        ArtistPaginationFooterModel.Loading -> PaginationLoadingMoreRow(
            horizontalPadding = horizontalPadding,
            modifier = modifier
        )

        is ArtistPaginationFooterModel.RetryFailed -> PaginationActionRow(
            text = model.message,
            onClick = onManualContinue,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            horizontalPadding = horizontalPadding,
            modifier = modifier
        )

        is ArtistPaginationFooterModel.ContinueAfterEmptyPages -> PaginationActionRow(
            text = model.message,
            onClick = onManualContinue,
            color = MaterialTheme.colorScheme.primary,
            horizontalPadding = horizontalPadding,
            modifier = modifier
        )

        is ArtistPaginationFooterModel.InvalidCursorNotice -> PaginationNoticeRow(
            text = model.message,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            horizontalPadding = horizontalPadding,
            modifier = modifier
        )
    }
}

@Composable
private fun ArtistCollectionTopStateBox(
    topPadding: androidx.compose.ui.unit.Dp,
    artistTopBarOcclusionProgress: Float,
    content: @Composable () -> Unit
) {
    Box(
        contentAlignment = Alignment.TopStart,
        modifier = Modifier
            .fillMaxSize()
            .artistTopBarContentOcclusion(
                topBarHeight = topPadding - ArtistCollectionTopGap,
                progress = artistTopBarOcclusionProgress
            )
            .padding(top = topPadding)
    ) {
        content()
    }
}

@Composable
private fun ArtistCollectionEmptyText(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = ArtistCollectionHorizontalPadding, vertical = 18.dp)
    )
}
