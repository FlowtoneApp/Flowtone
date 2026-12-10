package ink.tenqui.flowtone.app

import ink.tenqui.flowtone.core.model.LibraryPlaylistCard
import ink.tenqui.flowtone.core.model.PersistentTrack
import ink.tenqui.flowtone.core.model.Song
import ink.tenqui.flowtone.data.online.ProviderSong
import ink.tenqui.flowtone.data.online.ProviderArtist
import ink.tenqui.flowtone.data.online.ProviderAlbum
import ink.tenqui.flowtone.data.online.ProviderLikedSongs
import ink.tenqui.flowtone.data.online.ProviderPlaylistSearchItem
import ink.tenqui.flowtone.data.search.SearchScope
import ink.tenqui.flowtone.playback.PlaybackSource
import ink.tenqui.flowtone.ui.player.QueueDisplayOrder
import ink.tenqui.flowtone.ui.player.coerceFlowCloudSpeed
import ink.tenqui.flowtone.ui.player.lyrics.LyricsBackgroundStyle
import ink.tenqui.flowtone.ui.screens.ListeningRecordTab
import ink.tenqui.flowtone.ui.theme.AppThemeMode
import ink.tenqui.flowtone.data.online.ProviderSearchCategory
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodIdentity
import ink.tenqui.flowtone.data.online.packageformat.ExtensionInstallPreview
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermission

