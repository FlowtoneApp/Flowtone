package ink.tenqui.flowtone.ui.player

import ink.tenqui.flowtone.ui.player.lyrics.FullscreenPlaybackContentMode

internal class MiniPlayerTransitions(
    private val state: MiniPlayerState
) {
    fun enterLyricsMode() {
        if (
            state.fullscreenContentMode != FullscreenContentMode.Playback ||
            !state.isFullscreenPlayer
        ) {
            return
        }
        state.expandedMoreMenu = false
        state.fullscreenPlaybackContentMode = FullscreenPlaybackContentMode.Lyrics
    }

    fun exitLyricsMode() {
        state.fullscreenPlaybackContentMode = FullscreenPlaybackContentMode.Artwork
    }

    fun resetFullscreenPlaybackContentMode() {
        state.fullscreenPlaybackContentMode = FullscreenPlaybackContentMode.Artwork
    }

    fun enterAddToPlaylistMode() {
        state.artistPlaceholderArtists = emptyList()
        state.expandedMoreMenu = false
        state.addToPlaylistEnteredFromLyrics =
            state.fullscreenPlaybackContentMode == FullscreenPlaybackContentMode.Lyrics
        state.fullscreenContentMode = FullscreenContentMode.AddToPlaylist
    }

    fun finishAddToPlaylistProgress(finalValue: Float) {
        if (finalValue == 0f && state.fullscreenContentMode != FullscreenContentMode.AddToPlaylist) {
            state.addToPlaylistEnteredFromLyrics = false
        }
    }

    fun enterSongInfoMode(
        fullscreenContentExitProgress: Float,
        artistPlaceholderProgress: Float
    ) {
        if (
            state.fullscreenContentMode != FullscreenContentMode.Playback ||
            !state.isFullscreenPlayer ||
            fullscreenContentExitProgress > 0.01f ||
            artistPlaceholderProgress > 0.01f
        ) {
            return
        }
        state.artistPlaceholderArtists = emptyList()
        state.expandedMoreMenu = false
        state.songInfoEnteredFromLyrics =
            state.fullscreenPlaybackContentMode == FullscreenPlaybackContentMode.Lyrics
        state.fullscreenContentMode = FullscreenContentMode.SongInfo
    }

    fun finishSongInfoProgress(finalValue: Float) {
        if (finalValue == 0f && state.fullscreenContentMode != FullscreenContentMode.SongInfo) {
            state.songInfoEnteredFromLyrics = false
        }
    }

    fun enterArtistPlaceholderMode(
        candidates: List<PlayerArtistCandidate>,
        fullscreenContentExitProgress: Float,
        artistPlaceholderProgress: Float
    ) {
        if (
            state.fullscreenContentMode != FullscreenContentMode.Playback ||
            !state.isFullscreenPlayer ||
            fullscreenContentExitProgress > 0.01f ||
            artistPlaceholderProgress > 0.01f ||
            candidates.isEmpty()
        ) {
            return
        }

        state.expandedMoreMenu = false
        state.artistPlaceholderArtists = candidates
        state.artistEnteredFromLyrics =
            state.fullscreenPlaybackContentMode == FullscreenPlaybackContentMode.Lyrics
        state.fullscreenContentMode = FullscreenContentMode.ArtistPlaceholder
    }

    fun handleArtistClick(
        candidates: List<PlayerArtistCandidate>,
        artistClickEnabled: Boolean,
        fullscreenContentExitProgress: Float,
        artistPlaceholderProgress: Float
    ): PlayerArtistClickAction {
        val action = resolvePlayerArtistClickAction(
            candidates = candidates,
            artistClickEnabled = artistClickEnabled,
            isFullscreenPlayer = state.isFullscreenPlayer,
            fullscreenContentMode = state.fullscreenContentMode,
            fullscreenContentExitProgress = fullscreenContentExitProgress,
            artistPlaceholderProgress = artistPlaceholderProgress
        )
        when (action) {
            PlayerArtistClickAction.None -> Unit
            is PlayerArtistClickAction.OpenProviderArtistDirectly -> {
                resetFullscreenContentMode()
            }
            is PlayerArtistClickAction.EnterPlaceholder -> {
                enterArtistPlaceholderMode(
                    candidates = action.candidates,
                    fullscreenContentExitProgress = fullscreenContentExitProgress,
                    artistPlaceholderProgress = artistPlaceholderProgress
                )
            }
        }
        return action
    }

    fun openArtistDetailFromPlaceholder(
        candidate: PlayerArtistCandidate,
        artistPlaceholderActive: Boolean
    ): PlayerArtistCandidate? {
        if (!artistPlaceholderActive || candidate.displayName.trim().isBlank()) {
            return null
        }
        resetFullscreenContentMode()
        return candidate
    }

    fun finishArtistPlaceholderProgress(finalValue: Float) {
        if (
            finalValue == 0f &&
            state.fullscreenContentMode != FullscreenContentMode.ArtistPlaceholder
        ) {
            state.artistPlaceholderArtists = emptyList()
            state.artistEnteredFromLyrics = false
        }
    }

    fun exitArtistPlaceholderWithAnimation() {
        state.expandedMoreMenu = false
        if (state.fullscreenContentMode == FullscreenContentMode.ArtistPlaceholder) {
            state.fullscreenContentMode = FullscreenContentMode.Playback
        }
    }

    fun exitFullscreenContentMode() {
        when (state.fullscreenContentMode) {
            FullscreenContentMode.ArtistPlaceholder -> exitArtistPlaceholderWithAnimation()
            FullscreenContentMode.Playback -> {
                state.expandedMoreMenu = false
            }
            else -> {
                state.expandedMoreMenu = false
                state.artistPlaceholderArtists = emptyList()
                state.fullscreenContentMode = FullscreenContentMode.Playback
            }
        }
    }

    fun resetFullscreenContentMode() {
        state.expandedMoreMenu = false
        state.artistPlaceholderArtists = emptyList()
        if (state.fullscreenContentMode != FullscreenContentMode.Playback) {
            state.fullscreenContentMode = FullscreenContentMode.Playback
        }
    }

    fun exitFullscreenContentModeForSongChange(artistPlaceholderProgress: Float) {
        val artistPlaceholderExitInProgress = isArtistPlaceholderExitInProgress(
            fullscreenContentMode = state.fullscreenContentMode,
            artistPlaceholderArtists = state.artistPlaceholderArtists,
            artistPlaceholderProgress = artistPlaceholderProgress
        )
        if (state.fullscreenContentMode == FullscreenContentMode.ArtistPlaceholder) {
            exitArtistPlaceholderWithAnimation()
        } else if (!artistPlaceholderExitInProgress) {
            resetFullscreenContentMode()
        }
    }

    fun exitAddToPlaylistMode() {
        exitFullscreenContentMode()
    }

    fun lockPlayPauseVisual(isPlayingToLock: Boolean) {
        state.lockedIsPlayingDuringScrub = isPlayingToLock
        state.keepPlayPauseVisualLockedAfterSeek = true
        state.playPauseVisualLockToken += 1
    }

    fun preparePlayPrevious() {
        state.collapsedMetadataSwitchDirection = -1
        lockPlayPauseVisual(true)
    }

    fun preparePlayNext() {
        state.collapsedMetadataSwitchDirection = 1
        lockPlayPauseVisual(true)
    }

    fun prepareTogglePlayPause(hasCurrentSong: Boolean): Boolean {
        state.expandedMoreMenu = false
        if (hasCurrentSong) {
            state.isProgressScrubbing = false
            state.keepPlayPauseVisualLockedAfterSeek = false
            return true
        }
        return false
    }

    fun setProgressScrubbing(scrubbing: Boolean) {
        state.isProgressScrubbing = scrubbing
    }

    fun setKeepPlayPauseVisualLockedAfterSeek(locked: Boolean) {
        state.keepPlayPauseVisualLockedAfterSeek = locked
    }

    fun closeExpandedMoreMenu() {
        state.expandedMoreMenu = false
    }

    fun setExpandedMoreMenu(expanded: Boolean) {
        state.expandedMoreMenu = expanded
    }

    fun openQueueSheet() {
        state.queueSheetBackgroundBlurred = true
        state.showQueueSheet = true
    }

    fun startQueueSheetDismiss() {
        state.queueSheetBackgroundBlurred = false
    }

    fun finishQueueSheetDismiss() {
        state.showQueueSheet = false
    }
}
