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
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
import ink.tenqui.flowtone.data.online.toPresentationSong
import ink.tenqui.flowtone.data.online.toSearchItem
import ink.tenqui.flowtone.ui.components.FlowtoneCollectionArtworkCard
import ink.tenqui.flowtone.ui.components.FlowtoneCollectionArtworkCardSkeleton
import ink.tenqui.flowtone.ui.components.FlowtoneTopBarContentHeight
import ink.tenqui.flowtone.ui.components.PageMotion
import ink.tenqui.flowtone.ui.components.PageTransitionScope
import ink.tenqui.flowtone.ui.components.SongListItem
import ink.tenqui.flowtone.ui.components.SongListItemSkeleton
import ink.tenqui.flowtone.ui.components.rememberGridCardPageMotion
import ink.tenqui.flowtone.ui.components.rightSwipeBackGesture
import ink.tenqui.flowtone.viewmodel.ProviderCatalogLoadState

private val ArtistCollectionHorizontalPadding = 20.dp
private val ArtistCollectionTopGap = 12.dp
private val ArtistCollectionBottomPadding = 28.dp

@Composable
internal fun ArtistSongsPage(
    hasLocalContent: Boolean,
    localSongs: List<Song>,
    providerSongs: List<ProviderSong>,
    providerSongsLoadState: ProviderCatalogLoadState? = ProviderCatalogLoadState.Loaded,
    orderTitle: String?,
    currentSong: Song?,
    onLocalSongClick: (List<Song>, Int) -> Unit,
    onProviderSongClick: (List<ProviderSong>, Int) -> Unit,
    onRetrySongs: () -> Unit = {},
    onBack: () -> Unit,
    pageTransition: PageTransitionScope,
    artistTopBarOcclusionProgress: Float,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    val songs = remember(localSongs, providerSongs, hasLocalContent) {
        if (hasLocalContent) localSongs else providerSongs.map(ProviderSong::toPresentationSong)
    }
    val songsPresentation = artistSongsSectionPresentation(
        hasLocalContent = hasLocalContent,
        hasSongs = songs.isNotEmpty(),
        loadState = providerSongsLoadState
    )
    val density = LocalDensity.current
    val topPadding = with(density) { WindowInsets.statusBars.getTop(this).toDp() } +
        FlowtoneTopBarContentHeight + ArtistCollectionTopGap
    if (BuildConfig.DEBUG) {
        val diagnosticHeaderCount = if (orderTitle?.trim()?.isNotEmpty() == true) 1 else 0
        val diagnosticSongSamples = listState.layoutInfo.visibleItemsInfo
        .mapNotNull { item ->
            val songIndex = item.index - diagnosticHeaderCount
            val song = songs.getOrNull(songIndex) ?: return@mapNotNull null
            val key = if (hasLocalContent) {
                "local-song:${song.id}:$songIndex"
            } else {
                "provider-song:${providerSongs[songIndex].identity.stableKey}"
            }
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
        val displayOrderTitle = orderTitle?.trim()?.takeIf(String::isNotEmpty)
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
                items(ArtistLoadingSkeletonCount, key = { index -> "artist-songs-loading-$index" }) {
                    index ->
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
                    key = { index, song ->
                        if (hasLocalContent) "local-song:${song.id}:$index"
                        else "provider-song:${providerSongs[index].identity.stableKey}"
                    }
                ) { index, song ->
                    SongListItem(
                        song = song,
                        isCurrentSong = currentSong?.id == song.id || currentSong?.uri == song.uri,
                        onClick = {
                            if (hasLocalContent) onLocalSongClick(localSongs, index)
                            else onProviderSongClick(providerSongs, index)
                        },
                        extensionArtwork = providerSongs.getOrNull(index)?.artwork
                            .takeIf { !hasLocalContent },
                        modifier = pageTransition.elementModifier(index + 1)
                            .padding(horizontal = 8.dp)
                    )
                }
            }
        }
    }
}

@Composable
internal fun ArtistAlbumsPage(
    entryKey: String,
    artistCloudColor: Color,
    hasLocalContent: Boolean,
    localAlbums: List<LocalAlbum>,
    providerAlbums: List<ProviderAlbum>,
    providerAlbumsLoadState: ProviderCatalogLoadState? = ProviderCatalogLoadState.Loaded,
    onOpenAlbum: (Long) -> Unit,
    onOpenProviderAlbum: (ProviderAlbum) -> Unit,
    onRetryAlbums: () -> Unit = {},
    onBack: () -> Unit,
    pageTransition: PageTransitionScope,
    artistTopBarOcclusionProgress: Float,
    modifier: Modifier = Modifier
) {
    val gridState = rememberLazyGridState()
    val albumsPresentation = artistAlbumsSectionPresentation(
        hasLocalContent = hasLocalContent,
        hasAlbums = if (hasLocalContent) localAlbums.isNotEmpty() else providerAlbums.isNotEmpty(),
        loadState = providerAlbumsLoadState
    )
    val gridMotion = rememberGridCardPageMotion(
        sessionKey = entryKey,
        gridState = gridState,
        pageTransition = pageTransition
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
                    ArtistInlineRetryMessage(
                        message = "专辑加载失败",
                        onRetry = onRetryAlbums,
                        modifier = pageTransition.elementModifier(0)
                            .fillMaxWidth()
                            .padding(horizontal = ArtistCollectionHorizontalPadding, vertical = 12.dp)
                    )
                }
            }

            ArtistSectionPresentation.Hidden,
            ArtistSectionPresentation.Empty -> {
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
                            key = { _, album -> album.identity.stableKey }
                        ) { _, album ->
                            Box(
                                contentAlignment = Alignment.TopCenter,
                                modifier = gridMotion.itemModifier(
                                    album.identity.stableKey
                                ).fillMaxWidth()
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
                    }
                }
            }
        }
    }
}

@Composable
internal fun ArtistPlaylistsPage(
    entryKey: String,
    artistCloudColor: Color,
    hasLocalContent: Boolean,
    providerPlaylists: List<ProviderPlaylist>,
    providerPlaylistsLoadState: ProviderCatalogLoadState? = ProviderCatalogLoadState.Loaded,
    onOpenProviderPlaylist: (ProviderPlaylistSearchItem) -> Unit,
    onRetryPlaylists: () -> Unit = {},
    onBack: () -> Unit,
    pageTransition: PageTransitionScope,
    artistTopBarOcclusionProgress: Float,
    modifier: Modifier = Modifier
) {
    val gridState = rememberLazyGridState()
    val playlistsPresentation = artistPlaylistsSectionPresentation(
        hasLocalContent = hasLocalContent,
        hasPlaylists = providerPlaylists.isNotEmpty(),
        loadState = providerPlaylistsLoadState
    )
    val gridMotion = rememberGridCardPageMotion(
        sessionKey = entryKey,
        gridState = gridState,
        pageTransition = pageTransition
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
                    ArtistInlineRetryMessage(
                        message = "歌单加载失败",
                        onRetry = onRetryPlaylists,
                        modifier = pageTransition.elementModifier(0)
                            .fillMaxWidth()
                            .padding(horizontal = ArtistCollectionHorizontalPadding, vertical = 12.dp)
                    )
                }
            }

            ArtistSectionPresentation.Hidden,
            ArtistSectionPresentation.Empty -> {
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
                        key = { _, playlist -> playlist.identity.stableKey }
                    ) { _, playlist ->
                        Box(
                            contentAlignment = Alignment.TopCenter,
                            modifier = gridMotion.itemModifier(
                                playlist.identity.stableKey
                            ).fillMaxWidth()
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
                }
            }
        }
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
