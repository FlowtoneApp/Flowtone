package ink.tenqui.flowtone.viewmodel

import ink.tenqui.flowtone.app.ArtistDestinationIdentity
import ink.tenqui.flowtone.app.SecondaryDestination
import ink.tenqui.flowtone.app.SecondaryNavigationState
import ink.tenqui.flowtone.app.SecondaryPage
import ink.tenqui.flowtone.app.activeProviderAlbumDemand
import ink.tenqui.flowtone.app.activeProviderArtistDemand
import ink.tenqui.flowtone.core.online.ExtensionTrackRef
import ink.tenqui.flowtone.data.online.DefaultArtistAlbumsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistAlbumsPreviewCount
import ink.tenqui.flowtone.data.online.DefaultArtistPlaylistsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistPlaylistsPreviewCount
import ink.tenqui.flowtone.data.online.DefaultArtistSongsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistSongsPreviewCount
import ink.tenqui.flowtone.data.online.ExtensionRuntimeState
import ink.tenqui.flowtone.data.online.ProviderAlbum
import ink.tenqui.flowtone.data.online.ProviderCollectionPage
import ink.tenqui.flowtone.data.online.ProviderCollectionPageRequest
import ink.tenqui.flowtone.data.online.ProviderEntityIdentity
import ink.tenqui.flowtone.data.online.ProviderLikedSongs
import ink.tenqui.flowtone.data.online.ProviderPlaylist
import ink.tenqui.flowtone.data.online.ProviderPlaylistSearchItem
import ink.tenqui.flowtone.data.online.ProviderSong
import ink.tenqui.flowtone.data.online.ProviderSongLikedStateIdentity
import ink.tenqui.flowtone.data.online.ProviderSongLikedStatus
import ink.tenqui.flowtone.data.online.capability.AtomicCapabilityId
import ink.tenqui.flowtone.data.online.capability.CanonicalAtomicCapabilitySet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderLibraryCatalogCoordinatorTest {
    @Test
    fun pendingWriteKeepsOriginalSongAndProviderWhenSelectionChanges() = runBlocking {
        val gateway = FakeGateway(AtomicCapabilityId.UserLikedSongsCheck, AtomicCapabilityId.UserLikedSongsWrite)
        val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
        val first = ProviderSong(ExtensionTrackRef("a", "same"), "A", "artist")
        val second = ProviderSong(ExtensionTrackRef("b", "same"), "B", "artist")
        coordinator.updateProviderLikedSongState(first, false)
        coordinator.updateProviderLikedSongState(second, false)
        val write = async { coordinator.setProviderLikedSongState(first, true) }
        yield()
        assertEquals(first.trackRef, gateway.writeCalls.single().trackRef)
        gateway.writeCalls.single().result.complete(true)
        assertTrue(write.await())
        assertEquals(ProviderSongLikedStatus.Liked, coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(first.trackRef)])
        assertEquals(ProviderSongLikedStatus.NotLiked, coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(second.trackRef)])
    }

    @Test
    fun newAccountQueryClearsOldVisibleStatesBeforeInvalidationObserverRuns() = runBlocking {
        val gateway = FakeGateway(AtomicCapabilityId.UserLikedSongsCheck)
        val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
        val oldSong = song("old")
        val newSong = song("new")
        coordinator.updateProviderLikedSongState(oldSong, true)
        gateway.runtimeState.value = ExtensionRuntimeState(generation = 1, accountContextGeneration = 2)
        coordinator.loadProviderLikedSongStates(listOf(newSong))
        assertEquals(null, coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(oldSong.trackRef)])
        yield()
        gateway.likedStateCalls.single().result.complete(mapOf(newSong.trackRef to false))
        yield()
        assertEquals(ProviderSongLikedStatus.NotLiked, coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(newSong.trackRef)])
    }

    @Test
    fun likedCollectionIgnoresOldAccountResponse() = runBlocking {
        val gateway = FakeGateway(AtomicCapabilityId.UserLikedSongsList)
        val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
        val collection = ProviderLikedSongs("a")
        coordinator.loadProviderLikedSongs(collection)
        yield()
        gateway.runtimeState.value = ExtensionRuntimeState(generation = 1, accountContextGeneration = 2)
        gateway.likedCalls.single().second.complete(listOf(song("old")))
        yield()
        assertEquals(null, coordinator.state.value.providerLikedSongs[collection]?.songs)
        coordinator.invalidateProviderLikedSongStates()
        yield()
        gateway.likedCalls.last().second.complete(listOf(song("new")))
        yield()
        assertEquals(listOf(song("new")), coordinator.state.value.providerLikedSongs[collection]?.songs)
    }

    @Test
    fun writesUpdateStatusAndRefreshLikedCollectionWhileRejectingLateChecks() = runBlocking {
        val gateway = FakeGateway(AtomicCapabilityId.UserLikedSongsCheck, AtomicCapabilityId.UserLikedSongsWrite, AtomicCapabilityId.UserLikedSongsList)
        val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
        val song = song("one")
        val collection = ProviderLikedSongs("a")
        coordinator.loadProviderLikedSongs(collection)
        coordinator.loadProviderLikedSongStates(listOf(song))
        yield()
        gateway.likedCalls.single().second.complete(emptyList())
        val write = async { coordinator.setProviderLikedSongState(song, true) }
        yield()
        assertFalse(coordinator.setProviderLikedSongState(song, false))
        gateway.writeCalls.single().result.complete(true)
        assertTrue(write.await())
        gateway.likedStateCalls.single().result.complete(mapOf(song.trackRef to false))
        yield()
        assertEquals(ProviderSongLikedStatus.Liked, coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(song.trackRef)])
        assertEquals(2, gateway.likedCalls.size)
        gateway.likedCalls.last().second.complete(listOf(song))
        yield()
        assertEquals(listOf(song), coordinator.state.value.providerLikedSongs[collection]?.songs)
        val unlike = async { coordinator.setProviderLikedSongState(song, false) }
        yield()
        gateway.writeCalls.last().result.complete(true)
        assertTrue(unlike.await())
        assertEquals(ProviderSongLikedStatus.NotLiked, coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(song.trackRef)])
        yield()
        gateway.likedCalls.last().second.complete(emptyList())
        Unit
    }

    @Test
    fun failedOrStaleWritesDoNotChangeCachedStatusAndUnsupportedNeverCallsProvider() = runBlocking {
        val song = song("one")
        val unsupported = FakeGateway(AtomicCapabilityId.UserLikedSongsCheck)
        assertFalse(ProviderLibraryCatalogCoordinator(this, unsupported, { _, _, _ -> }).setProviderLikedSongState(song, true))
        assertTrue(unsupported.writeCalls.isEmpty())
        val gateway = FakeGateway(AtomicCapabilityId.UserLikedSongsCheck, AtomicCapabilityId.UserLikedSongsWrite)
        val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
        coordinator.updateProviderLikedSongState(song, false)
        val failed = async { coordinator.setProviderLikedSongState(song, true) }
        yield()
        gateway.writeCalls.last().result.complete(false)
        assertFalse(failed.await())
        assertEquals(ProviderSongLikedStatus.NotLiked, coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(song.trackRef)])
        val stale = async { coordinator.setProviderLikedSongState(song, true) }
        yield()
        gateway.runtimeState.value = ExtensionRuntimeState(generation = 1, accountContextGeneration = 2)
        gateway.writeCalls.last().result.complete(true)
        assertFalse(stale.await())
        assertEquals(ProviderSongLikedStatus.NotLiked, coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(song.trackRef)])
        Unit
    }

    @Test
    fun likedSongsShareInFlightRequestsAndKeepTheLastSuccessfulSnapshotOnRefreshFailure() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(AtomicCapabilityId.UserLikedSongsList)
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val first = ProviderLikedSongs("a")
            val second = ProviderLikedSongs("b")
            val songs = listOf(song("liked"))
            coordinator.loadProviderLikedSongs(first)
            coordinator.loadProviderLikedSongs(first)
            coordinator.loadProviderLikedSongs(second)
            val initialRefresh = async { coordinator.refreshProviderLibrary("a", coordinator.beginRefresh("a")) }
            yield()

            assertEquals(listOf(first, second), gateway.likedCalls.map { it.first })
            assertEquals(ProviderLikedSongsState(isLoading = true), coordinator.state.value.providerLikedSongs[first])
            gateway.likedCalls[0].second.complete(songs)
            gateway.likedCalls[1].second.complete(emptyList())
            assertTrue(initialRefresh.await())
            yield()
            assertEquals(ProviderLikedSongsState(songs = emptyList()), coordinator.state.value.providerLikedSongs[second])

            val refresh = async { coordinator.refreshProviderLibrary("a", coordinator.beginRefresh("a")) }
            yield()
            assertEquals(ProviderLikedSongsState(songs, isLoading = true), coordinator.state.value.providerLikedSongs[first])
            yield()
            gateway.likedCalls.last().second.complete(null)
            assertFalse(refresh.await())
            assertEquals(ProviderLikedSongsState(songs, loadFailed = true), coordinator.state.value.providerLikedSongs[first])

            coordinator.loadProviderLikedSongs(first, refresh = true)
            coordinator.loadProviderLikedSongs(first, refresh = true)
            yield()
            assertEquals(4, gateway.likedCalls.size)
            assertEquals(ProviderLikedSongsState(songs, isLoading = true), coordinator.state.value.providerLikedSongs[first])
            gateway.likedCalls.last().second.complete(emptyList())
            yield()
            assertEquals(ProviderLikedSongsState(songs = emptyList()), coordinator.state.value.providerLikedSongs[first])
            assertTrue(gateway.userPlaylistCalls.isEmpty())
        }
    }

    @Test
    fun likedSongsRequireCapabilityAndPublishColdFailure() = runBlocking {
        withTimeout(5_000) {
            val collection = ProviderLikedSongs("a")
            val legacy = FakeGateway(AtomicCapabilityId.UserPlaylistsList)
            ProviderLibraryCatalogCoordinator(this, legacy, { _, _, _ -> }).loadProviderLikedSongs(collection)
            assertTrue(legacy.likedCalls.isEmpty())

            val gateway = FakeGateway(AtomicCapabilityId.UserLikedSongsList)
            val failures = mutableListOf<Throwable>()
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, error -> failures += error })
            coordinator.loadProviderLikedSongs(collection)
            yield()
            gateway.likedCalls.single().second.complete(null)
            yield()
            assertEquals(ProviderLikedSongsState(loadFailed = true), coordinator.state.value.providerLikedSongs[collection])
            assertTrue(failures.isEmpty())
        }
    }

    @Test
    fun likedSongsDiscardResultsFromThePreviousExtensionRuntime() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(AtomicCapabilityId.UserLikedSongsList)
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val collection = ProviderLikedSongs("a")
            coordinator.loadProviderLikedSongs(collection)
            yield()

            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2)
            coordinator.invalidateRuntime()
            coordinator.reloadRequestedProviderData()
            yield()
            gateway.likedCalls[1].second.complete(listOf(song("new")))
            yield()
            gateway.likedCalls[0].second.complete(listOf(song("old")))
            yield()

            assertEquals(listOf(song("new")), coordinator.state.value.providerLikedSongs[collection]?.songs)
        }
    }

    @Test
    fun likedSongStateChecksAreCapabilityGatedBatchedDeduplicatedAndUnknownOnMissingResults() = runBlocking {
        val unsupported = FakeGateway()
        val unsupportedSong = song("unavailable")
        ProviderLibraryCatalogCoordinator(this, unsupported, { _, _, _ -> })
            .loadProviderLikedSongStates(listOf(unsupportedSong))
        yield()
        assertTrue(unsupported.likedStateCalls.isEmpty())

        val gateway = FakeGateway(AtomicCapabilityId.UserLikedSongsCheck)
        val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
        val first = song("first")
        val second = song("second")
        coordinator.loadProviderLikedSongStates(listOf(first, second, first))
        coordinator.loadProviderLikedSongStates(listOf(first, second))
        yield()

        val call = gateway.likedStateCalls.single()
        assertEquals(listOf(first.trackRef, second.trackRef), call.trackRefs)
        call.result.complete(mapOf(first.trackRef to true))
        yield()
        assertEquals(
            ProviderSongLikedStatus.Liked,
            coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(first.trackRef)]
        )
        assertEquals(
            ProviderSongLikedStatus.Unknown,
            coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(second.trackRef)]
        )
        coordinator.loadProviderLikedSongStates(listOf(first, second))
        yield()
        assertEquals(1, gateway.likedStateCalls.size)
    }

    @Test
    fun likedSongStateCacheSeparatesProvidersAndCredentialContextsAndRefreshFailureStaysUnknown() = runBlocking {
        val gateway = FakeGateway(AtomicCapabilityId.UserLikedSongsCheck)
        val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
        val firstProviderSong = ProviderSong(ExtensionTrackRef("a", "same-id"), "A", "Artist")
        val secondProviderSong = ProviderSong(ExtensionTrackRef("b", "same-id"), "B", "Artist")
        coordinator.loadProviderLikedSongStates(listOf(firstProviderSong, secondProviderSong))
        yield()
        assertEquals(2, gateway.likedStateCalls.size)
        assertTrue(gateway.likedStateCalls.all { it.trackRefs.map(ExtensionTrackRef::extensionId).distinct().size == 1 })
        gateway.likedStateCalls[0].result.complete(mapOf(firstProviderSong.trackRef to true))
        gateway.likedStateCalls[1].result.complete(mapOf(secondProviderSong.trackRef to false))
        yield()
        assertEquals(
            ProviderSongLikedStatus.Liked,
            coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(firstProviderSong.trackRef)]
        )
        assertEquals(
            ProviderSongLikedStatus.NotLiked,
            coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(secondProviderSong.trackRef)]
        )

        gateway.runtimeState.value = ExtensionRuntimeState(generation = 1, accountContextGeneration = 2)
        coordinator.invalidateProviderLikedSongStates()
        yield()
        assertEquals(4, gateway.likedStateCalls.size)
        gateway.likedStateCalls[2].result.complete(null)
        gateway.likedStateCalls[3].result.complete(mapOf(secondProviderSong.trackRef to true))
        yield()
        assertEquals(
            ProviderSongLikedStatus.Unknown,
            coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(firstProviderSong.trackRef)]
        )
        assertEquals(
            ProviderSongLikedStatus.Liked,
            coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(secondProviderSong.trackRef)]
        )
    }

    @Test
    fun likedSongStateRefreshBypassesCacheAndBatchesAtFiftyItems() = runBlocking {
        var now = 10L
        val gateway = FakeGateway(AtomicCapabilityId.UserLikedSongsCheck)
        val coordinator = ProviderLibraryCatalogCoordinator(
            scope = this,
            gateway = gateway,
            onFailure = { _, _, _ -> },
            currentTimeMillis = { now }
        )
        val songs = (0..50).map { song("track-$it") }
        coordinator.loadProviderLikedSongStates(songs)
        yield()
        assertEquals(listOf(50), gateway.likedStateCalls.map { it.trackRefs.size })
        gateway.likedStateCalls[0].result.complete(gateway.likedStateCalls[0].trackRefs.associateWith { false })
        yield()
        assertEquals(listOf(50, 1), gateway.likedStateCalls.map { it.trackRefs.size })
        gateway.likedStateCalls[1].result.complete(gateway.likedStateCalls[1].trackRefs.associateWith { false })
        yield()
        coordinator.loadProviderLikedSongStates(songs)
        yield()
        assertEquals(2, gateway.likedStateCalls.size)

        coordinator.loadProviderLikedSongStates(songs.take(1), refresh = true)
        yield()
        assertEquals(3, gateway.likedStateCalls.size)
        gateway.likedStateCalls.last().result.complete(null)
        yield()
        assertEquals(
            ProviderSongLikedStatus.Unknown,
            coordinator.state.value.providerSongLikedStates[ProviderSongLikedStateIdentity(songs.first().trackRef)]
        )
        now += 5_000L
        coordinator.loadProviderLikedSongStates(songs.take(1))
        yield()
        assertEquals(4, gateway.likedStateCalls.size)
        gateway.likedStateCalls.last().result.complete(mapOf(songs.first().trackRef to true))
        yield()
    }

    @Test
    fun normalLoadDeduplicatesUsesCachedStateAndChecksCapabilities() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(AtomicCapabilityId.CatalogSongsList)
            val failures = mutableListOf<Throwable>()
            val coordinator = ProviderLibraryCatalogCoordinator(
                scope = this,
                gateway = gateway,
                onFailure = { _, _, error -> failures += error }
            )
            val state = coordinator.state

            coordinator.loadProviderEntityCollections(" a ")
            coordinator.loadProviderEntityCollections("a")
            yield()
            assertEquals(1, gateway.songCalls.size)
            assertFalse(gateway.songCalls.single().refresh)
            assertEquals(ProviderCatalogLoadState.Loading, state.value.providerSongCatalogLoadStates["a"])
            assertEquals(0, gateway.albumCalls)

            gateway.songCalls.single().result.complete(listOf(song("loaded")))
            yield()
            coordinator.loadProviderEntityCollections("a")
            assertEquals(1, gateway.songCalls.size)
            assertEquals(listOf(song("loaded")), state.value.providerSongs["a"])
            assertEquals(ProviderCatalogLoadState.Loaded, state.value.providerSongCatalogLoadStates["a"])
            assertTrue(failures.isEmpty())
        }
    }

    @Test
    fun refreshKeepsNormalRequestAliveAndRejectsItsLateResult() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(AtomicCapabilityId.CatalogSongsList)
            val coordinator = ProviderLibraryCatalogCoordinator(
                scope = this,
                gateway = gateway,
                onFailure = { _, _, _ -> }
            )
            val state = coordinator.state

            coordinator.loadProviderEntityCollections("a")
            yield()
            val normal = gateway.songCalls.single()
            val version = coordinator.beginRefresh("a")
            val refresh = async { coordinator.refreshProviderLibrary("a", version) }
            yield()
            assertFalse(normal.result.isCancelled)
            assertEquals(listOf(false, true), gateway.songCalls.map { it.refresh })

            gateway.songCalls[1].result.complete(listOf(song("fresh")))
            assertTrue(refresh.await())
            normal.result.complete(listOf(song("stale")))
            yield()

            assertEquals(listOf(song("fresh")), state.value.providerSongs["a"])
        }
    }

    @Test
    fun failedRefreshRetainsExistingContentAndOtherSources() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(AtomicCapabilityId.CatalogSongsList)
            val before = ProviderLibraryState(
                providerSongs = mapOf("a" to listOf(song("old")), "b" to listOf(song("other"))),
                providerSongCatalogLoadStates = mapOf("a" to ProviderCatalogLoadState.Loaded)
            )
            val coordinator = ProviderLibraryCatalogCoordinator(
                scope = this,
                gateway = gateway,
                onFailure = { _, _, _ -> },
                initialState = before
            )
            val state = coordinator.state
            val version = coordinator.beginRefresh("a")
            val refresh = async { coordinator.refreshProviderLibrary("a", version) }
            yield()
            gateway.songCalls.single().result.complete(null)

            assertFalse(refresh.await())
            assertEquals(before.providerSongs, state.value.providerSongs)
            assertEquals(ProviderCatalogLoadState.Loaded, state.value.providerSongCatalogLoadStates["a"])
            assertEquals(0, gateway.albumCalls)
            assertTrue(gateway.userPlaylistCalls.isEmpty())
        }
    }

    @Test
    fun runtimeChangeReloadsRequestedCatalogAndIgnoresOldFailure() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(AtomicCapabilityId.CatalogSongsList)
            val failures = mutableListOf<Throwable>()
            val coordinator = ProviderLibraryCatalogCoordinator(
                scope = this,
                gateway = gateway,
                onFailure = { _, _, error -> failures += error }
            )
            val state = coordinator.state
            coordinator.loadProviderEntityCollections("a")
            yield()

            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2)
            coordinator.invalidateRuntime()
            coordinator.reloadRequestedProviderData()
            yield()
            assertEquals(2, gateway.songCalls.size)

            gateway.songCalls[0].result.complete(null)
            yield()
            assertTrue(state.value.providerSongs.isEmpty())
            assertTrue(failures.isEmpty())

            gateway.songCalls[1].result.complete(listOf(song("new-runtime")))
            yield()
            assertEquals(listOf(song("new-runtime")), state.value.providerSongs["a"])
        }
    }

    @Test
    fun runtimeChangeRejectsRefreshCompletion() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(AtomicCapabilityId.CatalogSongsList)
            val before = ProviderLibraryState(providerSongs = mapOf("a" to listOf(song("old"))))
            val coordinator = ProviderLibraryCatalogCoordinator(
                scope = this,
                gateway = gateway,
                onFailure = { _, _, _ -> },
                initialState = before
            )
            val state = coordinator.state
            val version = coordinator.beginRefresh("a")
            val refresh = async { coordinator.refreshProviderLibrary("a", version) }
            yield()
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2)
            gateway.songCalls.single().result.complete(listOf(song("obsolete")))

            assertFalse(refresh.await())
            assertEquals(before.providerSongs, state.value.providerSongs)
        }
    }

    @Test
    fun embeddedPlaylistSurvivesReloadWhenLegacyDetailReturnsNull() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway()
            val failures = mutableListOf<Throwable>()
            val coordinator = ProviderLibraryCatalogCoordinator(
                scope = this,
                gateway = gateway,
                onFailure = { _, _, error -> failures += error }
            )
            val state = coordinator.state
            val playlist = ProviderPlaylistSearchItem(
                identity = ProviderEntityIdentity("a", "playlist"),
                title = "Playlist",
                artist = "",
                songs = listOf(song("embedded"))
            )
            coordinator.loadProviderPlaylist(playlist)
            assertTrue(gateway.detailCalls.isEmpty())
            assertEquals(playlist.songs, state.value.providerPlaylistDetails[playlist.identity.stableKey]?.songs)

            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2)
            coordinator.invalidateRuntime()
            coordinator.reloadRequestedProviderData()
            yield()
            val refreshingDetail = state.value.providerPlaylistDetails.getValue(playlist.identity.stableKey)
            assertTrue(refreshingDetail.isLoading)
            assertEquals(playlist.songs, refreshingDetail.songs)
            gateway.detailCalls.single().result.complete(null)
            yield()

            val detail = state.value.providerPlaylistDetails.getValue(playlist.identity.stableKey)
            assertEquals(playlist.songs, detail.songs)
            assertFalse(detail.isLoading)
            assertFalse(detail.loadFailed)
            assertTrue(failures.isEmpty())
        }
    }

    @Test
    fun albumsFromSourcesWithoutSongCatalogFinishWithoutRequestingSongs() = runBlocking {
        val gateway = FakeGateway(AtomicCapabilityId.CatalogAlbumsList)
        val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })

        coordinator.loadProviderEntityCollections("a")
        yield()

        assertEquals(ProviderCatalogLoadState.Unavailable, coordinator.state.value.providerSongCatalogLoadStates["a"])
        assertTrue(gateway.songCalls.isEmpty())
        assertEquals(1, gateway.albumCalls)
    }

    @Test
    fun playlistDetailDistinguishesSuccessfulEmptyFromFailedRead() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway()
            val failures = mutableListOf<Throwable>()
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, error -> failures += error })
            val empty = ProviderPlaylistSearchItem(ProviderEntityIdentity("a", "empty"), "Empty", "")
            val failed = ProviderPlaylistSearchItem(ProviderEntityIdentity("a", "failed"), "Failed", "")

            coordinator.loadProviderPlaylist(empty)
            coordinator.loadProviderPlaylist(failed)
            val details = coordinator.state
            assertEquals(ProviderPlaylistDetailState(isLoading = true), details.value.providerPlaylistDetails[empty.identity.stableKey])
            assertEquals(ProviderPlaylistDetailState(isLoading = true), details.value.providerPlaylistDetails[failed.identity.stableKey])
            yield()

            gateway.detailCalls[0].result.complete(emptyList())
            gateway.detailCalls[1].result.complete(null)
            yield()

            assertEquals(ProviderPlaylistDetailState(), details.value.providerPlaylistDetails[empty.identity.stableKey])
            assertEquals(ProviderPlaylistDetailState(loadFailed = true), details.value.providerPlaylistDetails[failed.identity.stableKey])
            assertEquals(1, failures.size)
        }
    }

    @Test
    fun stalePlaylistDetailFromPreviousRuntimeCannotOverwriteReloadedDetail() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway()
            val coordinator = ProviderLibraryCatalogCoordinator(
                scope = this,
                gateway = gateway,
                onFailure = { _, _, _ -> }
            )
            val playlist = ProviderPlaylistSearchItem(
                identity = ProviderEntityIdentity("a", "playlist"),
                title = "Playlist",
                artist = ""
            )
            val detailKey = playlist.identity.stableKey
            coordinator.loadProviderPlaylist(playlist)
            yield()
            assertEquals(1, gateway.detailCalls.size)

            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2)
            coordinator.invalidateRuntime()
            coordinator.reloadRequestedProviderData()
            yield()
            assertEquals(2, gateway.detailCalls.size)

            gateway.detailCalls[1].result.complete(listOf(song("runtime-b")))
            yield()
            assertEquals(
                listOf(song("runtime-b")),
                coordinator.state.value.providerPlaylistDetails.getValue(detailKey).songs
            )

            gateway.detailCalls[0].result.complete(listOf(song("runtime-a")))
            yield()
            assertEquals(
                listOf(song("runtime-b")),
                coordinator.state.value.providerPlaylistDetails.getValue(detailKey).songs
            )
        }
    }

    @Test
    fun userPlaylistsWaitForRefreshDeduplicateAndRetryAfterFailure() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(AtomicCapabilityId.UserPlaylistsList)
            var refreshing = true
            val failures = mutableListOf<Throwable>()
            val coordinator = ProviderLibraryCatalogCoordinator(
                scope = this,
                gateway = gateway,
                onFailure = { _, _, error -> failures += error },
                isRefreshing = { refreshing }
            )
            val state = coordinator.state
            coordinator.loadProviderUserPlaylists("a")
            yield()
            assertTrue(gateway.userPlaylistCalls.isEmpty())

            refreshing = false
            coordinator.reloadRequestedProviderData()
            coordinator.loadProviderUserPlaylists("a")
            yield()
            assertEquals(1, gateway.userPlaylistCalls.size)
            gateway.userPlaylistCalls[0].complete(null)
            yield()
            assertEquals(ProviderCatalogLoadState.Failed, state.value.providerUserPlaylistLoadStates["a"])
            assertEquals(1, failures.size)

            coordinator.loadProviderUserPlaylists("a")
            yield()
            val playlists = listOf(ProviderPlaylist(ProviderEntityIdentity("a", "list"), "My playlist"))
            gateway.userPlaylistCalls[1].complete(playlists)
            yield()
            assertEquals(playlists, state.value.providerUserPlaylists["a"])
            assertEquals(ProviderCatalogLoadState.Loaded, state.value.providerUserPlaylistLoadStates["a"])
        }
    }

    @Test
    fun artistCollectionsIsolateUsersPassOpaqueIdsAndIgnoreEmptyCatalogCache() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(
                AtomicCapabilityId.CatalogSongsList,
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList
            )
            val failures = mutableListOf<Throwable>()
            val coordinator = ProviderLibraryCatalogCoordinator(
                scope = this,
                gateway = gateway,
                onFailure = { _, _, error -> failures += error },
                initialState = ProviderLibraryState(
                    providerSongs = mapOf("a" to emptyList()),
                    providerAlbums = mapOf("a" to emptyList()),
                    providerSongCatalogLoadStates = mapOf("a" to ProviderCatalogLoadState.Loaded),
                    providerAlbumCatalogLoadStates = mapOf("a" to ProviderCatalogLoadState.Unavailable)
                )
            )
            val state = coordinator.state
            val userA = ProviderEntityIdentity("a", "ext:user/alpha-1")
            val userB = ProviderEntityIdentity("a", "ext:user/beta-2")

            // Rapidly open User A then switch to User B
            coordinator.setActiveProviderArtistDemand(
                ActiveProviderArtistDemand(
                    ProviderEntityIdentity("a", "ext:user/alpha-1"),
                    ProviderArtistWorkRequirement.All,
                    sessionKey = 1L
                )
            )
            coordinator.setActiveProviderArtistDemand(
                ActiveProviderArtistDemand(
                    ProviderEntityIdentity("a", "ext:user/beta-2"),
                    ProviderArtistWorkRequirement.All,
                    sessionKey = 2L
                )
            )
            yield()

            assertEquals(listOf("ext:user/alpha-1", "ext:user/beta-2"), gateway.artistSongCalls.map { it.artistId })
            assertEquals(listOf("ext:user/alpha-1", "ext:user/beta-2"), gateway.artistAlbumCalls.map { it.artistId })
            assertTrue(gateway.songCalls.isEmpty())
            assertEquals(0, gateway.albumCalls)
            assertEquals(ProviderCatalogLoadState.Loading, state.value.providerArtistSongLoadStates[userA])
            assertEquals(ProviderCatalogLoadState.Loading, state.value.providerArtistSongLoadStates[userB])

            // User B finishes first, then User A finishes later -> neither overwrites the other
            val albumB = ProviderAlbum(ProviderEntityIdentity("a", "album-b"), "Album B", "Beta")
            gateway.artistSongCalls[1].result.complete(ProviderCollectionPage(listOf(song("song-b"))))
            gateway.artistAlbumCalls[1].result.complete(ProviderCollectionPage(listOf(albumB)))
            yield()
            assertEquals(listOf(song("song-b")), state.value.providerArtistSongs[userB])
            assertEquals(listOf(albumB), state.value.providerArtistAlbums[userB])

            gateway.artistSongCalls[0].result.complete(ProviderCollectionPage(listOf(song("song-a"))))
            gateway.artistAlbumCalls[0].result.complete(ProviderCollectionPage(emptyList()))
            yield()

            assertEquals(listOf(song("song-a")), state.value.providerArtistSongs[userA])
            assertEquals(emptyList<ProviderAlbum>(), state.value.providerArtistAlbums[userA])
            assertEquals(ProviderCatalogLoadState.Loaded, state.value.providerArtistAlbumLoadStates[userA])
            assertEquals(listOf(song("song-b")), state.value.providerArtistSongs[userB])
            assertEquals(emptyList<ProviderSong>(), state.value.providerSongs["a"])

            // Re-entering User A hits cached state without issuing new gateway calls
            coordinator.setActiveProviderArtistDemand(
                ActiveProviderArtistDemand(
                    userA,
                    ProviderArtistWorkRequirement.All,
                    sessionKey = 3L
                )
            )
            yield()
            assertEquals(2, gateway.artistSongCalls.size)
            assertEquals(2, gateway.artistAlbumCalls.size)
            assertTrue(failures.isEmpty())
        }
    }

    @Test
    fun artistCollectionsKeepSongAndAlbumFailuresIndependentAndRetryWithoutCachingFailureAsEmpty() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList
            )
            val failures = mutableListOf<Throwable>()
            val coordinator = ProviderLibraryCatalogCoordinator(
                scope = this,
                gateway = gateway,
                onFailure = { _, _, error -> failures += error }
            )
            val state = coordinator.state
            val artist = ProviderEntityIdentity("a", "artist-42")
            val album = ProviderAlbum(ProviderEntityIdentity("a", "album-1"), "Album 1", "Artist")

            coordinator.setActiveProviderArtistDemand(
                ActiveProviderArtistDemand(artist, ProviderArtistWorkRequirement.All, sessionKey = 1L)
            )
            yield()

            // Songs fail with exception while albums succeed
            gateway.artistSongCalls[0].result.completeExceptionally(IllegalStateException("network timeout"))
            gateway.artistAlbumCalls[0].result.complete(ProviderCollectionPage(listOf(album)))
            yield()

            assertFalse(artist in state.value.providerArtistSongs)
            assertEquals(ProviderCatalogLoadState.Failed, state.value.providerArtistSongLoadStates[artist])
            assertEquals(listOf(album), state.value.providerArtistAlbums[artist])
            assertEquals(ProviderCatalogLoadState.Loaded, state.value.providerArtistAlbumLoadStates[artist])
            // Page-level inline error is used instead of enqueuing debug stack-trace dialog
            assertTrue(failures.isEmpty())

            // Retrying songs only retries songs from page 1 and leaves loaded albums untouched
            coordinator.retryProviderArtistSongs("a", "artist-42")
            yield()
            assertEquals(2, gateway.artistSongCalls.size)
            assertNull(gateway.artistSongCalls[1].request.cursor)
            assertEquals(DefaultArtistSongsPageSize, gateway.artistSongCalls[1].request.limit)
            assertEquals(1, gateway.artistAlbumCalls.size)
            assertEquals(ProviderCatalogLoadState.Loading, state.value.providerArtistSongLoadStates[artist])
            assertEquals(ProviderCatalogLoadState.Loaded, state.value.providerArtistAlbumLoadStates[artist])

            gateway.artistSongCalls[1].result.complete(ProviderCollectionPage(listOf(song("recovered-song"))))
            yield()
            assertEquals(listOf(song("recovered-song")), state.value.providerArtistSongs[artist])
            assertEquals(ProviderCatalogLoadState.Loaded, state.value.providerArtistSongLoadStates[artist])
        }
    }

    @Test
    fun unsupportedArtistCapabilitiesMarkUnavailableImmediatelyAndRuntimeReloadDiscardsStaleArtistResults() = runBlocking {
        withTimeout(5_000) {
            val unsupportedGateway = FakeGateway(AtomicCapabilityId.SearchArtistPage)
            val unsupportedCoordinator = ProviderLibraryCatalogCoordinator(
                scope = this,
                gateway = unsupportedGateway,
                onFailure = { _, _, _ -> }
            )
            val artist = ProviderEntityIdentity("a", "artist-1")
            unsupportedCoordinator.setActiveProviderArtistDemand(
                ActiveProviderArtistDemand(artist, ProviderArtistWorkRequirement.All, sessionKey = 1L)
            )
            yield()
            assertEquals(
                ProviderCatalogLoadState.Unavailable,
                unsupportedCoordinator.state.value.providerArtistSongLoadStates[artist]
            )
            assertEquals(
                ProviderCatalogLoadState.Unavailable,
                unsupportedCoordinator.state.value.providerArtistAlbumLoadStates[artist]
            )
            assertEquals(
                ProviderCatalogLoadState.Unavailable,
                unsupportedCoordinator.state.value.providerArtistPlaylistLoadStates[artist]
            )
            assertTrue(unsupportedGateway.artistSongCalls.isEmpty())
            assertTrue(unsupportedGateway.artistAlbumCalls.isEmpty())
            assertTrue(unsupportedGateway.artistPlaylistCalls.isEmpty())

            // Runtime reload invalidates old in-flight artist request and reloads active artist under new generation
            val gateway = FakeGateway(AtomicCapabilityId.ArtistSongsList)
            val coordinator = ProviderLibraryCatalogCoordinator(
                scope = this,
                gateway = gateway,
                onFailure = { _, _, _ -> }
            )
            coordinator.setActiveProviderArtistDemand(
                ActiveProviderArtistDemand(artist, ProviderArtistWorkRequirement.All, sessionKey = 1L)
            )
            yield()
            assertEquals(1, gateway.artistSongCalls.size)

            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2)
            coordinator.invalidateRuntime()
            coordinator.reloadRequestedProviderData()
            yield()
            assertEquals(2, gateway.artistSongCalls.size)

            gateway.artistSongCalls[1].result.complete(ProviderCollectionPage(listOf(song("gen-2"))))
            yield()
            assertEquals(listOf(song("gen-2")), coordinator.state.value.providerArtistSongs[artist])

            // Stale completion from generation 1 cannot overwrite generation 2 state
            gateway.artistSongCalls[0].result.complete(ProviderCollectionPage(listOf(song("stale-gen-1"))))
            yield()
            assertEquals(listOf(song("gen-2")), coordinator.state.value.providerArtistSongs[artist])
        }
    }

    @Test
    fun scenarioA_visitingThirtyTwoArtistsThenLeavingTriggersZeroCallsOnRuntimeOrAccountReload() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList
            )
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            var nav = SecondaryNavigationState()

            for (index in 1..32) {
                val id = "artist-$index"
                nav = nav.replaceWith(
                    SecondaryDestination.Artist(
                        ArtistDestinationIdentity.Provider("a", id, "Artist $index", null)
                    )
                )
                coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
                yield()
                gateway.artistSongCalls.last().result.complete(ProviderCollectionPage(listOf(song("song-$id"))))
                gateway.artistAlbumCalls.last().result.complete(ProviderCollectionPage(emptyList()))
                yield()
            }
            assertEquals(32, gateway.artistSongCalls.size)
            assertEquals(32, gateway.artistAlbumCalls.size)

            // Leave to MainTabs / Library (no active artist page)
            nav = nav.pop()
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            gateway.artistSongCalls.clear()
            gateway.artistAlbumCalls.clear()

            // Trigger extension runtime reload & recovery
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2, isReloading = true)
            coordinator.invalidateRuntime()
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2, isReloading = false)
            coordinator.reloadRequestedProviderData()
            yield()

            assertEquals(0, gateway.artistSongCalls.size)
            assertEquals(0, gateway.artistAlbumCalls.size)
            assertTrue(coordinator.state.value.providerArtistSongs.isEmpty())
            assertTrue(coordinator.state.value.providerArtistAlbums.isEmpty())

            // Also verify credential / configuration invalidation triggers 0 artist calls
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2, accountContextGeneration = 1)
            coordinator.invalidateProviderLikedSongStates()
            yield()
            assertEquals(0, gateway.artistSongCalls.size)
            assertEquals(0, gateway.artistAlbumCalls.size)
        }
    }

    @Test
    fun scenarioB_stayingOnArtistDetailReloadsOnlyVisibleArtistAndSupportedCapabilities() = runBlocking {
        withTimeout(5_000) {
            // Sub-case B1: Both songs and albums supported; A and B remain in navigation back stack while staying on C
            val gateway = FakeGateway(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList
            )
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            var nav = SecondaryNavigationState()
            for (id in listOf("user-a", "user-b", "user-c")) {
                nav = nav.push(
                    SecondaryDestination.Artist(
                        ArtistDestinationIdentity.Provider("a", id, id, null)
                    )
                )
                coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
                yield()
                gateway.artistSongCalls.last().result.complete(ProviderCollectionPage(listOf(song("initial-$id"))))
                gateway.artistAlbumCalls.last().result.complete(ProviderCollectionPage(emptyList()))
                yield()
            }
            assertEquals(3, nav.entries.size)
            gateway.artistSongCalls.clear()
            gateway.artistAlbumCalls.clear()

            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2, isReloading = true)
            coordinator.invalidateRuntime()
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2, isReloading = false)
            coordinator.reloadRequestedProviderData()
            yield()

            assertEquals(listOf("user-c"), gateway.artistSongCalls.map { it.artistId })
            assertEquals(listOf("user-c"), gateway.artistAlbumCalls.map { it.artistId })
            gateway.artistSongCalls.single().result.complete(ProviderCollectionPage(listOf(song("reloaded-c"))))
            gateway.artistAlbumCalls.single().result.complete(ProviderCollectionPage(emptyList()))
            yield()
            assertEquals(
                listOf(song("reloaded-c")),
                coordinator.state.value.providerArtistSongs[ProviderEntityIdentity("a", "user-c")]
            )
            assertFalse(ProviderEntityIdentity("a", "user-a") in coordinator.state.value.providerArtistSongs)
            assertFalse(ProviderEntityIdentity("a", "user-b") in coordinator.state.value.providerArtistSongs)

            // Sub-case B2: Provider supports only ArtistSongsList -> only songs requested for C, albums marked Unavailable
            val songsOnlyGateway = FakeGateway(AtomicCapabilityId.ArtistSongsList)
            val songsOnlyCoordinator = ProviderLibraryCatalogCoordinator(this, songsOnlyGateway, { _, _, _ -> })
            songsOnlyCoordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            songsOnlyGateway.artistSongCalls.single().result.complete(ProviderCollectionPage(listOf(song("c-1"))))
            yield()
            songsOnlyGateway.artistSongCalls.clear()

            songsOnlyGateway.runtimeState.value = ExtensionRuntimeState(generation = 2)
            songsOnlyCoordinator.invalidateRuntime()
            songsOnlyCoordinator.reloadRequestedProviderData()
            yield()

            assertEquals(listOf("user-c"), songsOnlyGateway.artistSongCalls.map { it.artistId })
            assertEquals(0, songsOnlyGateway.artistAlbumCalls.size)
            assertEquals(
                ProviderCatalogLoadState.Unavailable,
                songsOnlyCoordinator.state.value.providerArtistAlbumLoadStates[ProviderEntityIdentity("a", "user-c")]
            )
            songsOnlyGateway.artistSongCalls.single().result.complete(ProviderCollectionPage(listOf(song("c-2"))))
            yield()
            assertEquals(
                listOf(song("c-2")),
                songsOnlyCoordinator.state.value.providerArtistSongs[ProviderEntityIdentity("a", "user-c")]
            )
        }
    }

    @Test
    fun scenarioC_backStackArtistDoesNotReloadEarlyAndLoadsOnDemandUponReturn() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList
            )
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val userAIdentity = ArtistDestinationIdentity.Provider("a", "user-a", "User A", null)
            val userAKey = ProviderEntityIdentity("a", "user-a")

            // 1. Enter User A
            var nav = SecondaryNavigationState().push(SecondaryDestination.Artist(userAIdentity))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            gateway.artistSongCalls.single().result.complete(ProviderCollectionPage(listOf(song("v1-song"))))
            gateway.artistAlbumCalls.single().result.complete(
                ProviderCollectionPage(listOf(ProviderAlbum(ProviderEntityIdentity("a", "v1-album"), "V1 Album", "User A")))
            )
            yield()

            // 2. Push Settings page on top of User A (User A stays in back stack)
            nav = nav.push(SecondaryDestination.Standard(SecondaryPage.Settings))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            gateway.artistSongCalls.clear()
            gateway.artistAlbumCalls.clear()

            // 3. Invalidate cache & recover runtime while User A is invisible in back stack
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2, isReloading = true)
            coordinator.invalidateRuntime()
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2, isReloading = false)
            coordinator.reloadRequestedProviderData()
            yield()

            assertEquals(0, gateway.artistSongCalls.size)
            assertEquals(0, gateway.artistAlbumCalls.size)
            assertFalse(userAKey in coordinator.state.value.providerArtistSongs)
            assertFalse(userAKey in coordinator.state.value.providerArtistAlbums)

            // 4. Pop back to User A -> loads on demand cleanly without permanent blank or stuck skeleton
            nav = nav.pop()
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            assertEquals(ProviderCatalogLoadState.Loading, coordinator.state.value.providerArtistSongLoadStates[userAKey])
            assertEquals(ProviderCatalogLoadState.Loading, coordinator.state.value.providerArtistAlbumLoadStates[userAKey])
            yield()

            assertEquals(listOf("user-a"), gateway.artistSongCalls.map { it.artistId })
            assertEquals(listOf("user-a"), gateway.artistAlbumCalls.map { it.artistId })
            val v2Album = ProviderAlbum(ProviderEntityIdentity("a", "v2-album"), "V2 Album", "User A")
            gateway.artistSongCalls.single().result.complete(ProviderCollectionPage(listOf(song("v2-song"))))
            gateway.artistAlbumCalls.single().result.complete(ProviderCollectionPage(listOf(v2Album)))
            yield()

            assertEquals(listOf(song("v2-song")), coordinator.state.value.providerArtistSongs[userAKey])
            assertEquals(listOf(v2Album), coordinator.state.value.providerArtistAlbums[userAKey])
            assertEquals(ProviderCatalogLoadState.Loaded, coordinator.state.value.providerArtistSongLoadStates[userAKey])
            assertEquals(ProviderCatalogLoadState.Loaded, coordinator.state.value.providerArtistAlbumLoadStates[userAKey])
        }
    }

    @Test
    fun scenarioD_singleWorkTypePagesReloadOnlyRequiredTypeAndLoadRemainingOnBack() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList
            )
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val artistIdentity = ArtistDestinationIdentity.Provider("a", "user-a", "User A", null)
            val artistKey = ProviderEntityIdentity("a", "user-a")

            // Open Artist detail -> push ArtistSongs
            var nav = SecondaryNavigationState()
                .push(SecondaryDestination.Artist(artistIdentity))
                .push(SecondaryDestination.ArtistSongs(artistIdentity))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            assertEquals(1, gateway.artistSongCalls.size)
            assertEquals(0, gateway.artistAlbumCalls.size)
            gateway.artistSongCalls.single().result.complete(ProviderCollectionPage(listOf(song("s1"))))
            yield()
            gateway.artistSongCalls.clear()

            // Invalidate while staying on ArtistSongs -> reloads ONLY songs (0 album calls)
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2)
            coordinator.invalidateRuntime()
            coordinator.reloadRequestedProviderData()
            yield()
            assertEquals(1, gateway.artistSongCalls.size)
            assertEquals(0, gateway.artistAlbumCalls.size)
            gateway.artistSongCalls.single().result.complete(ProviderCollectionPage(listOf(song("s2"))))
            yield()
            gateway.artistSongCalls.clear()

            // Pop back from ArtistSongs to Artist detail -> reuses loaded songs (0 song calls), loads missing albums (1 album call)
            nav = nav.pop()
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            assertEquals(0, gateway.artistSongCalls.size)
            assertEquals(1, gateway.artistAlbumCalls.size)
            val album1 = ProviderAlbum(ProviderEntityIdentity("a", "al-1"), "Album 1", "User A")
            gateway.artistAlbumCalls.single().result.complete(ProviderCollectionPage(listOf(album1)))
            yield()
            gateway.artistAlbumCalls.clear()

            // Push ArtistAlbums and trigger credential context invalidation -> reloads ONLY albums (0 song calls)
            nav = nav.push(SecondaryDestination.ArtistAlbums(artistIdentity))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            assertEquals(0, gateway.artistSongCalls.size)
            assertEquals(0, gateway.artistAlbumCalls.size)

            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2, accountContextGeneration = 1)
            coordinator.invalidateProviderLikedSongStates()
            yield()
            assertEquals(0, gateway.artistSongCalls.size)
            assertEquals(1, gateway.artistAlbumCalls.size)
            val album2 = ProviderAlbum(ProviderEntityIdentity("a", "al-2"), "Album 2", "User A")
            gateway.artistAlbumCalls.single().result.complete(ProviderCollectionPage(listOf(album2)))
            yield()
            assertEquals(listOf(album2), coordinator.state.value.providerArtistAlbums[artistKey])
            assertFalse(artistKey in coordinator.state.value.providerArtistSongs)
        }
    }

    @Test
    fun scenarioE_concurrencyRecompositionNavigationDuringReloadContinuousReloadsAndAccountIsolation() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList
            )
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val userA = ArtistDestinationIdentity.Provider("a", "user-a", "User A", null)
            val userB = ArtistDestinationIdentity.Provider("a", "user-b", "User B", null)
            val userAKey = ProviderEntityIdentity("a", "user-a")
            val userBKey = ProviderEntityIdentity("a", "user-b")

            // 1. Enter User A; repeated recompositions with identical demand do not duplicate in-flight requests
            var nav = SecondaryNavigationState().push(SecondaryDestination.Artist(userA))
            val demandA1 = activeProviderArtistDemand(nav.currentEntry)
            repeat(5) { coordinator.setActiveProviderArtistDemand(demandA1) }
            yield()
            assertEquals(1, gateway.artistSongCalls.size)
            assertEquals(1, gateway.artistAlbumCalls.size)

            // 2. Rapidly exit and re-enter User A while request is still in-flight -> reuses in-flight request
            nav = nav.pop().push(SecondaryDestination.Artist(userA))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            assertEquals(1, gateway.artistSongCalls.size)
            assertEquals(1, gateway.artistAlbumCalls.size)

            // Fail User A songs -> repeated recomposition on same entry does NOT loop failed request,
            // but leaving and re-entering User A (new entry sessionKey) allows reloading!
            gateway.artistSongCalls[0].result.complete(null)
            gateway.artistAlbumCalls[0].result.complete(ProviderCollectionPage(emptyList()))
            yield()
            assertEquals(ProviderCatalogLoadState.Failed, coordinator.state.value.providerArtistSongLoadStates[userAKey])
            val currentDemandAfterFail = activeProviderArtistDemand(nav.currentEntry)
            repeat(3) { coordinator.setActiveProviderArtistDemand(currentDemandAfterFail) }
            yield()
            assertEquals(1, gateway.artistSongCalls.size)

            nav = nav.pop().push(SecondaryDestination.Artist(userA))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            assertEquals(2, gateway.artistSongCalls.size)
            assertEquals(1, gateway.artistAlbumCalls.size) // Albums were already cached empty!

            // 3. Continuous reloads + switching from User A to User B DURING reload (isReloading = true)
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2, isReloading = true)
            coordinator.invalidateRuntime()
            // Switch to User B while reloading -> does not fire doomed request during reload
            nav = nav.push(SecondaryDestination.Artist(userB))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            assertEquals(2, gateway.artistSongCalls.size)

            // Consecutive reload starts (generation 3) before generation 2 even settled
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 3, isReloading = true)
            coordinator.invalidateRuntime()
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 3, isReloading = false)
            coordinator.reloadRequestedProviderData()
            yield()

            // Only User B is requested under generation 3; User A is NOT requested
            assertEquals(3, gateway.artistSongCalls.size)
            assertEquals("user-b", gateway.artistSongCalls.last().artistId)
            assertEquals(2, gateway.artistAlbumCalls.size)
            assertEquals("user-b", gateway.artistAlbumCalls.last().artistId)

            // Late completion from generation 1 User A cannot pollute generation 3 state
            gateway.artistSongCalls[1].result.complete(ProviderCollectionPage(listOf(song("stale-a"))))
            yield()
            assertFalse(userAKey in coordinator.state.value.providerArtistSongs)

            // 4. Account context change while User B is in-flight under (gen=3, account=0)
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 3, accountContextGeneration = 1)
            coordinator.invalidateProviderLikedSongStates()
            yield()
            assertEquals(4, gateway.artistSongCalls.size)
            assertEquals(3, gateway.artistAlbumCalls.size)

            // Complete new account=1 calls first, then complete old account=0 calls -> old calls ignored
            gateway.artistSongCalls[3].result.complete(ProviderCollectionPage(listOf(song("b-account-1"))))
            gateway.artistAlbumCalls[2].result.complete(ProviderCollectionPage(emptyList()))
            yield()
            gateway.artistSongCalls[2].result.complete(ProviderCollectionPage(listOf(song("stale-b-account-0"))))
            gateway.artistAlbumCalls[1].result.complete(
                ProviderCollectionPage(listOf(ProviderAlbum(ProviderEntityIdentity("a", "stale-al"), "Stale", "User B")))
            )
            yield()

            assertEquals(listOf(song("b-account-1")), coordinator.state.value.providerArtistSongs[userBKey])
            assertEquals(emptyList<ProviderAlbum>(), coordinator.state.value.providerArtistAlbums[userBKey])
        }
    }

    @Test
    fun albumSongsLoadIndependentlyFromCatalogAndArtistPreserveOrderAndRecoverOnlyWhenVisible() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(
                AtomicCapabilityId.AlbumSongsRead,
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList,
                AtomicCapabilityId.CatalogSongsList
            )
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val album1 = ProviderAlbum(ProviderEntityIdentity("a", "ext:album/101"), "Comp One", "Various")
            val album2 = ProviderAlbum(ProviderEntityIdentity("a", "ext:album/202"), "Album Two", "Artist Two")
            val artistA = ArtistDestinationIdentity.Provider("a", "user-a", "User A", null)

            // 1. Open Album 1 directly from Search -> does NOT load catalog songs or artist songs
            var nav = SecondaryNavigationState().push(SecondaryDestination.Album(album1))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            coordinator.setActiveProviderAlbumDemand(activeProviderAlbumDemand(nav.currentEntry))
            yield()

            assertEquals(listOf("ext:album/101"), gateway.albumSongCalls.map { it.albumId })
            assertTrue(gateway.songCalls.isEmpty())
            assertTrue(gateway.artistSongCalls.isEmpty())

            val intro = ProviderSong(ExtensionTrackRef("a", "t-1"), "Intro", "Host Artist")
            val guest = ProviderSong(ExtensionTrackRef("a", "t-2"), "Guest Cut", "Featured Guest")
            val reprise = ProviderSong(ExtensionTrackRef("a", "t-1"), "Intro Reprise", "Host Artist")
            gateway.albumSongCalls.single().result.complete(listOf(intro, guest, reprise))
            yield()

            // Preserves order, multi-artist track, and reprise duplicate; isolated from album 2
            assertEquals(
                listOf(intro, guest, reprise),
                coordinator.state.value.providerAlbumSongs[album1.identity]
            )
            assertFalse(album2.identity in coordinator.state.value.providerAlbumSongs)

            // 2. Opening the same Album 1 from Artist page reuses cache without issuing new album request
            nav = SecondaryNavigationState()
                .push(SecondaryDestination.Artist(artistA))
                .push(SecondaryDestination.Album(album1, parentArtist = artistA))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            coordinator.setActiveProviderAlbumDemand(activeProviderAlbumDemand(nav.currentEntry))
            yield()
            assertEquals(1, gateway.albumSongCalls.size)
            assertTrue(gateway.artistSongCalls.isEmpty())

            // 3. Open Album 2 -> fails -> retry succeeds
            nav = nav.pop().push(SecondaryDestination.Album(album2, parentArtist = artistA))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            coordinator.setActiveProviderAlbumDemand(activeProviderAlbumDemand(nav.currentEntry))
            yield()
            assertEquals(listOf("ext:album/101", "ext:album/202"), gateway.albumSongCalls.map { it.albumId })
            gateway.albumSongCalls[1].result.completeExceptionally(IllegalStateException("album 500"))
            yield()
            assertEquals(
                ProviderCatalogLoadState.Failed,
                coordinator.state.value.providerAlbumSongLoadStates[album2.identity]
            )
            // Album 1 cache remains untouched
            assertEquals(
                listOf(intro, guest, reprise),
                coordinator.state.value.providerAlbumSongs[album1.identity]
            )

            coordinator.retryProviderAlbumSongs("a", "ext:album/202")
            yield()
            assertEquals(3, gateway.albumSongCalls.size)
            assertTrue(gateway.albumSongCalls[2].refresh)
            gateway.albumSongCalls[2].result.complete(listOf(song("al2-song")))
            yield()
            assertEquals(
                listOf(song("al2-song")),
                coordinator.state.value.providerAlbumSongs[album2.identity]
            )

            // 4. Runtime reload while staying on Album 2 reloads ONLY Album 2 (invisible Artist A & Album 1 = 0 calls)
            gateway.albumSongCalls.clear()
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2, isReloading = true)
            coordinator.invalidateRuntime()
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2, isReloading = false)
            coordinator.reloadRequestedProviderData()
            yield()

            assertEquals(listOf("ext:album/202"), gateway.albumSongCalls.map { it.albumId })
            assertTrue(gateway.artistSongCalls.isEmpty())
            assertTrue(gateway.artistAlbumCalls.isEmpty())
            gateway.albumSongCalls.single().result.complete(listOf(song("al2-gen2")))
            yield()
            assertEquals(
                listOf(song("al2-gen2")),
                coordinator.state.value.providerAlbumSongs[album2.identity]
            )

            // 5. Extension without album.songs.read marks Unavailable immediately with 0 calls
            val legacyGateway = FakeGateway(AtomicCapabilityId.SearchAlbumPage)
            val legacyCoordinator = ProviderLibraryCatalogCoordinator(this, legacyGateway, { _, _, _ -> })
            legacyCoordinator.setActiveProviderAlbumDemand(
                ActiveProviderAlbumDemand(album1.identity, sessionKey = 1L)
            )
            yield()
            assertEquals(
                ProviderCatalogLoadState.Unavailable,
                legacyCoordinator.state.value.providerAlbumSongLoadStates[album1.identity]
            )
            assertTrue(legacyGateway.albumSongCalls.isEmpty())
        }
    }

    @Test
    fun artistPublicPlaylistsIsolateUsersStaySeparateFromAccountUserPlaylistsAndRecoverByPageType() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(
                AtomicCapabilityId.UserPlaylistsList,
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList,
                AtomicCapabilityId.ArtistPlaylistsList
            )
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val userA = ArtistDestinationIdentity.Provider("a", "user-a", "User A", null)
            val userB = ArtistDestinationIdentity.Provider("a", "user-b", "User B", null)
            val userAKey = ProviderEntityIdentity("a", "user-a")
            val userBKey = ProviderEntityIdentity("a", "user-b")

            // Load current account user playlists (Library)
            coordinator.loadProviderUserPlaylists("a")
            yield()
            val accountPlaylist = ProviderPlaylist(ProviderEntityIdentity("a", "pl-account"), "My Account Playlist", "Me")
            gateway.userPlaylistCalls.single().complete(listOf(accountPlaylist))
            yield()

            // Visit User A detail -> loads songs, albums, and User A public playlists
            var nav = SecondaryNavigationState().push(SecondaryDestination.Artist(userA))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            val plA = ProviderPlaylist(ProviderEntityIdentity("a", "pl-a"), "User A Public", "User A", songCount = 5)
            gateway.artistSongCalls.single().result.complete(ProviderCollectionPage(emptyList()))
            gateway.artistAlbumCalls.single().result.complete(ProviderCollectionPage(emptyList()))
            gateway.artistPlaylistCalls.single().result.complete(ProviderCollectionPage(listOf(plA)))
            yield()

            // Visit User B detail -> isolated from User A and from account playlists
            nav = nav.push(SecondaryDestination.Artist(userB))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            val plB = ProviderPlaylist(ProviderEntityIdentity("a", "pl-b"), "User B Public", "User B", songCount = 3)
            gateway.artistSongCalls.last().result.complete(ProviderCollectionPage(listOf(song("b-song"))))
            gateway.artistAlbumCalls.last().result.complete(ProviderCollectionPage(emptyList()))
            gateway.artistPlaylistCalls.last().result.complete(ProviderCollectionPage(listOf(plB)))
            yield()

            assertEquals(listOf(accountPlaylist), coordinator.state.value.providerUserPlaylists["a"])
            assertEquals(listOf(plA), coordinator.state.value.providerArtistPlaylists[userAKey])
            assertEquals(listOf(plB), coordinator.state.value.providerArtistPlaylists[userBKey])

            // Push ArtistPlaylists for User B -> credential invalidation reloads ONLY User B playlists (0 song/album calls, 0 User A calls)
            nav = nav.push(SecondaryDestination.ArtistPlaylists(userB))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            gateway.artistSongCalls.clear()
            gateway.artistAlbumCalls.clear()
            gateway.artistPlaylistCalls.clear()

            gateway.runtimeState.value = ExtensionRuntimeState(generation = 1, accountContextGeneration = 1)
            coordinator.invalidateProviderLikedSongStates()
            yield()

            assertTrue(gateway.artistSongCalls.isEmpty())
            assertTrue(gateway.artistAlbumCalls.isEmpty())
            assertEquals(listOf("user-b"), gateway.artistPlaylistCalls.map { it.artistId })

            // Fail User B playlists then retry via retryProviderArtistPlaylists
            gateway.artistPlaylistCalls.single().result.complete(null)
            yield()
            assertEquals(
                ProviderCatalogLoadState.Failed,
                coordinator.state.value.providerArtistPlaylistLoadStates[userBKey]
            )
            coordinator.retryProviderArtistPlaylists("a", "user-b")
            yield()
            assertEquals(2, gateway.artistPlaylistCalls.size)
            assertNull(gateway.artistPlaylistCalls[1].request.cursor)
            assertEquals(DefaultArtistPlaylistsPageSize, gateway.artistPlaylistCalls[1].request.limit)
            gateway.artistPlaylistCalls[1].result.complete(ProviderCollectionPage(listOf(plB)))
            yield()
            assertEquals(listOf(plB), coordinator.state.value.providerArtistPlaylists[userBKey])
            assertEquals(
                ProviderCatalogLoadState.Loaded,
                coordinator.state.value.providerArtistPlaylistLoadStates[userBKey]
            )
            // Account user playlists were not mutated by ArtistPlaylists
            assertEquals(listOf(accountPlaylist), coordinator.state.value.providerUserPlaylists["a"])
        }
    }

    @Test
    fun artistPagination_pageSizesShortPageWithCursorOrderDeduplicationAndExactLimitEnd() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList,
                AtomicCapabilityId.ArtistPlaylistsList
            )
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val artist = ArtistDestinationIdentity.Provider("a", "user-1", "User 1", null)
            val key = ProviderEntityIdentity("a", "user-1")

            var nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()

            assertEquals(50, DefaultArtistSongsPageSize)
            assertEquals(30, DefaultArtistAlbumsPageSize)
            assertEquals(30, DefaultArtistPlaylistsPageSize)
            assertEquals(DefaultArtistSongsPageSize, gateway.artistSongCalls.single().request.limit)
            assertEquals(DefaultArtistAlbumsPageSize, gateway.artistAlbumCalls.single().request.limit)
            assertEquals(DefaultArtistPlaylistsPageSize, gateway.artistPlaylistCalls.single().request.limit)
            assertNull(gateway.artistSongCalls.single().request.cursor)

            // Songs return fewer than limit (10 < 50, reaching preview target 10) WITH padded non-blank cursor;
            // Albums return exact limit (30 == 30) WITH null cursor (already ended!)
            val initialTenSongs = listOf(song("s3"), song("s1"), song("s2")) +
                (6..12).map { song("s$it") }
            gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage(
                    items = initialTenSongs,
                    nextCursor = "  cursor:page-2  "
                )
            )
            val exactLimitAlbums = (1..DefaultArtistAlbumsPageSize).map { index ->
                ProviderAlbum(ProviderEntityIdentity("a", "al-$index"), "Album $index", "User 1")
            }
            gateway.artistAlbumCalls[0].result.complete(
                ProviderCollectionPage(items = exactLimitAlbums, nextCursor = null)
            )
            gateway.artistPlaylistCalls[0].result.complete(
                ProviderCollectionPage(items = emptyList(), nextCursor = "   ")
            )
            yield()

            val songPage1 = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertTrue(songPage1.hasMore)
            assertFalse(songPage1.isEndReached)
            assertEquals("  cursor:page-2  ", songPage1.nextCursor)

            val albumPage1 = coordinator.state.value.providerArtistAlbumPages.getValue(key)
            assertFalse(albumPage1.hasMore)
            assertTrue(albumPage1.isEndReached)
            assertEquals(DefaultArtistAlbumsPageSize, albumPage1.items.size)

            val playlistPage1 = coordinator.state.value.providerArtistPlaylistPages.getValue(key)
            assertTrue(playlistPage1.isTrulyEmpty)
            assertTrue(playlistPage1.isEndReached)

            // Push ArtistAlbums -> exact-limit ended state must NOT request page 2
            nav = nav.push(SecondaryDestination.ArtistAlbums(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            coordinator.loadMoreProviderArtistAlbums("a", "user-1")
            yield()
            assertEquals(1, gateway.artistAlbumCalls.size)

            // Push ArtistSongs -> reuses page 1, deduplicates concurrent loadMore, preserves exact cursor & order
            nav = nav.pop().push(SecondaryDestination.ArtistSongs(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            coordinator.loadMoreProviderArtistSongs("a", "user-1")
            coordinator.loadMoreProviderArtistSongs("a", "user-1")
            coordinator.loadMoreProviderArtistSongs("a", "user-1")
            yield()

            assertEquals(2, gateway.artistSongCalls.size)
            assertEquals("  cursor:page-2  ", gateway.artistSongCalls[1].request.cursor)
            assertTrue(coordinator.state.value.providerArtistSongPages.getValue(key).isLoadingMore)

            gateway.artistSongCalls[1].result.complete(
                ProviderCollectionPage(
                    items = listOf(song("s2"), song("s4"), song("s1"), song("s5")),
                    nextCursor = null
                )
            )
            yield()

            val finalSongs = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertEquals(
                listOf("s3", "s1", "s2") + (6..12).map { "s$it" } + listOf("s4", "s5"),
                finalSongs.items.map { it.id }
            )
            assertTrue(finalSongs.isEndReached)
            assertFalse(finalSongs.hasMore)
            assertFalse(finalSongs.isLoadingMore)
        }
    }

    @Test
    fun artistPagination_appendFailureKeepsLoadedItemsStopsAutoLoopAndManualRetryReusesFailedCursor() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(AtomicCapabilityId.ArtistSongsList)
            val failures = mutableListOf<Throwable>()
            val coordinator = ProviderLibraryCatalogCoordinator(
                scope = this,
                gateway = gateway,
                onFailure = { _, _, error -> failures += error }
            )
            val artist = ArtistDestinationIdentity.Provider("a", "user-1", "User 1", null)
            val key = ProviderEntityIdentity("a", "user-1")

            val nav = SecondaryNavigationState()
                .push(SecondaryDestination.Artist(artist))
                .push(SecondaryDestination.ArtistSongs(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()

            gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage(listOf(song("s1"), song("s2")), nextCursor = "cursor-2")
            )
            yield()

            coordinator.loadMoreProviderArtistSongs("a", "user-1")
            yield()
            gateway.artistSongCalls[1].result.completeExceptionally(IllegalStateException("502 Bad Gateway"))
            yield()

            val failedAppend = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertEquals(listOf("s1", "s2"), failedAppend.items.map { it.id })
            assertEquals("cursor-2", failedAppend.nextCursor)
            assertEquals(ProviderCatalogLoadState.Loaded, failedAppend.initialLoadState)
            assertEquals(ProviderPaginationAppendState.Failed, failedAppend.appendState)
            assertFalse(failedAppend.canAutoLoadMore)
            assertTrue(failedAppend.canManualLoadMore)
            // Must NOT pop up global modal dialog on append failure
            assertTrue(failures.isEmpty())

            // Repeated auto scroll triggers must NOT auto-retry failed cursor
            repeat(4) { coordinator.loadMoreProviderArtistSongs("a", "user-1", manual = false) }
            yield()
            assertEquals(2, gateway.artistSongCalls.size)

            // Manual retry re-requests the exact failed cursor without misclassifying it as a loop
            coordinator.loadMoreProviderArtistSongs("a", "user-1", manual = true)
            yield()
            assertEquals(3, gateway.artistSongCalls.size)
            assertEquals("cursor-2", gateway.artistSongCalls[2].request.cursor)

            gateway.artistSongCalls[2].result.complete(
                ProviderCollectionPage(listOf(song("s3")), nextCursor = "cursor-3")
            )
            yield()

            val recovered = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertEquals(listOf("s1", "s2", "s3"), recovered.items.map { it.id })
            assertEquals("cursor-3", recovered.nextCursor)
            assertEquals(ProviderPaginationAppendState.Idle, recovered.appendState)
            assertTrue(recovered.canAutoLoadMore)
        }
    }

    @Test
    fun artistPagination_duplicateAndCycleCursorsTerminateProtocolWithoutMaskingAsNormalEnd() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistPlaylistsList
            )
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val artist = ArtistDestinationIdentity.Provider("a", "user-1", "User 1", null)
            val key = ProviderEntityIdentity("a", "user-1")

            // Case 1: Immediate duplicate cursor A -> A on Songs
            var nav = SecondaryNavigationState()
                .push(SecondaryDestination.Artist(artist))
                .push(SecondaryDestination.ArtistSongs(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage(listOf(song("s1")), nextCursor = "dup-cursor")
            )
            yield()

            coordinator.loadMoreProviderArtistSongs("a", "user-1")
            yield()
            gateway.artistSongCalls[1].result.complete(
                ProviderCollectionPage(listOf(song("s2")), nextCursor = "dup-cursor")
            )
            yield()

            val terminatedSongs = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertEquals(listOf("s1", "s2"), terminatedSongs.items.map { it.id })
            assertNull(terminatedSongs.nextCursor)
            assertEquals(ProviderPaginationAppendState.TerminatedByInvalidCursor, terminatedSongs.appendState)
            assertTrue(terminatedSongs.hasProtocolError)
            assertFalse(terminatedSongs.hasMore)
            assertFalse(terminatedSongs.isEndReached)
            assertFalse(terminatedSongs.isTrulyEmpty)

            coordinator.loadMoreProviderArtistSongs("a", "user-1", manual = false)
            coordinator.loadMoreProviderArtistSongs("a", "user-1", manual = true)
            yield()
            assertEquals(2, gateway.artistSongCalls.size)

            // Case 2: Cycle cursor A -> B -> A on Playlists
            nav = nav.pop().push(SecondaryDestination.ArtistPlaylists(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            val pl1 = ProviderPlaylist(ProviderEntityIdentity("a", "p1"), "P1")
            val pl2 = ProviderPlaylist(ProviderEntityIdentity("a", "p2"), "P2")
            val pl3 = ProviderPlaylist(ProviderEntityIdentity("a", "p3"), "P3")
            gateway.artistPlaylistCalls[0].result.complete(ProviderCollectionPage(listOf(pl1), nextCursor = "cur-a"))
            yield()

            coordinator.loadMoreProviderArtistPlaylists("a", "user-1")
            yield()
            gateway.artistPlaylistCalls[1].result.complete(ProviderCollectionPage(listOf(pl2), nextCursor = "cur-b"))
            yield()

            coordinator.loadMoreProviderArtistPlaylists("a", "user-1")
            yield()
            gateway.artistPlaylistCalls[2].result.complete(ProviderCollectionPage(listOf(pl3), nextCursor = "cur-a"))
            yield()

            val cycledPlaylists = coordinator.state.value.providerArtistPlaylistPages.getValue(key)
            assertEquals(listOf(pl1, pl2, pl3), cycledPlaylists.items)
            assertNull(cycledPlaylists.nextCursor)
            assertEquals(ProviderPaginationAppendState.TerminatedByInvalidCursor, cycledPlaylists.appendState)
            assertFalse(cycledPlaylists.isEndReached)
        }
    }

    @Test
    fun artistPagination_consecutiveEmptyAndDuplicatePagesAutoFollowAtMostTwicePauseAndContinueManually() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(AtomicCapabilityId.ArtistSongsList)
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val artist = ArtistDestinationIdentity.Provider("a", "user-empty", "User Empty", null)
            val key = ProviderEntityIdentity("a", "user-empty")

            var nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()

            // Initial call (cursor = null) -> empty + c1 -> auto-follow 1 (c1) -> empty + c2 -> auto-follow 2 (c2) -> empty + c3
            assertEquals(1, gateway.artistSongCalls.size)
            assertNull(gateway.artistSongCalls[0].request.cursor)
            gateway.artistSongCalls[0].result.complete(ProviderCollectionPage(emptyList(), nextCursor = "c1"))
            yield()

            assertEquals(2, gateway.artistSongCalls.size)
            assertEquals("c1", gateway.artistSongCalls[1].request.cursor)
            gateway.artistSongCalls[1].result.complete(ProviderCollectionPage(emptyList(), nextCursor = "c2"))
            yield()

            assertEquals(3, gateway.artistSongCalls.size)
            assertEquals("c2", gateway.artistSongCalls[2].request.cursor)
            gateway.artistSongCalls[2].result.complete(ProviderCollectionPage(emptyList(), nextCursor = "c3"))
            yield()

            // Must stop after 2 auto-follows (3 total calls) and pause with c3 preserved
            assertEquals(3, gateway.artistSongCalls.size)
            val pausedInitial = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertTrue(pausedInitial.items.isEmpty())
            assertEquals("c3", pausedInitial.nextCursor)
            assertEquals(ProviderPaginationAppendState.PausedAfterEmptyPages, pausedInitial.appendState)
            assertFalse(pausedInitial.isTrulyEmpty)
            assertFalse(pausedInitial.isEndReached)
            assertFalse(pausedInitial.canAutoLoadMore)
            assertTrue(pausedInitial.canManualLoadMore)

            // Entering ArtistSongs does NOT auto-request while paused; manual continue resumes from c3
            nav = nav.push(SecondaryDestination.ArtistSongs(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            coordinator.loadMoreProviderArtistSongs("a", "user-empty", manual = false)
            yield()
            assertEquals(3, gateway.artistSongCalls.size)

            coordinator.loadMoreProviderArtistSongs("a", "user-empty", manual = true)
            yield()
            assertEquals(4, gateway.artistSongCalls.size)
            assertEquals("c3", gateway.artistSongCalls[3].request.cursor)
            gateway.artistSongCalls[3].result.complete(
                ProviderCollectionPage(listOf(song("finally-1")), nextCursor = "c4")
            )
            yield()

            val afterManual = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertEquals(listOf("finally-1"), afterManual.items.map { it.id })
            assertEquals("c4", afterManual.nextCursor)
            assertEquals(ProviderPaginationAppendState.Idle, afterManual.appendState)
            assertTrue(afterManual.canAutoLoadMore)

            // Append with all-duplicate items ALSO obeys the 2-auto-follow cap
            coordinator.loadMoreProviderArtistSongs("a", "user-empty", manual = false)
            yield()
            gateway.artistSongCalls[4].result.complete(
                ProviderCollectionPage(listOf(song("finally-1")), nextCursor = "c5")
            )
            yield()
            gateway.artistSongCalls[5].result.complete(
                ProviderCollectionPage(emptyList(), nextCursor = "c6")
            )
            yield()
            gateway.artistSongCalls[6].result.complete(
                ProviderCollectionPage(listOf(song("finally-1")), nextCursor = "c7")
            )
            yield()

            assertEquals(7, gateway.artistSongCalls.size)
            val pausedDuplicateAppend = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertEquals(listOf("finally-1"), pausedDuplicateAppend.items.map { it.id })
            assertEquals("c7", pausedDuplicateAppend.nextCursor)
            assertEquals(ProviderPaginationAppendState.PausedAfterEmptyPages, pausedDuplicateAppend.appendState)
        }
    }

    @Test
    fun artistPagination_overviewAndInvisiblePagesBlockAppendAndStopEmptyFollowsAndGenerationsIsolateLateAppends() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(AtomicCapabilityId.ArtistSongsList)
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val artist = ArtistDestinationIdentity.Provider("a", "user-nav", "User Nav", null)
            val key = ProviderEntityIdentity("a", "user-nav")

            // 1. Leave artist page while empty page 1 is in-flight -> commits c1 without background auto-follow
            var nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            nav = nav.pop()
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            gateway.artistSongCalls[0].result.complete(ProviderCollectionPage(emptyList(), nextCursor = "c1"))
            yield()
            assertEquals(1, gateway.artistSongCalls.size)
            assertEquals("c1", coordinator.state.value.providerArtistSongPages.getValue(key).nextCursor)

            // Re-entering Artist resumes from c1 instead of re-fetching null
            nav = nav.push(SecondaryDestination.Artist(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            assertEquals(2, gateway.artistSongCalls.size)
            assertEquals("c1", gateway.artistSongCalls[1].request.cursor)
            gateway.artistSongCalls[1].result.complete(
                ProviderCollectionPage(
                    items = (1..DefaultArtistSongsPreviewCount).map { song("s$it") },
                    nextCursor = "c2"
                )
            )
            yield()

            // 2. Overview page (All) refuses auto loadMore once preview target items exist
            coordinator.loadMoreProviderArtistSongs("a", "user-nav")
            yield()
            assertEquals(2, gateway.artistSongCalls.size)

            // 3. Enter ArtistSongs -> start in-flight append c2 -> account context changes -> stale append ignored
            nav = nav.push(SecondaryDestination.ArtistSongs(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            coordinator.loadMoreProviderArtistSongs("a", "user-nav")
            yield()
            assertEquals(3, gateway.artistSongCalls.size)
            assertEquals("c2", gateway.artistSongCalls[2].request.cursor)

            gateway.runtimeState.value = ExtensionRuntimeState(generation = 1, accountContextGeneration = 1)
            coordinator.invalidateProviderLikedSongStates()
            yield()
            assertEquals(4, gateway.artistSongCalls.size)
            assertNull(gateway.artistSongCalls[3].request.cursor)

            // Late append from account=0 completes first -> must be ignored
            gateway.artistSongCalls[2].result.complete(
                ProviderCollectionPage(listOf(song("stale-append")), nextCursor = "stale-c3")
            )
            yield()
            assertNull(coordinator.state.value.providerArtistSongPages[key]?.nextCursor)

            gateway.artistSongCalls[3].result.complete(
                ProviderCollectionPage(listOf(song("fresh-account-song")), nextCursor = null)
            )
            yield()
            assertEquals(
                listOf("fresh-account-song"),
                coordinator.state.value.providerArtistSongs[key]?.map { it.id }
            )
        }
    }

    @Test
    fun `switching between artist overview, full collection pages and detail pages reuses loaded paginated data without duplicate requests`() {
        runBlocking {
            val gateway = FakeGateway(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList
            )
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val key = ProviderEntityIdentity("a", "artist-nav")

            // 1. Enter Artist overview -> loads page 1 of songs & albums
            coordinator.setActiveProviderArtistDemand(
                ActiveProviderArtistDemand(key, ProviderArtistWorkRequirement.All)
            )
            yield()
            assertEquals(1, gateway.artistSongCalls.size)
            assertEquals(1, gateway.artistAlbumCalls.size)
            gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage((1..20).map { song("s-$it") }, nextCursor = "songs-p2")
            )
            gateway.artistAlbumCalls[0].result.complete(
                ProviderCollectionPage(
                    (1..12).map { ProviderAlbum(ProviderEntityIdentity("a", "alb-$it"), "Album $it", "artist") },
                    nextCursor = "albums-p2"
                )
            )
            yield()

            // 2. Open ArtistSongsPage -> reuses page 1 without new request, then loads page 2
            coordinator.setActiveProviderArtistDemand(
                ActiveProviderArtistDemand(key, ProviderArtistWorkRequirement.SongsOnly)
            )
            yield()
            assertEquals(1, gateway.artistSongCalls.size)

            coordinator.loadMoreProviderArtistSongs("a", "artist-nav", manual = false)
            yield()
            assertEquals(2, gateway.artistSongCalls.size)
            assertEquals("songs-p2", gateway.artistSongCalls[1].request.cursor)
            gateway.artistSongCalls[1].result.complete(
                ProviderCollectionPage((21..35).map { song("s-$it") }, nextCursor = "songs-p3")
            )
            yield()
            assertEquals(35, coordinator.state.value.providerArtistSongPages.getValue(key).items.size)

            // 3. Navigate back to Artist overview and re-enter ArtistSongsPage -> reuses all 35 songs & cursor
            coordinator.setActiveProviderArtistDemand(
                ActiveProviderArtistDemand(key, ProviderArtistWorkRequirement.All)
            )
            yield()
            coordinator.setActiveProviderArtistDemand(
                ActiveProviderArtistDemand(key, ProviderArtistWorkRequirement.SongsOnly)
            )
            yield()
            assertEquals(2, gateway.artistSongCalls.size)
            val reusedSongPage = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertEquals(35, reusedSongPage.items.size)
            assertEquals("songs-p3", reusedSongPage.nextCursor)

            // 4. Open ArtistAlbumsPage -> load page 2 -> open Album detail (artist demand = null) -> back to ArtistAlbumsPage
            coordinator.setActiveProviderArtistDemand(
                ActiveProviderArtistDemand(key, ProviderArtistWorkRequirement.AlbumsOnly)
            )
            yield()
            assertEquals(1, gateway.artistAlbumCalls.size)
            coordinator.loadMoreProviderArtistAlbums("a", "artist-nav", manual = false)
            yield()
            assertEquals(2, gateway.artistAlbumCalls.size)
            gateway.artistAlbumCalls[1].result.complete(
                ProviderCollectionPage(
                    (13..18).map { ProviderAlbum(ProviderEntityIdentity("a", "alb-$it"), "Album $it", "artist") },
                    nextCursor = null
                )
            )
            yield()

            coordinator.setActiveProviderArtistDemand(null)
            yield()
            coordinator.setActiveProviderArtistDemand(
                ActiveProviderArtistDemand(key, ProviderArtistWorkRequirement.AlbumsOnly)
            )
            yield()
            assertEquals(2, gateway.artistAlbumCalls.size)
            val reusedAlbumPage = coordinator.state.value.providerArtistAlbumPages.getValue(key)
            assertEquals(18, reusedAlbumPage.items.size)
            assertTrue(reusedAlbumPage.isEndReached)
        }
    }

    @Test
    fun `pagination failure log redacts urls cursors and credentials`() {
        val failure = formatArtistPaginationFailure(
            stage = "coordinator",
            providerId = "soundcloud.music",
            collectionKind = "artist-songs",
            requestedLimit = DefaultArtistSongsPageSize,
            isFirstPage = true,
            errorType = "EvaluationFailedException",
            message = "Failed GET https://api-v2.soundcloud.com/users/7/tracks?client_id=secret123&cursor=tok999 token=bearer_xyz",
            totalLoadedCount = 0,
            hasNext = false,
            stateLabel = "Failed/Idle"
        )
        assertTrue(failure.startsWith("artist.pagination.failed stage=coordinator"))
        assertTrue(failure.contains("errorType=EvaluationFailedException"))
        assertFalse(failure.contains("https://"))
        assertFalse(failure.contains("secret123"))
        assertFalse(failure.contains("tok999"))
        assertFalse(failure.contains("bearer_xyz"))
    }

    @Test
    fun `foreign runtime CancellationException transitions active session to Failed instead of stranding Loading or faking empty page`() {
        runBlocking {
            val gateway = FakeGateway(AtomicCapabilityId.ArtistSongsList)
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val key = ProviderEntityIdentity("a", "soundcloud:users:7")

            coordinator.setActiveProviderArtistDemand(
                ActiveProviderArtistDemand(key, ProviderArtistWorkRequirement.SongsOnly)
            )
            yield()
            assertEquals(1, gateway.artistSongCalls.size)

            // Simulate foreign CancellationException thrown by ExtensionRuntimeLifecycle while coordinator scope stays active
            gateway.artistSongCalls[0].result.completeExceptionally(
                CancellationException("Extension runtime cancelled request")
            )
            yield()

            val failedPage = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertEquals(ProviderCatalogLoadState.Failed, failedPage.initialLoadState)
            assertFalse(failedPage.isTrulyEmpty)

            // Manual retry recovers cleanly
            coordinator.retryProviderArtistSongs("a", "soundcloud:users:7")
            yield()
            assertEquals(2, gateway.artistSongCalls.size)
            gateway.artistSongCalls[1].result.complete(
                ProviderCollectionPage(listOf(song("recovered-1")), nextCursor = null)
            )
            yield()

            val recoveredPage = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertEquals(ProviderCatalogLoadState.Loaded, recoveredPage.initialLoadState)
            assertEquals(listOf("recovered-1"), recoveredPage.items.map { it.id })
        }
    }

    @Test
    fun artistPreviewTopUp_stopsOnFirstPageAtTargetAndReusesAllCachedItemsInFullList() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList,
                AtomicCapabilityId.ArtistPlaylistsList
            )
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val artist = ArtistDestinationIdentity.Provider("a", "user-target-1", "Artist Target 1", null)
            val key = ProviderEntityIdentity("a", "user-target-1")

            var nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()

            // Songs Page 1 already reaches >= 10 (14 songs), Albums >= 6 (8 albums), Playlists == 6
            gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage((1..14).map { song("s-$it") }, nextCursor = "songs-p2")
            )
            gateway.artistAlbumCalls[0].result.complete(
                ProviderCollectionPage(
                    (1..8).map { ProviderAlbum(ProviderEntityIdentity("a", "al-$it"), "Album $it", "Artist") },
                    nextCursor = "albums-p2"
                )
            )
            gateway.artistPlaylistCalls[0].result.complete(
                ProviderCollectionPage(
                    (1..DefaultArtistPlaylistsPreviewCount).map {
                        ProviderPlaylist(ProviderEntityIdentity("a", "pl-$it"), "Playlist $it")
                    },
                    nextCursor = "playlists-p2"
                )
            )
            yield()

            // Must stop immediately at 1 page each without initiating preview top-up
            assertEquals(1, gateway.artistSongCalls.size)
            assertEquals(1, gateway.artistAlbumCalls.size)
            assertEquals(1, gateway.artistPlaylistCalls.size)

            val songsState = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertEquals(14, songsState.items.size)
            assertEquals("songs-p2", songsState.nextCursor)
            assertEquals(ProviderCatalogLoadState.Loaded, songsState.initialLoadState)
            assertEquals(ProviderPaginationAppendState.Idle, songsState.appendState)

            // Entering full list reuses all 14 cached songs & cursor without duplicate initial request,
            // and scroll-to-bottom loadMore continues from "songs-p2"
            nav = nav.push(SecondaryDestination.ArtistSongs(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            assertEquals(1, gateway.artistSongCalls.size)

            coordinator.loadMoreProviderArtistSongs("a", "user-target-1", manual = false)
            yield()
            assertEquals(2, gateway.artistSongCalls.size)
            assertEquals("songs-p2", gateway.artistSongCalls[1].request.cursor)
            gateway.artistSongCalls[1].result.complete(
                ProviderCollectionPage((15..18).map { song("s-$it") }, nextCursor = null)
            )
            yield()
            assertEquals(18, coordinator.state.value.providerArtistSongPages.getValue(key).items.size)
            assertTrue(coordinator.state.value.providerArtistSongPages.getValue(key).isEndReached)
        }
    }

    @Test
    fun artistPreviewTopUp_progressivelyCommitsItemsAndStopsAtPageTwoOncePreviewTargetReached() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList
            )
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val artist = ArtistDestinationIdentity.Provider("a", "user-prog", "Artist Prog", null)
            val key = ProviderEntityIdentity("a", "user-prog")

            val nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()

            // Songs Page 1 returns only 2 songs (< 10) WITH nextCursor -> immediately visible in state while Page 2 loads!
            gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage(listOf(song("s1"), song("s2")), nextCursor = "s-c2")
            )
            // Albums Page 1 returns 2 albums (< 6) WITH nextCursor
            gateway.artistAlbumCalls[0].result.complete(
                ProviderCollectionPage(
                    (1..2).map { ProviderAlbum(ProviderEntityIdentity("a", "al-$it"), "Album $it", "Artist") },
                    nextCursor = "al-c2"
                )
            )
            yield()

            val progressiveSongs = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertEquals(listOf("s1", "s2"), progressiveSongs.items.map { it.id })
            assertEquals(ProviderCatalogLoadState.Loaded, progressiveSongs.initialLoadState)
            assertEquals(ProviderPaginationAppendState.Loading, progressiveSongs.appendState)
            assertEquals(2, gateway.artistSongCalls.size)
            assertEquals("s-c2", gateway.artistSongCalls[1].request.cursor)
            assertEquals(2, gateway.artistAlbumCalls.size)
            assertEquals("al-c2", gateway.artistAlbumCalls[1].request.cursor)

            // Songs Page 2 adds 9 songs -> total 11 >= 10 (with s-c3 still available!) -> stops at 2 pages (does NOT use 3rd page budget)
            gateway.artistSongCalls[1].result.complete(
                ProviderCollectionPage((3..11).map { song("s$it") }, nextCursor = "s-c3")
            )
            // Albums Page 2 adds 4 albums -> total 6 == 6 (with al-c3 still available!) -> stops at 2 pages
            gateway.artistAlbumCalls[1].result.complete(
                ProviderCollectionPage(
                    (3..6).map { ProviderAlbum(ProviderEntityIdentity("a", "al-$it"), "Album $it", "Artist") },
                    nextCursor = "al-c3"
                )
            )
            yield()

            assertEquals(2, gateway.artistSongCalls.size)
            assertEquals(2, gateway.artistAlbumCalls.size)

            val settledSongs = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertEquals(11, settledSongs.items.size)
            assertEquals("s-c3", settledSongs.nextCursor)
            assertEquals(ProviderCatalogLoadState.Loaded, settledSongs.initialLoadState)
            assertEquals(ProviderPaginationAppendState.Idle, settledSongs.appendState)

            val settledAlbums = coordinator.state.value.providerArtistAlbumPages.getValue(key)
            assertEquals(DefaultArtistAlbumsPreviewCount, settledAlbums.items.size)
            assertEquals("al-c3", settledAlbums.nextCursor)
            assertEquals(ProviderPaginationAppendState.Idle, settledAlbums.appendState)
        }
    }

    @Test
    fun artistPreviewTopUp_sharedThreePageBudgetDistinguishesPartialLoadedIdleFromZeroValidPausedAndCountsOnlyDeduplicatedOwnedEntities() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList,
                AtomicCapabilityId.ArtistPlaylistsList
            )
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val artist = ArtistDestinationIdentity.Provider("a", "user-budget", "Artist Budget", null)
            val key = ProviderEntityIdentity("a", "user-budget")

            val nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()

            // 1. Songs: all 3 pages add small counts (2 + 3 + 2 = 7 < 10) + nextCursor -> stops after 3 pages in Loaded / Idle (Situation B)
            gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage(listOf(song("s1"), song("s2")), nextCursor = "s-c2")
            )
            // 2. Albums: 3 pages yield 0 valid owned items (foreign provider items rejected by Host ownership check!) + nextCursor
            //    -> enters PausedAfterEmptyPages (Situation C)
            val foreignAlbum = ProviderAlbum(ProviderEntityIdentity("foreign-provider", "al-foreign"), "Foreign", "Other")
            gateway.artistAlbumCalls[0].result.complete(
                ProviderCollectionPage(listOf(foreignAlbum), nextCursor = "al-c2")
            )
            // 3. Playlists: Page 1 = 0 items, Page 2 = 1 item (+ 10 foreign items), Page 3 = 2 new items (+ duplicate p1)
            //    -> shares the SAME 2-auto-follow budget (3 total pages), counts ONLY valid owned deduplicated items (3 < 6),
            //    and stops in Loaded / Idle (NOT PausedAfterEmptyPages, and does NOT reset budget when Page 2 added 1 item!)
            gateway.artistPlaylistCalls[0].result.complete(
                ProviderCollectionPage(emptyList(), nextCursor = "pl-c2")
            )
            yield()

            gateway.artistSongCalls[1].result.complete(
                ProviderCollectionPage(listOf(song("s3"), song("s4"), song("s5")), nextCursor = "s-c3")
            )
            gateway.artistAlbumCalls[1].result.complete(
                ProviderCollectionPage(emptyList(), nextCursor = "al-c3")
            )
            val foreignPlaylists = (1..10).map {
                ProviderPlaylist(ProviderEntityIdentity("foreign-provider", "fp-$it"), "Foreign $it")
            }
            val p1 = ProviderPlaylist(ProviderEntityIdentity("a", "p1"), "Playlist 1")
            val p2 = ProviderPlaylist(ProviderEntityIdentity("a", "p2"), "Playlist 2")
            val p3 = ProviderPlaylist(ProviderEntityIdentity("a", "p3"), "Playlist 3")
            gateway.artistPlaylistCalls[1].result.complete(
                ProviderCollectionPage(listOf(p1) + foreignPlaylists, nextCursor = "pl-c3")
            )
            yield()

            // Verify progressive state after Page 2: Songs has 5, Playlists has 1 (foreign items excluded!)
            assertEquals(5, coordinator.state.value.providerArtistSongPages.getValue(key).items.size)
            assertEquals(listOf(p1), coordinator.state.value.providerArtistPlaylistPages.getValue(key).items)
            assertEquals(3, gateway.artistSongCalls.size)
            assertEquals(3, gateway.artistAlbumCalls.size)
            assertEquals(3, gateway.artistPlaylistCalls.size)

            gateway.artistSongCalls[2].result.complete(
                ProviderCollectionPage(listOf(song("s6"), song("s7")), nextCursor = "s-c4")
            )
            gateway.artistAlbumCalls[2].result.complete(
                ProviderCollectionPage(listOf(foreignAlbum), nextCursor = "al-c4")
            )
            gateway.artistPlaylistCalls[2].result.complete(
                ProviderCollectionPage(listOf(p1, p2, p3), nextCursor = "pl-c4")
            )
            yield()

            // Budget exhausted at 1 + 2 = 3 pages each
            assertEquals(3, gateway.artistSongCalls.size)
            assertEquals(3, gateway.artistAlbumCalls.size)
            assertEquals(3, gateway.artistPlaylistCalls.size)

            val finalSongs = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertEquals(7, finalSongs.items.size)
            assertEquals("s-c4", finalSongs.nextCursor)
            assertEquals(ProviderCatalogLoadState.Loaded, finalSongs.initialLoadState)
            assertEquals(ProviderPaginationAppendState.Idle, finalSongs.appendState)
            assertTrue(finalSongs.hasMore)

            val finalAlbums = coordinator.state.value.providerArtistAlbumPages.getValue(key)
            assertTrue(finalAlbums.items.isEmpty())
            assertEquals("al-c4", finalAlbums.nextCursor)
            assertEquals(ProviderCatalogLoadState.Loaded, finalAlbums.initialLoadState)
            assertEquals(ProviderPaginationAppendState.PausedAfterEmptyPages, finalAlbums.appendState)
            assertTrue(finalAlbums.canManualLoadMore)

            val finalPlaylists = coordinator.state.value.providerArtistPlaylistPages.getValue(key)
            assertEquals(listOf(p1, p2, p3), finalPlaylists.items)
            assertEquals("pl-c4", finalPlaylists.nextCursor)
            assertEquals(ProviderCatalogLoadState.Loaded, finalPlaylists.initialLoadState)
            assertEquals(ProviderPaginationAppendState.Idle, finalPlaylists.appendState)
            assertTrue(finalPlaylists.hasMore)
        }
    }

    @Test
    fun artistPreviewTopUp_handlesMidTopUpNormalEndFailureAndDuplicateOrCyclicCursors() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList,
                AtomicCapabilityId.ArtistPlaylistsList
            )
            val modalFailures = mutableListOf<Throwable>()
            val coordinator = ProviderLibraryCatalogCoordinator(
                scope = this,
                gateway = gateway,
                onFailure = { _, _, error -> modalFailures += error }
            )
            val artist = ArtistDestinationIdentity.Provider("a", "user-term", "Artist Term", null)
            val key = ProviderEntityIdentity("a", "user-term")

            var nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()

            // 1. Songs: Page 1 = 3 songs + "s-c2", Page 2 = 2 songs + null -> normal end at 5 songs (Situation D)
            gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage((1..3).map { song("s$it") }, nextCursor = "s-c2")
            )
            // 2. Albums: Page 1 = 2 albums + "al-c2", Page 2 throws network error -> preserves 2 albums & failed cursor "al-c2" (Situation E)
            val al1 = ProviderAlbum(ProviderEntityIdentity("a", "al1"), "Album 1", "Artist")
            val al2 = ProviderAlbum(ProviderEntityIdentity("a", "al2"), "Album 2", "Artist")
            gateway.artistAlbumCalls[0].result.complete(
                ProviderCollectionPage(listOf(al1, al2), nextCursor = "al-c2")
            )
            // 3. Playlists: Page 1 = 1 playlist + "pl-c1", Page 2 = 1 playlist + "pl-c2", Page 3 returns cyclic "pl-c1"
            //    -> terminates immediately with TerminatedByInvalidCursor (Situation F)
            val pl1 = ProviderPlaylist(ProviderEntityIdentity("a", "pl1"), "PL 1")
            val pl2 = ProviderPlaylist(ProviderEntityIdentity("a", "pl2"), "PL 2")
            val pl3 = ProviderPlaylist(ProviderEntityIdentity("a", "pl3"), "PL 3")
            gateway.artistPlaylistCalls[0].result.complete(
                ProviderCollectionPage(listOf(pl1), nextCursor = "pl-c1")
            )
            yield()

            gateway.artistSongCalls[1].result.complete(
                ProviderCollectionPage(listOf(song("s4"), song("s5")), nextCursor = null)
            )
            gateway.artistAlbumCalls[1].result.completeExceptionally(IllegalStateException("HTTP 503"))
            gateway.artistPlaylistCalls[1].result.complete(
                ProviderCollectionPage(listOf(pl2), nextCursor = "pl-c2")
            )
            yield()

            gateway.artistPlaylistCalls[2].result.complete(
                ProviderCollectionPage(listOf(pl3), nextCursor = "pl-c1")
            )
            yield()

            // Situation D: Songs ended normally at 5 items after 2 requests
            assertEquals(2, gateway.artistSongCalls.size)
            val endedSongs = coordinator.state.value.providerArtistSongPages.getValue(key)
            assertEquals(5, endedSongs.items.size)
            assertNull(endedSongs.nextCursor)
            assertTrue(endedSongs.isEndReached)
            assertFalse(endedSongs.hasMore)

            // Situation E: Albums preserved al1, al2 + failed cursor "al-c2", hasMore = true keeps "查看更多" visible on Artist Home!
            assertEquals(2, gateway.artistAlbumCalls.size)
            assertTrue(modalFailures.isEmpty())
            val failedTopUpAlbums = coordinator.state.value.providerArtistAlbumPages.getValue(key)
            assertEquals(listOf(al1, al2), failedTopUpAlbums.items)
            assertEquals("al-c2", failedTopUpAlbums.nextCursor)
            assertEquals(ProviderCatalogLoadState.Loaded, failedTopUpAlbums.initialLoadState)
            assertEquals(ProviderPaginationAppendState.Failed, failedTopUpAlbums.appendState)
            assertTrue(failedTopUpAlbums.hasMore)
            assertFalse(failedTopUpAlbums.canAutoLoadMore)
            assertTrue(failedTopUpAlbums.canManualLoadMore)

            // Entering full album list does NOT auto-loop failed cursor, and manual retry recovers from "al-c2"
            nav = nav.push(SecondaryDestination.ArtistAlbums(artist))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            coordinator.loadMoreProviderArtistAlbums("a", "user-term", manual = false)
            yield()
            assertEquals(2, gateway.artistAlbumCalls.size)

            coordinator.loadMoreProviderArtistAlbums("a", "user-term", manual = true)
            yield()
            assertEquals(3, gateway.artistAlbumCalls.size)
            assertEquals("al-c2", gateway.artistAlbumCalls[2].request.cursor)
            val al3 = ProviderAlbum(ProviderEntityIdentity("a", "al3"), "Album 3", "Artist")
            gateway.artistAlbumCalls[2].result.complete(ProviderCollectionPage(listOf(al3), nextCursor = null))
            yield()
            assertEquals(listOf(al1, al2, al3), coordinator.state.value.providerArtistAlbumPages.getValue(key).items)

            // Situation F: Playlists terminated by cyclic cursor "pl-c1", preserving pl1..pl3
            assertEquals(3, gateway.artistPlaylistCalls.size)
            val cycledPlaylists = coordinator.state.value.providerArtistPlaylistPages.getValue(key)
            assertEquals(listOf(pl1, pl2, pl3), cycledPlaylists.items)
            assertNull(cycledPlaylists.nextCursor)
            assertEquals(ProviderPaginationAppendState.TerminatedByInvalidCursor, cycledPlaylists.appendState)
            assertTrue(cycledPlaylists.hasProtocolError)
        }
    }

    @Test
    fun artistPreviewTopUp_stopsOnArtistExitDiscardsStaleGenerationsAndNeverRestartsOnRecompositionOrReturn() = runBlocking {
        withTimeout(5_000) {
            val gateway = FakeGateway(AtomicCapabilityId.ArtistSongsList)
            val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
            val artistA = ArtistDestinationIdentity.Provider("a", "artist-a", "Artist A", null)
            val artistB = ArtistDestinationIdentity.Provider("a", "artist-b", "Artist B", null)
            val keyA = ProviderEntityIdentity("a", "artist-a")
            val keyB = ProviderEntityIdentity("a", "artist-b")

            // 1. Enter Artist A; duplicate active-demand syncs (recomposition) during top-up do NOT duplicate requests or reset budget
            var nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artistA))
            val demandA = activeProviderArtistDemand(nav.currentEntry)
            repeat(4) { coordinator.setActiveProviderArtistDemand(demandA) }
            yield()
            assertEquals(1, gateway.artistSongCalls.size)

            gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage(listOf(song("a1"), song("a2")), nextCursor = "a-c2")
            )
            yield()
            assertEquals(2, gateway.artistSongCalls.size)
            repeat(4) { coordinator.setActiveProviderArtistDemand(demandA) }
            yield()
            assertEquals(2, gateway.artistSongCalls.size)

            // 2. Leave Artist A (switch to Artist B) while Artist A Page 2 ("a-c2") is in-flight
            nav = nav.push(SecondaryDestination.Artist(artistB))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            assertEquals(3, gateway.artistSongCalls.size)
            assertEquals("artist-b", gateway.artistSongCalls[2].artistId)

            // Artist A Page 2 completes with 2 more songs (total 4 < 10) + "a-c3" -> commits to A cache, MUST NOT request "a-c3"!
            gateway.artistSongCalls[1].result.complete(
                ProviderCollectionPage(listOf(song("a3"), song("a4")), nextCursor = "a-c3")
            )
            yield()
            assertEquals(3, gateway.artistSongCalls.size)
            assertEquals(4, coordinator.state.value.providerArtistSongPages.getValue(keyA).items.size)
            assertEquals("a-c3", coordinator.state.value.providerArtistSongPages.getValue(keyA).nextCursor)

            // Complete Artist B across 3 pages (2 + 2 + 2 = 6 < 10) + "b-c4" to exhaust B's budget
            gateway.artistSongCalls[2].result.complete(
                ProviderCollectionPage(listOf(song("b1"), song("b2")), nextCursor = "b-c2")
            )
            yield()
            gateway.artistSongCalls[3].result.complete(
                ProviderCollectionPage(listOf(song("b3"), song("b4")), nextCursor = "b-c3")
            )
            yield()
            gateway.artistSongCalls[4].result.complete(
                ProviderCollectionPage(listOf(song("b5"), song("b6")), nextCursor = "b-c4")
            )
            yield()
            assertEquals(5, gateway.artistSongCalls.size)
            assertEquals(6, coordinator.state.value.providerArtistSongPages.getValue(keyB).items.size)

            // Duplicate active-demand syncs on Artist B after budget exhaustion do NOT trigger Page 4
            val demandB = activeProviderArtistDemand(nav.currentEntry)
            repeat(3) { coordinator.setActiveProviderArtistDemand(demandB) }
            yield()
            assertEquals(5, gateway.artistSongCalls.size)

            // 3. Pop back to already-loaded Artist A (4 < 10 songs, cursor "a-c3") AND push back to Artist B (6 < 10 songs, cursor "b-c4")
            //    -> neither starts a new round of automatic preview top-up!
            nav = nav.pop()
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            assertEquals(5, gateway.artistSongCalls.size)

            nav = nav.push(SecondaryDestination.Artist(artistB))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            assertEquals(5, gateway.artistSongCalls.size)

            // 4. Runtime generation / account context change mid-top-up discards stale top-up response
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2, accountContextGeneration = 0)
            coordinator.invalidateRuntime()
            coordinator.reloadRequestedProviderData()
            yield()
            assertEquals(6, gateway.artistSongCalls.size)
            assertNull(gateway.artistSongCalls[5].request.cursor)

            // Gen 2 Page 1 returns 2 songs -> triggers Gen 2 Page 2 ("g2-c2")
            gateway.artistSongCalls[5].result.complete(
                ProviderCollectionPage(listOf(song("g2-1"), song("g2-2")), nextCursor = "g2-c2")
            )
            yield()
            assertEquals(7, gateway.artistSongCalls.size)
            assertEquals("g2-c2", gateway.artistSongCalls[6].request.cursor)

            // Account context changes while Gen 2 Page 2 is in-flight!
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2, accountContextGeneration = 1)
            coordinator.invalidateProviderLikedSongStates()
            yield()
            assertEquals(8, gateway.artistSongCalls.size)
            assertNull(gateway.artistSongCalls[7].request.cursor)

            // Stale Gen 2 / Account 0 Page 2 completes -> MUST be discarded!
            gateway.artistSongCalls[6].result.complete(
                ProviderCollectionPage(listOf(song("stale-topup")), nextCursor = "stale-c3")
            )
            yield()
            assertNull(coordinator.state.value.providerArtistSongPages[keyB]?.nextCursor)

            gateway.artistSongCalls[7].result.complete(
                ProviderCollectionPage((1..10).map { song("fresh-$it") }, nextCursor = "fresh-c2")
            )
            yield()
            val freshPage = coordinator.state.value.providerArtistSongPages.getValue(keyB)
            assertEquals((1..10).map { "fresh-$it" }, freshPage.items.map { it.id })
            assertEquals("fresh-c2", freshPage.nextCursor)
        }
    }

    private fun song(id: String) = ProviderSong(ExtensionTrackRef("a", id), id, "artist")

    private class FakeGateway(vararg capabilities: AtomicCapabilityId) : ProviderLibraryCatalogGateway {
        override val runtimeState = MutableStateFlow(ExtensionRuntimeState(generation = 1))
        private val capabilities = CanonicalAtomicCapabilitySet.of(*capabilities)
        val songCalls = mutableListOf<SongCall>()
        val albumSongCalls = mutableListOf<AlbumSongCall>()
        val artistSongCalls = mutableListOf<ArtistSongCall>()
        val artistAlbumCalls = mutableListOf<ArtistAlbumCall>()
        val artistPlaylistCalls = mutableListOf<ArtistPlaylistCall>()
        val userPlaylistCalls = mutableListOf<CompletableDeferred<List<ProviderPlaylist>?>>()
        val detailCalls = mutableListOf<DetailCall>()
        val likedCalls = mutableListOf<Pair<ProviderLikedSongs, CompletableDeferred<List<ProviderSong>?>>>()
        val likedStateCalls = mutableListOf<LikedStateCall>()
        val writeCalls = mutableListOf<WriteCall>()
        var albumCalls = 0

        override fun providerCapabilities(extensionId: String) = capabilities

        override fun isMusicProviderRuntimeAvailable(extensionId: String) = !runtimeState.value.isReloading

        override suspend fun getProviderSongs(extensionId: String, refresh: Boolean): List<ProviderSong>? {
            val call = SongCall(refresh)
            songCalls += call
            return call.result.await()
        }

        override suspend fun getProviderAlbums(extensionId: String, refresh: Boolean): List<ProviderAlbum>? {
            albumCalls++
            return emptyList()
        }

        override suspend fun getProviderAlbumSongs(
            extensionId: String,
            albumId: String,
            refresh: Boolean
        ): List<ProviderSong>? {
            val call = AlbumSongCall(extensionId, albumId, refresh)
            albumSongCalls += call
            return call.result.await()
        }

        override suspend fun getProviderArtistSongs(
            extensionId: String,
            request: ProviderCollectionPageRequest
        ): ProviderCollectionPage<ProviderSong>? {
            val call = ArtistSongCall(extensionId, request)
            artistSongCalls += call
            return call.result.await()
        }

        override suspend fun getProviderArtistAlbums(
            extensionId: String,
            request: ProviderCollectionPageRequest
        ): ProviderCollectionPage<ProviderAlbum>? {
            val call = ArtistAlbumCall(extensionId, request)
            artistAlbumCalls += call
            return call.result.await()
        }

        override suspend fun getProviderArtistPlaylists(
            extensionId: String,
            request: ProviderCollectionPageRequest
        ): ProviderCollectionPage<ProviderPlaylist>? {
            val call = ArtistPlaylistCall(extensionId, request)
            artistPlaylistCalls += call
            return call.result.await()
        }

        override suspend fun getProviderUserPlaylists(extensionId: String): List<ProviderPlaylist>? {
            val result = CompletableDeferred<List<ProviderPlaylist>?>()
            userPlaylistCalls += result
            return result.await()
        }

        override suspend fun getProviderPlaylistSongs(extensionId: String, playlistId: String): List<ProviderSong>? {
            val call = DetailCall()
            detailCalls += call
            return call.result.await()
        }

        override suspend fun getProviderLikedSongs(collection: ProviderLikedSongs): List<ProviderSong>? {
            val result = CompletableDeferred<List<ProviderSong>?>()
            likedCalls += collection to result
            return result.await()
        }

        override suspend fun getProviderLikedSongStates(
            extensionId: String,
            trackRefs: List<ExtensionTrackRef>
        ): Map<ExtensionTrackRef, Boolean>? {
            val call = LikedStateCall(extensionId, trackRefs)
            likedStateCalls += call
            return call.result.await()
        }

        override suspend fun setProviderLikedSongState(extensionId: String, trackRef: ExtensionTrackRef, liked: Boolean, generation: Long, accountContextGeneration: Long): Boolean {
            val call = WriteCall(trackRef, liked)
            writeCalls += call
            return call.result.await()
        }

        class SongCall(
            val refresh: Boolean,
            val result: CompletableDeferred<List<ProviderSong>?> = CompletableDeferred()
        )

        class AlbumSongCall(
            val extensionId: String,
            val albumId: String,
            val refresh: Boolean,
            val result: CompletableDeferred<List<ProviderSong>?> = CompletableDeferred()
        )

        class ArtistSongCall(
            val extensionId: String,
            val request: ProviderCollectionPageRequest,
            val result: CompletableDeferred<ProviderCollectionPage<ProviderSong>?> = CompletableDeferred()
        ) {
            val artistId: String get() = request.id
        }

        class ArtistAlbumCall(
            val extensionId: String,
            val request: ProviderCollectionPageRequest,
            val result: CompletableDeferred<ProviderCollectionPage<ProviderAlbum>?> = CompletableDeferred()
        ) {
            val artistId: String get() = request.id
        }

        class ArtistPlaylistCall(
            val extensionId: String,
            val request: ProviderCollectionPageRequest,
            val result: CompletableDeferred<ProviderCollectionPage<ProviderPlaylist>?> = CompletableDeferred()
        ) {
            val artistId: String get() = request.id
        }

        class DetailCall(val result: CompletableDeferred<List<ProviderSong>?> = CompletableDeferred())
        class LikedStateCall(
            val extensionId: String,
            val trackRefs: List<ExtensionTrackRef>,
            val result: CompletableDeferred<Map<ExtensionTrackRef, Boolean>?> = CompletableDeferred()
        )
        class WriteCall(val trackRef: ExtensionTrackRef, val liked: Boolean, val result: CompletableDeferred<Boolean> = CompletableDeferred())
    }
}

