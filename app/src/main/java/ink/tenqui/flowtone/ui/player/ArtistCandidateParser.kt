package ink.tenqui.flowtone.ui.player

import androidx.compose.runtime.saveable.Saver
import ink.tenqui.flowtone.core.model.PersistentTrack
import ink.tenqui.flowtone.core.model.Song
import ink.tenqui.flowtone.core.model.SourceType
import ink.tenqui.flowtone.data.local.isSelectableLocalArtist
import ink.tenqui.flowtone.data.local.parseLocalArtistCandidates
import ink.tenqui.flowtone.data.online.ProviderArtist
import ink.tenqui.flowtone.data.online.ProviderEntityIdentity
import ink.tenqui.flowtone.playback.PlaybackQueueItem

internal sealed interface PlayerArtistCandidate {
    val displayName: String
    val stableSelectionKey: String

    data class Local(
        val artistName: String
    ) : PlayerArtistCandidate {
        override val displayName: String get() = artistName
        override val stableSelectionKey: String get() = "local:$artistName"
    }

    data class Provider(
        val artist: ProviderArtist
    ) : PlayerArtistCandidate {
        override val displayName: String get() = artist.title
        override val stableSelectionKey: String
            get() = "provider:${artist.identity.providerId}\u0000${artist.identity.remoteId}"
    }
}

internal sealed interface PlayerArtistClickAction {
    data object None : PlayerArtistClickAction
    data class EnterPlaceholder(
        val candidates: List<PlayerArtistCandidate>
    ) : PlayerArtistClickAction
    data class OpenProviderArtistDirectly(
        val artist: ProviderArtist
    ) : PlayerArtistClickAction
}

internal fun parseArtistCandidates(rawArtist: String): List<String> {
    return parseLocalArtistCandidates(rawArtist)
}

internal fun isSelectableArtist(rawArtist: String): Boolean {
    return isSelectableLocalArtist(rawArtist)
}

internal fun resolveCurrentPlaybackQueueItem(
    playbackQueueItems: List<PlaybackQueueItem>,
    currentQueueId: String?,
    currentQueueIndex: Int,
    currentSong: Song?
): PlaybackQueueItem? {
    val queueId = currentQueueId?.takeIf(String::isNotBlank)
    if (queueId != null) {
        return playbackQueueItems.firstOrNull { it.queueId == queueId }
    }
    val song = currentSong ?: return null
    return playbackQueueItems.getOrNull(currentQueueIndex)
        ?.takeIf { it.presentation.id == song.id && it.presentation.uri == song.uri }
        ?: playbackQueueItems.firstOrNull {
            it.presentation.id == song.id && it.presentation.uri == song.uri
        }
}

/**
 * 严格按本地/在线来源隔离解析可跳转艺术家：
 * - 本地歌曲保持原有字符串拆分与本地艺术家跳转语义；
 * - 在线歌曲仅接受具备明确 (providerId, remoteId) 的艺术家身份，缺失时安全降级为空列表，绝不落回本地艺术家或按名称猜测。
 */
internal fun resolvePlayerArtistCandidates(
    currentSong: Song?,
    currentQueueItem: PlaybackQueueItem?,
    currentTrack: PersistentTrack? = null
): List<PlayerArtistCandidate> {
    val isOnline = currentSong?.sourceType == SourceType.Online ||
        currentQueueItem?.isOnline == true ||
        currentTrack is PersistentTrack.Online
    if (!isOnline) {
        val displayArtist = currentSong?.artist?.trim().orEmpty()
        if (!isSelectableArtist(displayArtist)) {
            return emptyList()
        }
        return parseArtistCandidates(displayArtist).map(PlayerArtistCandidate::Local)
    }

    val providerSong = currentQueueItem?.runtimeProviderSong ?: return emptyList()
    val providerId = providerSong.providerId.trim().takeIf(String::isNotEmpty) ?: return emptyList()
    val seenIdentities = LinkedHashSet<ProviderEntityIdentity>()
    val resolved = ArrayList<PlayerArtistCandidate.Provider>(providerSong.artists.size)
    for (artistRef in providerSong.artists) {
        val remoteId = artistRef.remoteId?.trim()?.takeIf(String::isNotEmpty) ?: continue
        val displayName = artistRef.name.trim().takeIf(String::isNotEmpty) ?: continue
        val identity = ProviderEntityIdentity(providerId = providerId, remoteId = remoteId)
        if (!seenIdentities.add(identity)) continue
        resolved += PlayerArtistCandidate.Provider(
            artist = ProviderArtist(
                identity = identity,
                title = displayName
            )
        )
    }
    return resolved
}

