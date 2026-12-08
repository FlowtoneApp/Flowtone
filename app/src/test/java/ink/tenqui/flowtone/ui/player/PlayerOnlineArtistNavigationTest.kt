package ink.tenqui.flowtone.ui.player

import android.net.testUri
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateOf
import coil3.ImageLoader
import ink.tenqui.flowtone.app.ArtistDestinationIdentity
import ink.tenqui.flowtone.app.SecondaryDestination
import ink.tenqui.flowtone.app.SecondaryNavigationState
import ink.tenqui.flowtone.app.activeProviderArtistDemand
import ink.tenqui.flowtone.app.dispatchProviderArtistSongClick
import ink.tenqui.flowtone.app.enrichProviderArtistByIdentity
import ink.tenqui.flowtone.app.providerArtistDestination
import ink.tenqui.flowtone.core.model.PersistentTrack
import ink.tenqui.flowtone.core.model.Song
import ink.tenqui.flowtone.core.model.SourceType
import ink.tenqui.flowtone.core.online.ArtistMetadata
import ink.tenqui.flowtone.core.online.ExtensionImage
import ink.tenqui.flowtone.core.online.ExtensionTrackRef
import ink.tenqui.flowtone.data.listening.ListeningStatsSnapshot
import ink.tenqui.flowtone.data.online.ArtistSongOrderInfo
import ink.tenqui.flowtone.data.online.ExtensionRuntimeState
import ink.tenqui.flowtone.data.online.ProviderAlbum
import ink.tenqui.flowtone.data.online.ProviderAlbumRef
import ink.tenqui.flowtone.data.online.ProviderArtist
import ink.tenqui.flowtone.data.online.ProviderArtistRef
import ink.tenqui.flowtone.data.online.ProviderCollectionPage
import ink.tenqui.flowtone.data.online.ProviderCollectionPageRequest
import ink.tenqui.flowtone.data.online.ProviderEntityIdentity
import ink.tenqui.flowtone.data.online.ProviderLikedSongs
import ink.tenqui.flowtone.data.online.ProviderPlaylist
import ink.tenqui.flowtone.data.online.ProviderSearchCategory
import ink.tenqui.flowtone.data.online.ProviderSong
import ink.tenqui.flowtone.data.online.capability.AtomicCapabilityId
import ink.tenqui.flowtone.data.online.capability.CanonicalAtomicCapabilitySet
import ink.tenqui.flowtone.data.search.GlobalSearchUiState
import ink.tenqui.flowtone.data.search.ProviderSearchCategoryState
import ink.tenqui.flowtone.playback.LogicalQueueExtras
import ink.tenqui.flowtone.playback.PlaybackOrderMode
import ink.tenqui.flowtone.playback.PlaybackQueueItem
import ink.tenqui.flowtone.playback.PlaybackQueueMediaItemCodec
import ink.tenqui.flowtone.playback.PlaybackSessionController
import ink.tenqui.flowtone.playback.PlaybackSnapshot
import ink.tenqui.flowtone.playback.PlaybackSource
import ink.tenqui.flowtone.playback.PlaybackState
import ink.tenqui.flowtone.playback.SessionPlaybackQueue
import ink.tenqui.flowtone.viewmodel.ArtistPlaybackQueueCompleter
import ink.tenqui.flowtone.viewmodel.LocalLibraryState
import ink.tenqui.flowtone.viewmodel.MusicFeedbackState
import ink.tenqui.flowtone.viewmodel.MusicPlaybackSession
import ink.tenqui.flowtone.viewmodel.MusicUiState
import ink.tenqui.flowtone.viewmodel.ProviderLibraryCatalogCoordinator
import ink.tenqui.flowtone.viewmodel.ProviderLibraryCatalogGateway
import ink.tenqui.flowtone.viewmodel.assembleMusicUiState
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerOnlineArtistNavigationTest {

    // Scenario 1: 在线艺术家主页播放的歌曲可跳转至原艺术家
    @Test
    fun scenario01_songPlayedFromOnlineArtistHomeJumpsToOriginalArtistAndPreservesBackstackMetadata() =
        runNavigationHarnessTest { harness ->
            val avatar = ExtensionImage("soundcloud.music", "https://i1.sndcdn.com/avatars-001.jpg")
            val banner = ExtensionImage("soundcloud.music", "https://i1.sndcdn.com/visuals-001.jpg")
            val metadata = ArtistMetadata(
                biography = "Electronic producer",
                songCount = 128,
                albumCount = 4,
                banner = banner
            )
            val originalArtistIdentity = ArtistDestinationIdentity.Provider(
                providerId = "soundcloud.music",
                artistId = "soundcloud:users:9001",
                displayName = "Tycho",
                avatar = avatar,
                profileMetadata = metadata,
                songOrder = ArtistSongOrderInfo(title = "最新上传")
            )
            harness.navigation = harness.navigation
                .push(SecondaryDestination.Artist(originalArtistIdentity))
                .push(SecondaryDestination.ArtistSongs(originalArtistIdentity))
            harness.syncActiveArtistDemand()
            harness.settle()

            val page1Songs = (1..3).map { index ->
                providerSong(
                    providerId = "soundcloud.music",
                    songId = "soundcloud:tracks:$index",
                    title = "Awake $index",
                    artistDisplay = "Tycho",
                    artists = listOf(
                        ProviderArtistRef(remoteId = "soundcloud:users:9001", name = "Tycho")
                    )
                )
            }
            harness.gateway.artistSongCalls.single().result.complete(
                ProviderCollectionPage(items = page1Songs, nextCursor = null)
            )
            harness.settle()

            dispatchProviderArtistSongClick(
                providerIdentity = originalArtistIdentity,
                songs = page1Songs,
                index = 1,
                onProviderArtistSongClick = harness.completer::playArtistSong
            )
            harness.settle()

            harness.openFullscreenPlayer()
            harness.clickPlayerArtistText()

            assertFalse(harness.playerFullscreen)
            assertFalse(harness.playerExpanded)
            assertEquals(1, harness.openedProviderArtists.size)
            assertEquals(0, harness.openedLocalArtists.size)

            val currentDestination = harness.navigation.current as SecondaryDestination.Artist
            val destinationIdentity = currentDestination.identity as ArtistDestinationIdentity.Provider
            assertEquals("soundcloud.music", destinationIdentity.providerId)
            assertEquals("soundcloud:users:9001", destinationIdentity.artistId)
            assertEquals("Tycho", destinationIdentity.displayName)
            assertEquals(avatar, destinationIdentity.avatar)
            assertEquals(banner, destinationIdentity.profileMetadata?.banner)
            assertEquals("最新上传", destinationIdentity.songOrder?.title)
        }

    // Scenario 2: 在线搜索播放的歌曲可跳转至关联艺术家（并触发艺术家集合分页加载）
    @Test
    fun scenario02_songPlayedFromOnlineSearchJumpsToAssociatedArtistAndTriggersArtistPaginationDemand() =
        runNavigationHarnessTest { harness ->
            val searchedAvatar = ExtensionImage("soundcloud.music", "https://i1.sndcdn.com/avatars-202.jpg")
            val searchedArtist = ProviderArtist(
                identity = ProviderEntityIdentity("soundcloud.music", "soundcloud:users:2020"),
                title = "Nujabes",
                artwork = searchedAvatar,
                profileMetadata = ArtistMetadata(biography = "Hydeout Productions", songCount = 64)
            )
            harness.searchUiState = GlobalSearchUiState(
                queryText = "Feather",
                providerCategoryStates = mapOf(
                    ProviderSearchCategory.User to ProviderSearchCategoryState(
                        items = listOf(searchedArtist),
                        hasLoaded = true
                    )
                )
            )

            val searchSong = providerSong(
                providerId = "soundcloud.music",
                songId = "soundcloud:tracks:8801",
                title = "Feather",
                artistDisplay = "Nujabes",
                artists = listOf(
                    ProviderArtistRef(remoteId = "soundcloud:users:2020", name = "Nujabes")
                )
            )
            harness.playbackSession.playProviderSongQueue(
                queue = listOf(searchSong),
                startIndex = 0,
                source = PlaybackSource.Search
            )
            harness.settle()

            harness.openFullscreenPlayer()
            harness.clickPlayerArtistText()
            harness.settle()

            assertFalse(harness.playerFullscreen)
            assertFalse(harness.playerExpanded)
            val destination = harness.navigation.current as SecondaryDestination.Artist
            val identity = destination.identity as ArtistDestinationIdentity.Provider
            assertEquals("soundcloud.music", identity.providerId)
            assertEquals("soundcloud:users:2020", identity.artistId)
            assertEquals(searchedAvatar, identity.avatar)
            assertEquals("Hydeout Productions", identity.profileMetadata?.biography)

            // 验证现有艺术家歌曲、专辑、歌单分页需求已被激活
            assertEquals(1, harness.gateway.artistSongCalls.size)
            assertEquals("soundcloud:users:2020", harness.gateway.artistSongCalls.single().request.id)
            assertEquals(1, harness.gateway.artistAlbumCalls.size)
            assertEquals("soundcloud:users:2020", harness.gateway.artistAlbumCalls.single().request.id)
            assertEquals(1, harness.gateway.artistPlaylistCalls.size)
            assertEquals("soundcloud:users:2020", harness.gateway.artistPlaylistCalls.single().request.id)
        }

    // Scenario 3: 在线歌单中的歌曲可跳转至歌曲自身的关联艺术家（不错误指向歌单创建者）
    @Test
    fun scenario03_songPlayedFromOnlinePlaylistJumpsToTrackArtistNotPlaylistCurator() =
        runNavigationHarnessTest { harness ->
            val playlistTrack = providerSong(
                providerId = "soundcloud.music",
                songId = "soundcloud:tracks:3301",
                title = "Midnight City",
                artistDisplay = "M83",
                artists = listOf(
                    ProviderArtistRef(remoteId = "soundcloud:users:7788", name = "M83")
                )
            )
            harness.playbackSession.playProviderSongQueue(
                queue = listOf(playlistTrack),
                startIndex = 0,
                source = PlaybackSource.providerPlaylist(
                    providerId = "soundcloud.music",
                    playlistId = "soundcloud:playlists:500",
                    displayName = "Curated Chill by Another User"
                )
            )
            harness.settle()

            harness.openFullscreenPlayer()
            harness.clickPlayerArtistText()

            assertFalse(harness.playerFullscreen)
            assertFalse(harness.playerExpanded)
            val destination = harness.navigation.current as SecondaryDestination.Artist
            val identity = destination.identity as ArtistDestinationIdentity.Provider
            assertEquals("soundcloud.music", identity.providerId)
            assertEquals("soundcloud:users:7788", identity.artistId)
            assertEquals("M83", identity.displayName)
        }

    // Scenario 4: 在线专辑中的歌曲可跳转至关联艺术家
    @Test
    fun scenario04_songPlayedFromOnlineAlbumJumpsToAssociatedArtist() =
        runNavigationHarnessTest { harness ->
            val albumTrack = providerSong(
                providerId = "soundcloud.music",
                songId = "soundcloud:tracks:4401",
                title = "Intro",
                artistDisplay = "Bonobo",
                artists = listOf(
                    ProviderArtistRef(remoteId = "soundcloud:users:6600", name = "Bonobo")
                ),
                album = ProviderAlbumRef(remoteId = "soundcloud:albums:99", title = "Migration")
            )
            harness.playbackSession.playProviderSongQueue(
                queue = listOf(albumTrack),
                startIndex = 0,
                source = PlaybackSource.providerAlbum(
                    providerId = "soundcloud.music",
                    albumId = "soundcloud:albums:99",
                    displayName = "Migration"
                )
            )
            harness.settle()

            harness.openFullscreenPlayer()
            harness.clickPlayerArtistText()

            assertFalse(harness.playerFullscreen)
            assertFalse(harness.playerExpanded)
            val destination = harness.navigation.current as SecondaryDestination.Artist
            val identity = destination.identity as ArtistDestinationIdentity.Provider
            assertEquals("soundcloud.music", identity.providerId)
            assertEquals("soundcloud:users:6600", identity.artistId)
            assertEquals("Bonobo", identity.displayName)
        }

    // Scenario 5: 后台增量加入队列的歌曲经过编解码后仍支持艺术家跳转
    @Test
    fun scenario05_songAppendedByBackgroundQueueCompleterRetainsArtistIdentityAndJumpsCorrectly() =
        runNavigationHarnessTest { harness ->
            val hostArtist = ArtistDestinationIdentity.Provider(
                providerId = "soundcloud.music",
                artistId = "soundcloud:users:1100",
                displayName = "Host Artist",
                avatar = null
            )
            harness.navigation = harness.navigation.push(SecondaryDestination.Artist(hostArtist))
            harness.syncActiveArtistDemand()
            harness.settle()

            val page1Song = providerSong(
                providerId = "soundcloud.music",
                songId = "soundcloud:tracks:1",
                title = "Track 1",
                artistDisplay = "Host Artist",
                artists = listOf(
                    ProviderArtistRef(remoteId = "soundcloud:users:1100", name = "Host Artist")
                )
            )
            harness.gateway.recordAllCollectionsImmediateEmptyExceptSongs()
            harness.gateway.artistSongCalls.single().result.complete(
                ProviderCollectionPage(items = listOf(page1Song), nextCursor = "cursor-2")
            )
            harness.settle()

            dispatchProviderArtistSongClick(
                providerIdentity = hostArtist,
                songs = listOf(page1Song),
                index = 0,
                onProviderArtistSongClick = harness.completer::playArtistSong
            )
            harness.settle()

            // 第 2 页由后台补齐增量加入队列（模拟合辑/合作曲目拥有独立远程艺术家 ID）
            val appendedSong = providerSong(
                providerId = "soundcloud.music",
                songId = "soundcloud:tracks:2",
                title = "Track 2 (Collab)",
                artistDisplay = "Guest Producer",
                artists = listOf(
                    ProviderArtistRef(remoteId = "soundcloud:users:2299", name = "Guest Producer")
                )
            )
            harness.gateway.artistSongCalls.last().result.complete(
                ProviderCollectionPage(items = listOf(appendedSong), nextCursor = null)
            )
            harness.settle()

            assertEquals(2, harness.assembleUiState().playbackQueueItems.size)
            harness.playbackSession.playNext()
            harness.settle()

            assertEquals("Track 2 (Collab)", harness.playerUiState().currentSong?.title)
            harness.openFullscreenPlayer()
            harness.clickPlayerArtistText()

            val destination = harness.navigation.current as SecondaryDestination.Artist
            val identity = destination.identity as ArtistDestinationIdentity.Provider
            assertEquals("soundcloud.music", identity.providerId)
            assertEquals("soundcloud:users:2299", identity.artistId)
            assertEquals("Guest Producer", identity.displayName)
        }

    // Scenario 6: 不同 Provider 的同名艺术家正确隔离（导航目标与元数据增强均不跨源串台）
    @Test
    fun scenario06_sameNamedArtistsAcrossDifferentProvidersRemainStrictlyIsolated() =
        runNavigationHarnessTest { harness ->
            val otherProviderAvatar = ExtensionImage("other.provider", "https://other.example/aurora.jpg")
            harness.searchUiState = GlobalSearchUiState(
                queryText = "Aurora",
                providerCategoryStates = mapOf(
                    ProviderSearchCategory.User to ProviderSearchCategoryState(
                        items = listOf(
                            ProviderArtist(
                                identity = ProviderEntityIdentity("other.provider", "artist-999"),
                                title = "Aurora",
                                artwork = otherProviderAvatar,
                                profileMetadata = ArtistMetadata(biography = "Wrong provider bio")
                            )
                        ),
                        hasLoaded = true
                    )
                )
            )

            val soundcloudSong = providerSong(
                providerId = "soundcloud.music",
                songId = "soundcloud:tracks:6001",
                title = "Runaway",
                artistDisplay = "Aurora",
                artists = listOf(
                    ProviderArtistRef(remoteId = "soundcloud:users:555", name = "Aurora")
                )
            )
            harness.playbackSession.playProviderSongQueue(
                queue = listOf(soundcloudSong),
                startIndex = 0,
                source = PlaybackSource.Search
            )
            harness.settle()

            harness.openFullscreenPlayer()
            harness.clickPlayerArtistText()

            val scDestination = harness.navigation.current as SecondaryDestination.Artist
            val scIdentity = scDestination.identity as ArtistDestinationIdentity.Provider
            assertEquals("soundcloud.music", scIdentity.providerId)
            assertEquals("soundcloud:users:555", scIdentity.artistId)
            assertNull(scIdentity.avatar)
            assertNull(scIdentity.profileMetadata)

            // 切换到另一 Provider 的同名艺术家歌曲，stableId 与导航目标完全隔离
            val otherProviderSong = providerSong(
                providerId = "other.provider",
                songId = "other:tracks:1",
                title = "Daylight",
                artistDisplay = "Aurora",
                artists = listOf(
                    ProviderArtistRef(remoteId = "artist-999", name = "Aurora")
                )
            )
            harness.playbackSession.playProviderSongQueue(
                queue = listOf(otherProviderSong),
                startIndex = 0,
                source = PlaybackSource.Search
            )
            harness.settle()

            harness.openFullscreenPlayer()
            harness.clickPlayerArtistText()

            val otherDestination = harness.navigation.current as SecondaryDestination.Artist
            val otherIdentity = otherDestination.identity as ArtistDestinationIdentity.Provider
            assertEquals("other.provider", otherIdentity.providerId)
            assertEquals("artist-999", otherIdentity.artistId)
            assertEquals(otherProviderAvatar, otherIdentity.avatar)
            assertFalse(scDestination.stableId == otherDestination.stableId)
        }

    // Scenario 7: 同一 Provider 内的同名艺术家正确隔离（含多艺术家合作曲目同名选择面板）
    @Test
    fun scenario07_sameNamedArtistsWithinSameProviderRemainIsolatedInMultiArtistPicker() =
        runNavigationHarnessTest { harness ->
            val collabSong = providerSong(
                providerId = "soundcloud.music",
                songId = "soundcloud:tracks:7001",
                title = "Mirror Collab",
                artistDisplay = "Nova & Nova",
                artists = listOf(
                    ProviderArtistRef(remoteId = "soundcloud:users:101", name = "Nova"),
                    ProviderArtistRef(remoteId = "soundcloud:users:202", name = "Nova")
                )
            )
            harness.playbackSession.playProviderSongQueue(
                queue = listOf(collabSong),
                startIndex = 0,
                source = PlaybackSource.Search
            )
            harness.settle()

            harness.openFullscreenPlayer()
            harness.clickPlayerArtistText()

            // 多位明确在线艺术家：复用多艺人选择浮层，不立即关闭播放器
            assertTrue(harness.playerFullscreen)
            assertEquals(FullscreenContentMode.ArtistPlaceholder, harness.miniPlayerState.fullscreenContentMode)
            assertEquals(2, harness.miniPlayerState.artistPlaceholderArtists.size)
            assertFalse(
                harness.miniPlayerState.artistPlaceholderArtists[0].stableSelectionKey ==
                    harness.miniPlayerState.artistPlaceholderArtists[1].stableSelectionKey
            )

            // 点击第 2 位同名艺术家 -> 必须精确打开 soundcloud:users:202 而非第 1 位 101
            val secondCandidate = harness.miniPlayerState.artistPlaceholderArtists[1]
            harness.clickPlaceholderCandidate(secondCandidate)

            assertFalse(harness.playerFullscreen)
            assertFalse(harness.playerExpanded)
            assertEquals(FullscreenContentMode.Playback, harness.miniPlayerState.fullscreenContentMode)
            val destination = harness.navigation.current as SecondaryDestination.Artist
            val identity = destination.identity as ArtistDestinationIdentity.Provider
            assertEquals("soundcloud.music", identity.providerId)
            assertEquals("soundcloud:users:202", identity.artistId)
            assertEquals("Nova", identity.displayName)
        }

    // Scenario 8: 缺少可靠艺术家身份时安全降级（绝不伪造目标，绝不误跳本地同名艺术家；水合后自动恢复可点击）
    @Test
    fun scenario08_missingReliableOnlineArtistIdentityDegradesSafelyAndNeverFallsBackToLocalArtist() =
        runNavigationHarnessTest { harness ->
            val localSameNameSong = localSong(
                id = 42L,
                title = "Local Song",
                artist = "Shared Artist Name"
            )
            harness.localSongs = listOf(localSameNameSong)

            // 8a: 在线歌曲仅返回显示名称、缺少 remoteId（即使来自艺术家页且本地存在同名艺术家，也不得伪造或误跳本地）
            val noIdOnlineSong = providerSong(
                providerId = "soundcloud.music",
                songId = "soundcloud:tracks:8001",
                title = "Nameless ID Track",
                artistDisplay = "Shared Artist Name",
                artists = listOf(
                    ProviderArtistRef(remoteId = null, name = "Shared Artist Name"),
                    ProviderArtistRef(remoteId = "   ", name = "Shared Artist Name")
                )
            )
            harness.playbackSession.playProviderSongQueue(
                queue = listOf(noIdOnlineSong),
                startIndex = 0,
                source = PlaybackSource.providerArtist(
                    providerId = "soundcloud.music",
                    artistId = "soundcloud:users:9999",
                    displayName = "Profile Owner"
                )
            )
            harness.settle()

            harness.openFullscreenPlayer()
            assertTrue(harness.currentArtistCandidates().isEmpty())
            assertFalse(harness.isPlayerArtistClickEnabled())
            harness.clickPlayerArtistText()

            assertTrue(harness.playerFullscreen)
            assertEquals(FullscreenContentMode.Playback, harness.miniPlayerState.fullscreenContentMode)
            assertTrue(harness.openedLocalArtists.isEmpty())
            assertTrue(harness.openedProviderArtists.isEmpty())
            assertNull(harness.navigation.current)

            // 8b: 持久化的在线曲目（PersistentTrack.Online）尚未水合前不可点击；水合返回带身份的 ProviderSong 后恢复可点击
            val persistentOnline = PersistentTrack.Online(
                sourceHost = "soundcloud.com",
                persistentId = "soundcloud:tracks:8002",
                cachedTitle = "Saved Online Track",
                cachedArtist = "Shared Artist Name",
                cachedDurationMs = 180_000L
            )
            harness.playbackSession.playPersistentTrackQueue(
                tracks = listOf(persistentOnline),
                startIndex = 0,
                source = PlaybackSource.LikedSongs
            )
            harness.settle()

            assertTrue(harness.currentArtistCandidates().isEmpty())
            assertFalse(harness.isPlayerArtistClickEnabled())
            harness.clickPlayerArtistText()
            assertTrue(harness.openedLocalArtists.isEmpty())
            assertTrue(harness.openedProviderArtists.isEmpty())

            // 模拟按需水合完成
            val hydratedSong = providerSong(
                providerId = "soundcloud.music",
                songId = "soundcloud:tracks:8002",
                title = "Saved Online Track",
                artistDisplay = "Shared Artist Name",
                artists = listOf(
                    ProviderArtistRef(remoteId = "soundcloud:users:8080", name = "Shared Artist Name")
                ),
                persistentId = "soundcloud:tracks:8002",
                sourceHost = "soundcloud.com"
            )
            harness.playbackSession.applyHydratedMetadata(
                mapOf(persistentOnline.identityKey to hydratedSong)
            )
            harness.settle()

            assertEquals(1, harness.currentArtistCandidates().size)
            assertTrue(harness.isPlayerArtistClickEnabled())
            harness.clickPlayerArtistText()

            assertFalse(harness.playerFullscreen)
            assertTrue(harness.openedLocalArtists.isEmpty())
            assertEquals(1, harness.openedProviderArtists.size)
            assertEquals("soundcloud:users:8080", harness.openedProviderArtists.single().id)
        }

    // Scenario 9: 跳转过程中当前歌曲、队列身份与播放进度保持不变
    @Test
    fun scenario09_artistNavigationPreservesCurrentSongQueueSessionAndPlaybackProgress() =
        runNavigationHarnessTest { harness ->
            val song1 = providerSong(
                providerId = "soundcloud.music",
                songId = "soundcloud:tracks:9101",
                title = "Playing Now",
                artistDisplay = "ODESZA",
                artists = listOf(
                    ProviderArtistRef(remoteId = "soundcloud:users:9100", name = "ODESZA")
                )
            )
            val song2 = providerSong(
                providerId = "soundcloud.music",
                songId = "soundcloud:tracks:9102",
                title = "Up Next",
                artistDisplay = "ODESZA",
                artists = listOf(
                    ProviderArtistRef(remoteId = "soundcloud:users:9100", name = "ODESZA")
                )
            )
            harness.playbackSession.playProviderSongQueue(
                queue = listOf(song1, song2),
                startIndex = 0,
                source = PlaybackSource.Search
            )
            harness.controller.updateProgress(
                positionMs = 92_450L,
                bufferedPositionMs = 140_000L,
                durationMs = 210_000L
            )
            harness.settle()

            val queueIdBefore = harness.playerUiState().currentQueueId
            val playCallsBefore = harness.controller.playLogicalQueueCallCount
            assertEquals(92_450L, harness.playerUiState().positionMs)
            assertTrue(harness.playerUiState().isPlaying)

            harness.openFullscreenPlayer()
            harness.clickPlayerArtistText()
            harness.settle()

            assertEquals(playCallsBefore, harness.controller.playLogicalQueueCallCount)
            assertEquals(queueIdBefore, harness.playerUiState().currentQueueId)
            assertEquals("Playing Now", harness.playerUiState().currentSong?.title)
            assertEquals(92_450L, harness.playerUiState().positionMs)
            assertTrue(harness.playerUiState().isPlaying)
            assertEquals(2, harness.assembleUiState().playbackQueueItems.size)
        }

    // Scenario 10: 跳转至同一或其他在线艺术家均不会终止正在进行的后台队列补齐
    @Test
    fun scenario10_navigatingToOnlineArtistDoesNotTerminateActiveBackgroundQueueCompletion() =
        runNavigationHarnessTest { harness ->
            val artistA = ArtistDestinationIdentity.Provider(
                providerId = "soundcloud.music",
                artistId = "soundcloud:users:1001",
                displayName = "Artist A",
                avatar = null
            )
            harness.navigation = harness.navigation.push(SecondaryDestination.Artist(artistA))
            harness.syncActiveArtistDemand()
            harness.gateway.recordAllCollectionsImmediateEmptyExceptSongs()
            harness.settle()

            // 第 1 页含合作曲目（关联 Artist B），且存在 cursor-2 需要后台继续补齐 Artist A 的剩余歌曲
            val collabTrackOnArtistA = providerSong(
                providerId = "soundcloud.music",
                songId = "soundcloud:tracks:10001",
                title = "Collab Opener",
                artistDisplay = "Artist B",
                artists = listOf(
                    ProviderArtistRef(remoteId = "soundcloud:users:2002", name = "Artist B")
                )
            )
            harness.gateway.artistSongCalls.single().result.complete(
                ProviderCollectionPage(items = listOf(collabTrackOnArtistA), nextCursor = "cursor-a2")
            )
            harness.settle()

            dispatchProviderArtistSongClick(
                providerIdentity = artistA,
                songs = listOf(collabTrackOnArtistA),
                index = 0,
                onProviderArtistSongClick = harness.completer::playArtistSong
            )
            harness.settle()

            assertTrue(harness.completer.hasActiveCompletion)
            val pendingArtistACursor2Call = harness.gateway.artistSongCalls.last {
                it.request.id == "soundcloud:users:1001" && it.request.cursor == "cursor-a2"
            }

            // 在后台队列补齐仍在请求 cursor-a2 期间，用户在播放器点击跳转到 Artist B 主页
            harness.openFullscreenPlayer()
            harness.clickPlayerArtistText()
            harness.settle()

            val currentDest = harness.navigation.current as SecondaryDestination.Artist
            assertEquals(
                "soundcloud:users:2002",
                (currentDest.identity as ArtistDestinationIdentity.Provider).artistId
            )
            // Artist A 的后台队列补齐任务必须继续存活，不被页面导航打断
            assertTrue(harness.completer.hasActiveCompletion)

            // 完成 Artist A 的第 2 页与第 3 页响应，验证全部曲目继续透明追加到当前播放队列
            val artistAPage2Song = providerSong(
                providerId = "soundcloud.music",
                songId = "soundcloud:tracks:10002",
                title = "Artist A Track 2",
                artistDisplay = "Artist A",
                artists = listOf(
                    ProviderArtistRef(remoteId = "soundcloud:users:1001", name = "Artist A")
                )
            )
            pendingArtistACursor2Call.result.complete(
                ProviderCollectionPage(items = listOf(artistAPage2Song), nextCursor = null)
            )
            harness.settle()

            assertFalse(harness.completer.hasActiveCompletion)
            assertEquals(
                listOf("Collab Opener", "Artist A Track 2"),
                harness.assembleUiState().playbackQueueItems.map { it.presentation.title }
            )
            assertEquals("Collab Opener", harness.playerUiState().currentSong?.title)
        }

    // Scenario 11: 本地歌曲艺术家跳转行为保持不变（单艺人占位本地曲目卡片、多艺人选择浮层、未知艺术家禁用）
    @Test
    fun scenario11_localSongSingleMultiAndUnknownArtistBehaviorsRemainUnchanged() =
        runNavigationHarnessTest { harness ->
            val localSingle = localSong(id = 1L, title = "Local Solo", artist = "Local Soloist")
            val localCollab = localSong(id = 2L, title = "Local Duet", artist = "Alice / Bob")
            val localUnknown = localSong(id = 3L, title = "Untitled", artist = "<unknown>")
            harness.localSongs = listOf(localSingle, localCollab, localUnknown)

            // 11a: 本地单艺术家 -> 先进入 ArtistPlaceholder 浮层，再点击头像跳转本地艺术家页
            harness.playbackSession.playSongQueue(listOf(localSingle), startIndex = 0)
            harness.settle()
            harness.openFullscreenPlayer()
            assertTrue(harness.isPlayerArtistClickEnabled())
            harness.clickPlayerArtistText()

            assertTrue(harness.playerFullscreen)
            assertEquals(FullscreenContentMode.ArtistPlaceholder, harness.miniPlayerState.fullscreenContentMode)
            val singleCandidate = harness.miniPlayerState.artistPlaceholderArtists.single()
            assertTrue(singleCandidate is PlayerArtistCandidate.Local)
            assertEquals(
                listOf(localSingle),
                localSongsForArtist(harness.localSongs, singleCandidate.displayName)
            )

            harness.clickPlaceholderCandidate(singleCandidate)
            assertFalse(harness.playerFullscreen)
            assertFalse(harness.playerExpanded)
            assertEquals(listOf("Local Soloist"), harness.openedLocalArtists)
            assertTrue(harness.openedProviderArtists.isEmpty())
            assertTrue((harness.navigation.current as SecondaryDestination.Artist).identity is ArtistDestinationIdentity.Local)

            // 11b: 本地多艺术家 -> 进入多艺人选择浮层，点击第二位跳转对应本地艺术家页
            harness.playbackSession.playSongQueue(listOf(localCollab), startIndex = 0)
            harness.settle()
            harness.openFullscreenPlayer()
            harness.clickPlayerArtistText()

            assertEquals(FullscreenContentMode.ArtistPlaceholder, harness.miniPlayerState.fullscreenContentMode)
            assertEquals(
                listOf("Alice", "Bob"),
                harness.miniPlayerState.artistPlaceholderArtists.map(PlayerArtistCandidate::displayName)
            )
            harness.clickPlaceholderCandidate(harness.miniPlayerState.artistPlaceholderArtists[1])
            assertEquals(listOf("Local Soloist", "Bob"), harness.openedLocalArtists)
            assertTrue(harness.openedProviderArtists.isEmpty())

            // 11c: 本地 <unknown> 艺术家 -> 不可点击
            harness.playbackSession.playSongQueue(listOf(localUnknown), startIndex = 0)
            harness.settle()
            harness.openFullscreenPlayer()
            assertTrue(harness.currentArtistCandidates().isEmpty())
            assertFalse(harness.isPlayerArtistClickEnabled())
        }

    // Scenario 12: 播放队列编解码往返、旧记录缺失艺术家字段兼容及 Saveable 状态恢复
    @Test
    fun scenario12_playbackQueueCodecRoundTripLegacyRecordCompatibilityAndSaveableSaver() {
        val multiArtistSong = providerSong(
            providerId = "soundcloud.music",
            songId = "soundcloud:tracks:12001",
            title = "Codec Roundtrip",
            artistDisplay = "Alpha, Legacy Name, Beta",
            artists = listOf(
                ProviderArtistRef(remoteId = "soundcloud:users:1", name = "Alpha"),
                ProviderArtistRef(remoteId = null, name = "Legacy Name"),
                ProviderArtistRef(remoteId = "soundcloud:users:2", name = "Beta")
            ),
            album = ProviderAlbumRef(remoteId = "soundcloud:albums:77", title = "Codec EP"),
            persistentId = "soundcloud:tracks:12001",
            sourceHost = "soundcloud.com"
        )
        val originalItem = PlaybackQueueItem.provider(
            song = multiArtistSong,
            presentation = testPresentProviderSong(multiArtistSong),
            source = PlaybackSource.Search,
            sourceIndex = 3
        )

        val wireExtras = MapLogicalQueueExtras()
        PlaybackQueueMediaItemCodec.encodeExtras(
            target = wireExtras,
            item = originalItem,
            queueSessionId = 99L
        )
        val decodedItem = PlaybackQueueMediaItemCodec.decodeExtras(
            extras = wireExtras,
            title = originalItem.presentation.title,
            artist = originalItem.presentation.artist,
            parseUri = ::testUri
        )

        assertNotNull(decodedItem)
        val decodedProviderSong = decodedItem!!.runtimeProviderSong
        assertNotNull(decodedProviderSong)
        assertEquals("soundcloud.music", decodedProviderSong!!.providerId)
        assertEquals("soundcloud:tracks:12001", decodedProviderSong.id)
        assertEquals(
            listOf(
                ProviderArtistRef(remoteId = "soundcloud:users:1", name = "Alpha"),
                ProviderArtistRef(remoteId = null, name = "Legacy Name"),
                ProviderArtistRef(remoteId = "soundcloud:users:2", name = "Beta")
            ),
            decodedProviderSong.artists
        )
        assertEquals(
            ProviderAlbumRef(remoteId = "soundcloud:albums:77", title = "Codec EP"),
            decodedProviderSong.album
        )

        // 解析可导航艺术家时仅保留具有明确 remoteId 的 Alpha 与 Beta，丢弃 remoteId == null 的项
        val navigableCandidates = resolvePlayerArtistCandidates(
            currentSong = decodedItem.presentation,
            currentQueueItem = decodedItem,
            currentTrack = decodedItem.persistentTrack
        )
        assertEquals(
            listOf("soundcloud:users:1", "soundcloud:users:2"),
            navigableCandidates.filterIsInstance<PlayerArtistCandidate.Provider>()
                .map { it.artist.id }
        )

        // 模拟升级前的旧版 MediaSession / 历史恢复队列 Bundle（无 provider_artist_ids / names 字段）
        val legacyExtras = wireExtras.withoutArtistExtras()
        val legacyDecoded = PlaybackQueueMediaItemCodec.decodeExtras(
            extras = legacyExtras,
            title = originalItem.presentation.title,
            artist = originalItem.presentation.artist,
            parseUri = ::testUri
        )
        assertNotNull(legacyDecoded)
        assertNotNull(legacyDecoded!!.runtimeProviderSong)
        assertTrue(legacyDecoded.runtimeProviderSong!!.artists.isEmpty())
        assertTrue(
            resolvePlayerArtistCandidates(
                currentSong = legacyDecoded.presentation,
                currentQueueItem = legacyDecoded,
                currentTrack = legacyDecoded.persistentTrack
            ).isEmpty()
        )

        // 验证 rememberSaveable 使用的候选艺术家列表编码/解码器（含异常条目容错）
        val mixedCandidates = navigableCandidates + PlayerArtistCandidate.Local("Local Guest")
        val savedList = encodeSavedPlayerArtistCandidates(mixedCandidates)
        savedList += "corrupted_entry"
        savedList += "provider\u0000soundcloud.music\u0000\u0000MissingId"
        val restoredCandidates = decodeSavedPlayerArtistCandidates(savedList)
        assertEquals(mixedCandidates, restoredCandidates)
    }

    // Scenario 13: 扩展运行时代际与账户上下文切换时保持艺术家身份与分页会话隔离
    @Test
    fun scenario13_runtimeGenerationAndAccountContextChangesStayIsolatedDuringArtistJump() =
        runNavigationHarnessTest { harness ->
            val track = providerSong(
                providerId = "soundcloud.music",
                songId = "soundcloud:tracks:13001",
                title = "Generation Track",
                artistDisplay = "Porter Robinson",
                artists = listOf(
                    ProviderArtistRef(remoteId = "soundcloud:users:1300", name = "Porter Robinson")
                )
            )
            harness.playbackSession.playProviderSongQueue(
                queue = listOf(track),
                startIndex = 0,
                source = PlaybackSource.Search
            )
            harness.settle()

            // 模拟扩展正在重载（generation 切换中），搜索态已清空旧代际缓存
            harness.searchUiState = GlobalSearchUiState()
            harness.gateway.runtimeState.value = ExtensionRuntimeState(
                generation = 2L,
                accountContextGeneration = 2L,
                isReloading = true
            )
            harness.coordinator.invalidateRuntime()
            harness.settle()

            // 重载期间点击跳转仍按稳定 (providerId, remoteId) 建立导航目标，不崩溃且不在重载完成前误发旧代际请求
            harness.openFullscreenPlayer()
            harness.clickPlayerArtistText()
            harness.settle()

            val dest = harness.navigation.current as SecondaryDestination.Artist
            val identity = dest.identity as ArtistDestinationIdentity.Provider
            assertEquals("soundcloud.music", identity.providerId)
            assertEquals("soundcloud:users:1300", identity.artistId)
            assertTrue(harness.gateway.artistSongCalls.isEmpty())

            // 扩展重载与账户上下文切换完成后，新一代运行时自动按当前激活的艺术家需求恢复分页加载
            harness.gateway.runtimeState.value = ExtensionRuntimeState(
                generation = 2L,
                accountContextGeneration = 2L,
                isReloading = false
            )
            harness.coordinator.invalidateProviderLikedSongStates()
            harness.settle()

            assertEquals(1, harness.gateway.artistSongCalls.size)
            assertEquals("soundcloud:users:1300", harness.gateway.artistSongCalls.single().request.id)
        }

    private fun runNavigationHarnessTest(
        block: suspend (NavigationTestHarness) -> Unit
    ) = runBlocking {
        withTimeout(10_000L) {
            val testJob = SupervisorJob(coroutineContext[Job])
            val testScope = CoroutineScope(coroutineContext + testJob)
            val harness = NavigationTestHarness(testScope)
            try {
                harness.playbackSession.start()
                harness.settle()
                block(harness)
            } finally {
                harness.completer.stopForNewPlaybackIntent()
                harness.playbackSession.close()
                testJob.cancel()
            }
        }
    }

    private class NavigationTestHarness(
        val scope: CoroutineScope
    ) {
        val gateway = FakeCatalogGateway()
        val coordinator = ProviderLibraryCatalogCoordinator(
            scope = scope,
            gateway = gateway,
            onFailure = { _, _, _ -> }
        )
        val controller = CodecRoundTripPlaybackController()
        var localSongs: List<Song> = emptyList()
        var navigation: SecondaryNavigationState = SecondaryNavigationState()
        var searchUiState: GlobalSearchUiState = GlobalSearchUiState()
        var playerExpanded: Boolean = false
        var playerFullscreen: Boolean = false

        val openedLocalArtists = mutableListOf<String>()
        val openedProviderArtists = mutableListOf<ProviderArtist>()

        val playbackSession = MusicPlaybackSession(
            scope = scope,
            playbackController = controller,
            persistPlaybackOrderMode = {},
            localSongs = { localSongs },
            presentProviderSong = ::testPresentProviderSong,
            presentPersistentTrack = ::testPresentPersistentTrack,
            onQueueChanged = {}
        )

        val completer = ArtistPlaybackQueueCompleter(
            coordinator = coordinator,
            startInitialPlayback = { queue, startIndex, source ->
                playbackSession.playProviderSongQueue(queue, startIndex, source)
            },
            appendToActiveQueue = playbackSession::appendProviderSongsToActiveQueue,
            isQueueSessionActive = playbackSession::isQueueSessionActive
        )

        val miniPlayerState = createTestMiniPlayerState()
        val transitions = MiniPlayerTransitions(miniPlayerState)

        val callbacks = MiniPlayerCallbacks(
            onTogglePlayPause = playbackSession::togglePlayPause,
            onPlayPrevious = { playbackSession.playPrevious() },
            onPlayNext = { playbackSession.playNext() },
            onSeekTo = playbackSession::seekTo,
            onTogglePlaybackOrderMode = playbackSession::togglePlaybackOrderMode,
            onPlayQueueSong = playbackSession::playQueueSong,
            onPlayArtistSongQueue = { songs, index, source ->
                playbackSession.playSongQueue(songs, index, source)
            },
            onToggleSongLiked = {},
            onOpenArtist = { artistName ->
                playerFullscreen = false
                playerExpanded = false
                miniPlayerState.isFullscreenPlayer = false
                val display = artistName.trim()
                if (display.isNotEmpty()) {
                    openedLocalArtists += display
                    navigation = navigation.push(SecondaryDestination.Artist(display))
                    syncActiveArtistDemand()
                }
            },
            onOpenProviderArtist = { artist ->
                playerFullscreen = false
                playerExpanded = false
                miniPlayerState.isFullscreenPlayer = false
                val enriched = enrichProviderArtistByIdentity(
                    artist = artist,
                    navigationState = navigation,
                    searchUiState = searchUiState
                )
                openedProviderArtists += enriched
                val destination = providerArtistDestination(enriched)
                if (destination != null) {
                    navigation = navigation.push(destination)
                    syncActiveArtistDemand()
                }
            }
        )

        fun syncActiveArtistDemand() {
            coordinator.setActiveProviderArtistDemand(
                activeProviderArtistDemand(navigation.currentEntry)
            )
        }

        fun playerUiState(): PlayerUiState = PlayerUiState.from(controller.playbackState.value)

        fun assembleUiState(): MusicUiState = assembleMusicUiState(
            local = LocalLibraryState(hasPermission = true, songs = localSongs, hasScanned = true),
            provider = coordinator.state.value,
            queue = playbackSession.queueState.value,
            feedback = MusicFeedbackState(),
            likedTracks = emptyList(),
            listeningStats = ListeningStatsSnapshot()
        )

        fun openFullscreenPlayer() {
            playerExpanded = true
            playerFullscreen = true
            miniPlayerState.isFullscreenPlayer = playerUiState().hasCurrentSong
        }

        fun currentArtistCandidates(): List<PlayerArtistCandidate> {
            val uiState = assembleUiState()
            val pState = playerUiState()
            val queueItem = resolveCurrentPlaybackQueueItem(
                playbackQueueItems = uiState.playbackQueueItems,
                currentQueueId = pState.currentQueueId,
                currentQueueIndex = uiState.currentQueueIndex,
                currentSong = pState.currentSong
            )
            return resolvePlayerArtistCandidates(
                currentSong = pState.currentSong,
                currentQueueItem = queueItem,
                currentTrack = pState.currentTrack
            )
        }

        fun isPlayerArtistClickEnabled(): Boolean {
            val candidates = currentArtistCandidates()
            return candidates.isNotEmpty() && isArtistClickEnabled(
                isFullscreenPlayer = miniPlayerState.isFullscreenPlayer,
                fullscreenContentMode = miniPlayerState.fullscreenContentMode,
                fullscreenContentExitProgress = 0f,
                artistPlaceholderProgress = 0f
            )
        }

        fun clickPlayerArtistText() {
            handleMiniPlayerArtistClick(
                candidates = currentArtistCandidates(),
                artistClickEnabled = isPlayerArtistClickEnabled(),
                fullscreenContentExitProgress = 0f,
                artistPlaceholderProgress = 0f,
                transitions = transitions,
                callbacks = callbacks
            )
        }

        fun clickPlaceholderCandidate(candidate: PlayerArtistCandidate) {
            val placeholderActive = isArtistPlaceholderActive(
                fullscreenContentMode = miniPlayerState.fullscreenContentMode,
                fullscreen = playerFullscreen,
                expanded = playerExpanded,
                hasCurrentSong = playerUiState().hasCurrentSong
            )
            handleMiniPlayerArtistHostArtistClick(
                candidate = candidate,
                artistPlaceholderActive = placeholderActive,
                transitions = transitions,
                callbacks = callbacks
            )
        }

        suspend fun settle() {
            repeat(8) { yield() }
        }
    }

    /**
     * 模拟真实 MediaController <-> MediaSession 队列边界：
     * 所有写入与读出逻辑队列的曲目均经过 [PlaybackQueueMediaItemCodec] 编解码往返，
     * 确保任何未在 Codec 中序列化的字段都会在测试中真实暴露。
     */
    private class CodecRoundTripPlaybackController : PlaybackSessionController {
        val sessionQueue = SessionPlaybackQueue(random = kotlin.random.Random(7))
        private val _playbackState = MutableStateFlow(PlaybackState())
        override val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()
        override val isConnected: StateFlow<Boolean> = MutableStateFlow(true)

        private var activeQueueSessionId = 0L
        var playLogicalQueueCallCount = 0

        override fun clearPendingPlaybackRequest() = Unit

        override fun clearPlayback() {
            activeQueueSessionId = 0L
            sessionQueue.clear()
            _playbackState.value = PlaybackState()
        }

        override fun playLogicalQueue(
            items: List<PlaybackQueueItem>,
            startIndex: Int,
            playWhenReady: Boolean,
            queueSessionId: Long
        ) {
            playLogicalQueueCallCount += 1
            activeQueueSessionId = queueSessionId.coerceAtLeast(0L)
            val wireDecodedItems = items.mapIndexed { idx, item ->
                roundTripThroughCodec(item, if (idx == 0) activeQueueSessionId else 0L)
            }
            sessionQueue.replace(
                items = wireDecodedItems,
                selectedIndex = startIndex,
                mode = sessionQueue.orderMode,
                queueSessionId = activeQueueSessionId
            )
            publishCurrentState(playWhenReady = playWhenReady, resetPosition = true)
        }

        override fun appendLogicalQueueItems(
            expectedQueueSessionId: Long,
            items: List<PlaybackQueueItem>,
            onResult: (Boolean) -> Unit
        ) {
            if (!isQueueSessionActive(expectedQueueSessionId)) {
                onResult(false)
                return
            }
            val wireDecodedItems = items.map { roundTripThroughCodec(it) }
            val added = sessionQueue.appendForSession(expectedQueueSessionId, wireDecodedItems)
            if (added <= 0) {
                activeQueueSessionId = 0L
                onResult(false)
                return
            }
            publishQueueUpdateWithoutInterruptingPlayback()
            onResult(true)
        }

        override fun isQueueSessionActive(expectedQueueSessionId: Long): Boolean =
            expectedQueueSessionId > 0L && expectedQueueSessionId == activeQueueSessionId

        override fun playAt(index: Int, playWhenReady: Boolean): Boolean {
            if (sessionQueue.select(index) == null) return false
            publishCurrentState(playWhenReady = playWhenReady, resetPosition = true)
            return true
        }

        override fun addSongsNext(songs: List<Song>, source: PlaybackSource): Boolean = false

        override fun addProviderItemsNext(
            items: List<PlaybackQueueItem>,
            onResult: (Boolean) -> Unit
        ) {
            activeQueueSessionId = 0L
            sessionQueue.addNext(items.map { roundTripThroughCodec(it) })
            publishQueueUpdateWithoutInterruptingPlayback()
            onResult(true)
        }

        override fun appendSongsToQueue(songs: List<Song>, source: PlaybackSource): Boolean = false

        override fun updateCurrentSong(
            song: Song,
            extensionArtwork: ExtensionImage?,
            extensionLargeArtwork: ExtensionImage?,
            persistentTrack: PersistentTrack?
        ) {
            _playbackState.update { it.copy(currentSong = song, currentTrack = persistentTrack) }
        }

        override fun getPlaybackSnapshot(): PlaybackSnapshot? = null

        override fun updateFromSnapshot(
            currentSong: Song,
            isPlaying: Boolean,
            playWhenReady: Boolean,
            isBuffering: Boolean,
            positionMs: Long,
            bufferedPositionMs: Long,
            durationMs: Long,
            playbackOrderMode: PlaybackOrderMode
        ) = Unit

        override fun getPlaybackOrderMode(): PlaybackOrderMode = sessionQueue.orderMode

        override fun togglePlayPause() {
            val next = !_playbackState.value.playWhenReady
            _playbackState.update { it.copy(playWhenReady = next, isPlaying = next) }
        }

        override fun setPlaybackOrderMode(mode: PlaybackOrderMode) {
            sessionQueue.setOrderMode(mode)
            _playbackState.update { it.copy(playbackOrderMode = mode) }
            publishQueueUpdateWithoutInterruptingPlayback()
        }

        override fun seekTo(positionMs: Long) {
            _playbackState.update { it.copy(positionMs = positionMs) }
        }

        override fun updateProgress(positionMs: Long, bufferedPositionMs: Long, durationMs: Long) {
            _playbackState.update {
                it.copy(
                    positionMs = positionMs,
                    bufferedPositionMs = bufferedPositionMs,
                    durationMs = durationMs
                )
            }
        }

        override fun playNext(playWhenReady: Boolean): Boolean {
            val next = sessionQueue.nextIndex ?: return false
            sessionQueue.select(next)
            publishCurrentState(
                playWhenReady = if (playWhenReady) true else _playbackState.value.playWhenReady,
                resetPosition = true
            )
            return true
        }

        override fun playPrevious(playWhenReady: Boolean): Boolean {
            val prev = sessionQueue.previousIndex ?: return false
            sessionQueue.select(prev)
            publishCurrentState(
                playWhenReady = if (playWhenReady) true else _playbackState.value.playWhenReady,
                resetPosition = true
            )
            return true
        }

        private fun publishCurrentState(playWhenReady: Boolean, resetPosition: Boolean) {
            val current = sessionQueue.currentItem?.let { roundTripThroughCodec(it) } ?: return
            val decodedSource = sessionQueue.sourceItems.map { roundTripThroughCodec(it) }
            val decodedPlayback = sessionQueue.playbackItems.map { roundTripThroughCodec(it) }
            _playbackState.update { state ->
                state.copy(
                    currentSong = current.presentation,
                    currentTrack = current.persistentTrack,
                    extensionArtwork = current.extensionArtwork,
                    extensionLargeArtwork = current.extensionLargeArtwork,
                    isPlaying = playWhenReady,
                    playWhenReady = playWhenReady,
                    isBuffering = false,
                    positionMs = if (resetPosition) 0L else state.positionMs,
                    durationMs = current.presentation.durationMs,
                    playbackOrderMode = sessionQueue.orderMode,
                    sourceQueue = decodedSource,
                    playbackQueue = decodedPlayback,
                    currentQueueIndex = sessionQueue.currentIndex,
                    currentQueueId = current.queueId
                )
            }
        }

        private fun publishQueueUpdateWithoutInterruptingPlayback() {
            val current = sessionQueue.currentItem?.let { roundTripThroughCodec(it) }
            val decodedSource = sessionQueue.sourceItems.map { roundTripThroughCodec(it) }
            val decodedPlayback = sessionQueue.playbackItems.map { roundTripThroughCodec(it) }
            _playbackState.update { state ->
                state.copy(
                    currentSong = current?.presentation ?: state.currentSong,
                    currentTrack = current?.persistentTrack ?: state.currentTrack,
                    playbackOrderMode = sessionQueue.orderMode,
                    sourceQueue = decodedSource,
                    playbackQueue = decodedPlayback,
                    currentQueueIndex = sessionQueue.currentIndex,
                    currentQueueId = current?.queueId ?: state.currentQueueId
                )
            }
        }

        private fun roundTripThroughCodec(
            item: PlaybackQueueItem,
            queueSessionId: Long = 0L
        ): PlaybackQueueItem {
            val extras = MapLogicalQueueExtras()
            PlaybackQueueMediaItemCodec.encodeExtras(
                target = extras,
                item = item,
                queueSessionId = queueSessionId
            )
            return checkNotNull(
                PlaybackQueueMediaItemCodec.decodeExtras(
                    extras = extras,
                    title = item.presentation.title,
                    artist = item.presentation.artist,
                    parseUri = ::testUri
                )
            )
        }
    }

    private class FakeCatalogGateway : ProviderLibraryCatalogGateway {
        override val runtimeState = MutableStateFlow(ExtensionRuntimeState(generation = 1))
        private val capabilities = CanonicalAtomicCapabilitySet.of(
            AtomicCapabilityId.ArtistSongsList,
            AtomicCapabilityId.ArtistAlbumsList,
            AtomicCapabilityId.ArtistPlaylistsList
        )

        val artistSongCalls = mutableListOf<PageCall<ProviderSong>>()
        val artistAlbumCalls = mutableListOf<PageCall<ProviderAlbum>>()
        val artistPlaylistCalls = mutableListOf<PageCall<ProviderPlaylist>>()
        private var autoCompleteNonSongCollections = false

        fun recordAllCollectionsImmediateEmptyExceptSongs() {
            autoCompleteNonSongCollections = true
            artistAlbumCalls.forEach { call ->
                if (!call.result.isCompleted) {
                    call.result.complete(ProviderCollectionPage(emptyList(), null))
                }
            }
            artistPlaylistCalls.forEach { call ->
                if (!call.result.isCompleted) {
                    call.result.complete(ProviderCollectionPage(emptyList(), null))
                }
            }
        }

        override fun providerCapabilities(extensionId: String): CanonicalAtomicCapabilitySet =
            capabilities

        override fun isMusicProviderRuntimeAvailable(extensionId: String): Boolean =
            !runtimeState.value.isReloading && runtimeState.value.generation > 0L

        override suspend fun getProviderSongs(extensionId: String, refresh: Boolean): List<ProviderSong>? =
            emptyList()

        override suspend fun getProviderAlbums(extensionId: String, refresh: Boolean): List<ProviderAlbum>? =
            emptyList()

        override suspend fun getProviderArtistSongs(
            extensionId: String,
            request: ProviderCollectionPageRequest
        ): ProviderCollectionPage<ProviderSong>? {
            val call = PageCall<ProviderSong>(extensionId, request)
            artistSongCalls += call
            return call.result.await()
        }

        override suspend fun getProviderArtistAlbums(
            extensionId: String,
            request: ProviderCollectionPageRequest
        ): ProviderCollectionPage<ProviderAlbum>? {
            val call = PageCall<ProviderAlbum>(extensionId, request)
            artistAlbumCalls += call
            if (autoCompleteNonSongCollections) {
                call.result.complete(ProviderCollectionPage(emptyList(), null))
            }
            return call.result.await()
        }

        override suspend fun getProviderArtistPlaylists(
            extensionId: String,
            request: ProviderCollectionPageRequest
        ): ProviderCollectionPage<ProviderPlaylist>? {
            val call = PageCall<ProviderPlaylist>(extensionId, request)
            artistPlaylistCalls += call
            if (autoCompleteNonSongCollections) {
                call.result.complete(ProviderCollectionPage(emptyList(), null))
            }
            return call.result.await()
        }

        override suspend fun getProviderUserPlaylists(extensionId: String): List<ProviderPlaylist>? =
            emptyList()

        override suspend fun getProviderLikedSongs(collection: ProviderLikedSongs): List<ProviderSong>? =
            emptyList()

        override suspend fun getProviderPlaylistSongs(
            extensionId: String,
            playlistId: String
        ): List<ProviderSong>? = emptyList()

        class PageCall<T>(
            val extensionId: String,
            val request: ProviderCollectionPageRequest,
            val result: CompletableDeferred<ProviderCollectionPage<T>?> = CompletableDeferred()
        )
    }

    private class MapLogicalQueueExtras(
        initialValues: Map<String, Any?> = emptyMap()
    ) : LogicalQueueExtras {
        private val values = LinkedHashMap<String, Any?>(initialValues)

        override fun containsKey(key: String): Boolean = values.containsKey(key)

        override fun putInt(key: String, value: Int) {
            values[key] = value
        }

        override fun getInt(key: String, defaultValue: Int): Int =
            (values[key] as? Int) ?: defaultValue

        override fun putLong(key: String, value: Long) {
            values[key] = value
        }

        override fun getLong(key: String, defaultValue: Long): Long =
            (values[key] as? Long) ?: defaultValue

        override fun putString(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }

        override fun getString(key: String): String? = values[key] as? String

        override fun putStringArrayList(key: String, value: ArrayList<String>) {
            values[key] = ArrayList(value)
        }

        @Suppress("UNCHECKED_CAST")
        override fun getStringArrayList(key: String): ArrayList<String>? =
            (values[key] as? ArrayList<String>)?.let(::ArrayList)

        fun withoutArtistExtras(): MapLogicalQueueExtras {
            val copy = LinkedHashMap(values)
            copy.remove("flowtone.logical.provider_artist_ids")
            copy.remove("flowtone.logical.provider_artist_names")
            return MapLogicalQueueExtras(copy)
        }
    }
}