private val ProviderLibraryState.providerArtistSongs: Map<ProviderEntityIdentity, List<ProviderSong>>
    get() = providerArtistSongPages.testLoadedItemsMap()

private val ProviderLibraryState.providerArtistAlbums: Map<ProviderEntityIdentity, List<ProviderAlbum>>
    get() = providerArtistAlbumPages.testLoadedItemsMap()

private val ProviderLibraryState.providerArtistPlaylists: Map<ProviderEntityIdentity, List<ProviderPlaylist>>
    get() = providerArtistPlaylistPages.testLoadedItemsMap()

private val ProviderLibraryState.providerArtistSongLoadStates: Map<ProviderEntityIdentity, ProviderCatalogLoadState>
    get() = providerArtistSongPages.mapValues { (_, state) -> state.testCatalogLoadState() }

private val ProviderLibraryState.providerArtistAlbumLoadStates: Map<ProviderEntityIdentity, ProviderCatalogLoadState>
    get() = providerArtistAlbumPages.mapValues { (_, state) -> state.testCatalogLoadState() }

private val ProviderLibraryState.providerArtistPlaylistLoadStates: Map<ProviderEntityIdentity, ProviderCatalogLoadState>
    get() = providerArtistPlaylistPages.mapValues { (_, state) -> state.testCatalogLoadState() }

