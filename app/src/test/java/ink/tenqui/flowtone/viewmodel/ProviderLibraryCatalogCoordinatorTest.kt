package ink.tenqui.flowtone.viewmodel

import ink.tenqui.flowtone.app.ArtistDestinationIdentity
import ink.tenqui.flowtone.app.SecondaryDestination
import ink.tenqui.flowtone.app.SecondaryNavigationState
import ink.tenqui.flowtone.app.SecondaryPage
import ink.tenqui.flowtone.app.activeProviderAlbumDemand
import ink.tenqui.flowtone.app.activeProviderArtistDemand
import ink.tenqui.flowtone.core.online.ExtensionTrackRef
import ink.tenqui.flowtone.data.online.ExtensionRuntimeState
import ink.tenqui.flowtone.data.online.ProviderAlbum
import ink.tenqui.flowtone.data.online.ProviderEntityIdentity
import ink.tenqui.flowtone.data.online.ProviderLikedSongs
import ink.tenqui.flowtone.data.online.ProviderPlaylist
import ink.tenqui.flowtone.data.online.ProviderPlaylistSearchItem
import ink.tenqui.flowtone.data.online.ProviderSong
import ink.tenqui.flowtone.data.online.ProviderSongLikedStateIdentity
import ink.tenqui.flowtone.data.online.ProviderSongLikedStatus
import ink.tenqui.flowtone.data.online.capability.AtomicCapabilityId
import ink.tenqui.flowtone.data.online.capability.CanonicalAtomicCapabilitySet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            gateway.artistSongCalls[1].result.complete(listOf(song("song-b")))
            gateway.artistAlbumCalls[1].result.complete(listOf(albumB))
            yield()
            assertEquals(listOf(song("song-b")), state.value.providerArtistSongs[userB])
            assertEquals(listOf(albumB), state.value.providerArtistAlbums[userB])

            gateway.artistSongCalls[0].result.complete(listOf(song("song-a")))
            gateway.artistAlbumCalls[0].result.complete(emptyList())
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
            gateway.artistAlbumCalls[0].result.complete(listOf(album))
            yield()

            assertFalse(artist in state.value.providerArtistSongs)
            assertEquals(ProviderCatalogLoadState.Failed, state.value.providerArtistSongLoadStates[artist])
            assertEquals(listOf(album), state.value.providerArtistAlbums[artist])
            assertEquals(ProviderCatalogLoadState.Loaded, state.value.providerArtistAlbumLoadStates[artist])
            // Page-level inline error is used instead of enqueuing debug stack-trace dialog
            assertTrue(failures.isEmpty())

            // Retrying songs only retries songs (refresh = true) and leaves loaded albums untouched
            coordinator.retryProviderArtistSongs("a", "artist-42")
            yield()
            assertEquals(2, gateway.artistSongCalls.size)
            assertTrue(gateway.artistSongCalls[1].refresh)
            assertEquals(1, gateway.artistAlbumCalls.size)
            assertEquals(ProviderCatalogLoadState.Loading, state.value.providerArtistSongLoadStates[artist])
            assertEquals(ProviderCatalogLoadState.Loaded, state.value.providerArtistAlbumLoadStates[artist])

            gateway.artistSongCalls[1].result.complete(listOf(song("recovered-song")))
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

            gateway.artistSongCalls[1].result.complete(listOf(song("gen-2")))
            yield()
            assertEquals(listOf(song("gen-2")), coordinator.state.value.providerArtistSongs[artist])

            // Stale completion from generation 1 cannot overwrite generation 2 state
            gateway.artistSongCalls[0].result.complete(listOf(song("stale-gen-1")))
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
                gateway.artistSongCalls.last().result.complete(listOf(song("song-$id")))
                gateway.artistAlbumCalls.last().result.complete(emptyList())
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
                gateway.artistSongCalls.last().result.complete(listOf(song("initial-$id")))
                gateway.artistAlbumCalls.last().result.complete(emptyList())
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
            gateway.artistSongCalls.single().result.complete(listOf(song("reloaded-c")))
            gateway.artistAlbumCalls.single().result.complete(emptyList())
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
            songsOnlyGateway.artistSongCalls.single().result.complete(listOf(song("c-1")))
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
            songsOnlyGateway.artistSongCalls.single().result.complete(listOf(song("c-2")))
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
            gateway.artistSongCalls.single().result.complete(listOf(song("v1-song")))
            gateway.artistAlbumCalls.single().result.complete(
                listOf(ProviderAlbum(ProviderEntityIdentity("a", "v1-album"), "V1 Album", "User A"))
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
            gateway.artistSongCalls.single().result.complete(listOf(song("v2-song")))
            gateway.artistAlbumCalls.single().result.complete(listOf(v2Album))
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
            gateway.artistSongCalls.single().result.complete(listOf(song("s1")))
            yield()
            gateway.artistSongCalls.clear()

            // Invalidate while staying on ArtistSongs -> reloads ONLY songs (0 album calls)
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 2)
            coordinator.invalidateRuntime()
            coordinator.reloadRequestedProviderData()
            yield()
            assertEquals(1, gateway.artistSongCalls.size)
            assertEquals(0, gateway.artistAlbumCalls.size)
            gateway.artistSongCalls.single().result.complete(listOf(song("s2")))
            yield()
            gateway.artistSongCalls.clear()

            // Pop back from ArtistSongs to Artist detail -> reuses loaded songs (0 song calls), loads missing albums (1 album call)
            nav = nav.pop()
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            assertEquals(0, gateway.artistSongCalls.size)
            assertEquals(1, gateway.artistAlbumCalls.size)
            val album1 = ProviderAlbum(ProviderEntityIdentity("a", "al-1"), "Album 1", "User A")
            gateway.artistAlbumCalls.single().result.complete(listOf(album1))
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
            gateway.artistAlbumCalls.single().result.complete(listOf(album2))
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
            gateway.artistAlbumCalls[0].result.complete(emptyList())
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
            gateway.artistSongCalls[1].result.complete(listOf(song("stale-a")))
            yield()
            assertFalse(userAKey in coordinator.state.value.providerArtistSongs)

            // 4. Account context change while User B is in-flight under (gen=3, account=0)
            gateway.runtimeState.value = ExtensionRuntimeState(generation = 3, accountContextGeneration = 1)
            coordinator.invalidateProviderLikedSongStates()
            yield()
            assertEquals(4, gateway.artistSongCalls.size)
            assertEquals(3, gateway.artistAlbumCalls.size)

            // Complete new account=1 calls first, then complete old account=0 calls -> old calls ignored
            gateway.artistSongCalls[3].result.complete(listOf(song("b-account-1")))
            gateway.artistAlbumCalls[2].result.complete(emptyList())
            yield()
            gateway.artistSongCalls[2].result.complete(listOf(song("stale-b-account-0")))
            gateway.artistAlbumCalls[1].result.complete(
                listOf(ProviderAlbum(ProviderEntityIdentity("a", "stale-al"), "Stale", "User B"))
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
            gateway.artistSongCalls.single().result.complete(emptyList())
            gateway.artistAlbumCalls.single().result.complete(emptyList())
            gateway.artistPlaylistCalls.single().result.complete(listOf(plA))
            yield()

            // Visit User B detail -> isolated from User A and from account playlists
            nav = nav.push(SecondaryDestination.Artist(userB))
            coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            yield()
            val plB = ProviderPlaylist(ProviderEntityIdentity("a", "pl-b"), "User B Public", "User B", songCount = 3)
            gateway.artistSongCalls.last().result.complete(listOf(song("b-song")))
            gateway.artistAlbumCalls.last().result.complete(emptyList())
            gateway.artistPlaylistCalls.last().result.complete(listOf(plB))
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
            assertTrue(gateway.artistPlaylistCalls[1].refresh)
            gateway.artistPlaylistCalls[1].result.complete(listOf(plB))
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
            artistId: String,
            refresh: Boolean
        ): List<ProviderSong>? {
            val call = ArtistSongCall(extensionId, artistId, refresh)
            artistSongCalls += call
            return call.result.await()
        }

        override suspend fun getProviderArtistAlbums(
            extensionId: String,
            artistId: String,
            refresh: Boolean
        ): List<ProviderAlbum>? {
            val call = ArtistAlbumCall(extensionId, artistId, refresh)
            artistAlbumCalls += call
            return call.result.await()
        }

        override suspend fun getProviderArtistPlaylists(
            extensionId: String,
            artistId: String,
            refresh: Boolean
        ): List<ProviderPlaylist>? {
            val call = ArtistPlaylistCall(extensionId, artistId, refresh)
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
            val artistId: String,
            val refresh: Boolean,
            val result: CompletableDeferred<List<ProviderSong>?> = CompletableDeferred()
        )

        class ArtistAlbumCall(
            val extensionId: String,
            val artistId: String,
            val refresh: Boolean,
            val result: CompletableDeferred<List<ProviderAlbum>?> = CompletableDeferred()
        )

        class ArtistPlaylistCall(
            val extensionId: String,
            val artistId: String,
            val refresh: Boolean,
            val result: CompletableDeferred<List<ProviderPlaylist>?> = CompletableDeferred()
        )

        class DetailCall(val result: CompletableDeferred<List<ProviderSong>?> = CompletableDeferred())
        class LikedStateCall(
            val extensionId: String,
            val trackRefs: List<ExtensionTrackRef>,
            val result: CompletableDeferred<Map<ExtensionTrackRef, Boolean>?> = CompletableDeferred()
        )
        class WriteCall(val trackRef: ExtensionTrackRef, val liked: Boolean, val result: CompletableDeferred<Boolean> = CompletableDeferred())
    }
}