private fun createTestMiniPlayerState(): MiniPlayerState {
    val stubImageLoader = Proxy.newProxyInstance(
        ImageLoader::class.java.classLoader,
        arrayOf(ImageLoader::class.java)
    ) { _, _, _ -> null } as ImageLoader
    val fallbackBackdrop = PlayerBackdropState.Fallback(
        key = "test-backdrop",
        colors = emptyList()
    )
    return MiniPlayerState(
        fullscreenContentModeState = mutableStateOf(FullscreenContentMode.Playback),
        fullscreenPlaybackContentModeState = mutableStateOf(
            ink.tenqui.flowtone.ui.player.lyrics.FullscreenPlaybackContentMode.Artwork
        ),
        addToPlaylistEnteredFromLyricsState = mutableStateOf(false),
        songInfoEnteredFromLyricsState = mutableStateOf(false),
        artistEnteredFromLyricsState = mutableStateOf(false),
        artistPlaceholderArtistsState = mutableStateOf(emptyList()),
        collapsedMetadataSwitchDirectionState = mutableStateOf(1),
        isFullscreenPlayerState = mutableStateOf(false),
        lastStableBackdropState = mutableStateOf(fallbackBackdrop),
        usingFallbackCloudColorsState = mutableStateOf(true),
        isProgressScrubbingState = mutableStateOf(false),
        lockedIsPlayingDuringScrubState = mutableStateOf(false),
        keepPlayPauseVisualLockedAfterSeekState = mutableStateOf(false),
        playPauseVisualLockTokenState = mutableStateOf(0),
        showQueueSheetState = mutableStateOf(false),
        expandedMoreMenuState = mutableStateOf(false),
        queueSheetBackgroundBlurredState = mutableStateOf(false),
        accumulatedDragYState = mutableStateOf(0f),
        noRippleInteractionSource = MutableInteractionSource(),
        addToPlaylistListState = LazyListState(),
        queueSheetBackgroundBlurProgress = Animatable(0f),
        artworkImageLoader = stubImageLoader,
        backgroundImageRequest = null,
        coverImageRequest = null,
        largeCoverImageRequest = null,
        paletteImageRequest = null,
        fallbackSeedColors = emptyList(),
        fallbackCloudColors = emptyList(),
        fallbackBackdrop = fallbackBackdrop,
        artistPlaceholderLocalSongs = emptyList()
    )
}

