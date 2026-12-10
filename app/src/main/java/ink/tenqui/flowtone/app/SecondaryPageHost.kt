package ink.tenqui.flowtone.app

import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import ink.tenqui.flowtone.core.model.LikedSongsPlaylistId
import ink.tenqui.flowtone.core.model.LocalAlbum
import ink.tenqui.flowtone.core.model.PlaylistSongEntry
import ink.tenqui.flowtone.core.model.PersistentTrack
import ink.tenqui.flowtone.core.model.Song
import ink.tenqui.flowtone.data.online.ProviderAlbum
import ink.tenqui.flowtone.data.online.ProviderEntityIdentity
import ink.tenqui.flowtone.data.online.ProviderLikedSongs
import ink.tenqui.flowtone.data.online.ProviderPlaylistSearchItem
import ink.tenqui.flowtone.data.online.ProviderSong
import ink.tenqui.flowtone.data.online.displayTitleOrNull
import ink.tenqui.flowtone.data.online.providerScopedAlbumSongs
import ink.tenqui.flowtone.playback.PlaybackSource
import ink.tenqui.flowtone.ui.components.PageTransitionScope
import ink.tenqui.flowtone.ui.components.rightSwipeBackGesture
import ink.tenqui.flowtone.ui.library.ArtistPage
import ink.tenqui.flowtone.ui.library.ArtistAlbumsPage
import ink.tenqui.flowtone.ui.library.ArtistHeroStateOwner
import ink.tenqui.flowtone.ui.library.ArtistPlaylistsPage
import ink.tenqui.flowtone.ui.library.ArtistSongsPage
import ink.tenqui.flowtone.ui.library.ArtistTopBarStateOwner
import ink.tenqui.flowtone.ui.library.artistTopBarContentOcclusion
import ink.tenqui.flowtone.ui.library.ArtistScrollStateOwner
import ink.tenqui.flowtone.ui.library.artistAlbumsFor
import ink.tenqui.flowtone.ui.components.FlowtoneTopBarContentHeight
import ink.tenqui.flowtone.ui.library.AlbumDetailScreen
import ink.tenqui.flowtone.ui.library.ProviderSongCollectionDetailScreen
import ink.tenqui.flowtone.ui.library.ProviderSongCollectionHeader
import ink.tenqui.flowtone.ui.library.collectionHeader
import ink.tenqui.flowtone.ui.library.providerCatalogPresentation
import ink.tenqui.flowtone.ui.library.providerPlaylistDetailPresentation
import ink.tenqui.flowtone.ui.library.providerLikedSongsPresentation
import ink.tenqui.flowtone.ui.library.LikedSongsPlaylistScreen
import ink.tenqui.flowtone.ui.library.LocalLibraryScreen
import ink.tenqui.flowtone.ui.library.PlaylistDetailScreen
import ink.tenqui.flowtone.ui.library.PlaylistDetailMetadata
import ink.tenqui.flowtone.ui.library.PlaylistBatchActions
import ink.tenqui.flowtone.ui.screens.AboutScreen
import ink.tenqui.flowtone.ui.screens.UpdatesScreen
import ink.tenqui.flowtone.ui.screens.ListeningRecordTab
import ink.tenqui.flowtone.ui.screens.ListeningRecordsScreen
import ink.tenqui.flowtone.ui.screens.OpenSourceScreen
import ink.tenqui.flowtone.ui.screens.SettingsScreen
import ink.tenqui.flowtone.ui.screens.ExtensionInstallScreen
import ink.tenqui.flowtone.ui.screens.ExtensionNetworkAccessScreen
import ink.tenqui.flowtone.ui.screens.ExtensionSettingsScreen
import ink.tenqui.flowtone.ui.screens.ExtensionConfigurationScreen
import ink.tenqui.flowtone.ui.screens.ExtensionCredentialGrantsScreen
import ink.tenqui.flowtone.ui.screens.ExtensionCredentialSourcePickerScreen
import ink.tenqui.flowtone.ui.screens.CredentialAccountDetailScreen
import ink.tenqui.flowtone.ui.screens.CredentialManualLoginScreen
import ink.tenqui.flowtone.ui.screens.CredentialPlatformLoginScreen
import ink.tenqui.flowtone.ui.screens.CredentialSourcesScreen
import ink.tenqui.flowtone.ui.screens.CredentialSourceEditScreen
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodIdentity
import ink.tenqui.flowtone.data.online.packageformat.ExtensionInstallPreview
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermission
import ink.tenqui.flowtone.ui.theme.AppThemeMode
import ink.tenqui.flowtone.ui.player.lyrics.LyricsBackgroundStyle
import ink.tenqui.flowtone.ui.player.localSongsForArtist
import ink.tenqui.flowtone.viewmodel.MusicUiState
import ink.tenqui.flowtone.viewmodel.ProviderCatalogLoadState
import ink.tenqui.flowtone.ui.library.PlaylistSongSort

internal class PlaylistDetailDestination(
    val playlistId: String?,
    initialMetadata: PlaylistDetailMetadata
) {
    var metadata by mutableStateOf(initialMetadata)
        private set

    fun updateMetadata(updatedMetadata: PlaylistDetailMetadata) {
        if (metadata != updatedMetadata) {
            metadata = updatedMetadata
        }
    }

    fun updateDescription(description: String?): Boolean {
        if (metadata.description == description) return false
        updateMetadata(metadata.copy(description = description))
        return true
    }

    override fun equals(other: Any?): Boolean {
        return other is PlaylistDetailDestination && playlistId == other.playlistId
    }

    override fun hashCode(): Int = playlistId?.hashCode() ?: 0
}

