package ink.tenqui.flowtone.app

import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.animateColor
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ink.tenqui.flowtone.core.model.LikedSongsPlaylistId
import ink.tenqui.flowtone.core.model.LocalPlaylistCreatorName
import ink.tenqui.flowtone.core.model.PlaylistSongEntry
import ink.tenqui.flowtone.core.model.playlistAppearanceColorKeyForStableId
import ink.tenqui.flowtone.playback.PlaybackSource
import ink.tenqui.flowtone.ui.components.FlowtoneMotion
import ink.tenqui.flowtone.ui.components.LocalFlowtoneModalOverlayHost
import ink.tenqui.flowtone.ui.components.PageTransitionHost
import ink.tenqui.flowtone.ui.components.PageTransitionPhase
import ink.tenqui.flowtone.ui.components.PageTransitionScope
import ink.tenqui.flowtone.ui.components.PlaylistCardVisualType
import ink.tenqui.flowtone.ui.components.AlbumDetailCloudPlacement
import ink.tenqui.flowtone.ui.components.TopLevelBackgroundCloudPlacement
import ink.tenqui.flowtone.ui.components.albumDetailCloudPalette
import ink.tenqui.flowtone.ui.components.playlistCardVisualTypeFor
import ink.tenqui.flowtone.ui.components.playlistDetailCloudPaletteFor
import ink.tenqui.flowtone.ui.components.rememberAlbumArtworkCloudColor
import ink.tenqui.flowtone.ui.library.ArtistHeroBackgroundKind
import ink.tenqui.flowtone.ui.library.ArtistHeroStateStore
import ink.tenqui.flowtone.ui.library.ArtistScrollStateStore
import ink.tenqui.flowtone.ui.library.ArtistTopBarStateStore
import ink.tenqui.flowtone.ui.library.artistTopBarContentOcclusionProgress
import ink.tenqui.flowtone.ui.library.LibraryPlaylistController
import ink.tenqui.flowtone.ui.library.LibraryHomeContent
import ink.tenqui.flowtone.ui.library.PlaylistBatchActions
import ink.tenqui.flowtone.ui.library.PlaylistDetailMetadata
import ink.tenqui.flowtone.ui.library.PlaylistSongSort
import ink.tenqui.flowtone.ui.search.GlobalSearchContent
import ink.tenqui.flowtone.ui.components.topLevelPageBackground
import ink.tenqui.flowtone.ui.theme.FlowtoneCloudPalette
import ink.tenqui.flowtone.ui.theme.LocalMainPagesCloudPalette
import ink.tenqui.flowtone.ui.theme.accentAt
import ink.tenqui.flowtone.ui.theme.monochromeFlowtoneCloudPalette
import ink.tenqui.flowtone.ui.screens.rememberInstalledExtensionIconAccent

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun FlowtoneScaffoldContent(
    state: FlowtoneAppScaffoldState,
    callbacks: FlowtoneAppCallbacks,
    librarySourceKey: String,
    onLibrarySourceSelected: (String) -> Unit,
    homeScrollState: ScrollState,
    topLevelPageCollapseProgress: TopLevelPageCollapseProgress,
    libraryPlaylistController: LibraryPlaylistController,
    playlistSongEntries: List<PlaylistSongEntry>,
    playlistBatchActions: PlaylistBatchActions,
    likedSongCount: Int,
    descriptionBlurRadius: Dp,
    onUpdatePlaylistDescription: (String, String?) -> Unit,
    onPlaylistBackActionChange: ((() -> Unit)?) -> Unit,
    onDetailHeaderCollapseProgressStateChange: (State<Float>?) -> Unit,
    playlistSongSort: PlaylistSongSort,
    playlistSortPanelOpen: Boolean,
    onClosePlaylistSortPanel: () -> Unit,
    onFullTitleRequest: (String) -> Unit,
    onExtensionDiscardChangesConfirmationChange: (ExtensionDiscardChangesConfirmation?) -> Unit,
    innerPadding: PaddingValues,
    topBarBackgroundHeight: androidx.compose.ui.unit.Dp,
    artistHeroStateStore: ArtistHeroStateStore,
    artistScrollStateStore: ArtistScrollStateStore,
    artistTopBarStateStore: ArtistTopBarStateStore,
    modifier: Modifier = Modifier
) {
    val secondaryPageStateHolder = rememberSaveableStateHolder()
    val retainedSecondaryStateKeys = remember { mutableSetOf<String>() }
    val homeGallerySeed = remember { kotlin.random.Random.nextLong() }
    val homeGallery = remember(state.uiState.songs, homeGallerySeed) {
        selectHomeGallery(state.uiState.songs, homeGallerySeed)
    }
    val activeSecondaryStateKeys = remember(state.secondaryEntries) {
        state.secondaryEntries.mapTo(mutableSetOf(), SecondaryStackEntry::uiStateKey)
    }
    val activeArtistEntryKeys = remember(state.secondaryEntries) {
        state.secondaryEntries
            .filter { it.destination is SecondaryDestination.Artist }
            .mapTo(mutableSetOf(), SecondaryStackEntry::uiStateKey)
    }
    SideEffect {
        (retainedSecondaryStateKeys - activeSecondaryStateKeys).forEach(
            secondaryPageStateHolder::removeState
        )
        retainedSecondaryStateKeys.clear()
        retainedSecondaryStateKeys.addAll(activeSecondaryStateKeys)
        artistScrollStateStore.retainEntries(activeArtistEntryKeys)
        artistTopBarStateStore.retainEntries(activeArtistEntryKeys)
    }
    val extensionSettingsDestination = state.secondaryEntries
        .asReversed()
        .firstNotNullOfOrNull { entry ->
            entry.destination as? SecondaryDestination.ExtensionSettings
        }
    val sharedCloudPaletteTarget = when {
        state.secondaryPage == SecondaryPage.Playlist ||
            state.secondaryPage == SecondaryPage.LocalLibrary -> SharedCloudPaletteTarget.Detail

        state.secondaryPage == SecondaryPage.Settings -> SharedCloudPaletteTarget.Settings
        extensionSettingsDestination != null -> SharedCloudPaletteTarget.ExtensionSettings
        else -> SharedCloudPaletteTarget.MainPages
    }
    val pagePosition = topLevelContinuousPagePosition(
        currentPage = state.pagerState.currentPage,
        currentPageOffsetFraction = state.pagerState.currentPageOffsetFraction
    )
    val mainPagesCloudPalette = LocalMainPagesCloudPalette.current
    val mainPageCloudAccent = mainPagesCloudPalette.accentAt(pagePosition)
    val settingsCloudAccent = lerp(
        mainPagesCloudPalette.homeAccent,
        MaterialTheme.colorScheme.background,
        SettingsCloudBackgroundBlend
    )
    val activeArtistTopBarRoute = artistTopBarRoute(state.secondaryEntries)
    val artistPathCloudAccent = activeArtistTopBarRoute?.let { route ->
        artistHeroStateStore.owner(route.artistEntryKey)?.resolvedCloudColor
    }
    val sharedCloudBaseAccent = resolveSharedCloudBaseAccent(
        mainPageAccent = mainPageCloudAccent,
        artistPathAccent = artistPathCloudAccent
    )
    val cloudPlacement = topLevelCloudPlacementForPagePosition(pagePosition)
    val selectedPlaylistDestination = state.secondaryDestination as? SecondaryDestination.Playlist
    val selectedAlbumDestination = state.secondaryDestination as? SecondaryDestination.Album
    val selectedPlaylistCard = remember(
        selectedPlaylistDestination?.playlistId,
        libraryPlaylistController.playlists
    ) {
        libraryPlaylistController.playlists.firstOrNull { playlist ->
            playlist.id == selectedPlaylistDestination?.playlistId
        }
    }
    val selectedPlaylistVisualType = when {
        state.secondaryDestination is SecondaryDestination.ProviderLikedSongsDetail -> PlaylistCardVisualType.LikedMusic
        selectedPlaylistDestination?.playlistId == LikedSongsPlaylistId -> PlaylistCardVisualType.LikedMusic
        selectedPlaylistCard != null -> playlistCardVisualTypeFor(selectedPlaylistCard)
        selectedPlaylistDestination != null -> PlaylistCardVisualType.UserPlaylist
        else -> PlaylistCardVisualType.Default
    }
    val selectedPlaylistAppearanceColorKey = selectedPlaylistCard?.appearanceColorKey
        ?: selectedPlaylistDestination?.playlistId
            ?.takeUnless { playlistId -> playlistId == LikedSongsPlaylistId }
            ?.let(::playlistAppearanceColorKeyForStableId)
    val selectedLocalAlbumId =
        (selectedAlbumDestination?.identity as? AlbumDestinationIdentity.Local)?.albumId
    val selectedAlbum = remember(selectedLocalAlbumId, state.uiState.albums) {
        state.uiState.albums.firstOrNull { album -> album.id == selectedLocalAlbumId }
    }
    val isDarkTheme = MaterialTheme.colorScheme.background.luminance() <= 0.5f
    val extensionIconAccent = rememberInstalledExtensionIconAccent(
        installed = extensionSettingsDestination?.installed,
        isDarkTheme = isDarkTheme
    )
    val extensionSettingsCloudAccent = extensionIconAccent?.let { iconColor ->
        lerp(iconColor, MaterialTheme.colorScheme.background, SettingsCloudBackgroundBlend)
    } ?: settingsCloudAccent
    val albumArtworkCloudColor = rememberAlbumArtworkCloudColor(
        artworkData = albumCloudArtworkData(
            destination = selectedAlbumDestination,
            localArtwork = selectedAlbum?.artworkUri
        ),
        fallbackColor = mainPagesCloudPalette.libraryAccent,
        isDarkTheme = isDarkTheme
    )
    val targetCloudPalette = remember(
        state.secondaryPage,
        selectedPlaylistDestination,
        selectedPlaylistVisualType,
        selectedPlaylistAppearanceColorKey,
        isDarkTheme,
        mainPageCloudAccent
    ) {
        when (state.secondaryPage) {
            SecondaryPage.LocalLibrary -> playlistDetailCloudPaletteFor(
                visualType = PlaylistCardVisualType.LocalLibrary,
                appearanceColorKey = null,
                isDarkTheme = isDarkTheme,
                fallbackAccent = mainPageCloudAccent
            )

            SecondaryPage.Playlist -> playlistDetailCloudPaletteFor(
                visualType = selectedPlaylistVisualType,
                appearanceColorKey = selectedPlaylistAppearanceColorKey,
                isDarkTheme = isDarkTheme,
                fallbackAccent = mainPageCloudAccent
            )

            else -> FlowtoneCloudPalette(
                primary = mainPageCloudAccent,
                secondary = mainPageCloudAccent,
                tertiary = mainPageCloudAccent
            )
        }
    }
    val sharedCloudPaletteTransitionTarget = SharedCloudPaletteTransitionTarget(
        palette = sharedCloudPaletteTarget,
        extensionSettingsAccent = extensionSettingsCloudAccent.takeIf {
            sharedCloudPaletteTarget == SharedCloudPaletteTarget.ExtensionSettings
        }
    )
    val sharedCloudPaletteTransition = updateTransition(
        targetState = sharedCloudPaletteTransitionTarget,
        label = "SharedCloudPaletteTransition"
    )
    val animatedPrimaryCloudColor by sharedCloudPaletteTransition.animateColor(
        transitionSpec = {
            tween(FlowtoneMotion.DurationMillis, easing = FlowtoneMotion.Easing)
        },
        label = "SharedCloudPrimaryColor"
    ) { target ->
        when (target.palette) {
            SharedCloudPaletteTarget.Detail -> targetCloudPalette.primary
            SharedCloudPaletteTarget.Settings -> settingsCloudAccent
            SharedCloudPaletteTarget.ExtensionSettings ->
                target.extensionSettingsAccent ?: settingsCloudAccent
            SharedCloudPaletteTarget.MainPages -> sharedCloudBaseAccent
        }
    }
    val animatedSecondaryCloudColor by sharedCloudPaletteTransition.animateColor(
        transitionSpec = {
            tween(FlowtoneMotion.DurationMillis, easing = FlowtoneMotion.Easing)
        },
        label = "SharedCloudSecondaryColor"
    ) { target ->
        when (target.palette) {
            SharedCloudPaletteTarget.Detail -> targetCloudPalette.secondary
            SharedCloudPaletteTarget.Settings -> settingsCloudAccent
            SharedCloudPaletteTarget.ExtensionSettings ->
                target.extensionSettingsAccent ?: settingsCloudAccent
            SharedCloudPaletteTarget.MainPages -> sharedCloudBaseAccent
        }
    }
    val animatedTertiaryCloudColor by sharedCloudPaletteTransition.animateColor(
        transitionSpec = {
            tween(FlowtoneMotion.DurationMillis, easing = FlowtoneMotion.Easing)
        },
        label = "SharedCloudTertiaryColor"
    ) { target ->
        when (target.palette) {
            SharedCloudPaletteTarget.Detail -> targetCloudPalette.tertiary
            SharedCloudPaletteTarget.Settings -> settingsCloudAccent
            SharedCloudPaletteTarget.ExtensionSettings ->
                target.extensionSettingsAccent ?: settingsCloudAccent
            SharedCloudPaletteTarget.MainPages -> sharedCloudBaseAccent
        }
    }
    val settingsCloudPositionProgress by sharedCloudPaletteTransition.animateFloat(
        transitionSpec = {
            tween(FlowtoneMotion.DurationMillis, easing = FlowtoneMotion.Easing)
        },
        label = "SettingsCloudPosition"
    ) { target ->
        if (
            target.palette == SharedCloudPaletteTarget.Settings ||
                target.palette == SharedCloudPaletteTarget.ExtensionSettings
        ) 1f else 0f
    }
    val animatedCloudPlacement = cloudPlacement.copy(
        cloudCenterRadiusOffsetYFactor = cloudPlacement.cloudCenterRadiusOffsetYFactor -
            SettingsCloudUpwardShiftFactor * settingsCloudPositionProgress
    )
    val animatedPaletteCloudPalette = if (
        sharedCloudPaletteTransition.currentState.palette != SharedCloudPaletteTarget.MainPages ||
            sharedCloudPaletteTransition.targetState.palette != SharedCloudPaletteTarget.MainPages
    ) {
        FlowtoneCloudPalette(
            primary = animatedPrimaryCloudColor,
            secondary = animatedSecondaryCloudColor,
            tertiary = animatedTertiaryCloudColor
        )
    } else {
        monochromeFlowtoneCloudPalette(sharedCloudBaseAccent)
    }
    val albumCloudTransition = updateTransition(
        targetState = state.secondaryPage == SecondaryPage.Album,
        label = "AlbumDetailCloudTransition"
    )
    val animatedAlbumCloudColor by albumCloudTransition.animateColor(
        transitionSpec = {
            tween(FlowtoneMotion.DurationMillis, easing = FlowtoneMotion.Easing)
        },
        label = "AlbumDetailCloudColor"
    ) { albumDetailActive ->
        albumDetailCloudColorTarget(
            albumDetailActive = albumDetailActive,
            albumAccent = albumArtworkCloudColor,
            nonAlbumAccent = sharedCloudBaseAccent
        )
    }
    val animatedCloudPalette = if (
        albumCloudTransition.currentState || albumCloudTransition.targetState
    ) {
        albumDetailCloudPalette(animatedAlbumCloudColor)
    } else {
        animatedPaletteCloudPalette
    }
    val modalOverlayHost = LocalFlowtoneModalOverlayHost.current
    SideEffect {
        modalOverlayHost?.updateCloudAccent(animatedCloudPalette.primary)
    }
    val playlistDetailDestination = selectedPlaylistDestination
        ?.takeIf { it.providerPlaylist == null }
        ?.let { selectedDestination ->
        val playlistId = selectedDestination.playlistId
        val metadata = if (playlistId == LikedSongsPlaylistId) {
            PlaylistDetailMetadata(
                title = selectedDestination.title,
                creatorName = LocalPlaylistCreatorName
            )
        } else {
            PlaylistDetailMetadata(
                title = selectedDestination.title.ifBlank {
                    selectedPlaylistCard?.title ?: SecondaryPage.Playlist.title
                },
                creatorName = selectedPlaylistCard?.creatorName ?: LocalPlaylistCreatorName,
                description = selectedPlaylistCard?.description,
                customArtworkUri = selectedPlaylistCard?.customArtworkUri,
                isDescriptionEditable = false
            )
        }
        remember(playlistId) {
            PlaylistDetailDestination(
                playlistId = playlistId,
                initialMetadata = metadata
            )
        }.also { destination ->
            SideEffect {
                destination.updateMetadata(metadata)
            }
        }
    }
    val albumDetailDestination = selectedLocalAlbumId?.let { albumId ->
        remember(albumId) {
            AlbumDetailDestination(
                albumId = albumId,
                initialAlbum = selectedAlbum
            )
        }.also { destination ->
            SideEffect {
                destination.updateAlbum(selectedAlbum)
            }
        }
    }
    val targetPage = state.secondaryEntry?.let { entry ->
        FlowtoneScaffoldPage.Secondary(
            entry = entry,
            playlistDetailDestination = playlistDetailDestination,
            albumDetailDestination = albumDetailDestination
        )
    } ?: FlowtoneScaffoldPage.MainTabs
    Box(modifier = modifier.fillMaxSize()) {
        SharedTransitionLayout(
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(state.topBarScrollConnection)
        ) {
            PageTransitionHost(
                targetState = targetPage,
                modifier = Modifier.fillMaxSize(),
                reversibleTransitionKey = ::flowtoneReversibleTransitionKey,
                outgoingPageBlurEnabled = { page ->
                    val secondary = page as? FlowtoneScaffoldPage.Secondary
                    secondary?.destination?.page != SecondaryPage.Artist &&
                        secondary?.destination?.page != SecondaryPage.Album
                }
            ) { page ->
                val pageScope = this
                val pageUsesSharedCloud = when (page) {
                    FlowtoneScaffoldPage.MainTabs -> true
                    is FlowtoneScaffoldPage.Secondary -> when (page.destination.page) {
                        SecondaryPage.Playlist,
                        SecondaryPage.Album,
                        SecondaryPage.LocalLibrary,
                        SecondaryPage.Settings,
                        SecondaryPage.CredentialSources,
                        SecondaryPage.CredentialPlatformLogin,
                        SecondaryPage.CredentialLoginExecution,
                        SecondaryPage.CredentialAccountDetail,
                        SecondaryPage.CredentialSourceEdit,
                        SecondaryPage.ExtensionSettings,
                        SecondaryPage.ExtensionConfiguration,
                        SecondaryPage.ExtensionNetworkAccess,
                        SecondaryPage.ExtensionCredentialGrants,
                        SecondaryPage.ExtensionCredentialSourcePicker -> true
                        else -> false
                    }
                }
                val pageKeepsCloudTopBarTransparent = when (page) {
                    FlowtoneScaffoldPage.MainTabs -> true
                    is FlowtoneScaffoldPage.Secondary ->
                        page.destination.page == SecondaryPage.Playlist ||
                            page.destination.page == SecondaryPage.Album ||
                            page.destination.page == SecondaryPage.LocalLibrary ||
                            page.destination.page == SecondaryPage.Settings
                }
                val pageCloudAlpha = if (pageUsesSharedCloud) 1f else 0f
                val pageSecondaryBackgroundAlpha = if (pageUsesSharedCloud) 0f else 1f
                val pageCloudPlacement = sharedCloudPlacementForSecondaryPage(
                    secondaryPage = (page as? FlowtoneScaffoldPage.Secondary)
                        ?.destination?.page,
                    topLevelPlacement = animatedCloudPlacement
                )
                val pageTopBarSurfaceAlpha = when {
                    // FlowtoneAppEffects resets the shared scroll offset after navigation.
                    // An incoming slot must not briefly inherit the outgoing page's alpha
                    // while that reset animates; every destination starts with its normal
                    // transparent scroll surface and PageTransitionHost reveals it as one layer.
                    pageScope.phase == PageTransitionPhase.Incoming -> 0f

                    pageKeepsCloudTopBarTransparent -> 0f

                    page is FlowtoneScaffoldPage.Secondary &&
                        secondaryTopPresentationOwner(page.destination) ==
                            SecondaryTopPresentationOwner.ArtistTopBar -> 0f

                    page is FlowtoneScaffoldPage.MainTabs && state.searchActive -> 0f
                    else -> state.topBarBackgroundAlpha
                }
                Box(modifier = Modifier.fillMaxSize()) {
                    Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .then(pageScope.backgroundModifier())
                                .blur(descriptionBlurRadius)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                        .topLevelPageBackground(
                                        cloudPalette = animatedCloudPalette,
                                        cloudAlpha = pageCloudAlpha,
                                        cloudPlacement = pageCloudPlacement
                                    )
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                        .background(
                                            MaterialTheme.colorScheme.background.copy(
                                            alpha = pageSecondaryBackgroundAlpha
                                            )
                                        )
                            )
                        }
                    }
                    when (page) {
                        FlowtoneScaffoldPage.MainTabs -> PageTransitionHost(
                            targetState = mainTabsContentMode(state.searchActive),
                            parentScope = pageScope,
                            modifier = Modifier.fillMaxSize()
                        ) { mode ->
                            val mainModeScope = this
                            when (mode) {
                                MainTabsContentMode.Normal -> Box(
                                    modifier = Modifier.fillMaxSize()
                                ) {
                                    Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .then(mainModeScope.backgroundModifier())
                                                .topLevelPageBackground(
                                                    cloudPalette = animatedCloudPalette,
                                                    cloudPlacement = animatedCloudPlacement
                                                )
                                        )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(innerPadding)
                                            .padding(
                                                bottom = state.miniPlayerContentBottomPadding
                                            )
                                    ) {
                                        TopLevelPagerContent(
                                            pagerState = state.pagerState,
                                            homeGallery = homeGallery,
                                            homeScrollState = homeScrollState,
                                            onSongClick = callbacks.onSongClick,
                                            libraryContent = {
                                                LibraryHomeContent(
                                                    pageTransition = mainModeScope,
                                                    uiState = state.uiState,
                                                    playlistController = libraryPlaylistController,
                                                    likedSongCount = likedSongCount,
                                                    selectedSourceKey = librarySourceKey,
                                                    isPageActive = state.pagerState.currentPage == TopLevelPage.Library.index &&
                                                        state.secondaryPage == null && !state.searchActive &&
                                                        !state.miniPlayerExpanded && !state.miniPlayerFullscreen,
                                                    onSourceSelected = onLibrarySourceSelected,
                                                    onOpenPlaylist = callbacks.onOpenPlaylist,
                                                    onOpenLocalLibrary = callbacks.onOpenLocalLibrary,
                                                    onOpenAlbum = callbacks.onOpenAlbum,
                                                    onOpenArtist = callbacks.onOpenArtist,
                                                    onOpenProviderAlbum = callbacks.onOpenProviderAlbum,
                                                    onOpenProviderPlaylist = callbacks.onOpenProviderPlaylist,
                                                    onOpenProviderLikedSongs = callbacks.onOpenProviderLikedSongs,
                                                    onProviderSongQueueClick = callbacks.onProviderSongQueueClick,
                                                    onLoadProviderCollections = callbacks.onLoadProviderEntityCollections,
                                                    onLoadProviderPlaylists = callbacks.onLoadProviderUserPlaylists,
                                                    onLoadProviderLikedSongs = callbacks.onLoadProviderLikedSongs,
                                                    onRefreshLibrary = callbacks.onRefreshLibrary,
                                                    flowCloudSpeed = state.flowCloudSpeed,
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                            },
                                            showSwipeHint = state.showSwipeHint,
                                            pageScope = mainModeScope,
                                            userScrollEnabled =
                                                libraryPlaylistController.editingPlaylistId == null,
                                            onOpenSettings = callbacks.onOpenSettings,
                                            onOpenAbout = callbacks.onOpenAbout,
                                            cloudAccent = animatedCloudPalette.primary,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                        TopLevelSharedPageHeader(
                                            pagerState = state.pagerState,
                                            collapseProgress =
                                                topLevelPageCollapseProgress,
                                            pageScope = mainModeScope,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(
                                                    start = 21.dp,
                                                    top = 48.dp,
                                                    end = 20.dp
                                                )
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(topBarBackgroundHeight)
                                            .then(mainModeScope.backgroundModifier())
                                            .background(
                                                MaterialTheme.colorScheme.surfaceContainer.copy(
                                                    alpha = pageTopBarSurfaceAlpha
                                                )
                                            )
                                            .blur(descriptionBlurRadius)
                                    )
                                }

                                MainTabsContentMode.Search -> FlowtoneMainTabsSearchContent(
                                    state = state,
                                    callbacks = callbacks,
                                    pageTransition = mainModeScope,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }

                        is FlowtoneScaffoldPage.Secondary -> Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(
                                    if (secondaryTopPresentationOwner(page.destination) ==
                                        SecondaryTopPresentationOwner.ArtistTopBar
                                    ) {
                                        // Artist owns its toolbar insets. The returning
                                        // parent's live TopBar must not move this outgoing slot.
                                        PaddingValues(
                                            bottom = innerPadding.calculateBottomPadding()
                                        )
                                    } else {
                                        innerPadding
                                    }
                                )
                                .padding(bottom = state.miniPlayerContentBottomPadding)
                        ) {
                            secondaryPageStateHolder.SaveableStateProvider(
                                key = page.entry.uiStateKey()
                            ) {
                                val artistScrollStateOwner = remember(page.entry.uiStateKey()) {
                                    if (page.destination is SecondaryDestination.Artist) {
                                        artistScrollStateStore.ownerFor(page.entry.uiStateKey())
                                    } else {
                                        null
                                    }
                                }
                                val artistDestination =
                                    page.destination as? SecondaryDestination.Artist
                                val artistPathParentEntryKey = remember(
                                    page.entry.uiStateKey(),
                                    state.secondaryEntries
                                ) {
                                    if (artistDestination != null) {
                                        page.entry.uiStateKey()
                                    } else {
                                        val parentIdentity = artistPathIdentity(page.destination)
                                        state.secondaryEntries.lastOrNull { entry ->
                                            (entry.destination as? SecondaryDestination.Artist)
                                                ?.identity?.stableId == parentIdentity?.stableId
                                        }?.uiStateKey()
                                    }
                                }
                                val artistHeroStateOwner = remember(page.entry.uiStateKey()) {
                                    if (artistDestination != null) {
                                        artistHeroStateStore.ownerFor(
                                            entryKey = page.entry.uiStateKey(),
                                            initialAvatar = artistDestination.identity.avatar,
                                            initialBackgroundKind = if (
                                                artistDestination.identity.profileMetadata
                                                    ?.banner != null
                                            ) {
                                                ArtistHeroBackgroundKind.Banner
                                            } else {
                                                ArtistHeroBackgroundKind.Cloud
                                            }
                                        )
                                    } else {
                                        artistHeroStateStore.owner(artistPathParentEntryKey)
                                    }
                                }
                                val artistTopBarStateOwner =
                                    if (artistDestination != null) {
                                        artistTopBarStateStore.ownerFor(
                                            entryKey = page.entry.uiStateKey(),
                                            initialScrollPosition = checkNotNull(
                                                artistScrollStateOwner
                                            ).position
                                        )
                                    } else {
                                        artistTopBarStateStore.owner(artistPathParentEntryKey)
                                    }
                                val artistTopBarOcclusionProgress =
                                    artistTopBarContentOcclusionProgress(
                                        presentationProgress = artistTopBarStateOwner
                                            ?.presentationProgress?.value ?: 0f,
                                        ownsOcclusion = artistTopBarOcclusionOwnsTransitionSlot(
                                            slotDestination = page.destination,
                                            activeArtistRoute = activeArtistTopBarRoute
                                        )
                                    )
                        SecondaryPageHost(
                        destination = page.destination,
                        navigationEntryKey = page.entry.uiStateKey(),
                        isPageActive = state.secondaryEntry?.uiStateKey() == page.entry.uiStateKey(),
                        artistScrollStateOwner = artistScrollStateOwner,
                        artistHeroStateOwner = artistHeroStateOwner,
                        artistTopBarStateOwner = artistTopBarStateOwner,
                        artistTopBarOcclusionProgress = artistTopBarOcclusionProgress,
                        pageScope = pageScope,
                        extensionCardAccent = extensionIconAccent,
                        appPreferences = state.appPreferences,
                    themeMode = state.themeMode,
                    onThemeModeChange = callbacks.onThemeModeChange,
                    disablePausedArtworkTilt = state.disablePausedArtworkTilt,
                    onDisablePausedArtworkTiltChange = callbacks.onDisablePausedArtworkTiltChange,
                    strictProgressBar = state.strictProgressBar,
                    onStrictProgressBarChange = callbacks.onStrictProgressBarChange,
                    allowScreenOffOnLyricsPage = state.allowScreenOffOnLyricsPage,
                    onAllowScreenOffOnLyricsPageChange =
                        callbacks.onAllowScreenOffOnLyricsPageChange,
                    hideSecondaryBackButton = state.hideSecondaryBackButton,
                    onHideSecondaryBackButtonChange = callbacks.onHideSecondaryBackButtonChange,
                    resumePlaybackAfterCall = state.resumePlaybackAfterCall,
                    onResumePlaybackAfterCallChange = callbacks.onResumePlaybackAfterCallChange,
                    skipExpandedMiniPlayer = state.skipExpandedMiniPlayer,
                    onSkipExpandedMiniPlayerChange =
                        callbacks.onSkipExpandedMiniPlayerChange,
                    preloadSongMetadataCount = state.preloadSongMetadataCount,
                    onPreloadSongMetadataCountChange =
                        callbacks.onPreloadSongMetadataCountChange,
                    preloadLyricsCount = state.preloadLyricsCount,
                    onPreloadLyricsCountChange = callbacks.onPreloadLyricsCountChange,
                    onlinePlaybackPreloadCount = state.onlinePlaybackPreloadCount,
                    onOnlinePlaybackPreloadCountChange =
                        callbacks.onOnlinePlaybackPreloadCountChange,
                    onlinePlaybackPreloadPercentage = state.onlinePlaybackPreloadPercentage,
                    onOnlinePlaybackPreloadPercentageChange =
                        callbacks.onOnlinePlaybackPreloadPercentageChange,
                    songRecordThresholdSeconds = state.songRecordThresholdSeconds,
                    onOpenSongRecordThresholdDialog = callbacks.onOpenSongRecordThresholdDialog,
                    flowCloudSpeed = state.flowCloudSpeed,
                    onOpenFlowCloudSpeedDialog = callbacks.onOpenFlowCloudSpeedDialog,
                    darkFlowCloudOverlayEnabled = state.darkFlowCloudOverlayEnabled,
                    onDarkFlowCloudOverlayChange = callbacks.onDarkFlowCloudOverlayChange,
                    lyricsBackgroundStyle = state.lyricsBackgroundStyle,
                    onLyricsBackgroundStyleChange = callbacks.onLyricsBackgroundStyleChange,
                    uiState = state.uiState,
                    currentSong = state.playerUiState.currentSong,
                    isPlaying = state.playerUiState.isPlaying,
                    playlistDetailDestination = page.playlistDetailDestination,
                    albumDetailDestination = page.albumDetailDestination,
                    onUpdatePlaylistDescription = onUpdatePlaylistDescription,
                    onPlaylistBackActionChange = onPlaylistBackActionChange,
                    listeningRecordInitialTab = state.listeningRecordInitialTab,
                    likedSongKeys = state.likedSongKeys,
                    playlistSongEntries = playlistSongEntries,
                    playlistBatchActions = playlistBatchActions,
                    onDetailHeaderCollapseProgressStateChange =
                        onDetailHeaderCollapseProgressStateChange,
                    playlistSongSort = playlistSongSort,
                    playlistSortPanelOpen = playlistSortPanelOpen,
                    onClosePlaylistSortPanel = onClosePlaylistSortPanel,
                    permissionDenied = state.permissionDenied,
                    onRequestPermission = callbacks.onRequestPermission,
                    onSongClick = callbacks.onSongClick,
                    onPlaylistSongClick = callbacks.onPlaylistSongClick,
                    onPersistentTrackQueueClick = callbacks.onPersistentTrackQueueClick,
                    onProviderSongQueueClick = callbacks.onProviderSongQueueClick,
                    onProviderArtistSongClick = callbacks.onProviderArtistSongClick,
                    onOpenAlbum = callbacks.onOpenAlbum,
                    onOpenProviderAlbum = callbacks.onOpenProviderAlbum,
                    onOpenProviderPlaylist = callbacks.onOpenProviderPlaylist,
                    onRefreshProviderLikedSongs = callbacks.onRefreshProviderLikedSongs,
                    onOpenArtistSongs = callbacks.onOpenArtistSongs,
                    onOpenArtistAlbums = callbacks.onOpenArtistAlbums,
                    onOpenArtistPlaylists = callbacks.onOpenArtistPlaylists,
                    onRetryProviderAlbumSongs = callbacks.onRetryProviderAlbumSongs,
                    onRetryProviderArtistSongs = callbacks.onRetryProviderArtistSongs,
                    onRetryProviderArtistAlbums = callbacks.onRetryProviderArtistAlbums,
                    onRetryProviderArtistPlaylists = callbacks.onRetryProviderArtistPlaylists,
                    onLoadMoreProviderArtistSongs = callbacks.onLoadMoreProviderArtistSongs,
                    onLoadMoreProviderArtistAlbums = callbacks.onLoadMoreProviderArtistAlbums,
                    onLoadMoreProviderArtistPlaylists = callbacks.onLoadMoreProviderArtistPlaylists,
                    onFullTitleRequest = onFullTitleRequest,
                    onCloseSecondaryPage = callbacks.onCloseSecondaryPage,
                    onOpenCredentialSources = callbacks.onOpenCredentialSources,
                    onOpenCredentialPlatformLogin = callbacks.onOpenCredentialPlatformLogin,
                    onOpenCredentialLoginExecution = callbacks.onOpenCredentialLoginExecution,
                    onFinishCredentialLogin = callbacks.onFinishCredentialLogin,
                    onOpenCredentialAccountDetailFromLogin = callbacks.onOpenCredentialAccountDetailFromLogin,
                    onOpenExtensionCredentialGrantsFromLogin = callbacks.onOpenExtensionCredentialGrantsFromLogin,
                    onOpenCredentialAccountDetail = callbacks.onOpenCredentialAccountDetail,
                    onOpenCredentialSourceEdit = callbacks.onOpenCredentialSourceEdit,
                    onCreatedCredentialAccount = callbacks.onCreatedCredentialAccount,
                    pendingExtensionPreview = state.pendingExtensionPreview,
                    onOpenExtensionInstall = callbacks.onOpenExtensionInstall,
                    onOpenExtensionSettings = callbacks.onOpenExtensionSettings,
                    onOpenExtensionConfiguration = callbacks.onOpenExtensionConfiguration,
                    onOpenExtensionNetworkAccess = callbacks.onOpenExtensionNetworkAccess,
                    onOpenExtensionCredentialGrants = callbacks.onOpenExtensionCredentialGrants,
                    onOpenExtensionCredentialSourcePicker = callbacks.onOpenExtensionCredentialSourcePicker,
                    onCloseExtensionInstall = callbacks.onCloseExtensionInstall,
                    extensionInstallBusy = state.extensionInstallBusy,
                    onConfirmExtensionInstall = callbacks.onConfirmExtensionInstall,
                    onSettingsBackActionChange = callbacks.settingsBackActionChange,
                    onExtensionDiscardChangesConfirmationChange =
                        onExtensionDiscardChangesConfirmationChange,
                    onSettingsPathSegmentsChange = callbacks.onSettingsPathSegmentsChange,
                    settingsPathSegments = state.secondaryPathSegments,
                    onCheckUpdates = callbacks.onCheckUpdates,
                    onOpenSource = callbacks.onOpenSource,
                    onOpenSourceBack = callbacks.onOpenSourceBack,
                    onOpenSourceBackActionChange = callbacks.openSourceBackActionChange,
                    onOpenSourcePathSegmentsChange = callbacks.onOpenSourcePathSegmentsChange,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                    }
                    if (page is FlowtoneScaffoldPage.Secondary) {
                        // The top-bar color is part of this page visual layer. The
                        // controls remain in ScaffoldTopLayer, but no second page
                        // clock is needed to synchronize their background.
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(topBarBackgroundHeight)
                                .then(pageScope.backgroundModifier())
                                .background(
                                    MaterialTheme.colorScheme.surfaceContainer.copy(
                                        alpha = pageTopBarSurfaceAlpha
                                    )
                                )
                                .blur(descriptionBlurRadius)
                        )
                    }
                }
            }
            SideEffect {
                artistHeroStateStore.retainEntries(activeArtistEntryKeys)
            }
        }
}

internal fun artistTopBarOcclusionOwnsTransitionSlot(
    slotDestination: SecondaryDestination?,
    activeArtistRoute: ArtistTopBarRoute?
): Boolean {
    val activeArtistIdentity = activeArtistRoute?.artist?.identity ?: return false
    return secondaryTopPresentationOwner(slotDestination) ==
        SecondaryTopPresentationOwner.ArtistTopBar &&
        artistPathIdentity(slotDestination)?.stableId == activeArtistIdentity.stableId
}

internal fun albumCloudArtworkData(
    destination: SecondaryDestination.Album?,
    localArtwork: Any?
): Any? = when (destination?.identity) {
    is AlbumDestinationIdentity.Local -> localArtwork
    is AlbumDestinationIdentity.Provider -> destination.providerAlbum?.artwork
    null -> null
}

internal fun sharedCloudPlacementForSecondaryPage(
    secondaryPage: SecondaryPage?,
    topLevelPlacement: TopLevelBackgroundCloudPlacement
): TopLevelBackgroundCloudPlacement = if (secondaryPage == SecondaryPage.Album) {
    AlbumDetailCloudPlacement
} else {
    topLevelPlacement
}

internal fun albumDetailCloudColorTarget(
    albumDetailActive: Boolean,
    albumAccent: Color,
    nonAlbumAccent: Color
): Color = if (albumDetailActive) albumAccent else nonAlbumAccent

internal fun resolveSharedCloudBaseAccent(
    mainPageAccent: Color,
    artistPathAccent: Color?
): Color = artistPathAccent ?: mainPageAccent
@Composable
private fun FlowtoneMainTabsSearchContent(
    state: FlowtoneAppScaffoldState,
    callbacks: FlowtoneAppCallbacks,
    pageTransition: PageTransitionScope,
    modifier: Modifier = Modifier
) {
    val miniPlayerSpaceProgress by animateFloatAsState(
        targetValue = if (
            state.searchActive &&
            state.searchKeyboardVisible &&
            state.playerUiState.hasCurrentSong
        ) {
            0f
        } else {
            1f
        },
        animationSpec = tween(
            durationMillis = 360,
            easing = FastOutSlowInEasing
        ),
        label = "SearchMiniPlayerBottomSpaceProgress"
    )
    GlobalSearchContent(
        searchUiState = state.searchUiState,
        currentSong = state.playerUiState.currentSong,
        listState = state.searchListState,
        onSongClick = { songs, index ->
            callbacks.onPlaylistSongClick(songs, index, PlaybackSource.Search)
        },
        onOnlineSongClick = callbacks.onOnlineSongClick,
        onArtistClick = { artist ->
            callbacks.onOpenArtist(artist.name)
        },
        onProviderArtistClick = callbacks.onOpenProviderArtist,
        onAlbumClick = callbacks.onOpenAlbum,
        onProviderAlbumClick = callbacks.onOpenProviderAlbum,
        onProviderPlaylistClick = callbacks.onOpenProviderPlaylist,
        onExitSearch = callbacks.onExitSearch,
        onQueryChange = callbacks.onSearchQueryChange,
        onScopeChange = callbacks.onSearchScopeChange,
        onCategoryChange = callbacks.onSearchCategoryChange,
        onLoadMore = callbacks.onLoadMoreSearchResults,
        onRetryLoadMore = callbacks.onRetrySearchLoadMore,
        searchInputFocused = state.searchInputFocused,
        searchFocusRequest = state.searchFocusRequest,
        searchKeyboardDismissRequest = state.searchKeyboardDismissRequest,
        onSearchInputFocusChange = callbacks.onSearchInputFocusChange,
        onSearchKeyboardDismissRequestConsumed = callbacks.onSearchKeyboardDismissRequestConsumed,
        bottomContentPadding =
            state.miniPlayerContentBottomPadding * miniPlayerSpaceProgress,
        interactionsEnabled = true,
        reentryProgress = 1f,
        pageTransition = pageTransition,
        modifier = modifier
    )
}

internal enum class MainTabsContentMode {
    Normal,
    Search
}

internal fun mainTabsContentMode(searchActive: Boolean): MainTabsContentMode {
    return if (searchActive) MainTabsContentMode.Search else MainTabsContentMode.Normal
}

private enum class SharedCloudPaletteTarget {
    MainPages,
    Detail,
    Settings,
    ExtensionSettings
}

private data class SharedCloudPaletteTransitionTarget(
    val palette: SharedCloudPaletteTarget,
    val extensionSettingsAccent: Color?
)

private const val SettingsCloudBackgroundBlend = 0.22f
private const val SettingsCloudUpwardShiftFactor = 0.08f

private sealed interface FlowtoneScaffoldPage {
    data object MainTabs : FlowtoneScaffoldPage
    data class Secondary(
        val entry: SecondaryStackEntry,
        val playlistDetailDestination: PlaylistDetailDestination? = null,
        val albumDetailDestination: AlbumDetailDestination? = null
    ) : FlowtoneScaffoldPage {
        val destination: SecondaryDestination
            get() = entry.destination
    }
}

private sealed interface FlowtoneReversibleTransitionKey {
    data object MainTabs : FlowtoneReversibleTransitionKey
    data class SecondaryEntry(val entryId: Long) : FlowtoneReversibleTransitionKey
}

private fun flowtoneReversibleTransitionKey(
    page: FlowtoneScaffoldPage
): FlowtoneReversibleTransitionKey? {
    return when (page) {
        FlowtoneScaffoldPage.MainTabs -> FlowtoneReversibleTransitionKey.MainTabs
        is FlowtoneScaffoldPage.Secondary ->
            FlowtoneReversibleTransitionKey.SecondaryEntry(
                page.entry.transitionIdentityKey()
            )
    }
}

internal fun isArtistAlbumTransition(
    first: SecondaryDestination?,
    second: SecondaryDestination?
): Boolean {
    val artist = listOfNotNull(first, second)
        .filterIsInstance<SecondaryDestination.Artist>()
        .singleOrNull() ?: return false
    val album = listOfNotNull(first, second)
        .filterIsInstance<SecondaryDestination.Album>()
        .singleOrNull() ?: return false
    return album.parentArtist?.stableId == artist.identity.stableId
}

private fun topLevelContinuousPagePosition(
    currentPage: Int,
    currentPageOffsetFraction: Float
): Float {
    return (currentPage + currentPageOffsetFraction).coerceIn(
        minimumValue = 0f,
        maximumValue = TopLevelPage.entries.lastIndex.toFloat()
    )
}