internal data class FlowtoneAppCallbacks(
    val onThemeModeChange: (AppThemeMode) -> Unit,
    val onDisablePausedArtworkTiltChange: (Boolean) -> Unit,
    val onStrictProgressBarChange: (Boolean) -> Unit,
    val onAllowScreenOffOnLyricsPageChange: (Boolean) -> Unit,
    val onHideSecondaryBackButtonChange: (Boolean) -> Unit,
    val onResumePlaybackAfterCallChange: (Boolean) -> Unit,
    val onSkipExpandedMiniPlayerChange: (Boolean) -> Unit,
    val onPreloadSongMetadataCountChange: (Int) -> Unit,
    val onPreloadLyricsCountChange: (Int) -> Unit,
    val onOnlinePlaybackPreloadCountChange: (Int) -> Unit,
    val onOnlinePlaybackPreloadPercentageChange: (Int) -> Unit,
    val onSongRecordThresholdSecondsChange: (Int) -> Unit,
    val onOpenSongRecordThresholdDialog: () -> Unit,
    val onCloseSongRecordThresholdDialog: () -> Unit,
    val onSongRecordThresholdDialogClosed: () -> Unit,
    val onFlowCloudSpeedChange: (Float) -> Unit,
    val onDarkFlowCloudOverlayChange: (Boolean) -> Unit,
    val onLyricsBackgroundStyleChange: (LyricsBackgroundStyle) -> Unit,
    val onOpenFlowCloudSpeedDialog: () -> Unit,
    val onCloseFlowCloudSpeedDialog: () -> Unit,
    val onFlowCloudSpeedDialogClosed: () -> Unit,
    val onPlaybackQueueDisplayOrderChange: (QueueDisplayOrder) -> Unit,
    val settingsBackActionChange: ((() -> Unit)?) -> Unit,
    val onSettingsPathSegmentsChange: (List<String>) -> Unit,
    val openSourceBackActionChange: ((() -> Unit)?) -> Unit,
    val onOpenSourcePathSegmentsChange: (List<String>) -> Unit,
    val onNavigateBack: () -> Unit,
    val onCloseSecondaryPage: () -> Unit,
    val onOpenCredentialSources: () -> Unit,
    val onOpenCredentialPlatformLogin: (String, String) -> Unit,
    val onOpenCredentialLoginExecution: (ExtensionLoginMethodIdentity, String) -> Unit,
    val onFinishCredentialLogin: () -> Unit,
    val onOpenCredentialAccountDetailFromLogin: (String) -> Unit,
    val onOpenExtensionCredentialGrantsFromLogin: (InstalledExtension) -> Unit,
    val onOpenCredentialAccountDetail: (String) -> Unit,
    val onOpenCredentialSourceEdit: (String?) -> Unit,
    val onCreatedCredentialAccount: (String) -> Unit,
    val onOpenExtensionInstall: (ExtensionInstallPreview) -> Unit,
    val onOpenExtensionSettings: (InstalledExtension) -> Unit,
    val onOpenExtensionConfiguration: (InstalledExtension) -> Unit,
    val onOpenExtensionNetworkAccess: (Set<NetworkOriginPermission>) -> Unit,
    val onOpenExtensionCredentialGrants: (InstalledExtension) -> Unit,
    val onOpenExtensionCredentialSourcePicker: (InstalledExtension, String) -> Unit,
    val onCloseExtensionInstall: () -> Unit,
    val onConfirmExtensionInstall: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onOpenAbout: () -> Unit,
    val onOpenLocalLibrary: () -> Unit,
    val onOpenPlaylist: (LibraryPlaylistCard) -> Unit,
    val onOpenAlbum: (Long) -> Unit,
    val onOpenProviderAlbum: (ProviderAlbum) -> Unit,
    val onOpenProviderPlaylist: (ProviderPlaylistSearchItem) -> Unit,
    val onOpenProviderLikedSongs: (ProviderLikedSongs) -> Unit,
    val onOpenArtistSongs: (ArtistDestinationIdentity) -> Unit,
    val onOpenArtistAlbums: (ArtistDestinationIdentity) -> Unit,
    val onOpenArtistPlaylists: (ArtistDestinationIdentity) -> Unit,
    val onRetryProviderAlbumSongs: (String, String) -> Unit,
    val onRetryProviderArtistSongs: (String, String) -> Unit,
    val onRetryProviderArtistAlbums: (String, String) -> Unit,
    val onRetryProviderArtistPlaylists: (String, String) -> Unit,
    val onLoadMoreProviderArtistSongs: (String, String, Boolean) -> Unit,
    val onLoadMoreProviderArtistAlbums: (String, String, Boolean) -> Unit,
    val onLoadMoreProviderArtistPlaylists: (String, String, Boolean) -> Unit,
    val onOpenArtist: (String) -> Unit,
    val onOpenProviderArtist: (ProviderArtist) -> Unit,
    val onOpenListeningRecords: (ListeningRecordTab) -> Unit,
    val onCheckUpdates: () -> Unit,
    val onOpenSource: () -> Unit,
    val onOpenSourceBack: () -> Unit,
    val onRequestPermission: () -> Unit,
    val onSongClick: (Song) -> Unit,
    val onLoadProviderEntityCollections: (String) -> Unit,
    val onLoadProviderUserPlaylists: (String) -> Unit,
    val onLoadProviderLikedSongs: (ProviderLikedSongs) -> Unit,
    val onRefreshProviderLikedSongs: (ProviderLikedSongs) -> Unit,
    val onRefreshLibrary: (String) -> Unit,
    val onOnlineSongClick: (ProviderSong) -> Unit,
    val onProviderSongQueueClick: (List<ProviderSong>, Int, PlaybackSource) -> Unit,
    val onProviderArtistSongClick: (String, String, String, ProviderSong) -> Unit,
    val onDismissExpandedPlayer: () -> Unit,
    val onExpandedChange: (Boolean) -> Unit,
    val onFullscreenChange: (Boolean) -> Unit,
    val onMinimizedChange: (Boolean) -> Unit,
    val onTogglePlayPause: () -> Unit,
    val onPlayPrevious: () -> Unit,
    val onPlayNext: () -> Unit,
    val onSeekTo: (Long) -> Unit,
    val onTogglePlaybackOrderMode: () -> Unit,
    val onPlayQueueSong: (Song) -> Unit,
    val onPlaylistSongClick: (List<Song>, Int, PlaybackSource) -> Unit,
    val onPersistentTrackQueueClick: (List<PersistentTrack>, Int, PlaybackSource) -> Unit,
    val onAddSongsToNext: (List<Song>) -> Boolean,
    val onAddProviderSongsToNext: (List<ProviderSong>, (Boolean) -> Unit) -> Unit,
    val onAppendSongsToQueue: (List<Song>) -> Boolean,
    val onSetSongLiked: (Song, Boolean) -> Unit,
    val onSetSongsLiked: (List<Song>, Boolean) -> Unit,
    val onSetTracksLiked: (List<PersistentTrack>, Boolean) -> Unit,
    val onDeleteSongs: (List<Song>, (Boolean) -> Unit) -> Unit,
    val onToggleSongLiked: (Song) -> Unit,
    val onSetProviderSongLiked: suspend (ProviderSong, Boolean, Long, Long) -> Boolean,
    val onRefreshProviderSongLiked: (ProviderSong) -> Unit,
    val onOpenSearch: () -> Unit,
    val onExitSearch: () -> Unit,
    val onSearchQueryChange: (String) -> Unit,
    val onSearchScopeChange: (SearchScope) -> Unit,
    val onSearchCategoryChange: (ProviderSearchCategory) -> Unit,
    val onLoadMoreSearchResults: () -> Unit,
    val onRetrySearchLoadMore: () -> Unit = onLoadMoreSearchResults,
    val onRefreshSearchSources: () -> Unit,
    val onClearSearch: () -> Unit,
    val onSearchFocusRequestConsumed: () -> Unit,
    val onSearchKeyboardDismissRequestConsumed: () -> Unit,
    val onSearchInputFocusChange: (Boolean) -> Unit,
    val onSearchImeAction: () -> Unit
)

