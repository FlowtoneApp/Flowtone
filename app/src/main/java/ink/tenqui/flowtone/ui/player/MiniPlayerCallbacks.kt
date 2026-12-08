package ink.tenqui.flowtone.ui.player

import ink.tenqui.flowtone.core.model.Song
import ink.tenqui.flowtone.data.online.ProviderArtist
import ink.tenqui.flowtone.playback.PlaybackSource

internal data class MiniPlayerCallbacks(
    val onTogglePlayPause: () -> Unit,
    val onPlayPrevious: () -> Unit,
    val onPlayNext: () -> Unit,
    val onSeekTo: (Long) -> Unit,
    val onTogglePlaybackOrderMode: () -> Unit,
    val onPlayQueueSong: (Song) -> Unit,
    val onPlayArtistSongQueue: (List<Song>, Int, PlaybackSource) -> Unit,
    val onToggleSongLiked: (Song) -> Unit,
    val onOpenArtist: (String) -> Unit,
    val onOpenProviderArtist: (ProviderArtist) -> Unit = {}
)