internal class AlbumDetailDestination(
    val albumId: Long,
    initialAlbum: LocalAlbum?
) {
    var album by mutableStateOf(initialAlbum)
        private set

    fun updateAlbum(updatedAlbum: LocalAlbum?) {
        if (updatedAlbum != null && album != updatedAlbum) {
            album = updatedAlbum
        }
    }

    override fun equals(other: Any?): Boolean {
        return other is AlbumDetailDestination && albumId == other.albumId
    }

    override fun hashCode(): Int = albumId.hashCode()
}

@Composable
internal fun SecondaryPageHost(
    destination: SecondaryDestination,
    navigationEntryKey: String,
    isPageActive: Boolean = true,
    artistScrollStateOwner: ArtistScrollStateOwner? = null,
    artistHeroStateOwner: ArtistHeroStateOwner? = null,
    artistTopBarStateOwner: ArtistTopBarStateOwner? = null,
    artistTopBarOcclusionProgress: Float = 0f,
    pageScope: PageTransitionScope,
    extensionCardAccent: Color?,
    appPreferences: AppPreferences,
    themeMode: AppThemeMode,
    onThemeModeChange: (AppThemeMode) -> Unit,
    disablePausedArtworkTilt: Boolean,
    onDisablePausedArtworkTiltChange: (Boolean) -> Unit,
    strictProgressBar: Boolean,
    onStrictProgressBarChange: (Boolean) -> Unit,
    allowScreenOffOnLyricsPage: Boolean,
    onAllowScreenOffOnLyricsPageChange: (Boolean) -> Unit,
    hideSecondaryBackButton: Boolean,
    onHideSecondaryBackButtonChange: (Boolean) -> Unit,
    resumePlaybackAfterCall: Boolean,
    onResumePlaybackAfterCallChange: (Boolean) -> Unit,
    skipExpandedMiniPlayer: Boolean,
    onSkipExpandedMiniPlayerChange: (Boolean) -> Unit,
    preloadSongMetadataCount: Int,
    onPreloadSongMetadataCountChange: (Int) -> Unit,
    preloadLyricsCount: Int,
    onPreloadLyricsCountChange: (Int) -> Unit,
    onlinePlaybackPreloadCount: Int,
    onOnlinePlaybackPreloadCountChange: (Int) -> Unit,
    onlinePlaybackPreloadPercentage: Int,
    onOnlinePlaybackPreloadPercentageChange: (Int) -> Unit,
    songRecordThresholdSeconds: Int,
    onOpenSongRecordThresholdDialog: () -> Unit,
    flowCloudSpeed: Float,
    onOpenFlowCloudSpeedDialog: () -> Unit,
    darkFlowCloudOverlayEnabled: Boolean,
    onDarkFlowCloudOverlayChange: (Boolean) -> Unit,
    lyricsBackgroundStyle: LyricsBackgroundStyle,
    onLyricsBackgroundStyleChange: (LyricsBackgroundStyle) -> Unit,
    uiState: MusicUiState,
    currentSong: Song?,
    isPlaying: Boolean,
    playlistDetailDestination: PlaylistDetailDestination?,
    albumDetailDestination: AlbumDetailDestination?,
    listeningRecordInitialTab: ListeningRecordTab,
    likedSongKeys: List<String>,
    playlistSongEntries: List<PlaylistSongEntry>,
    playlistBatchActions: PlaylistBatchActions,
    onUpdatePlaylistDescription: (String, String?) -> Unit,
    onPlaylistBackActionChange: ((() -> Unit)?) -> Unit,
    onDetailHeaderCollapseProgressStateChange: (State<Float>?) -> Unit,
    playlistSongSort: PlaylistSongSort,
    playlistSortPanelOpen: Boolean,
    onClosePlaylistSortPanel: () -> Unit,
    permissionDenied: Boolean,
    onRequestPermission: () -> Unit,
    onSongClick: (Song) -> Unit,
    onPlaylistSongClick: (List<Song>, Int, PlaybackSource) -> Unit,
    onPersistentTrackQueueClick: (List<PersistentTrack>, Int, PlaybackSource) -> Unit,
    onProviderSongQueueClick: (List<ProviderSong>, Int, PlaybackSource) -> Unit,
    onProviderArtistSongClick: (String, String, String, ProviderSong) -> Unit,
    onOpenAlbum: (Long) -> Unit,
    onOpenProviderAlbum: (ProviderAlbum) -> Unit,
    onOpenProviderPlaylist: (ProviderPlaylistSearchItem) -> Unit = {},
    onRefreshProviderLikedSongs: (ProviderLikedSongs) -> Unit,
    onOpenArtistSongs: (ArtistDestinationIdentity) -> Unit,
    onOpenArtistAlbums: (ArtistDestinationIdentity) -> Unit,
    onOpenArtistPlaylists: (ArtistDestinationIdentity) -> Unit = {},
    onRetryProviderAlbumSongs: (String, String) -> Unit = { _, _ -> },
    onRetryProviderArtistSongs: (String, String) -> Unit = { _, _ -> },
    onRetryProviderArtistAlbums: (String, String) -> Unit = { _, _ -> },
    onRetryProviderArtistPlaylists: (String, String) -> Unit = { _, _ -> },
    onLoadMoreProviderArtistSongs: (String, String, Boolean) -> Unit = { _, _, _ -> },
    onLoadMoreProviderArtistAlbums: (String, String, Boolean) -> Unit = { _, _, _ -> },
    onLoadMoreProviderArtistPlaylists: (String, String, Boolean) -> Unit = { _, _, _ -> },
    onFullTitleRequest: (String) -> Unit = {},
    onCloseSecondaryPage: () -> Unit,
    onOpenCredentialSources: () -> Unit,
    onOpenCredentialPlatformLogin: (String, String) -> Unit,
    onOpenCredentialLoginExecution: (ExtensionLoginMethodIdentity, String) -> Unit,
    onFinishCredentialLogin: () -> Unit,
    onOpenCredentialAccountDetailFromLogin: (String) -> Unit,
    onOpenExtensionCredentialGrantsFromLogin: (InstalledExtension) -> Unit,
    onOpenCredentialAccountDetail: (String) -> Unit,
    onOpenCredentialSourceEdit: (String?) -> Unit,
    onCreatedCredentialAccount: (String) -> Unit,
    pendingExtensionPreview: ExtensionInstallPreview?,
    onOpenExtensionInstall: (ExtensionInstallPreview) -> Unit,
    onOpenExtensionSettings: (InstalledExtension) -> Unit,
    onOpenExtensionConfiguration: (InstalledExtension) -> Unit,
    onOpenExtensionNetworkAccess: (Set<NetworkOriginPermission>) -> Unit,
    onOpenExtensionCredentialGrants: (InstalledExtension) -> Unit,
    onOpenExtensionCredentialSourcePicker: (InstalledExtension, String) -> Unit,
    onCloseExtensionInstall: () -> Unit,
    extensionInstallBusy: Boolean,
    onConfirmExtensionInstall: () -> Unit,
    onSettingsBackActionChange: ((() -> Unit)?) -> Unit,
    onExtensionDiscardChangesConfirmationChange: (ExtensionDiscardChangesConfirmation?) -> Unit,
    onSettingsPathSegmentsChange: (List<String>) -> Unit,
    settingsPathSegments: List<String>,
    onCheckUpdates: () -> Unit,
    onOpenSource: () -> Unit,
    onOpenSourceBack: () -> Unit,
    onOpenSourceBackActionChange: ((() -> Unit)?) -> Unit,
    onOpenSourcePathSegmentsChange: (List<String>) -> Unit,
    modifier: Modifier = Modifier
) {
    var songSelectionActive by remember { mutableStateOf(false) }
    var extensionSettingsRequestBack by remember(destination) { mutableStateOf<(() -> Unit)?>(null) }
    var credentialSourceEditRequestBack by remember(destination) { mutableStateOf<(() -> Unit)?>(null) }
    var credentialLoginExecutionRequestBack by remember(destination) { mutableStateOf<(() -> Unit)?>(null) }
    val activeBatchActions = playlistBatchActions.copy(
        onSelectionModeChange = { active ->
            songSelectionActive = active
            playlistBatchActions.onSelectionModeChange(active)
        }
    )
    fun closeSelectionOrPage() {
        if (playlistSortPanelOpen) {
            onClosePlaylistSortPanel()
        } else if (songSelectionActive) {
            playlistBatchActions.onRequestClearSelection()
        } else {
            onCloseSecondaryPage()
        }
    }
    val secondaryPage = destination.page

    fun elementModifier(index: Int): Modifier {
        return pageScope.elementModifier(index)
    }

    fun playlistItemModifier(
        pageProgress: Float,
        order: Int,
        orderCount: Int
    ): Modifier {
        return pageScope.elementAppearanceModifierAt(pageProgress, order, orderCount)
    }

    fun songItemMotionModifier(
        pageProgress: Float,
        order: Int,
        orderCount: Int
    ): Modifier {
        return pageScope.elementModifierAt(pageProgress, order, orderCount)
    }

    fun viewportItemModifier(order: Int, orderCount: Int): Modifier {
        return pageScope.elementModifier(order, orderCount)
    }
    Box(modifier = modifier) {
        when (secondaryPage) {
            SecondaryPage.Settings -> SettingsScreen(
                appPreferences = appPreferences,
                themeMode = themeMode,
                onThemeModeChange = onThemeModeChange,
                disablePausedArtworkTilt = disablePausedArtworkTilt,
                onDisablePausedArtworkTiltChange = onDisablePausedArtworkTiltChange,
                strictProgressBar = strictProgressBar,
                onStrictProgressBarChange = onStrictProgressBarChange,
                allowScreenOffOnLyricsPage = allowScreenOffOnLyricsPage,
                onAllowScreenOffOnLyricsPageChange =
                    onAllowScreenOffOnLyricsPageChange,
                onBack = onCloseSecondaryPage,
                onBackActionChange = onSettingsBackActionChange,
                onPathSegmentsChange = onSettingsPathSegmentsChange,
                hideSecondaryBackButton = hideSecondaryBackButton,
                onHideSecondaryBackButtonChange = onHideSecondaryBackButtonChange,
                resumePlaybackAfterCall = resumePlaybackAfterCall,
                onResumePlaybackAfterCallChange = onResumePlaybackAfterCallChange,
                skipExpandedMiniPlayer = skipExpandedMiniPlayer,
                onSkipExpandedMiniPlayerChange = onSkipExpandedMiniPlayerChange,
                pageScope = pageScope,
                preloadSongMetadataCount = preloadSongMetadataCount,
                onPreloadSongMetadataCountChange = onPreloadSongMetadataCountChange,
                preloadLyricsCount = preloadLyricsCount,
                onPreloadLyricsCountChange = onPreloadLyricsCountChange,
                onlinePlaybackPreloadCount = onlinePlaybackPreloadCount,
                onOnlinePlaybackPreloadCountChange = onOnlinePlaybackPreloadCountChange,
                onlinePlaybackPreloadPercentage = onlinePlaybackPreloadPercentage,
                onOnlinePlaybackPreloadPercentageChange =
                    onOnlinePlaybackPreloadPercentageChange,
                songRecordThresholdSeconds = songRecordThresholdSeconds,
                onOpenSongRecordThresholdDialog = onOpenSongRecordThresholdDialog,
                flowCloudSpeed = flowCloudSpeed,
                onOpenFlowCloudSpeedDialog = onOpenFlowCloudSpeedDialog,
                darkFlowCloudOverlayEnabled = darkFlowCloudOverlayEnabled,
                onDarkFlowCloudOverlayChange = onDarkFlowCloudOverlayChange,
                lyricsBackgroundStyle = lyricsBackgroundStyle,
                onLyricsBackgroundStyleChange = onLyricsBackgroundStyleChange,
                onOpenCredentialSources = onOpenCredentialSources,
                onOpenExtensionInstall = onOpenExtensionInstall,
                onOpenExtensionSettings = onOpenExtensionSettings,
                restoredPathSegments = settingsPathSegments,
                modifier = Modifier.fillMaxSize()
            )
            SecondaryPage.CredentialSources -> CredentialSourcesScreen(
                pageScope = pageScope,
                onOpenAccountDetail = onOpenCredentialAccountDetail,
                onOpenPlatformLogin = onOpenCredentialPlatformLogin,
                onOpenAdvanced = onOpenCredentialSourceEdit,
                modifier = Modifier.fillMaxSize().rightSwipeBackGesture(onCloseSecondaryPage)
            )

            SecondaryPage.CredentialPlatformLogin -> (destination as? SecondaryDestination.CredentialPlatformLogin)?.let { login ->
                CredentialPlatformLoginScreen(
                    realm = login.realm,
                    fallbackPlatformName = login.fallbackPlatformName,
                    pageScope = pageScope,
                    onOpenExecutableMethod = { method ->
                        onOpenCredentialLoginExecution(method.identity, method.displayTitle)
                    },
                    modifier = Modifier.fillMaxSize().rightSwipeBackGesture(onCloseSecondaryPage)
                )
            }

            SecondaryPage.CredentialLoginExecution ->
                (destination as? SecondaryDestination.CredentialLoginExecution)?.let { execution ->
                    CredentialManualLoginScreen(
                        methodIdentity = execution.methodIdentity,
                        fallbackMethodTitle = execution.fallbackMethodTitle,
                        pageScope = pageScope,
                        onBack = onCloseSecondaryPage,
                        onFinish = onFinishCredentialLogin,
                        onOpenAccountDetail = onOpenCredentialAccountDetailFromLogin,
                        onOpenExtensionCredentialGrants = onOpenExtensionCredentialGrantsFromLogin,
                        onBackActionChange = { requestBack ->
                            credentialLoginExecutionRequestBack = requestBack
                            onSettingsBackActionChange(requestBack)
                        },
                        onDiscardChangesConfirmationChange = onExtensionDiscardChangesConfirmationChange,
                        modifier = Modifier.fillMaxSize().rightSwipeBackGesture {
                            credentialLoginExecutionRequestBack?.invoke() ?: onCloseSecondaryPage()
                        }
                    )
                }

            SecondaryPage.CredentialAccountDetail -> (destination as? SecondaryDestination.CredentialAccountDetail)?.let { detail ->
                CredentialAccountDetailScreen(
                    sourceId = detail.sourceId,
                    pageScope = pageScope,
                    onOpenExtensionCredentialGrants = onOpenExtensionCredentialGrants,
                    onOpenAdvanced = { onOpenCredentialSourceEdit(detail.sourceId) },
                    onBack = onCloseSecondaryPage,
                    onDiscardChangesConfirmationChange = onExtensionDiscardChangesConfirmationChange,
                    modifier = Modifier.fillMaxSize().rightSwipeBackGesture(onCloseSecondaryPage)
                )
            }

            SecondaryPage.CredentialSourceEdit -> (destination as? SecondaryDestination.CredentialSourceEdit)?.let {
                CredentialSourceEditScreen(
                    sourceId = it.sourceId,
                    pageScope = pageScope,
                    onBack = onCloseSecondaryPage,
                    onCreatedAccount = onCreatedCredentialAccount,
                    onBackActionChange = { requestBack ->
                        credentialSourceEditRequestBack = requestBack
                        onSettingsBackActionChange(requestBack)
                    },
                    onDiscardChangesConfirmationChange = onExtensionDiscardChangesConfirmationChange,
                    modifier = Modifier.fillMaxSize().rightSwipeBackGesture {
                        credentialSourceEditRequestBack?.invoke() ?: onCloseSecondaryPage()
                    }
                )
            }

            SecondaryPage.ExtensionInstall -> pendingExtensionPreview?.let { preview ->
                ExtensionInstallScreen(
                    preview = preview,
                    installing = extensionInstallBusy,
                    onConfirm = onConfirmExtensionInstall,
                    onOpenNetworkAccess = { onOpenExtensionNetworkAccess(preview.networkPermissions) },
                    pageScope = pageScope,
                    modifier = Modifier
                        .fillMaxSize()
                        .rightSwipeBackGesture(onCloseExtensionInstall)
                )
            }

            SecondaryPage.ExtensionSettings -> (destination as? SecondaryDestination.ExtensionSettings)?.let {
                ExtensionSettingsScreen(
                    installed = it.installed,
                    pageScope = pageScope,
                    onOpenNetworkAccess = { permissions -> onOpenExtensionNetworkAccess(permissions) },
                    onOpenCredentialGrants = onOpenExtensionCredentialGrants,
                    onOpenConfiguration = onOpenExtensionConfiguration,
                    onUninstalled = onCloseSecondaryPage,
                    onBack = onCloseSecondaryPage,
                    modifier = Modifier
                        .fillMaxSize()
                        .rightSwipeBackGesture(onCloseSecondaryPage)
                )
            }

            SecondaryPage.ExtensionConfiguration ->
                (destination as? SecondaryDestination.ExtensionConfiguration)?.let { configuration ->
                    ExtensionConfigurationScreen(
                        installed = configuration.installed,
                        pageScope = pageScope,
                        onBack = onCloseSecondaryPage,
                        onBackActionChange = { requestBack ->
                            extensionSettingsRequestBack = requestBack
                            onSettingsBackActionChange(requestBack)
                        },
                        onDiscardChangesConfirmationChange =
                            onExtensionDiscardChangesConfirmationChange,
                        modifier = Modifier
                            .fillMaxSize()
                            .rightSwipeBackGesture {
                                extensionSettingsRequestBack?.invoke() ?: onCloseSecondaryPage()
                            }
                    )
                }

            SecondaryPage.ExtensionNetworkAccess -> (destination as? SecondaryDestination.ExtensionNetworkAccess)?.let { network ->
                ExtensionNetworkAccessScreen(
                    permissions = network.permissions,
                    iconAccent = extensionCardAccent,
                    pageScope = pageScope,
                    modifier = Modifier
                        .fillMaxSize()
                        .rightSwipeBackGesture(onCloseSecondaryPage)
                )
            }

            SecondaryPage.ExtensionCredentialGrants -> (destination as? SecondaryDestination.ExtensionCredentialGrants)?.let { grants ->
                ExtensionCredentialGrantsScreen(
                    installed = grants.installed,
                    pageScope = pageScope,
                    onChooseSource = onOpenExtensionCredentialSourcePicker,
                    onBack = onCloseSecondaryPage,
                    modifier = Modifier.fillMaxSize().rightSwipeBackGesture(onCloseSecondaryPage)
                )
            }

            SecondaryPage.ExtensionCredentialSourcePicker -> (destination as? SecondaryDestination.ExtensionCredentialSourcePicker)?.let { picker ->
                ExtensionCredentialSourcePickerScreen(
                    installed = picker.installed,
                    requestId = picker.requestId,
                    pageScope = pageScope,
                    onOpenCredentialSources = onOpenCredentialSources,
                    onBack = onCloseSecondaryPage,
                    modifier = Modifier.fillMaxSize()
                )
            }

            SecondaryPage.About -> AboutScreen(
                onCheckUpdates = onCheckUpdates,
                onOpenSource = onOpenSource,
                onBack = onCloseSecondaryPage,
                pageScope = pageScope,
                modifier = Modifier.fillMaxSize()
            )

            SecondaryPage.Updates -> UpdatesScreen(
                onBack = onCloseSecondaryPage,
                pageScope = pageScope,
                modifier = Modifier.fillMaxSize()
            )

            SecondaryPage.OpenSource -> OpenSourceScreen(
                onBack = onOpenSourceBack,
                onBackActionChange = onOpenSourceBackActionChange,
                onPathSegmentsChange = onOpenSourcePathSegmentsChange,
                pageScope = pageScope,
                modifier = Modifier.fillMaxSize()
            )

            SecondaryPage.LocalLibrary -> LocalLibraryScreen(
                title = SecondaryPage.LocalLibrary.title,
                uiState = uiState,
                currentSong = currentSong,
                songSort = playlistSongSort,
                permissionDenied = permissionDenied,
                onRequestPermission = onRequestPermission,
                onSongClick = onSongClick,
                batchActions = activeBatchActions,
                showContentHeader = false,
                pageTransition = pageScope,
                itemModifier = ::playlistItemModifier,
                onCollapseProgressStateChange =
                    onDetailHeaderCollapseProgressStateChange,
                headerModifier = elementModifier(0),
                modifier = Modifier
                    .fillMaxSize()
                    .rightSwipeBackGesture(::closeSelectionOrPage)
            )

            SecondaryPage.Playlist -> {
                val providerPlaylist = (destination as? SecondaryDestination.Playlist)?.providerPlaylist
                val likedCollection = (destination as? SecondaryDestination.ProviderLikedSongsDetail)?.collection
                val header = if (likedCollection != null) {
                    ProviderSongCollectionHeader(
                        key = likedCollection.stableKey,
                        title = ProviderLikedSongs.Title,
                        subtitle = uiState.libraryProviderOptions.firstOrNull {
                            it.extensionId == likedCollection.providerId
                        }?.name ?: "在线来源",
                        likedArtwork = true
                    )
                } else providerPlaylist?.collectionHeader()
                if (header != null) {
                    val likedDetail = likedCollection?.let(uiState.providerLikedSongs::get)
                    val playlistDetail = providerPlaylist?.identity?.stableKey?.let(uiState.providerPlaylistDetails::get)
                    val songs = if (likedCollection != null) likedDetail?.songs.orEmpty()
                        else playlistDetail?.songs ?: providerPlaylist?.songs.orEmpty()
                    val playbackSource = if (likedCollection != null) {
                        PlaybackSource.providerLikedSongs(likedCollection)
                    } else {
                        val playlist = requireNotNull(providerPlaylist)
                        PlaybackSource.providerPlaylist(playlist.providerId, playlist.id, playlist.title)
                    }
                    ProviderSongCollectionDetailScreen(
                        header = header,
                        songs = songs,
                        presentation = if (likedCollection != null) providerLikedSongsPresentation(likedDetail)
                            else providerPlaylistDetailPresentation(songs.isNotEmpty(), playlistDetail),
                        presentationSessionKey = navigationEntryKey,
                        currentSong = currentSong,
                        isPlaying = isPlaying,
                        playlistBatchActions = activeBatchActions,
                        onSongClick = { queue, index ->
                            onProviderSongQueueClick(queue, index, playbackSource)
                        },
                        emptyMessage = if (likedCollection != null) "此来源暂无喜欢的歌曲" else "该歌单暂无歌曲",
                        errorMessage = if (likedCollection != null) "当前在线来源无法读取喜欢的歌曲"
                            else "当前在线来源无法读取该歌单",
                        headerAction = if (likedCollection != null) {
                            {
                                TextButton(
                                    onClick = { onRefreshProviderLikedSongs(likedCollection) },
                                    enabled = likedDetail?.isLoading == false
                                ) {
                                    Text(
                                        when {
                                            likedDetail?.isLoading != false -> "正在读取"
                                            likedDetail.loadFailed && likedDetail.songs == null -> "重试"
                                            likedDetail.loadFailed -> "刷新失败，重试"
                                            else -> "刷新"
                                        }
                                    )
                                }
                            }
                        } else null,
                        pageTransition = pageScope,
                        itemModifier = ::playlistItemModifier,
                        onCollapseProgressStateChange =
                            onDetailHeaderCollapseProgressStateChange,
                        headerModifier = elementModifier(0),
                        modifier = Modifier
                            .fillMaxSize()
                            .rightSwipeBackGesture(::closeSelectionOrPage)
                    )
                } else {
                    val detailDestination = playlistDetailDestination ?: return@Box
                    if (detailDestination.playlistId == LikedSongsPlaylistId) {
                        LikedSongsPlaylistScreen(
                            metadata = detailDestination.metadata,
                            allSongs = uiState.songs,
                            likedTracks = uiState.likedTracks,
                            currentSong = currentSong,
                            songSort = playlistSongSort,
                            onSongClick = { tracks, index ->
                                onPersistentTrackQueueClick(
                                    tracks,
                                    index,
                                    PlaybackSource.LikedSongs
                                )
                            },
                            playbackErrorMessage = uiState.trackPlaybackErrorMessage,
                            playbackErrorEventId = uiState.trackPlaybackErrorEventId,
                            batchActions = activeBatchActions,
                            pageTransition = pageScope,
                            itemModifier = ::playlistItemModifier,
                            onCollapseProgressStateChange =
                                onDetailHeaderCollapseProgressStateChange,
                            headerModifier = elementModifier(0),
                            modifier = Modifier
                                .fillMaxSize()
                                .rightSwipeBackGesture(::closeSelectionOrPage)
                        )
                    } else {
                        PlaylistDetailScreen(
                            playlistId = detailDestination.playlistId,
                            metadata = detailDestination.metadata,
                            allSongs = uiState.songs,
                            playlistSongEntries = playlistSongEntries,
                            currentSong = currentSong,
                            songSort = playlistSongSort,
                            onSongClick = { tracks, index ->
                                onPersistentTrackQueueClick(
                                    tracks,
                                    index,
                                    PlaybackSource.userPlaylist(
                                        playlistId = detailDestination.playlistId.orEmpty(),
                                        displayName = detailDestination.metadata.title
                                    )
                                )
                            },
                            playbackErrorMessage = uiState.trackPlaybackErrorMessage,
                            playbackErrorEventId = uiState.trackPlaybackErrorEventId,
                            batchActions = activeBatchActions,
                            pageTransition = pageScope,
                            itemModifier = ::playlistItemModifier,
                            onCollapseProgressStateChange =
                                onDetailHeaderCollapseProgressStateChange,
                            headerModifier = elementModifier(0),
                            suppressEmptyState = secondaryPage != SecondaryPage.Playlist,
                            modifier = Modifier
                                .fillMaxSize()
                                .rightSwipeBackGesture(::closeSelectionOrPage)
                        )
                    }
                }
            }

            SecondaryPage.Album -> {
                val navigationDestination =
                    destination as? SecondaryDestination.Album ?: return@Box
                val parentArtist = navigationDestination.parentArtist
                val artistAlbumTopInset = if (parentArtist == null) {
                    0.dp
                } else {
                    with(LocalDensity.current) {
                        WindowInsets.statusBars.getTop(this).toDp()
                    } + FlowtoneTopBarContentHeight
                }
                val albumContentModifier = Modifier
                    .fillMaxSize()
                    .artistTopBarContentOcclusion(
                        topBarHeight = artistAlbumTopInset,
                        progress = artistTopBarOcclusionProgress
                    )
                    .padding(top = artistAlbumTopInset)
                    .rightSwipeBackGesture(::closeSelectionOrPage)
                when (val identity = navigationDestination.identity) {
                    is AlbumDestinationIdentity.Local -> {
                        val detail = albumDetailDestination ?: return@Box
                        AlbumDetailScreen(
                            albumId = detail.albumId,
                            album = detail.album,
                            currentSong = currentSong,
                            isPlaying = isPlaying,
                            songSort = playlistSongSort,
                            onSongClick = { songs, index ->
                                onPlaylistSongClick(
                                    songs,
                                    index,
                                    PlaybackSource.album(
                                        albumId = detail.albumId,
                                        displayName = detail.album?.title.orEmpty()
                                    )
                                )
                            },
                            playbackErrorMessage = uiState.trackPlaybackErrorMessage,
                            playbackErrorEventId = uiState.trackPlaybackErrorEventId,
                            batchActions = activeBatchActions,
                            pageTransition = pageScope,
                            itemModifier = ::songItemMotionModifier,
                            onCollapseProgressStateChange =
                                onDetailHeaderCollapseProgressStateChange,
                            headerModifier = elementModifier(0),
                            modifier = albumContentModifier
                        )
                    }

                    is AlbumDestinationIdentity.Provider -> {
                        val albumEntityKey = ProviderEntityIdentity(identity.providerId, identity.albumId)
                        val album = navigationDestination.providerAlbum
                        val header = album?.collectionHeader() ?: ProviderSongCollectionHeader(
                            key = albumEntityKey.stableKey,
                            title = navigationDestination.title,
                            subtitle = "在线专辑"
                        )
                        val rawAlbumSongs = uiState.providerAlbumSongs[albumEntityKey].orEmpty()
                        val songs = remember(identity.providerId, rawAlbumSongs) {
                            providerScopedAlbumSongs(rawAlbumSongs, identity.providerId)
                        }
                        val albumLoadState = uiState.providerAlbumSongLoadStates[albumEntityKey]
                        val albumTitle = album?.title ?: navigationDestination.title
                        ProviderSongCollectionDetailScreen(
                            header = header,
                            songs = songs,
                            presentation = providerCatalogPresentation(
                                hasContent = songs.isNotEmpty(),
                                loadState = albumLoadState,
                                isRefreshing = false
                            ),
                            presentationSessionKey = navigationEntryKey,
                            currentSong = currentSong,
                            isPlaying = isPlaying,
                            playlistBatchActions = activeBatchActions,
                            useVinylArtwork = true,
                            emptyMessage = "该专辑暂无歌曲",
                            errorMessage = if (albumLoadState == ProviderCatalogLoadState.Unavailable) {
                                "当前在线来源不支持读取专辑曲目"
                            } else {
                                "专辑曲目加载失败"
                            },
                            onRetry = if (albumLoadState == ProviderCatalogLoadState.Failed) {
                                { onRetryProviderAlbumSongs(identity.providerId, identity.albumId) }
                            } else {
                                null
                            },
                            onSongClick = { queue, index ->
                                onProviderSongQueueClick(
                                    queue,
                                    index,
                                    PlaybackSource.providerAlbum(
                                        identity.providerId,
                                        identity.albumId,
                                        albumTitle
                                    )
                                )
                            },
                            pageTransition = pageScope,
                            itemModifier = ::songItemMotionModifier,
                            onCollapseProgressStateChange =
                                onDetailHeaderCollapseProgressStateChange,
                            headerModifier = elementModifier(0),
                            modifier = albumContentModifier
                        )
                    }
                }
            }

            SecondaryPage.Artist -> {
                when (val artistDestination = destination) {
                    is SecondaryDestination.Artist -> {
                        val providerIdentity = artistDestination.identity
                            as? ArtistDestinationIdentity.Provider
                        val artistEntityKey = providerIdentity?.let {
                            ProviderEntityIdentity(it.providerId, it.artistId)
                        }
                        ArtistPage(
                            entryKey = navigationEntryKey,
                            scrollStateOwner = checkNotNull(artistScrollStateOwner),
                            heroStateOwner = checkNotNull(artistHeroStateOwner),
                            artistTopBarStateOwner = checkNotNull(artistTopBarStateOwner),
                            artistTopBarOcclusionProgress = artistTopBarOcclusionProgress,
                            artistName = artistDestination.name,
                            hasLocalContent = artistDestination.identity.hasLocalContent,
                            providedAvatar = artistDestination.identity.avatar,
                            providedMetadata = artistDestination.identity.profileMetadata,
                            allSongs = uiState.songs,
                            albums = uiState.albums,
                            providerId = providerIdentity?.providerId,
                            providerArtistId = providerIdentity?.artistId,
                            providerSongsPage = artistEntityKey?.let {
                                uiState.providerArtistSongPages[it]
                            },
                            providerAlbumsPage = artistEntityKey?.let {
                                uiState.providerArtistAlbumPages[it]
                            },
                            providerPlaylistsPage = artistEntityKey?.let {
                                uiState.providerArtistPlaylistPages[it]
                            },
                            songOrderTitle = providerIdentity?.songOrder.displayTitleOrNull(),
                            currentSong = currentSong,
                            onNavigateBack = onCloseSecondaryPage,
                            onSongClick = { songs, index ->
                                onPlaylistSongClick(
                                    songs,
                                    index,
                                    PlaybackSource.artist(artistDestination.name)
                                )
                            },
                            onProviderSongClick = { songs, index ->
                                dispatchProviderArtistSongClick(
                                    providerIdentity = providerIdentity,
                                    songs = songs,
                                    index = index,
                                    onProviderArtistSongClick = onProviderArtistSongClick
                                )
                            },
                            onOpenAlbum = onOpenAlbum,
                            onOpenProviderAlbum = onOpenProviderAlbum,
                            onOpenProviderPlaylist = onOpenProviderPlaylist,
                            onOpenAllSongs = {
                                onOpenArtistSongs(artistDestination.identity)
                            },
                            onOpenAllAlbums = {
                                onOpenArtistAlbums(artistDestination.identity)
                            },
                            onOpenAllPlaylists = {
                                onOpenArtistPlaylists(artistDestination.identity)
                            },
                            onRetrySongs = {
                                providerIdentity?.let { identity ->
                                    onRetryProviderArtistSongs(identity.providerId, identity.artistId)
                                }
                            },
                            onRetryAlbums = {
                                providerIdentity?.let { identity ->
                                    onRetryProviderArtistAlbums(identity.providerId, identity.artistId)
                                }
                            },
                            onRetryPlaylists = {
                                providerIdentity?.let { identity ->
                                    onRetryProviderArtistPlaylists(identity.providerId, identity.artistId)
                                }
                            },
                            onContinueSongs = {
                                providerIdentity?.let { identity ->
                                    onLoadMoreProviderArtistSongs(
                                        identity.providerId,
                                        identity.artistId,
                                        true
                                    )
                                }
                            },
                            onContinueAlbums = {
                                providerIdentity?.let { identity ->
                                    onLoadMoreProviderArtistAlbums(
                                        identity.providerId,
                                        identity.artistId,
                                        true
                                    )
                                }
                            },
                            onContinuePlaylists = {
                                providerIdentity?.let { identity ->
                                    onLoadMoreProviderArtistPlaylists(
                                        identity.providerId,
                                        identity.artistId,
                                        true
                                    )
                                }
                            },
                            pageTransition = pageScope,
                            modifier = Modifier.fillMaxSize()
                        )
                    }

                    is SecondaryDestination.ArtistSongs -> {
                        val identity = artistDestination.parentArtist
                        val providerIdentity = identity as? ArtistDestinationIdentity.Provider
                        val artistEntityKey = providerIdentity?.let {
                            ProviderEntityIdentity(it.providerId, it.artistId)
                        }
                        val localSongs = remember(identity, uiState.songs) {
                            if (identity.hasLocalContent) {
                                localSongsForArtist(uiState.songs, identity.displayName)
                            } else {
                                emptyList()
                            }
                        }
                        ArtistSongsPage(
                            entryKey = navigationEntryKey,
                            isPageActive = isPageActive,
                            hasLocalContent = identity.hasLocalContent,
                            providerId = providerIdentity?.providerId,
                            localSongs = localSongs,
                            providerSongsPage = artistEntityKey?.let {
                                uiState.providerArtistSongPages[it]
                            },
                            orderTitle = providerIdentity?.songOrder.displayTitleOrNull(),
                            currentSong = currentSong,
                            onLocalSongClick = { songs, index ->
                                onPlaylistSongClick(
                                    songs,
                                    index,
                                    PlaybackSource.artist(identity.displayName)
                                )
                            },
                            onProviderSongClick = { songs, index ->
                                dispatchProviderArtistSongClick(
                                    providerIdentity = providerIdentity,
                                    songs = songs,
                                    index = index,
                                    onProviderArtistSongClick = onProviderArtistSongClick
                                )
                            },
                            onRetrySongs = {
                                providerIdentity?.let { provider ->
                                    onRetryProviderArtistSongs(provider.providerId, provider.artistId)
                                }
                            },
                            onLoadMoreSongs = { manual ->
                                providerIdentity?.let { provider ->
                                    onLoadMoreProviderArtistSongs(
                                        provider.providerId,
                                        provider.artistId,
                                        manual
                                    )
                                }
                            },
                            onBack = onCloseSecondaryPage,
                            pageTransition = pageScope,
                            artistTopBarOcclusionProgress = artistTopBarOcclusionProgress,
                            modifier = Modifier.fillMaxSize()
                        )
                    }

                    is SecondaryDestination.ArtistAlbums -> {
                        val identity = artistDestination.parentArtist
                        val providerIdentity = identity as? ArtistDestinationIdentity.Provider
                        val artistEntityKey = providerIdentity?.let {
                            ProviderEntityIdentity(it.providerId, it.artistId)
                        }
                        val localAlbums = remember(identity, uiState.albums) {
                            if (identity.hasLocalContent) {
                                artistAlbumsFor(uiState.albums, identity.displayName)
                            } else {
                                emptyList()
                            }
                        }
                        ArtistAlbumsPage(
                            entryKey = navigationEntryKey,
                            isPageActive = isPageActive,
                            artistCloudColor = checkNotNull(artistHeroStateOwner)
                                .resolvedCloudColor
                                ?: MaterialTheme.colorScheme.primaryContainer,
                            hasLocalContent = identity.hasLocalContent,
                            providerId = providerIdentity?.providerId,
                            localAlbums = localAlbums,
                            providerAlbumsPage = artistEntityKey?.let {
                                uiState.providerArtistAlbumPages[it]
                            },
                            onOpenAlbum = onOpenAlbum,
                            onOpenProviderAlbum = onOpenProviderAlbum,
                            onRetryAlbums = {
                                providerIdentity?.let { provider ->
                                    onRetryProviderArtistAlbums(provider.providerId, provider.artistId)
                                }
                            },
                            onLoadMoreAlbums = { manual ->
                                providerIdentity?.let { provider ->
                                    onLoadMoreProviderArtistAlbums(
                                        provider.providerId,
                                        provider.artistId,
                                        manual
                                    )
                                }
                            },
                            onBack = onCloseSecondaryPage,
                            pageTransition = pageScope,
                            artistTopBarOcclusionProgress = artistTopBarOcclusionProgress,
                            modifier = Modifier.fillMaxSize()
                        )
                    }

                    is SecondaryDestination.ArtistPlaylists -> {
                        val identity = artistDestination.parentArtist
                        val providerIdentity = identity as? ArtistDestinationIdentity.Provider
                        val artistEntityKey = providerIdentity?.let {
                            ProviderEntityIdentity(it.providerId, it.artistId)
                        }
                        ArtistPlaylistsPage(
                            entryKey = navigationEntryKey,
                            isPageActive = isPageActive,
                            artistCloudColor = checkNotNull(artistHeroStateOwner)
                                .resolvedCloudColor
                                ?: MaterialTheme.colorScheme.primaryContainer,
                            hasLocalContent = identity.hasLocalContent,
                            providerId = providerIdentity?.providerId,
                            providerPlaylistsPage = artistEntityKey?.let {
                                uiState.providerArtistPlaylistPages[it]
                            },
                            onOpenProviderPlaylist = onOpenProviderPlaylist,
                            onRetryPlaylists = {
                                providerIdentity?.let { provider ->
                                    onRetryProviderArtistPlaylists(provider.providerId, provider.artistId)
                                }
                            },
                            onLoadMorePlaylists = { manual ->
                                providerIdentity?.let { provider ->
                                    onLoadMoreProviderArtistPlaylists(
                                        provider.providerId,
                                        provider.artistId,
                                        manual
                                    )
                                }
                            },
                            onBack = onCloseSecondaryPage,
                            pageTransition = pageScope,
                            artistTopBarOcclusionProgress = artistTopBarOcclusionProgress,
                            modifier = Modifier.fillMaxSize()
                        )
                    }

                    else -> return@Box
                }
            }

            SecondaryPage.ListeningRecords -> ListeningRecordsScreen(
                listeningStats = uiState.listeningStats,
                initialTab = listeningRecordInitialTab,
                onBack = onCloseSecondaryPage,
                itemModifier = ::elementModifier,
                modifier = Modifier
                    .fillMaxSize()
            )

        }
    }
}

internal fun dispatchProviderArtistSongClick(
    providerIdentity: ArtistDestinationIdentity.Provider?,
    songs: List<ProviderSong>,
    index: Int,
    onProviderArtistSongClick: (String, String, String, ProviderSong) -> Unit
) {
    val selectedSong = songs.getOrNull(index)
    if (selectedSong != null && providerIdentity != null) {
        onProviderArtistSongClick(
            providerIdentity.providerId,
            providerIdentity.artistId,
            providerIdentity.displayName,
            selectedSong
        )
    }
}