internal fun flowtoneAppCallbacks(
    appState: FlowtoneAppState,
    appPreferences: AppPreferences,
    discardExtensionPreview: (ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageSnapshotHandle) -> Unit,
    onConfirmExtensionInstall: () -> Unit,
    onThemeModeChange: (AppThemeMode) -> Unit,
    onNavigateBack: () -> Unit,
    onOpenArtist: (String) -> Unit,
    onOpenProviderArtist: (ProviderArtist) -> Unit,
    onRequestPermission: () -> Unit,
    onSongClick: (Song) -> Unit,
    onLoadProviderEntityCollections: (String) -> Unit,
    onLoadProviderUserPlaylists: (String) -> Unit,
    onLoadProviderLikedSongs: (ProviderLikedSongs) -> Unit,
    onRefreshProviderLikedSongs: (ProviderLikedSongs) -> Unit,
    onRefreshLibrary: (String) -> Unit,
    onOnlineSongClick: (ProviderSong) -> Unit,
    onProviderSongQueueClick: (List<ProviderSong>, Int, PlaybackSource) -> Unit,
    onProviderArtistSongClick: (String, String, String, ProviderSong) -> Unit,
    onPlaylistSongClick: (List<Song>, Int, PlaybackSource) -> Unit,
    onPersistentTrackQueueClick: (List<PersistentTrack>, Int, PlaybackSource) -> Unit,
    onOpenAlbum: (Long) -> Unit,
    onOpenProviderAlbum: (ProviderAlbum) -> Unit,
    onOpenProviderPlaylist: (ProviderPlaylistSearchItem) -> Unit,
    onOpenProviderLikedSongs: (ProviderLikedSongs) -> Unit,
    onOpenArtistSongs: (ArtistDestinationIdentity) -> Unit,
    onOpenArtistAlbums: (ArtistDestinationIdentity) -> Unit,
    onOpenArtistPlaylists: (ArtistDestinationIdentity) -> Unit,
    onRetryProviderAlbumSongs: (String, String) -> Unit,
    onRetryProviderArtistSongs: (String, String) -> Unit,
    onRetryProviderArtistAlbums: (String, String) -> Unit,
    onRetryProviderArtistPlaylists: (String, String) -> Unit,
    onLoadMoreProviderArtistSongs: (String, String, Boolean) -> Unit = { _, _, _ -> },
    onLoadMoreProviderArtistAlbums: (String, String, Boolean) -> Unit = { _, _, _ -> },
    onLoadMoreProviderArtistPlaylists: (String, String, Boolean) -> Unit = { _, _, _ -> },
    onExitMiniPlayerFullscreen: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onPlayPrevious: () -> Unit,
    onPlayNext: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onTogglePlaybackOrderMode: () -> Unit,
    onPlayQueueSong: (Song) -> Unit,
    onAddSongsToNext: (List<Song>) -> Boolean,
    onAddProviderSongsToNext: (List<ProviderSong>, (Boolean) -> Unit) -> Unit,
    onAppendSongsToQueue: (List<Song>) -> Boolean,
    onSetSongLiked: (Song, Boolean) -> Unit,
    onSetSongsLiked: (List<Song>, Boolean) -> Unit,
    onSetTracksLiked: (List<PersistentTrack>, Boolean) -> Unit,
    onDeleteSongs: (List<Song>, (Boolean) -> Unit) -> Unit,
    onToggleSongLiked: (Song) -> Unit,
    onSetProviderSongLiked: suspend (ProviderSong, Boolean, Long, Long) -> Boolean,
    onRefreshProviderSongLiked: (ProviderSong) -> Unit,
    onOpenSearch: () -> Unit,
    onExitSearch: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSearchScopeChange: (SearchScope) -> Unit,
    onSearchCategoryChange: (ProviderSearchCategory) -> Unit,
    onLoadMoreSearchResults: () -> Unit,
    onRetrySearchLoadMore: () -> Unit = onLoadMoreSearchResults,
    onRefreshSearchSources: () -> Unit,
    onClearSearch: () -> Unit
): FlowtoneAppCallbacks {
    return FlowtoneAppCallbacks(
        onThemeModeChange = onThemeModeChange,
        onDisablePausedArtworkTiltChange = { disable ->
            appState.disablePausedArtworkTilt = disable
            appPreferences.setDisablePausedArtworkTilt(disable)
        },
        onStrictProgressBarChange = { strict ->
            appState.strictProgressBar = strict
            appPreferences.setStrictProgressBar(strict)
        },
        onAllowScreenOffOnLyricsPageChange = { allow ->
            appState.allowScreenOffOnLyricsPage = allow
            appPreferences.setAllowScreenOffOnLyricsPage(allow)
        },
        onHideSecondaryBackButtonChange = { hide ->
            appState.hideSecondaryBackButton = hide
            appPreferences.setHideSecondaryBackButton(hide)
        },
        onResumePlaybackAfterCallChange = { resume ->
            appState.resumePlaybackAfterCall = resume
            appPreferences.setResumePlaybackAfterCall(resume)
        },
        onSkipExpandedMiniPlayerChange = { skip ->
            appState.skipExpandedMiniPlayer = skip
            appPreferences.setSkipExpandedMiniPlayer(skip)
            if (skip && appState.miniPlayerExpanded && !appState.miniPlayerFullscreen) {
                appState.miniPlayerExpanded = false
            }
        },
        onPreloadSongMetadataCountChange = { count ->
            appState.preloadSongMetadataCount = count
            appPreferences.setSongMetadataPreloadCount(count)
        },
        onPreloadLyricsCountChange = { count ->
            appState.preloadLyricsCount = count
            appPreferences.setLyricsPreloadCount(count)
        },
        onOnlinePlaybackPreloadCountChange = { count ->
            appState.onlinePlaybackPreloadCount = count
            appPreferences.setOnlinePlaybackPreloadCount(count)
        },
        onOnlinePlaybackPreloadPercentageChange = { percentage ->
            appState.onlinePlaybackPreloadPercentage = percentage
            appPreferences.setOnlinePlaybackPreloadPercentage(percentage)
        },
        onSongRecordThresholdSecondsChange = { seconds ->
            appState.songRecordThresholdSeconds = seconds
            appPreferences.setSongRecordThresholdSeconds(seconds)
        },
        onOpenSongRecordThresholdDialog = {
            if (appState.songRecordThresholdDialogState == SongRecordThresholdDialogState.Idle) {
                appState.songRecordThresholdDialogState = SongRecordThresholdDialogState.Editing
            }
        },
        onCloseSongRecordThresholdDialog = {
            if (appState.songRecordThresholdDialogState == SongRecordThresholdDialogState.Editing) {
                appState.songRecordThresholdDialogState = SongRecordThresholdDialogState.Closing
            }
        },
        onSongRecordThresholdDialogClosed = {
            if (appState.songRecordThresholdDialogState == SongRecordThresholdDialogState.Closing) {
                appState.songRecordThresholdDialogState = SongRecordThresholdDialogState.Idle
            }
        },
        onFlowCloudSpeedChange = { speed ->
            val safeSpeed = speed.coerceFlowCloudSpeed()
            appState.flowCloudSpeed = safeSpeed
            appPreferences.setFlowCloudSpeed(safeSpeed)
        },
        onDarkFlowCloudOverlayChange = { enabled ->
            appState.darkFlowCloudOverlayEnabled = enabled
            appPreferences.setDarkFlowCloudOverlay(enabled)
        },
        onLyricsBackgroundStyleChange = { style ->
            appState.lyricsBackgroundStyle = style
            appPreferences.setLyricsBackgroundStyle(style)
        },
        onOpenFlowCloudSpeedDialog = {
            if (appState.flowCloudSpeedDialogState == FlowCloudSpeedDialogState.Idle) {
                appState.flowCloudSpeedDialogState = FlowCloudSpeedDialogState.Editing
            }
        },
        onCloseFlowCloudSpeedDialog = {
            if (appState.flowCloudSpeedDialogState == FlowCloudSpeedDialogState.Editing) {
                appState.flowCloudSpeedDialogState = FlowCloudSpeedDialogState.Closing
            }
        },
        onFlowCloudSpeedDialogClosed = {
            if (appState.flowCloudSpeedDialogState == FlowCloudSpeedDialogState.Closing) {
                appState.flowCloudSpeedDialogState = FlowCloudSpeedDialogState.Idle
            }
        },
        onPlaybackQueueDisplayOrderChange = { order ->
            appState.playbackQueueDisplayOrder = order
            appPreferences.setPlaybackQueueDisplayOrder(order)
        },
        settingsBackActionChange = { action ->
            appState.settingsBackAction = action
        },
        onSettingsPathSegmentsChange = { segments ->
            if (appState.secondaryPage == SecondaryPage.Settings) {
                appState.secondaryPathSegments = segments
            }
        },
        openSourceBackActionChange = { action ->
            appState.openSourceBackAction = action
        },
        onOpenSourcePathSegmentsChange = { segments ->
            if (appState.secondaryPage == SecondaryPage.OpenSource) {
                appState.secondaryPathSegments = segments
            }
        },
        onNavigateBack = onNavigateBack,
        onCloseSecondaryPage = { closeFlowtoneSecondaryPage(appState) },
        onOpenCredentialSources = {
            appState.secondaryNavigation = appState.secondaryNavigation.push(
                SecondaryDestination.CredentialSources
            )
        },
        onOpenCredentialPlatformLogin = { realm, platformName ->
            appState.secondaryNavigation = appState.secondaryNavigation.push(
                SecondaryDestination.CredentialPlatformLogin(realm, platformName)
            )
        },
        onOpenCredentialLoginExecution = { methodIdentity, methodTitle ->
            appState.secondaryNavigation = appState.secondaryNavigation.push(
                SecondaryDestination.CredentialLoginExecution(methodIdentity, methodTitle)
            )
        },
        onFinishCredentialLogin = {
            appState.secondaryNavigation = popCompletedCredentialLoginFlow(appState.secondaryNavigation)
        },
        onOpenCredentialAccountDetailFromLogin = { sourceId ->
            appState.secondaryNavigation = popCompletedCredentialLoginFlow(appState.secondaryNavigation)
                .push(SecondaryDestination.CredentialAccountDetail(sourceId))
        },
        onOpenExtensionCredentialGrantsFromLogin = { installed ->
            appState.secondaryNavigation = popCompletedCredentialLoginFlow(appState.secondaryNavigation)
                .push(SecondaryDestination.ExtensionCredentialGrants(installed))
        },
        onOpenCredentialAccountDetail = { sourceId ->
            appState.secondaryNavigation = appState.secondaryNavigation.push(
                SecondaryDestination.CredentialAccountDetail(sourceId)
            )
        },
        onOpenCredentialSourceEdit = { sourceId ->
            appState.secondaryNavigation = appState.secondaryNavigation.push(
                SecondaryDestination.CredentialSourceEdit(sourceId)
            )
        },
        onCreatedCredentialAccount = { sourceId ->
            val popped = if (appState.secondaryNavigation.current is SecondaryDestination.CredentialSourceEdit) {
                appState.secondaryNavigation.pop()
            } else {
                appState.secondaryNavigation
            }
            appState.secondaryNavigation = popped
                .push(SecondaryDestination.CredentialAccountDetail(sourceId))
                .push(SecondaryDestination.CredentialSourceEdit(sourceId))
        },
        onOpenExtensionInstall = { preview ->
            appState.pendingExtensionPreview = preview
            appState.secondaryNavigation = appState.secondaryNavigation.push(
                SecondaryDestination.ExtensionInstall
            )
        },
        onOpenExtensionSettings = { installed ->
            appState.secondaryNavigation = appState.secondaryNavigation.push(
                SecondaryDestination.ExtensionSettings(installed)
            )
        },
        onOpenExtensionConfiguration = { installed ->
            appState.secondaryNavigation = appState.secondaryNavigation.push(
                SecondaryDestination.ExtensionConfiguration(installed)
            )
        },
        onOpenExtensionNetworkAccess = { permissions ->
            appState.secondaryNavigation = appState.secondaryNavigation.push(
                SecondaryDestination.ExtensionNetworkAccess(permissions)
            )
        },
        onOpenExtensionCredentialGrants = { installed ->
            appState.secondaryNavigation = appState.secondaryNavigation.push(
                SecondaryDestination.ExtensionCredentialGrants(installed)
            )
        },
        onOpenExtensionCredentialSourcePicker = { installed, requestId ->
            appState.secondaryNavigation = appState.secondaryNavigation.push(
                SecondaryDestination.ExtensionCredentialSourcePicker(installed, requestId)
            )
        },
        onCloseExtensionInstall = {
            if (!appState.extensionInstallBusy) {
                appState.pendingExtensionPreview?.snapshotHandle?.let { handle ->
                    discardExtensionPreview(handle)
                }
                appState.pendingExtensionPreview = null
                closeFlowtoneSecondaryPage(appState)
            }
        },
        onConfirmExtensionInstall = onConfirmExtensionInstall,
        onOpenSettings = {
            appState.secondaryPathSegments = emptyList()
            appState.secondaryNavigation = appState.secondaryNavigation.replaceWith(
                SecondaryDestination.Standard(SecondaryPage.Settings)
            )
        },
        onOpenAbout = {
            appState.secondaryPathSegments = emptyList()
            appState.secondaryNavigation = appState.secondaryNavigation.replaceWith(
                SecondaryDestination.Standard(SecondaryPage.About)
            )
        },
        onOpenLocalLibrary = {
            appState.secondaryPathSegments = emptyList()
            appState.secondaryNavigation = appState.secondaryNavigation.replaceWith(
                SecondaryDestination.Standard(SecondaryPage.LocalLibrary)
            )
        },
        onOpenPlaylist = { playlist ->
            appState.secondaryNavigation = appState.secondaryNavigation.replaceWith(
                SecondaryDestination.Playlist(playlist.id, playlist.title)
            )
        },
        onOpenAlbum = onOpenAlbum,
        onOpenProviderAlbum = onOpenProviderAlbum,
        onOpenProviderPlaylist = onOpenProviderPlaylist,
        onOpenProviderLikedSongs = onOpenProviderLikedSongs,
        onOpenArtistSongs = onOpenArtistSongs,
        onOpenArtistAlbums = onOpenArtistAlbums,
        onOpenArtistPlaylists = onOpenArtistPlaylists,
        onRetryProviderAlbumSongs = onRetryProviderAlbumSongs,
        onRetryProviderArtistSongs = onRetryProviderArtistSongs,
        onRetryProviderArtistAlbums = onRetryProviderArtistAlbums,
        onRetryProviderArtistPlaylists = onRetryProviderArtistPlaylists,
        onLoadMoreProviderArtistSongs = onLoadMoreProviderArtistSongs,
        onLoadMoreProviderArtistAlbums = onLoadMoreProviderArtistAlbums,
        onLoadMoreProviderArtistPlaylists = onLoadMoreProviderArtistPlaylists,
        onOpenArtist = onOpenArtist,
        onOpenProviderArtist = onOpenProviderArtist,
        onOpenListeningRecords = { initialTab ->
            appState.listeningRecordInitialTab = initialTab
            appState.secondaryPathSegments = emptyList()
            appState.secondaryNavigation = appState.secondaryNavigation.replaceWith(
                SecondaryDestination.Standard(SecondaryPage.ListeningRecords)
            )
        },
        onCheckUpdates = {
            appState.secondaryPathSegments = emptyList()
            appState.secondaryNavigation = appState.secondaryNavigation.push(
                SecondaryDestination.Standard(SecondaryPage.Updates)
            )
        },
        onOpenSource = {
            appState.secondaryPathSegments = emptyList()
            appState.secondaryNavigation = appState.secondaryNavigation.replaceWith(
                SecondaryDestination.Standard(SecondaryPage.OpenSource)
            )
        },
        onOpenSourceBack = {
            appState.secondaryPathSegments = emptyList()
            appState.secondaryNavigation = appState.secondaryNavigation.replaceWith(
                SecondaryDestination.Standard(SecondaryPage.About)
            )
        },
        onRequestPermission = onRequestPermission,
        onSongClick = onSongClick,
        onLoadProviderEntityCollections = onLoadProviderEntityCollections,
        onLoadProviderUserPlaylists = onLoadProviderUserPlaylists,
        onLoadProviderLikedSongs = onLoadProviderLikedSongs,
        onRefreshProviderLikedSongs = onRefreshProviderLikedSongs,
        onRefreshLibrary = onRefreshLibrary,
        onOnlineSongClick = onOnlineSongClick,
        onProviderSongQueueClick = onProviderSongQueueClick,
        onProviderArtistSongClick = onProviderArtistSongClick,
        onDismissExpandedPlayer = {
            if (appState.miniPlayerFullscreen) {
                onExitMiniPlayerFullscreen()
            } else {
                appState.miniPlayerExpanded = false
            }
        },
        onExpandedChange = { expanded ->
            if (expanded && appState.skipExpandedMiniPlayer) {
                appState.miniPlayerExpanded = true
                appState.miniPlayerMinimized = false
                appState.miniPlayerFullscreen = true
            } else if (!expanded && appState.miniPlayerFullscreen) {
                onExitMiniPlayerFullscreen()
            } else {
                if (expanded) {
                    appState.miniPlayerMinimized = false
                }
                appState.miniPlayerExpanded = expanded
            }
        },
        onFullscreenChange = { fullscreen ->
            if (fullscreen) {
                appState.miniPlayerExpanded = true
                appState.miniPlayerMinimized = false
                appState.miniPlayerFullscreen = true
            } else {
                onExitMiniPlayerFullscreen()
            }
        },
        onMinimizedChange = { minimized ->
            if (minimized) {
                appState.miniPlayerFullscreen = false
                appState.miniPlayerExpanded = false
            }
            appState.miniPlayerMinimized = minimized
        },
        onTogglePlayPause = onTogglePlayPause,
        onPlayPrevious = onPlayPrevious,
        onPlayNext = onPlayNext,
        onSeekTo = onSeekTo,
        onTogglePlaybackOrderMode = onTogglePlaybackOrderMode,
        onPlayQueueSong = onPlayQueueSong,
        onPlaylistSongClick = onPlaylistSongClick,
        onPersistentTrackQueueClick = onPersistentTrackQueueClick,
        onAddSongsToNext = onAddSongsToNext,
        onAddProviderSongsToNext = onAddProviderSongsToNext,
        onAppendSongsToQueue = onAppendSongsToQueue,
        onSetSongLiked = onSetSongLiked,
        onSetSongsLiked = onSetSongsLiked,
        onSetTracksLiked = onSetTracksLiked,
        onDeleteSongs = onDeleteSongs,
        onToggleSongLiked = onToggleSongLiked,
        onSetProviderSongLiked = onSetProviderSongLiked,
        onRefreshProviderSongLiked = onRefreshProviderSongLiked,
        onOpenSearch = onOpenSearch,
        onExitSearch = onExitSearch,
        onSearchQueryChange = onSearchQueryChange,
        onSearchScopeChange = onSearchScopeChange,
        onSearchCategoryChange = onSearchCategoryChange,
        onLoadMoreSearchResults = onLoadMoreSearchResults,
        onRetrySearchLoadMore = onRetrySearchLoadMore,
        onRefreshSearchSources = onRefreshSearchSources,
        onClearSearch = onClearSearch,
        onSearchFocusRequestConsumed = {
            appState.searchFocusRequest = 0
        },
        onSearchKeyboardDismissRequestConsumed = {
            appState.searchKeyboardDismissRequest = 0
        },
        onSearchInputFocusChange = { focused ->
            appState.searchInputFocused = focused
        },
        onSearchImeAction = {
            appState.searchInputFocused = false
        }
    )
}

internal fun popCompletedCredentialLoginFlow(
    navigation: SecondaryNavigationState
): SecondaryNavigationState {
    var result = navigation
    if (result.current is SecondaryDestination.CredentialLoginExecution) {
        result = result.pop()
    }
    if (result.current is SecondaryDestination.CredentialPlatformLogin) {
        result = result.pop()
    }
    return result
}