private fun providerSong(
    providerId: String,
    songId: String,
    title: String,
    artistDisplay: String,
    artists: List<ProviderArtistRef>,
    album: ProviderAlbumRef? = null,
    persistentId: String? = songId,
    sourceHost: String? = "soundcloud.com"
): ProviderSong = ProviderSong(
    trackRef = ExtensionTrackRef(extensionId = providerId, opaqueId = songId),
    title = title,
    artist = artistDisplay,
    durationMs = 200_000L,
    persistentId = persistentId,
    sourceHost = sourceHost,
    artists = artists,
    album = album
)

private fun localSong(
    id: Long,
    title: String,
    artist: String
): Song = Song(
    id = id,
    sourceType = SourceType.Local,
    title = title,
    artist = artist,
    durationMs = 180_000L,
    uri = testUri("content://media/external/audio/media/$id"),
    displayName = title
)

private fun testPresentProviderSong(song: ProviderSong): Song = Song(
    id = -(("${song.providerId}:${song.id}").hashCode().toLong().let { kotlin.math.abs(it) + 1L }),
    sourceType = SourceType.Online,
    title = song.title,
    artist = song.artist,
    durationMs = song.durationMs ?: 0L,
    uri = testUri("flowtone-extension://track/${song.providerId}/${song.id}"),
    albumTitle = song.album?.title,
    displayName = song.title
)

private fun testPresentPersistentTrack(track: PersistentTrack): Song? = when (track) {
    is PersistentTrack.Local -> null
    is PersistentTrack.Online -> Song(
        id = -(track.identityKey.hashCode().toLong().let { kotlin.math.abs(it) + 1L }),
        sourceType = SourceType.Online,
        title = track.cachedTitle ?: track.persistentId,
        artist = track.cachedArtist ?: track.sourceHost,
        durationMs = track.cachedDurationMs ?: 0L,
        uri = testUri("flowtone-persistent://${track.sourceHost}/${track.persistentId}")
    )
}
