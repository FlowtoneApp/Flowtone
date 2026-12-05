package ink.tenqui.flowtone.ui.library

import ink.tenqui.flowtone.core.online.ExtensionImage
import ink.tenqui.flowtone.data.online.ProviderEntityIdentity
import ink.tenqui.flowtone.core.online.ExtensionTrackRef
import ink.tenqui.flowtone.data.online.ProviderPlaylist
import ink.tenqui.flowtone.data.online.ProviderPlaylistSearchItem
import ink.tenqui.flowtone.data.online.ProviderSearchMetadata
import ink.tenqui.flowtone.data.online.ProviderSong
import ink.tenqui.flowtone.data.online.toSearchItem
import ink.tenqui.flowtone.ui.components.PageTransitionPhase
import ink.tenqui.flowtone.ui.components.pageElementKeysAwaitingEntry
import ink.tenqui.flowtone.ui.components.pageElementStaggerKeys
import ink.tenqui.flowtone.viewmodel.ProviderCatalogLoadState
import ink.tenqui.flowtone.viewmodel.ProviderPlaylistDetailState
import ink.tenqui.flowtone.viewmodel.ProviderLikedSongsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderLibraryPresentationTest {
    @Test
    fun providerLikedSongsDistinguishEmptyFailureAndRefreshWithoutDroppingContent() {
        val song = ProviderSong(ExtensionTrackRef("example.music", "track"), "Track", "Artist")
        val cached = ProviderLikedSongsState(songs = listOf(song))
        val empty = ProviderLikedSongsState(songs = emptyList())

        assertEquals(ProviderLibraryPresentation.Loading, providerLikedSongsPresentation(null))
        assertEquals(ProviderLibraryPresentation.Ready, providerLikedSongsPresentation(cached))
        assertEquals(ProviderLibraryPresentation.Refreshing, providerLikedSongsPresentation(cached.copy(isLoading = true)))
        assertEquals(ProviderLibraryPresentation.Ready, providerLikedSongsPresentation(cached.copy(loadFailed = true)))
        assertEquals(ProviderLibraryPresentation.Empty, providerLikedSongsPresentation(empty))
        assertEquals(ProviderLibraryPresentation.Empty, providerLikedSongsPresentation(empty.copy(isLoading = true)))
        assertEquals(ProviderLibraryPresentation.Error, providerLikedSongsPresentation(ProviderLikedSongsState(loadFailed = true)))
    }

    @Test
    fun initialRequestsShowLoadingBeforeAndAfterTheRequestStateIsPublished() {
        assertPresentations(
            ProviderLibraryPresentation.Loading,
            catalog = null,
            detail = null
        )
        assertPresentations(
            ProviderLibraryPresentation.Loading,
            catalog = ProviderCatalogLoadState.Loading,
            detail = ProviderPlaylistDetailState(isLoading = true)
        )
    }

    @Test
    fun completedRequestsWithContentReplaceLoadingRows() {
        assertPresentations(
            ProviderLibraryPresentation.Ready,
            catalog = ProviderCatalogLoadState.Loaded,
            detail = ProviderPlaylistDetailState(),
            hasContent = true
        )
    }

    @Test
    fun successfulEmptyResultsAndFailuresUseDifferentMessages() {
        assertPresentations(
            ProviderLibraryPresentation.Empty,
            catalog = ProviderCatalogLoadState.Loaded,
            detail = ProviderPlaylistDetailState()
        )
        assertPresentations(
            ProviderLibraryPresentation.Error,
            catalog = ProviderCatalogLoadState.Failed,
            detail = ProviderPlaylistDetailState(loadFailed = true)
        )
        assertEquals(
            ProviderLibraryPresentation.Error,
            providerCatalogPresentation(false, ProviderCatalogLoadState.Unavailable, false)
        )
    }

    @Test
    fun existingContentRemainsVisibleDuringRefreshAndAfterFailure() {
        assertPresentations(
            ProviderLibraryPresentation.Refreshing,
            catalog = ProviderCatalogLoadState.Loaded,
            detail = ProviderPlaylistDetailState(isLoading = true),
            hasContent = true,
            isRefreshing = true
        )
        assertPresentations(
            ProviderLibraryPresentation.Ready,
            catalog = ProviderCatalogLoadState.Failed,
            detail = ProviderPlaylistDetailState(loadFailed = true),
            hasContent = true
        )
    }

    @Test
    fun catalogRetryLoadsWhenNoSuccessfulResultExists() {
        assertEquals(
            ProviderLibraryPresentation.Loading,
            providerCatalogPresentation(false, ProviderCatalogLoadState.Failed, true)
        )
        assertEquals(
            ProviderLibraryPresentation.Empty,
            providerCatalogPresentation(false, ProviderCatalogLoadState.Loaded, true)
        )
    }

    @Test
    fun loadingKeysAreStableAndSeparateFromAllRealRowKeyFormats() {
        val identity = ProviderEntityIdentity("test-provider", providerDetailSkeletonKey(0))
        val realKeys = providerPlaylistSelectionKeys(listOf(identity, identity)) +
            listOf(identity.stableKey, "provider-playlist:${identity.stableKey}")
        val songSkeletons = List(ProviderDetailSkeletonCount, ::providerDetailSkeletonKey)
        val playlistSkeletons = List(ProviderPlaylistSkeletonCount) { index ->
            providerPlaylistSkeletonKey(identity.providerId, index)
        }
        val loadingKeys = songSkeletons + playlistSkeletons

        assertEquals(loadingKeys.size, loadingKeys.toSet().size)
        assertEquals(songSkeletons, List(ProviderDetailSkeletonCount, ::providerDetailSkeletonKey))
        assertTrue(loadingKeys.intersect(realKeys.toSet()).isEmpty())
    }

    @Test
    fun rowsLoadedDuringPageEntranceStartTheirOwnBatchAndKeepItWhenPageSettles() {
        val loadedRows = listOf("cached", "newly-loaded")
        val enteredKeys = setOf("cached", providerDetailSkeletonKey(0))
        val incomingKeys = providerRowEnterKeys(loadedRows, PageTransitionPhase.Incoming)
        val incomingBatch = pageElementKeysAwaitingEntry(incomingKeys, enteredKeys, emptySet())
        assertEquals(listOf("newly-loaded"), incomingBatch)

        val currentKeys = providerRowEnterKeys(loadedRows, PageTransitionPhase.Current)
        assertEquals(emptyList<Any>(), pageElementKeysAwaitingEntry(currentKeys, enteredKeys, incomingBatch.toSet()))
        assertEquals(emptyList<String>(), providerRowEnterKeys(loadedRows, PageTransitionPhase.Outgoing))
    }

    @Test
    fun artistPlaylistSummaryPreservesHeaderMetadataImmediatelyBeforeTracksLoad() {
        val artwork = ExtensionImage("soundcloud", "https://images.example/playlist.jpg")
        val artistPlaylist = ProviderPlaylist(
            identity = ProviderEntityIdentity("soundcloud", "playlist-42"),
            title = "Synthwave Selects",
            creator = "Kou!",
            artwork = artwork,
            songCount = 18
        )

        val header = artistPlaylist.toSearchItem().collectionHeader()

        assertEquals("Synthwave Selects", header.title)
        assertEquals("Kou!", header.subtitle)
        assertEquals(artwork, header.artwork)
        assertEquals(18, header.songCount)
        assertEquals(
            18,
            providerCollectionResolvedSongCount(
                loadedSongCount = 0,
                headerSongCount = header.songCount,
                presentation = ProviderLibraryPresentation.Loading
            )
        )
        assertEquals(
            "Kou! · 18 首歌曲",
            albumMetadataSupportingText(artist = header.subtitle, songCount = header.songCount)
        )
    }

    @Test
    fun playlistHeaderFallsBackToCreatorMetadataAndDoesNotShowFakeZeroWhileLoadingUnknownCount() {
        val searchItem = ProviderPlaylistSearchItem(
            identity = ProviderEntityIdentity("soundcloud", "playlist-99"),
            title = "Late Night",
            artist = "",
            metadata = listOf(ProviderSearchMetadata(type = "creator", text = "Curator"))
        )

        val header = searchItem.collectionHeader()
        assertEquals("Curator", header.subtitle)
        assertNull(header.songCount)

        val loadingCount = providerCollectionResolvedSongCount(
            loadedSongCount = 0,
            headerSongCount = header.songCount,
            presentation = ProviderLibraryPresentation.Loading
        )
        assertNull(loadingCount)
        assertEquals(
            "Curator",
            albumMetadataSupportingText(artist = header.subtitle, songCount = loadingCount)
        )

        val emptyCount = providerCollectionResolvedSongCount(
            loadedSongCount = 0,
            headerSongCount = header.songCount,
            presentation = ProviderLibraryPresentation.Empty
        )
        assertEquals(0, emptyCount)
        assertEquals(
            "Curator · 0 首歌曲",
            albumMetadataSupportingText(artist = header.subtitle, songCount = emptyCount)
        )

        val loadedCount = providerCollectionResolvedSongCount(
            loadedSongCount = 24,
            headerSongCount = header.songCount,
            presentation = ProviderLibraryPresentation.Ready
        )
        assertEquals(24, loadedCount)
        assertEquals(
            "Curator · 24 首歌曲",
            albumMetadataSupportingText(artist = header.subtitle, songCount = loadedCount)
        )
    }

    @Test
    fun dynamicRowViewportKeysMapFromVisibleSkeletonSlotsOnTheSameFrameSongsArrive() {
        val songKeys = (0 until 20).map { index -> "provider:12:song-$index:0" }
        // Header occupies index 0; 6 skeleton rows occupy indices 1..6 on the frame songs arrive.
        val skeletonLayoutIndices = listOf(0, 1, 2, 3, 4, 5, 6)

        val viewportKeys = providerDynamicRowViewportKeys(
            visibleItemIndices = skeletonLayoutIndices,
            headerItemCount = 1,
            rowKeys = songKeys
        )

        assertEquals(songKeys.take(6), viewportKeys)
        assertEquals(
            songKeys.take(6),
            pageElementStaggerKeys(newKeys = songKeys, viewportKeys = viewportKeys)
        )
        assertEquals(
            emptyList<String>(),
            providerDynamicRowViewportKeys(
                visibleItemIndices = listOf(0),
                headerItemCount = 1,
                rowKeys = songKeys
            )
        )
    }

    private fun assertPresentations(
        expected: ProviderLibraryPresentation,
        catalog: ProviderCatalogLoadState?,
        detail: ProviderPlaylistDetailState?,
        hasContent: Boolean = false,
        isRefreshing: Boolean = false
    ) {
        assertEquals(expected, providerCatalogPresentation(hasContent, catalog, isRefreshing))
        assertEquals(expected, providerPlaylistDetailPresentation(hasContent, detail))
    }
}