private fun <T> Map<ProviderEntityIdentity, ProviderPaginatedCollectionState<T>>.testLoadedItemsMap():
    Map<ProviderEntityIdentity, List<T>> = buildMap {
    for ((identity, state) in this@testLoadedItemsMap) {
        if (state.initialLoadState == ProviderCatalogLoadState.Loaded &&
            (state.items.isNotEmpty() ||
                (state.appendState != ProviderPaginationAppendState.Loading &&
                    state.appendState != ProviderPaginationAppendState.Failed &&
                    state.appendState != ProviderPaginationAppendState.TerminatedByInvalidCursor))
        ) {
            put(identity, state.items)
        }
    }
}

private fun <T> ProviderPaginatedCollectionState<T>.testCatalogLoadState(): ProviderCatalogLoadState = when {
    initialLoadState != ProviderCatalogLoadState.Loaded -> initialLoadState
    items.isNotEmpty() -> ProviderCatalogLoadState.Loaded
    appendState == ProviderPaginationAppendState.Loading -> ProviderCatalogLoadState.Loading
    appendState == ProviderPaginationAppendState.Failed ||
        appendState == ProviderPaginationAppendState.TerminatedByInvalidCursor ->
        ProviderCatalogLoadState.Failed
    else -> ProviderCatalogLoadState.Loaded
}
