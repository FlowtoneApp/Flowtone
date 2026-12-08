package ink.tenqui.flowtone.ui.player

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.imageLoader
import ink.tenqui.flowtone.core.model.LibraryPlaylistCard
import ink.tenqui.flowtone.core.model.PersistentTrack
import ink.tenqui.flowtone.core.model.Song
import ink.tenqui.flowtone.core.model.SourceType
import ink.tenqui.flowtone.core.model.toPersistentTrack
import ink.tenqui.flowtone.data.local.isSongLiked
import ink.tenqui.flowtone.data.online.ExtensionManager
import ink.tenqui.flowtone.data.online.ProviderSongLikedStatus
import ink.tenqui.flowtone.data.online.ProviderSong
import ink.tenqui.flowtone.data.search.SearchProviderOption
import ink.tenqui.flowtone.data.online.capability.AtomicCapabilityId
import ink.tenqui.flowtone.playback.PlaybackSource
import ink.tenqui.flowtone.playback.PlaybackQueueItem
import ink.tenqui.flowtone.ui.components.FlowtoneMotion
import ink.tenqui.flowtone.ui.debug.performanceSample
import ink.tenqui.flowtone.ui.player.lyrics.LyricsBackgroundStyle
import ink.tenqui.flowtone.ui.player.lyrics.FullscreenPlaybackContentMode
import ink.tenqui.flowtone.ui.player.lyrics.isLyricsPlaybackContentActive
import ink.tenqui.flowtone.lyrics.SongLyricsState
import ink.tenqui.flowtone.viewmodel.MusicViewModel