internal fun resolvePlayerArtistClickAction(
    candidates: List<PlayerArtistCandidate>,
    artistClickEnabled: Boolean,
    isFullscreenPlayer: Boolean,
    fullscreenContentMode: FullscreenContentMode,
    fullscreenContentExitProgress: Float,
    artistPlaceholderProgress: Float
): PlayerArtistClickAction {
    if (
        !artistClickEnabled ||
        !isFullscreenPlayer ||
        fullscreenContentMode != FullscreenContentMode.Playback ||
        fullscreenContentExitProgress > 0.01f ||
        artistPlaceholderProgress > 0.01f ||
        candidates.isEmpty()
    ) {
        return PlayerArtistClickAction.None
    }
    val singleProvider = candidates.singleOrNull() as? PlayerArtistCandidate.Provider
    if (singleProvider != null) {
        return PlayerArtistClickAction.OpenProviderArtistDirectly(singleProvider.artist)
    }
    return PlayerArtistClickAction.EnterPlaceholder(candidates)
}

internal fun encodeSavedPlayerArtistCandidates(
    candidates: List<PlayerArtistCandidate>
): ArrayList<String> {
    val out = ArrayList<String>(candidates.size)
    for (candidate in candidates) {
        when (candidate) {
            is PlayerArtistCandidate.Local -> {
                val name = candidate.artistName.trim()
                if (name.isNotEmpty()) {
                    out += "local\u0000$name"
                }
            }
            is PlayerArtistCandidate.Provider -> {
                val providerId = candidate.artist.identity.providerId.trim()
                val remoteId = candidate.artist.identity.remoteId.trim()
                val title = candidate.artist.title.trim()
                if (providerId.isNotEmpty() && remoteId.isNotEmpty() && title.isNotEmpty()) {
                    out += "provider\u0000$providerId\u0000$remoteId\u0000$title"
                }
            }
        }
    }
    return out
}

internal fun decodeSavedPlayerArtistCandidates(
    encoded: List<String>
): List<PlayerArtistCandidate> {
    return encoded.mapNotNull { entry ->
        val parts = entry.split('\u0000')
        when (parts.firstOrNull()) {
            "local" -> {
                val name = parts.getOrNull(1)?.trim()?.takeIf(String::isNotEmpty)
                    ?: return@mapNotNull null
                PlayerArtistCandidate.Local(name)
            }
            "provider" -> {
                val providerId = parts.getOrNull(1)?.trim()?.takeIf(String::isNotEmpty)
                    ?: return@mapNotNull null
                val remoteId = parts.getOrNull(2)?.trim()?.takeIf(String::isNotEmpty)
                    ?: return@mapNotNull null
                val title = parts.getOrNull(3)?.trim()?.takeIf(String::isNotEmpty)
                    ?: return@mapNotNull null
                PlayerArtistCandidate.Provider(
                    ProviderArtist(
                        identity = ProviderEntityIdentity(providerId, remoteId),
                        title = title
                    )
                )
            }
            else -> null
        }
    }
}

internal val PlayerArtistCandidateListSaver: Saver<List<PlayerArtistCandidate>, ArrayList<String>> =
    Saver(
        save = { encodeSavedPlayerArtistCandidates(it) },
        restore = ::decodeSavedPlayerArtistCandidates
    )

internal fun localSongsForArtist(
    allSongs: List<Song>,
    artistName: String
): List<Song> {
    val displayArtist = artistName.trim()
    if (displayArtist.isBlank()) {
        return emptyList()
    }

    return allSongs.filter { song ->
        song.sourceType == SourceType.Local &&
            parseArtistCandidates(song.artist).any { candidate ->
                candidate.equals(displayArtist, ignoreCase = true)
            }
    }
}