@Composable
fun MiniPlayer(
    playerUiState: PlayerUiState,
    songLyricsState: SongLyricsState = SongLyricsState(),
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    fullscreen: Boolean,
    onFullscreenChange: (Boolean) -> Unit,
    fullscreenHeight: Dp,
    skipExpandedMiniPlayer: Boolean = false,
    allowFullscreenFromExpanded: Boolean = true,
    disablePausedArtworkTilt: Boolean = false,
    strictProgressBar: Boolean = false,
    allowScreenOffOnLyricsPage: Boolean = false,
    flowCloudSpeed: Float = DefaultFlowCloudSpeed,
    lyricsBackgroundStyle: LyricsBackgroundStyle = LyricsBackgroundStyle.BlurredArtwork,
    minimized: Boolean,
    onMinimizedChange: (Boolean) -> Unit,
    onTogglePlayPause: () -> Unit,
    onPlayPrevious: () -> Unit,
    onPlayNext: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onTogglePlaybackOrderMode: () -> Unit,
    libraryPlaylists: List<LibraryPlaylistCard> = emptyList(),
    playlistIdsContainingCurrentSong: Set<String> = emptySet(),
    newlyCreatedPlaylistId: String? = null,
    onNewPlaylistCreateAnimationFinished: (String) -> Unit = {},
    onCreatePlaylistClick: () -> Unit = {},
    onAddSongToPlaylist: (LibraryPlaylistCard, () -> Unit) -> Unit = { _, onAdded ->
        onAdded()
    },
    sourceQueue: List<Song> = emptyList(),
    playbackQueue: List<Song> = emptyList(),
    sourceQueueItems: List<PlaybackQueueItem> = emptyList(),
    playbackQueueItems: List<PlaybackQueueItem> = emptyList(),
    allSongs: List<Song> = emptyList(),
    currentQueueIndex: Int = -1,
    queueDisplayOrder: QueueDisplayOrder = QueueDisplayOrder.PlaybackOrder,
    onQueueDisplayOrderChange: (QueueDisplayOrder) -> Unit = {},
    onPlayQueueSong: (Song) -> Unit = {},
    onPlayArtistSongQueue: (List<Song>, Int, PlaybackSource) -> Unit = { _, _, _ -> },
    likedSongKeys: List<String> = emptyList(),
    providerLikedSongStatus: ProviderSongLikedStatus? = null,
    providerOptions: List<SearchProviderOption> = emptyList(),
    onToggleSongLiked: (Song) -> Unit = {},
    onSetTrackLiked: (PersistentTrack, Boolean) -> Unit = { _, _ -> },
    onSetProviderSongLiked: suspend (ProviderSong, Boolean, Long, Long) -> Boolean = { _, _, _, _ -> false },
    onRefreshProviderSongLiked: (ProviderSong) -> Unit = {},
    onOpenArtist: (String) -> Unit = {},
    onOpenProviderArtist: (ink.tenqui.flowtone.data.online.ProviderArtist) -> Unit = {},
    forceHidden: Boolean = false,
    modifier: Modifier = Modifier
) {
    val currentSong = playerUiState.currentSong
    val hasCurrentSong = playerUiState.hasCurrentSong
    val hasQueueTarget = currentQueueIndex in playbackQueue.indices
    val previousEnabled = hasCurrentSong && hasQueueTarget && currentQueueIndex > 0
    val nextEnabled = hasCurrentSong &&
        hasQueueTarget &&
        currentQueueIndex < playbackQueue.lastIndex
    val miniPlayerVisible = hasCurrentSong && !forceHidden
    val title = currentSong?.title.orEmpty()
    val artist = currentSong?.artist.orEmpty()
    val callbacks = remember(
        onTogglePlayPause,
        onPlayPrevious,
        onPlayNext,
        onSeekTo,
        onTogglePlaybackOrderMode,
        onPlayQueueSong,
        onPlayArtistSongQueue,
        onToggleSongLiked,
        onOpenArtist,
        onOpenProviderArtist
    ) {
        MiniPlayerCallbacks(
            onTogglePlayPause = onTogglePlayPause,
            onPlayPrevious = onPlayPrevious,
            onPlayNext = onPlayNext,
            onSeekTo = onSeekTo,
            onTogglePlaybackOrderMode = onTogglePlaybackOrderMode,
            onPlayQueueSong = onPlayQueueSong,
            onPlayArtistSongQueue = onPlayArtistSongQueue,
            onToggleSongLiked = onToggleSongLiked,
            onOpenArtist = onOpenArtist,
            onOpenProviderArtist = onOpenProviderArtist
        )
    }
    val artworkUri = playerUiState.artworkUri
    val extensionArtwork = playerUiState.extensionArtwork
    val extensionLargeArtwork = playerUiState.extensionLargeArtwork
    val artworkData = extensionArtwork ?: extensionLargeArtwork ?: artworkUri
    val largeArtworkData = extensionLargeArtwork ?: extensionArtwork ?: artworkUri
    val useLocalArtworkLoading = currentSong?.sourceType == SourceType.Local
    val durationMs = playerUiState.durationMs
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val context = LocalContext.current
    val artworkImageLoader = remember(extensionArtwork, extensionLargeArtwork, context) {
        if (extensionArtwork != null || extensionLargeArtwork != null) {
            ExtensionManager.get(context).extensionImageLoader
        } else {
            context.imageLoader
        }
    }
    val lyricsViewModel: MusicViewModel = viewModel()
    val extensionManager = remember(context) { ExtensionManager.get(context) }
    val extensionRuntime by extensionManager.runtimeState.collectAsState()
    val currentQueueItem = remember(
        playbackQueueItems,
        playerUiState.currentQueueId,
        currentQueueIndex,
        currentSong
    ) {
        resolveCurrentPlaybackQueueItem(
            playbackQueueItems = playbackQueueItems,
            currentQueueId = playerUiState.currentQueueId,
            currentQueueIndex = currentQueueIndex,
            currentSong = currentSong
        )
    }
    val currentProviderSong = currentQueueItem?.runtimeProviderSong
    val currentArtistCandidates = remember(
        currentSong,
        currentQueueItem,
        playerUiState.currentTrack
    ) {
        resolvePlayerArtistCandidates(
            currentSong = currentSong,
            currentQueueItem = currentQueueItem,
            currentTrack = playerUiState.currentTrack
        )
    }
    var favoriteDialogVisible by remember(playerUiState.currentQueueId, currentSong, extensionRuntime.generation, extensionRuntime.accountContextGeneration, extensionRuntime.isReloading) { mutableStateOf(false) }
    val openFavoriteDialog = {
        if (providerLikedSongStatus == null || providerLikedSongStatus == ProviderSongLikedStatus.Unknown) {
            currentProviderSong?.let(onRefreshProviderSongLiked)
        }
        favoriteDialogVisible = true
    }
    val lyricsDirectoryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            Log.d("Lyrics", "directory selected=$treeUri")
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }.onFailure { error ->
                Log.d("Lyrics", "directory permission persistence failed=${error::class.simpleName}")
            }
            lyricsViewModel.setLyricsDirectory(treeUri)
        }
    }
    val isDarkTheme = MaterialTheme.colorScheme.background.luminance() <= 0.5f
    val fallbackSeedColor = MaterialTheme.colorScheme.primary.toArgb()
    val state = rememberMiniPlayerState(
        fullscreen = fullscreen,
        expanded = expanded,
        hasCurrentSong = hasCurrentSong,
        initialPlayWhenReady = playerUiState.playWhenReady,
        currentSong = currentSong,
        title = title,
        artist = artist,
        artworkData = artworkData,
        largeArtworkData = largeArtworkData,
        artworkImageLoader = artworkImageLoader,
        fallbackSeedColor = fallbackSeedColor,
        isDarkTheme = isDarkTheme,
        context = context,
        allSongs = allSongs
    )
    var lastLyricInteractionUptimeMs by remember {
        mutableLongStateOf(Long.MIN_VALUE)
    }
    var lyricProgressSeekSequence by remember { mutableLongStateOf(0L) }
    var lyricProgressSeekAnimation by remember {
        mutableStateOf<PlaybackProgressSeekAnimation?>(null)
    }
    var progressTrackingRequestVersion by remember { mutableLongStateOf(0L) }
    val transitions = remember(state) { MiniPlayerTransitions(state) }
    val currentPlayWhenReadyForLyricSeek by rememberUpdatedState(playerUiState.playWhenReady)
    val currentSongIdForLyricSeek by rememberUpdatedState(currentSong?.id)
    val onLyricPressCallback = remember {
        {
            lastLyricInteractionUptimeMs = SystemClock.uptimeMillis()
        }
    }
    val onLyricSeekCallback = remember(callbacks, transitions) {
        { positionMs: Long ->
            lastLyricInteractionUptimeMs = SystemClock.uptimeMillis()
            currentSongIdForLyricSeek?.let { songId ->
                lyricProgressSeekSequence += 1L
                lyricProgressSeekAnimation = PlaybackProgressSeekAnimation(
                    sequence = lyricProgressSeekSequence,
                    songId = songId,
                    targetPositionMs = positionMs
                )
            }
            // seek 引发的短暂 BUFFERING 不应改变由播放意图决定的封面、背景和控件视觉。
            transitions.lockPlayPauseVisual(currentPlayWhenReadyForLyricSeek)
            callbacks.onSeekTo(positionMs)
        }
    }
    val collapsedHeight = MiniPlayerCollapsedHeight
    val minimizedHeight = MiniPlayerMinimizedHeight
    val dragHotZoneHeight = MiniPlayerDragHotZoneHeight
    val swipeThresholdPx = with(density) { 40.dp.toPx() }
    val fullscreenSwipeThresholdPx = with(density) { 72.dp.toPx() }
    val songSwipeThresholdPx = with(density) { 64.dp.toPx() }
    val targetExpandedHeight = configuration.screenHeightDp.dp * 0.618f
    val widthBasedArtworkSize = if (configuration.screenWidthDp.dp * 0.76f < 340.dp) {
        configuration.screenWidthDp.dp * 0.76f
    } else {
        340.dp
    }
    val expandedHeight = if (targetExpandedHeight > collapsedHeight) {
        targetExpandedHeight
    } else {
        collapsedHeight
    }
    val fullscreenTargetHeight = if (fullscreenHeight > expandedHeight) {
        fullscreenHeight
    } else {
        expandedHeight
    }
    val heightLimitedArtworkSize = expandedHeight * 0.52f
    val expandedArtworkSize = if (widthBasedArtworkSize < heightLimitedArtworkSize) {
        widthBasedArtworkSize
    } else {
        heightLimitedArtworkSize
    }
    val expandedArtworkTop = 24.dp
    val expandedMetadataTop = expandedArtworkTop + expandedArtworkSize + 14.dp
    val expandedProgressTop = expandedMetadataTop + 76.dp
    val expandedControlsTop = expandedProgressTop + 58.dp
    val animationProgress by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = tween(
            durationMillis = MINI_PLAYER_ANIMATION_DURATION_MS,
            easing = MiniPlayerEasing
        ),
        label = "MiniPlayerProgress"
    )
    val minimizedProgress by animateFloatAsState(
        targetValue = if (minimized) 0f else 1f,
        animationSpec = tween(
            durationMillis = MINI_PLAYER_MINIMIZE_ANIMATION_DURATION_MS,
            easing = FastOutSlowInEasing
        ),
        label = "MiniPlayerMinimizedProgress"
    )
    val artworkAnimationProgress by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = tween(
            durationMillis = ARTWORK_ANIMATION_DURATION_MS,
            easing = ArtworkEasing
        ),
        label = "MiniPlayerArtworkProgress"
    )
    val artworkScaleProgress by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = tween(
            durationMillis = ARTWORK_ANIMATION_DURATION_MS,
            easing = if (expanded) {
                ArtworkScaleShrinkEasing
            } else {
                ArtworkScaleEasing
            }
        ),
        label = "MiniPlayerArtworkScaleProgress"
    )
    val baseHeight = lerpDp(minimizedHeight, collapsedHeight, minimizedProgress)
    val currentHeight = baseHeight + (expandedHeight - collapsedHeight) * animationProgress
    val fullscreenProgress by animateFloatAsState(
        targetValue = if (fullscreen && expanded && hasCurrentSong) 1f else 0f,
        animationSpec = tween(
            durationMillis = MINI_PLAYER_ANIMATION_DURATION_MS,
            easing = MiniPlayerEasing
        ),
        label = "MiniPlayerFullscreenProgress",
        finishedListener = { finalValue ->
            state.isFullscreenPlayer =
                finalValue == 1f && fullscreen && expanded && hasCurrentSong
        }
    )
    val fullscreenInteractionActive = isFullscreenInteractionActive(
        fullscreen = fullscreen,
        fullscreenProgress = fullscreenProgress
    )
    val fullscreenContentExitProgress by animateFloatAsState(
        targetValue = if (
            shouldShowFullscreenContentExit(
                fullscreenContentMode = state.fullscreenContentMode,
                fullscreen = fullscreen,
                expanded = expanded,
                hasCurrentSong = hasCurrentSong
            )
        ) {
            1f
        } else {
            0f
        },
        animationSpec = tween(
            durationMillis = MINI_PLAYER_ANIMATION_DURATION_MS,
            easing = MiniPlayerEasing
        ),
        label = "FullscreenContentExitProgress"
    )
    val addToPlaylistProgress by animateFloatAsState(
        targetValue = if (
            shouldShowAddToPlaylistContent(
                fullscreenContentMode = state.fullscreenContentMode,
                fullscreen = fullscreen,
                expanded = expanded,
                hasCurrentSong = hasCurrentSong
            )
        ) {
            1f
        } else {
            0f
        },
        animationSpec = tween(
            durationMillis = MINI_PLAYER_ANIMATION_DURATION_MS,
            easing = MiniPlayerEasing
        ),
        label = "AddToPlaylistProgress",
        finishedListener = transitions::finishAddToPlaylistProgress
    )
    val songInfoProgress by animateFloatAsState(
        targetValue = if (
            shouldShowSongInfoContent(
                fullscreenContentMode = state.fullscreenContentMode,
                fullscreen = fullscreen,
                expanded = expanded,
                hasCurrentSong = hasCurrentSong
            )
        ) {
            1f
        } else {
            0f
        },
        animationSpec = tween(
            durationMillis = MINI_PLAYER_ANIMATION_DURATION_MS,
            easing = MiniPlayerEasing
        ),
        label = "FullscreenSongInfoProgress",
        finishedListener = transitions::finishSongInfoProgress
    )
    val artistPlaceholderActive = isArtistPlaceholderActive(
        fullscreenContentMode = state.fullscreenContentMode,
        fullscreen = fullscreen,
        expanded = expanded,
        hasCurrentSong = hasCurrentSong
    )
    val artistPlaceholderProgress by animateFloatAsState(
        targetValue = if (artistPlaceholderActive) 1f else 0f,
        animationSpec = tween(
            durationMillis = FlowtoneMotion.DurationMillis,
            easing = FlowtoneMotion.Easing
        ),
        label = "ArtistPlaceholderProgress",
        finishedListener = transitions::finishArtistPlaceholderProgress
    )
    val lyricsModeActive = isLyricsPlaybackContentActive(
        playbackContentMode = state.fullscreenPlaybackContentMode,
        fullscreenContentMode = state.fullscreenContentMode,
        fullscreen = fullscreen,
        expanded = expanded,
        hasCurrentSong = hasCurrentSong
    )
    MiniPlayerLyricsKeepScreenOnEffect(
        keepScreenOn = shouldKeepScreenOnForLyricsPage(
            lyricsModeActive = lyricsModeActive,
            allowScreenOffOnLyricsPage = allowScreenOffOnLyricsPage
        )
    )
    val artworkVisibilityProgress by animateFloatAsState(
        targetValue = if (lyricsModeActive) 0f else 1f,
        animationSpec = if (lyricsModeActive) {
            tween(durationMillis = 220, easing = FastOutSlowInEasing)
        } else {
            tween(durationMillis = 260, delayMillis = 60, easing = FastOutSlowInEasing)
        },
        label = "FullscreenArtworkVisibilityProgress"
    )
    val lyricsVisibilityProgress by animateFloatAsState(
        targetValue = if (lyricsModeActive) 1f else 0f,
        animationSpec = if (lyricsModeActive) {
            tween(durationMillis = 260, delayMillis = 70, easing = FastOutSlowInEasing)
        } else {
            tween(durationMillis = 180, easing = FastOutSlowInEasing)
        },
        label = "FullscreenLyricsVisibilityProgress"
    )
    // 从歌词页进入二级内容再返回时，直到退出动画结束都沿用歌词页的位移基准，
    // 避免内容退出与歌词恢复两条动画产生相反方向的回弹。
    val keepsLyricsControlsOffsetDuringFullscreenContent =
        state.addToPlaylistEnteredFromLyrics ||
            state.songInfoEnteredFromLyrics ||
            state.artistEnteredFromLyrics
    val lyricsControlsOffsetY = if (keepsLyricsControlsOffsetDuringFullscreenContent) {
        LyricsControlsDownOffset
    } else {
        LyricsControlsDownOffset * (1f - artworkVisibilityProgress)
    }
    val lyricsBlurredArtworkProgress by animateFloatAsState(
        targetValue = if (
            lyricsModeActive && lyricsBackgroundStyle == LyricsBackgroundStyle.BlurredArtwork
        ) {
            1f
        } else {
            0f
        },
        animationSpec = tween(durationMillis = 360, easing = FastOutSlowInEasing),
        label = "LyricsBlurredArtworkBackgroundProgress"
    )
    val hostHeight = lerpDp(
        currentHeight + dragHotZoneHeight,
        fullscreenTargetHeight,
        fullscreenProgress
    )
    val visualPanelHeight = lerpDp(currentHeight, fullscreenTargetHeight, fullscreenProgress)
    val visualPanelTop = hostHeight - visualPanelHeight
    val handleOffsetY = (visualPanelHeight + dragHotZoneHeight) * fullscreenProgress
    val fullscreenCoverCenterY = fullscreenTargetHeight * 0.4f
    val fullscreenStationaryControlsOffsetY =
        (fullscreenTargetHeight - currentHeight) * fullscreenProgress
    val fullscreenControlsLiftY =
        PlayerControlsFullscreenTransitionDistance * fullscreenProgress
    val visibleProgress by animateFloatAsState(
        targetValue = if (miniPlayerVisible) 1f else 0f,
        animationSpec = tween(
            durationMillis = MINI_PLAYER_ANIMATION_DURATION_MS,
            easing = FastOutSlowInEasing
        ),
        label = "MiniPlayerVisibleProgress"
    )
    val hiddenOffsetDp = currentHeight + dragHotZoneHeight + 32.dp

    val miniPlayerSlideOffsetY by animateDpAsState(
        targetValue = if (miniPlayerVisible) 0.dp else hiddenOffsetDp,
        animationSpec = tween(
            durationMillis = MINI_PLAYER_SLIDE_ANIMATION_DURATION_MS,
            easing = if (miniPlayerVisible) {
                MiniPlayerSlideInEasing
            } else {
                FastOutSlowInEasing
            }
        ),
        label = "MiniPlayerSlideOffsetY"
    )
    MiniPlayerBackdropEffects(
        currentSong = currentSong,
        title = title,
        artworkData = artworkData,
        fallbackSeedColor = fallbackSeedColor,
        isDarkTheme = isDarkTheme,
        paletteImageRequest = state.paletteImageRequest,
        backgroundImageRequest = state.backgroundImageRequest,
        coverImageRequest = state.coverImageRequest,
        fallbackSeedColors = state.fallbackSeedColors,
        fallbackCloudColors = state.fallbackCloudColors,
        fallbackBackdrop = state.fallbackBackdrop,
        lastStableBackdrop = state.lastStableBackdrop,
        usingFallbackCloudColors = state.usingFallbackCloudColors,
        context = context,
        artworkImageLoader = state.artworkImageLoader,
        onLastStableBackdropChange = { state.lastStableBackdrop = it },
        onUsingFallbackCloudColorsChange = {
            state.usingFallbackCloudColors = it
        }
    )
    val titleColor = Color.White
    val artistColor = Color.White
    val controlIconColor = Color.White
    val progressTrackColor = Color(0xFF9E9E9E)
    val progressColor = Color.White
    val isCurrentSongLiked = currentSong?.let { song ->
        playerUiState.currentTrack?.identityKey?.let(likedSongKeys::contains)
            ?: isSongLiked(song, likedSongKeys)
    } ?: false
    if (favoriteDialogVisible && currentSong != null) {
        val providerInfo = remember(currentProviderSong, providerOptions) {
            currentProviderSong?.let { song -> providerOptions.firstOrNull { it.extensionId == song.providerId } }
        }
        val canWrite = currentProviderSong?.let { song ->
            AtomicCapabilityId.UserLikedSongsWrite in extensionManager.providerCapabilities(song.providerId)
        } == true
        val persistentTrack = playerUiState.currentTrack ?: currentSong.takeIf { it.sourceType == SourceType.Local }?.toPersistentTrack()
        FavoriteManagementDialog(
            localLiked = isCurrentSongLiked,
            localAvailable = persistentTrack != null,
            providerName = currentProviderSong?.let { providerInfo?.name ?: it.providerId },
            providerColor = providerInfo?.color,
            providerStatus = providerLikedSongStatus,
            providerWritable = canWrite,
            onSetLocal = { liked -> persistentTrack?.let { onSetTrackLiked(it, liked) } },
            onSetProvider = { liked -> currentProviderSong?.let {
                onSetProviderSongLiked(it, liked, extensionRuntime.generation, extensionRuntime.accountContextGeneration)
            } ?: false },
            onDismiss = { favoriteDialogVisible = false }
        )
    }
    BackHandler(
        enabled = state.fullscreenContentMode == FullscreenContentMode.AddToPlaylist &&
            fullscreenInteractionActive
    ) {
        transitions.exitAddToPlaylistMode()
    }
    BackHandler(
        enabled = state.fullscreenContentMode == FullscreenContentMode.SongInfo &&
            fullscreenInteractionActive
    ) {
        transitions.exitFullscreenContentMode()
    }
    BackHandler(
        enabled = state.fullscreenContentMode == FullscreenContentMode.ArtistPlaceholder &&
            fullscreenInteractionActive
    ) {
        transitions.exitFullscreenContentMode()
    }
    BackHandler(
        enabled = shouldReturnFromLyricsToArtwork(
            fullscreenContentMode = state.fullscreenContentMode,
            fullscreenPlaybackContentMode = state.fullscreenPlaybackContentMode,
            fullscreenInteractionActive = fullscreenInteractionActive
        )
    ) {
        transitions.exitLyricsMode()
    }
    MiniPlayerFullscreenContentEffects(
        fullscreen = fullscreen,
        expanded = expanded,
        hasCurrentSong = hasCurrentSong,
        currentSong = currentSong,
        onFullscreenPlayerChange = { state.isFullscreenPlayer = it },
        resetFullscreenContentMode = transitions::resetFullscreenContentMode,
        resetFullscreenPlaybackContentMode =
            transitions::resetFullscreenPlaybackContentMode,
        exitFullscreenContentModeForSongChange = {
            transitions.exitFullscreenContentModeForSongChange(artistPlaceholderProgress)
        }
    )
    val artistClickEnabled = !lyricsModeActive &&
        currentArtistCandidates.isNotEmpty() &&
        isArtistClickEnabled(
            isFullscreenPlayer = state.isFullscreenPlayer,
            fullscreenContentMode = state.fullscreenContentMode,
            fullscreenContentExitProgress = fullscreenContentExitProgress,
            artistPlaceholderProgress = artistPlaceholderProgress
        )
    val fullscreenInteractionHandlers = miniPlayerFullscreenInteractionHandlers(
        currentSong = currentSong,
        artistCandidates = currentArtistCandidates,
        expanded = expanded,
        fullscreen = fullscreen,
        minimized = minimized,
        hasCurrentSong = hasCurrentSong,
        artistClickEnabled = artistClickEnabled,
        artistPlaceholderActive = artistPlaceholderActive,
        fullscreenContentMode = state.fullscreenContentMode,
        fullscreenContentExitProgress = fullscreenContentExitProgress,
        artistPlaceholderProgress = artistPlaceholderProgress,
        transitions = transitions,
        callbacks = callbacks,
        onAddSongToPlaylist = onAddSongToPlaylist,
        onFullscreenChange = onFullscreenChange
    )
    MiniPlayerSongTransitionEffects(
        currentSong = currentSong,
        onProgressScrubbingChange = transitions::setProgressScrubbing
    )
    val visualIsPlaying = if (
        state.isProgressScrubbing ||
        state.keepPlayPauseVisualLockedAfterSeek
    ) {
        state.lockedIsPlayingDuringScrub
    } else {
        // resolve / prepare / BUFFERING 只改变引擎事实；封面的暂停态由用户播放意图决定。
        playerUiState.playWhenReady
    }
    val artworkPlaybackScale by animateFloatAsState(
        targetValue = if (visualIsPlaying || !hasCurrentSong) {
            1f
        } else {
            PAUSED_ARTWORK_SCALE
        },
        animationSpec = tween(
            durationMillis = PAUSE_ARTWORK_SCALE_DURATION_MS,
            easing = FastOutSlowInEasing
        ),
        label = "ArtworkPlaybackScale"
    )
    val artworkPlaybackRotationDegrees by animateFloatAsState(
        targetValue = if (
            visualIsPlaying ||
            !hasCurrentSong ||
            disablePausedArtworkTilt
        ) {
            0f
        } else {
            PAUSED_ARTWORK_ROTATION_DEGREES
        },
        animationSpec = tween(
            durationMillis = PAUSE_ARTWORK_ROTATION_DURATION_MS,
            easing = FastOutSlowInEasing
        ),
        label = "ArtworkPlaybackRotation"
    )
    MiniPlayerPlayPauseVisualLockEffects(
        playPauseVisualLockToken = state.playPauseVisualLockToken,
        keepPlayPauseVisualLockedAfterSeek = state.keepPlayPauseVisualLockedAfterSeek,
        onKeepPlayPauseVisualLockedAfterSeekChange =
            transitions::setKeepPlayPauseVisualLockedAfterSeek
    )
    val playbackGesturesEnabled = isPlaybackGestureContent(state.fullscreenContentMode)
    val fullscreenContentBackGesturesEnabled =
        isFullscreenContentBackGestureContent(state.fullscreenContentMode)
    val playerGesturesEnabled = isPlayerGesturesEnabled(
        playbackGesturesEnabled = playbackGesturesEnabled,
        fullscreenContentBackGesturesEnabled = fullscreenContentBackGesturesEnabled
    )
    val gestureModifier = if (playerGesturesEnabled) {
        Modifier.pointerInput(
            hasCurrentSong,
            expanded,
            fullscreenInteractionActive,
            state.fullscreenContentMode,
            minimized,
            swipeThresholdPx,
            fullscreenSwipeThresholdPx,
            skipExpandedMiniPlayer,
            allowFullscreenFromExpanded
        ) {
            detectVerticalDragGestures(
                onDragStart = {
                    state.accumulatedDragY = 0f
                },
                onVerticalDrag = { _, dragAmount ->
                    if (hasCurrentSong) {
                        state.accumulatedDragY += dragAmount
                    }
                },
                onDragEnd = {
                    handleMiniPlayerVerticalDragEnd(
                        state = state,
                        transitions = transitions,
                        hasCurrentSong = hasCurrentSong,
                        fullscreenContentBackGesturesEnabled =
                            fullscreenContentBackGesturesEnabled,
                        swipeThresholdPx = swipeThresholdPx,
                        fullscreenSwipeThresholdPx = fullscreenSwipeThresholdPx,
                        minimized = minimized,
                        expanded = expanded,
                        fullscreenInteractionActive = fullscreenInteractionActive,
                        skipExpandedMiniPlayer = skipExpandedMiniPlayer,
                        allowFullscreenFromExpanded = allowFullscreenFromExpanded,
                        onMinimizedChange = onMinimizedChange,
                        onFullscreenChange = onFullscreenChange,
                        onExpandedChange = onExpandedChange
                    )
                },
                onDragCancel = {
                    state.accumulatedDragY = 0f
                }
            )
        }
    } else {
        Modifier
    }
    val progressGestureStartY =
        expandedProgressTop +
            fullscreenStationaryControlsOffsetY -
            fullscreenControlsLiftY +
            lyricsControlsOffsetY
    val progressGestureEndY = progressGestureStartY + 64.dp
    val progressGestureIgnoreRangePx = with(density) {
        progressGestureStartY.toPx()..progressGestureEndY.toPx()
    }
    val songSwipeModifier = Modifier.swipeToChangeSong(
        enabled = hasCurrentSong && playbackGesturesEnabled,
        thresholdPx = songSwipeThresholdPx,
        ignoredStartYRangePx = progressGestureIgnoreRangePx,
        onSwipeLeft = {
            handleMiniPlayerPlayNext(
                hasCurrentSong = hasCurrentSong,
                transitions = transitions,
                callbacks = callbacks
            )
        },
        onSwipeRight = {
            handleMiniPlayerPlayPrevious(
                hasCurrentSong = hasCurrentSong,
                transitions = transitions,
                callbacks = callbacks
            )
        }
    )
    val addToPlaylistBackSwipeThresholdPx = with(density) {
        72.dp.toPx()
    }
    val addToPlaylistBackSwipeModifier = Modifier.addToPlaylistBackSwipeGesture(
        enabled = isAddToPlaylistBackGestureEnabled(state.fullscreenContentMode),
        thresholdPx = addToPlaylistBackSwipeThresholdPx,
        onBack = transitions::exitAddToPlaylistMode
    )
    val addToPlaylistPullDownThresholdPx = with(density) {
        64.dp.toPx()
    }
    val addToPlaylistPullDownBackModifier = Modifier.addToPlaylistPullDownBackGesture(
        enabled = isAddToPlaylistBackGestureEnabled(state.fullscreenContentMode),
        listState = state.addToPlaylistListState,
        thresholdPx = addToPlaylistPullDownThresholdPx,
        onBack = transitions::exitAddToPlaylistMode
    )
    MiniPlayerQueueEffects(
        queueSheetBackgroundBlurred = state.queueSheetBackgroundBlurred,
        queueSheetBackgroundBlurProgress = state.queueSheetBackgroundBlurProgress
    )
    val queueSheetBackgroundBlurRadius =
        12.dp * state.queueSheetBackgroundBlurProgress.value
    val miniPlayerScene = miniPlayerScene(
        expanded = expanded,
        fullscreen = fullscreen,
        hasCurrentSong = hasCurrentSong,
        fullscreenContentMode = state.fullscreenContentMode,
        artistPlaceholderActive = artistPlaceholderActive,
        artistPlaceholderProgress = artistPlaceholderProgress,
        showQueueSheet = state.showQueueSheet
    )
    MiniPlayerVisualSurface(
        stableRootHeight = fullscreenTargetHeight,
        hostHeight = hostHeight,
        miniPlayerSlideOffsetY = miniPlayerSlideOffsetY,
        visibleProgress = visibleProgress,
        fullscreenProgress = fullscreenProgress,
        queueSheetBackgroundBlurRadius = queueSheetBackgroundBlurRadius,
        animationProgress = animationProgress,
        visualPanelTop = visualPanelTop,
        visualPanelHeight = visualPanelHeight,
        dragHotZoneHeight = dragHotZoneHeight,
        handleOffsetY = handleOffsetY,
        hasCurrentSong = hasCurrentSong,
        expanded = expanded,
        interactionSource = state.noRippleInteractionSource,
        gestureModifier = gestureModifier,
        onActivate = {
            handleMiniPlayerActivate(
                minimized = minimized,
                onMinimizedChange = onMinimizedChange,
                onExpandedChange = onExpandedChange,
                onFullscreenChange = onFullscreenChange,
                skipExpandedMiniPlayer = skipExpandedMiniPlayer
            )
        },
        modifier = modifier.performanceSample("MiniPlayer") {
            "expanded=$expanded fullscreen=$fullscreen lyrics=$lyricsModeActive " +
                "queue=${state.showQueueSheet} playing=$visualIsPlaying"
        },
        panelContent = { playerShape ->
                BoxWithConstraints(
                    modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(visualPanelHeight)
                    .graphicsLayer {
                        shape = playerShape
                        clip = true
                    }
                    .then(addToPlaylistBackSwipeModifier)
                    .then(addToPlaylistPullDownBackModifier)
                ) {
                    val playerWidth = maxWidth
                    val addToPlaylistStatusBarsTop = with(density) {
                        WindowInsets.statusBars.getTop(this).toDp()
                    }
                    val fullscreenLayoutMetrics = miniPlayerFullscreenLayoutMetrics(
                        playerWidth = playerWidth,
                        visualPanelHeight = visualPanelHeight,
                        fullscreenCoverCenterY = fullscreenCoverCenterY,
                        addToPlaylistStatusBarsTop = addToPlaylistStatusBarsTop,
                        fullscreenContentExitProgress = fullscreenContentExitProgress,
                        artistPlaceholderProgress = artistPlaceholderProgress,
                        addToPlaylistProgress = addToPlaylistProgress
                    )
                    val fullscreenContentTapEnabled = fullscreen &&
                        expanded &&
                        hasCurrentSong &&
                        state.fullscreenContentMode == FullscreenContentMode.Playback &&
                        !state.expandedMoreMenu
                    val lyricsTapTop = with(density) {
                        WindowInsets.statusBars.getTop(this).toDp()
                    } + 56.dp + 60.dp + 12.dp
                    val lyricsTapBottom = (
                        expandedProgressTop +
                            fullscreenStationaryControlsOffsetY -
                            fullscreenControlsLiftY -
                            56.dp +
                            lyricsControlsOffsetY
                        ).coerceAtLeast(lyricsTapTop)
                    // The mode switch band starts below the collapse arrow and ends above
                    // the side action row. It is intentionally wider than the lyric list.
                    val fullscreenContentTapTop = with(density) {
                        WindowInsets.statusBars.getTop(this).toDp()
                    } + 48.dp
                    val fullscreenContentTapBottom = lyricsTapBottom
                    val fullscreenContentTapHeight =
                        (fullscreenContentTapBottom - fullscreenContentTapTop).coerceAtLeast(0.dp)
                    val showingLyrics = state.fullscreenPlaybackContentMode ==
                        FullscreenPlaybackContentMode.Lyrics
                    val lyricsMetadataTapRangePx = if (showingLyrics) {
                        with(density) {
                            val top = WindowInsets.statusBars.getTop(this).toDp() + 56.dp
                            top.toPx()..(top + 56.dp).toPx()
                        }
                    } else {
                        null
                    }
                    val lyricsMetadataProgress = 1f - artworkVisibilityProgress

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(songSwipeModifier)
                            .fullscreenContentTapGesture(
                                enabled = fullscreenContentTapEnabled,
                                contentTop = fullscreenContentTapTop,
                                contentHeight = fullscreenContentTapHeight,
                                ignoredStartYRangePx = lyricsMetadataTapRangePx,
                                onTap = {
                                    val now = SystemClock.uptimeMillis()
                                    val lyricTapWasHandled =
                                        lastLyricInteractionUptimeMs != Long.MIN_VALUE &&
                                            now - lastLyricInteractionUptimeMs <=
                                            LyricsTapSuppressionWindowMs
                                    if (!lyricTapWasHandled) {
                                        if (
                                            state.fullscreenPlaybackContentMode ==
                                                FullscreenPlaybackContentMode.Artwork
                                        ) {
                                            transitions.enterLyricsMode()
                                        } else {
                                            transitions.exitLyricsMode()
                                        }
                                    }
                                }
                            )
                    ) {
                    MiniPlayerBackgroundLayers(
                        gestureModifier = gestureModifier,
                        songSwipeModifier = Modifier,
                        backgroundColor = coverTintDialogBackgroundColor(
                            state.lastStableBackdrop.colors
                        ),
                        backgroundImageRequest =
                            state.lastStableBackdrop.backgroundImageRequest,
                        cloudColors = state.lastStableBackdrop.colors,
                        animationProgress = animationProgress,
                        isPlaying = visualIsPlaying,
                        flowCloudSpeed = flowCloudSpeed,
                        waitForArtworkLoad = useLocalArtworkLoading,
                        lyricsBlurredArtworkProgress = lyricsBlurredArtworkProgress
                    )
                    MiniPlayerFullscreenLayout(
                        imageRequest = state.coverImageRequest,
                        largeArtworkRequest = state.largeCoverImageRequest,
                        artworkImageLoader = state.artworkImageLoader,
                        playerUiState = playerUiState,
                        songLyricsState = songLyricsState,
                        confirmedPlaybackPosition =
                            lyricsViewModel.confirmedPlaybackPosition,
                        title = title,
                        artist = artist,
                        hasCurrentSong = hasCurrentSong,
                        previousEnabled = previousEnabled,
                        nextEnabled = nextEnabled,
                        visualIsPlaying = visualIsPlaying,
                        playWhenReady = playerUiState.playWhenReady,
                        strictProgressBar = strictProgressBar,
                        lyricProgressSeekAnimation = lyricProgressSeekAnimation,
                        progressTrackingRequestVersion = progressTrackingRequestVersion,
                        currentHeight = currentHeight,
                        visualPanelHeight = visualPanelHeight,
                        collapsedHeight = collapsedHeight,
                        minimizedHeight = minimizedHeight,
                        expandedHeight = expandedHeight,
                        expandedArtworkSize = expandedArtworkSize,
                        expandedArtworkTop = expandedArtworkTop,
                        expandedMetadataTop = expandedMetadataTop,
                        expandedProgressTop = expandedProgressTop,
                        expandedControlsTop = expandedControlsTop,
                        playerWidth = playerWidth,
                        fullscreenProgress = fullscreenProgress,
                        animationProgress = animationProgress,
                        artworkAnimationProgress = artworkAnimationProgress,
                        artworkScaleProgress = artworkScaleProgress,
                        minimizedProgress = minimizedProgress,
                        fullscreenCoverCenterY = fullscreenCoverCenterY,
                        fullscreenStationaryControlsOffsetY = fullscreenStationaryControlsOffsetY,
                        fullscreenControlsLiftY = fullscreenControlsLiftY,
                        layoutMetrics = fullscreenLayoutMetrics,
                        artworkPlaybackScale = artworkPlaybackScale,
                        artworkPlaybackRotationDegrees = artworkPlaybackRotationDegrees,
                        artworkVisibilityProgress = artworkVisibilityProgress,
                        lyricsVisibilityProgress = lyricsVisibilityProgress,
                        lyricsControlsOffsetY = lyricsControlsOffsetY,
                        lyricsMetadataProgress = lyricsMetadataProgress,
                        titleColor = titleColor,
                        artistColor = artistColor,
                        controlIconColor = controlIconColor,
                        progressTrackColor = progressTrackColor,
                        progressColor = progressColor,
                        collapsedMetadataSwitchDirection =
                            state.collapsedMetadataSwitchDirection,
                        artistClickEnabled = artistClickEnabled,
                        fullscreenContentMode = state.fullscreenContentMode,
                        addToPlaylistEnteredFromLyrics =
                            state.addToPlaylistEnteredFromLyrics,
                        songInfoEnteredFromLyrics = state.songInfoEnteredFromLyrics,
                        artistEnteredFromLyrics = state.artistEnteredFromLyrics,
                        libraryPlaylists = libraryPlaylists,
                        playlistIdsContainingCurrentSong = playlistIdsContainingCurrentSong,
                        newlyCreatedPlaylistId = newlyCreatedPlaylistId,
                        addToPlaylistListState = state.addToPlaylistListState,
                        isCurrentSongLiked = isCurrentSongLiked,
                        providerLikedSongStatus = providerLikedSongStatus,
                        expandedMoreMenu = state.expandedMoreMenu,
                        fullscreen = fullscreen,
                        expanded = expanded,
                        artistPlaceholderArtists = state.artistPlaceholderArtists,
                        artistPlaceholderLocalSongs =
                            state.artistPlaceholderLocalSongs,
                        artistPlaceholderActive = artistPlaceholderActive,
                        artistPlaceholderProgress = artistPlaceholderProgress,
                        fullscreenSwipeThresholdPx = fullscreenSwipeThresholdPx,
                        songInfoProgress = songInfoProgress,
                        callbacks = callbacks,
                        onLyricPress = onLyricPressCallback,
                        onLyricSeek = onLyricSeekCallback,
                        onPlayerProgressChanged = {
                            progressTrackingRequestVersion += 1L
                        },
                        collapseInteractionSource = state.noRippleInteractionSource,
                        onArtistClick = fullscreenInteractionHandlers.onArtistClick,
                        onNewPlaylistCreateAnimationFinished =
                            onNewPlaylistCreateAnimationFinished,
                        onDismissAddToPlaylistAtTop =
                            fullscreenInteractionHandlers.onDismissAddToPlaylistAtTop,
                        onCreatePlaylistClick = onCreatePlaylistClick,
                        onPlaylistClick = fullscreenInteractionHandlers.onPlaylistClick,
                        onLockPlayPauseVisual =
                            fullscreenInteractionHandlers.onLockPlayPauseVisual,
                        onScrubbingChange = fullscreenInteractionHandlers.onScrubbingChange,
                        onPlayPrevious = fullscreenInteractionHandlers.onPlayPrevious,
                        onTogglePlayPause = fullscreenInteractionHandlers.onTogglePlayPause,
                        onPlayNext = fullscreenInteractionHandlers.onPlayNext,
                        onMoreMenuExpandedChange =
                            fullscreenInteractionHandlers.onMoreMenuExpandedChange,
                        onToggleLiked = fullscreenInteractionHandlers.onToggleLiked,
                        onManageLiked = openFavoriteDialog,
                        onOpenQueue = fullscreenInteractionHandlers.onOpenQueue,
                        onArtistHostBack = fullscreenInteractionHandlers.onArtistHostBack,
                        onArtistHostArtistClick =
                            fullscreenInteractionHandlers.onArtistHostArtistClick,
                        onCollapseClick = fullscreenInteractionHandlers.onCollapseClick,
                        onChooseLyricsDirectory = { lyricsDirectoryLauncher.launch(null) }
                    )
                    FullscreenContentTapAreaSemantics(
                        enabled = fullscreenContentTapEnabled,
                        contentTop = fullscreenContentTapTop,
                        contentHeight = fullscreenContentTapHeight,
                        showingLyrics = showingLyrics,
                        onClick = {
                            if (
                                state.fullscreenPlaybackContentMode ==
                                    FullscreenPlaybackContentMode.Artwork
                            ) {
                                transitions.enterLyricsMode()
                            } else {
                                transitions.exitLyricsMode()
                            }
                        }
                    )
                    }
            }
        },
        overlayContent = {
            BoxWithConstraints(modifier = Modifier.matchParentSize()) {
                val stablePlayerWidth = maxWidth
                val stableFullscreenLayoutScale =
                    fullscreenPlayerLayoutScale(stablePlayerWidth)
                val stableAddToPlaylistStatusBarsTop = with(LocalDensity.current) {
                    WindowInsets.statusBars.getTop(this).toDp()
                }
                val stableFullscreenLayoutMetrics = miniPlayerFullscreenLayoutMetrics(
                    playerWidth = stablePlayerWidth,
                    visualPanelHeight = visualPanelHeight,
                    fullscreenCoverCenterY = fullscreenCoverCenterY,
                    addToPlaylistStatusBarsTop = stableAddToPlaylistStatusBarsTop,
                    fullscreenContentExitProgress = fullscreenContentExitProgress,
                    artistPlaceholderProgress = artistPlaceholderProgress,
                    addToPlaylistProgress = addToPlaylistProgress
                )
                // 这是 fullscreen=1 时旧布局的最终屏幕 Y：固定在稳定根坐标系中，
                // 不再继承 playback-content Box 的逐帧 translationY。
                val stableFullscreenActionsBaseY =
                    fullscreenTargetHeight - expandedHeight + expandedArtworkSize +
                        (expandedArtworkTop - 16.dp) * stableFullscreenLayoutScale
                FullscreenSideActionsOverlay(
                    playerWidth = stablePlayerWidth,
                    stableRootHeight = fullscreenTargetHeight,
                    baseY = stableFullscreenActionsBaseY,
                    fullscreenLayoutScale = stableFullscreenLayoutScale,
                    fullscreenProgress = fullscreenProgress,
                    lyricsControlsOffsetY = lyricsControlsOffsetY,
                    layoutMetrics = stableFullscreenLayoutMetrics,
                    liked = isCurrentSongLiked,
                    providerLikedSongStatus = providerLikedSongStatus,
                    hasCurrentSong = hasCurrentSong,
                    iconColor = controlIconColor,
                    moreMenuExpanded = state.expandedMoreMenu,
                    onMoreMenuExpandedChange =
                        fullscreenInteractionHandlers.onMoreMenuExpandedChange,
                    onToggleLiked = fullscreenInteractionHandlers.onToggleLiked,
                    onManageLiked = openFavoriteDialog,
                    onAddToPlaylist = fullscreenInteractionHandlers.onAddToPlaylist,
                    onOpenSongInfo = fullscreenInteractionHandlers.onOpenSongInfo,
                    modifier = Modifier.matchParentSize()
                )
            }
            MiniPlayerQueueSheetHost(
            showQueueSheet = state.showQueueSheet,
            playbackQueue = playbackQueueItems,
            sourceQueue = sourceQueueItems,
            currentQueueIndex = currentQueueIndex,
            currentSong = currentSong,
            playbackOrderMode = playerUiState.playbackOrderMode,
            displayOrder = queueDisplayOrder,
            onDisplayOrderChange = onQueueDisplayOrderChange,
            backgroundImageRequest = state.lastStableBackdrop.backgroundImageRequest,
            cloudColors = state.lastStableBackdrop.colors,
            backgroundProgress = animationProgress,
            isPlaying = playerUiState.isPlaying,
            flowCloudSpeed = flowCloudSpeed,
            waitForArtworkLoad = useLocalArtworkLoading,
            onSongClick = callbacks.onPlayQueueSong,
            onDismissStart = transitions::startQueueSheetDismiss,
            onDismiss = transitions::finishQueueSheetDismiss
            )
        }
    )
}

private val LyricsControlsDownOffset = 48.dp
private const val LyricsTapSuppressionWindowMs = 750L
