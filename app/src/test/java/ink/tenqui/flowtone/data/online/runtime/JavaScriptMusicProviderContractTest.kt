package ink.tenqui.flowtone.data.online.runtime

import ink.tenqui.flowtone.core.online.ExtensionTrackRef
import ink.tenqui.flowtone.data.online.DefaultArtistAlbumsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistPlaylistsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistSongsPageSize
import ink.tenqui.flowtone.data.online.ProviderArtist
import ink.tenqui.flowtone.data.online.ProviderCollectionPageRequest
import ink.tenqui.flowtone.data.online.ProviderEntityIdentity
import ink.tenqui.flowtone.data.online.ProviderSearchCategory
import ink.tenqui.flowtone.data.online.ProviderSearchRequest
import ink.tenqui.flowtone.data.online.capability.AtomicCapabilityId
import ink.tenqui.flowtone.data.online.capability.CanonicalAtomicCapabilitySet
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class JavaScriptMusicProviderContractTest {
    @Test
    fun artistCollectionPagesPassIdClampedLimitAndVerbatimOpaqueCursor() = runBlocking {
        val invoker = RecordingJsonInvoker("mock.provider") { method, request ->
            val payload = requireNotNull(request)
            val id = payload.getString("id")
            when (method) {
                "getArtistSongs" -> JSONObject()
                    .put(
                        "items",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("id", "song-for-$id")
                                    .put("title", "Collab Track")
                                    .put("artist", "Different Stage Name")
                                    .put("providerId", "spoofed.provider")
                                    .put("durationMs", 180_000)
                            )
                            .put(
                                JSONObject()
                                    .put("id", "song-for-$id")
                                    .put("title", "Duplicate")
                                    .put("artist", "Ignored")
                            )
                    )
                    .put(
                        "nextCursor",
                        if (payload.isNull("cursor")) "  opaque:next/token?sig=1  " else JSONObject.NULL
                    )
                    .toString()

                "getArtistAlbums" -> JSONObject()
                    .put(
                        "items",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("id", "album-for-$id")
                                    .put("title", "Opaque Album")
                                    .put("artist", "Artist")
                                    .put("songCount", 6)
                                    .put("providerId", "spoofed.provider")
                            )
                            .put(
                                JSONObject()
                                    .put("id", "album-for-$id")
                                    .put("title", "Duplicate")
                                    .put("artist", "Ignored")
                            )
                    )
                    .put("nextCursor", "   ")
                    .toString()

                else -> throw AssertionError("Unexpected method: $method")
            }
        }
        val provider = JavaScriptMusicProvider(
            runtime = invoker,
            musicSources = setOf("example.com"),
            capabilities = CanonicalAtomicCapabilitySet.of(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList
            )
        )

        val opaqueArtistId = "ext:user/alpha-99#profile"
        val firstSongs = requireNotNull(
            provider.getArtistSongs(
                ProviderCollectionPageRequest(
                    id = "  $opaqueArtistId  ",
                    limit = 999,
                    cursor = "   "
                )
            )
        )
        assertEquals("  opaque:next/token?sig=1  ", firstSongs.nextCursor)
        assertEquals(1, firstSongs.items.size)
        assertEquals(
            ExtensionTrackRef("mock.provider", "song-for-$opaqueArtistId"),
            firstSongs.items.single().trackRef
        )
        assertEquals("Different Stage Name", firstSongs.items.single().artist)

        val secondSongs = requireNotNull(
            provider.getArtistSongs(
                ProviderCollectionPageRequest(
                    id = opaqueArtistId,
                    limit = 0,
                    cursor = firstSongs.nextCursor
                )
            )
        )
        assertNull(secondSongs.nextCursor)

        val albums = requireNotNull(
            provider.getArtistAlbums(
                ProviderCollectionPageRequest(
                    id = "  $opaqueArtistId  ",
                    limit = DefaultArtistAlbumsPageSize
                )
            )
        )
        assertEquals(1, albums.items.size)
        assertEquals(
            ProviderEntityIdentity("mock.provider", "album-for-$opaqueArtistId"),
            albums.items.single().identity
        )
        assertEquals(6, albums.items.single().songCount)
        assertNull(albums.nextCursor)

        // Verify limit clamping (1..100) and verbatim preservation of non-blank cursor
        assertEquals(100, invoker.calls[0].second?.getInt("limit"))
        assertTrue(invoker.calls[0].second?.isNull("cursor") == true)
        assertEquals(1, invoker.calls[1].second?.getInt("limit"))
        assertEquals("  opaque:next/token?sig=1  ", invoker.calls[1].second?.getString("cursor"))
        assertEquals(DefaultArtistAlbumsPageSize, invoker.calls[2].second?.getInt("limit"))

        assertNull(provider.getArtistSongs(ProviderCollectionPageRequest("   ", DefaultArtistSongsPageSize)))
        assertNull(provider.getArtistAlbums(ProviderCollectionPageRequest("", DefaultArtistAlbumsPageSize)))
        assertEquals(3, invoker.calls.size)
    }

    @Test
    fun legacyArrayAndMalformedPaginatedPayloadsAreRejectedWithContractErrors() = runBlocking {
        var currentPayload = "[]"
        val invoker = RecordingJsonInvoker("strict.provider") { _, _ -> currentPayload }
        val provider = JavaScriptMusicProvider(
            runtime = invoker,
            capabilities = CanonicalAtomicCapabilitySet.of(
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList,
                AtomicCapabilityId.ArtistPlaylistsList
            )
        )

        val invalidPayloads = listOf(
            "[]",
            """[{"id":"1","title":"Legacy Array","artist":"A"}]""",
            "null",
            "\"string\"",
            "{}",
            """{"results":[],"nextCursor":null}""",
            """{"items":null,"nextCursor":null}""",
            """{"items":"not-array","nextCursor":null}""",
            """{"items":[123],"nextCursor":null}""",
            """{"items":[]}""",
            """{"items":[],"nextCursor":42}""",
            """{"items":[],"nextCursor":false}""",
            """{"items":[],"nextCursor":{}}"""
        )

        for (payload in invalidPayloads) {
            currentPayload = payload
            assertThrowsContractError(payload) {
                provider.getArtistSongs(ProviderCollectionPageRequest("artist-1", 20))
            }
            assertThrowsContractError(payload) {
                provider.getArtistAlbums(ProviderCollectionPageRequest("artist-1", 12))
            }
            assertThrowsContractError(payload) {
                provider.getArtistPlaylists(ProviderCollectionPageRequest("artist-1", 12))
            }
        }
    }

    @Test
    fun legacySearchOnlyExtensionRemainsCompatibleWithoutInvokingArtistCollectionMethods() = runBlocking {
        val invoker = RecordingJsonInvoker("legacy.search") { method, _ ->
            when (method) {
                "searchPage" -> JSONObject()
                    .put(
                        "results",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "remote-artist-uuid")
                                .put("title", "Legacy Artist")
                                .put("artist", "Legacy Artist")
                                .put("category", "user")
                        )
                    )
                    .put("nextCursor", "   ")
                    .toString()

                else -> throw AssertionError("Undeclared method invoked: $method")
            }
        }
        val provider = JavaScriptMusicProvider(
            runtime = invoker,
            capabilities = CanonicalAtomicCapabilitySet.of(AtomicCapabilityId.SearchArtistPage)
        )

        val searchPage = provider.searchPage(
            ProviderSearchRequest(keyword = "Legacy", category = ProviderSearchCategory.User, cursor = "  ")
        )
        val artist = searchPage.results.single() as ProviderArtist
        assertEquals("remote-artist-uuid", artist.id)
        assertNull(searchPage.nextCursor)
        assertTrue(invoker.calls.single().second?.isNull("cursor") == true)
        assertNull(provider.getAlbumSongs("remote-album-uuid"))
        assertNull(provider.getArtistSongs(ProviderCollectionPageRequest(artist.id, DefaultArtistSongsPageSize)))
        assertNull(provider.getArtistAlbums(ProviderCollectionPageRequest(artist.id, DefaultArtistAlbumsPageSize)))
        assertNull(provider.getArtistPlaylists(ProviderCollectionPageRequest(artist.id, DefaultArtistPlaylistsPageSize)))
        assertNull(provider.getSongs())
        assertNull(provider.getAlbums())
        assertEquals(listOf("searchPage"), invoker.calls.map { it.first })
    }

    @Test
    fun albumSongsStayOneShotOrderedWhileArtistPlaylistsUsePaginatedContractIsolatedFromUserPlaylists() = runBlocking {
        val invoker = RecordingJsonInvoker("mock.provider") { method, request ->
            when (method) {
                "getAlbumSongs" -> {
                    val albumId = requireNotNull(request).getString("id")
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("id", "track-intro")
                                .put("title", "Intro")
                                .put("artist", "Album Owner")
                                .put("album", JSONObject().put("id", albumId).put("title", "Comp Vol. 1"))
                        )
                        .put(
                            JSONObject()
                                .put("id", "track-guest")
                                .put("title", "Guest Feature")
                                .put("artist", "Guest Artist")
                        )
                        .put(
                            JSONObject()
                                .put("id", "track-intro")
                                .put("title", "Intro")
                                .put("artist", "Album Owner")
                        )
                        .toString()
                }

                "getArtistPlaylists" -> {
                    val payload = requireNotNull(request)
                    val artistId = payload.getString("id")
                    JSONObject()
                        .put(
                            "items",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("id", "pl-for-$artistId")
                                        .put("title", "Public Set")
                                        .put("creator", "Target User")
                                        .put("songCount", 12)
                                )
                                .put(
                                    JSONObject()
                                        .put("id", "pl-for-$artistId")
                                        .put("title", "Duplicate Set")
                                        .put("creator", "Ignored")
                                )
                        )
                        .put("nextCursor", "pl-cursor-2")
                        .toString()
                }

                else -> throw AssertionError("Unexpected method: $method")
            }
        }
        val provider = JavaScriptMusicProvider(
            runtime = invoker,
            musicSources = setOf("example.com"),
            capabilities = CanonicalAtomicCapabilitySet.of(
                AtomicCapabilityId.AlbumSongsRead,
                AtomicCapabilityId.ArtistPlaylistsList
            )
        )

        val opaqueAlbumId = "ext:album/vol-1?edition=deluxe"
        val opaqueArtistId = "ext:user/public-curator#77"
        val albumSongs = requireNotNull(provider.getAlbumSongs("  $opaqueAlbumId  "))
        val artistPlaylists = requireNotNull(
            provider.getArtistPlaylists(
                ProviderCollectionPageRequest(
                    id = "  $opaqueArtistId  ",
                    limit = DefaultArtistPlaylistsPageSize
                )
            )
        )

        assertEquals(
            listOf(
                "getAlbumSongs" to opaqueAlbumId,
                "getArtistPlaylists" to opaqueArtistId
            ),
            invoker.calls.map { (method, payload) -> method to payload?.getString("id") }
        )
        assertEquals(
            listOf("track-intro", "track-guest", "track-intro"),
            albumSongs.map { it.id }
        )
        assertEquals(1, artistPlaylists.items.size)
        assertEquals(
            ProviderEntityIdentity("mock.provider", "pl-for-$opaqueArtistId"),
            artistPlaylists.items.single().identity
        )
        assertEquals("Target User", artistPlaylists.items.single().creator)
        assertEquals(12, artistPlaylists.items.single().songCount)
        assertEquals("pl-cursor-2", artistPlaylists.nextCursor)

        assertNull(provider.getUserPlaylists())
        assertNull(provider.getAlbumSongs("   "))
        assertNull(provider.getArtistPlaylists(ProviderCollectionPageRequest("", DefaultArtistPlaylistsPageSize)))
        assertEquals(2, invoker.calls.size)
    }

    @Test
    fun artistCapabilitiesAreAuthorizedIndependentlyFromCatalogAndFromEachOther() = runBlocking {
        val invoker = RecordingJsonInvoker("partial.artist") { method, request ->
            if (method == "getArtistSongs") {
                JSONObject()
                    .put(
                        "items",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "s-${request?.getString("id")}")
                                .put("title", "Track")
                                .put("artist", "Artist")
                        )
                    )
                    .put("nextCursor", JSONObject.NULL)
                    .toString()
            } else {
                throw AssertionError("Unexpected method: $method")
            }
        }
        val provider = JavaScriptMusicProvider(
            runtime = invoker,
            capabilities = CanonicalAtomicCapabilitySet.of(AtomicCapabilityId.ArtistSongsList)
        )

        assertEquals(
            "s-artist-a",
            provider.getArtistSongs(ProviderCollectionPageRequest("artist-a", DefaultArtistSongsPageSize))
                ?.items?.single()?.id
        )
        assertNull(provider.getArtistAlbums(ProviderCollectionPageRequest("artist-a", DefaultArtistAlbumsPageSize)))
        assertNull(provider.getSongs())
        assertNull(provider.getAlbums())
        assertTrue(invoker.calls.all { it.first == "getArtistSongs" })
    }

    private suspend fun assertThrowsContractError(label: String, block: suspend () -> Any?) {
        try {
            block()
            fail("Expected IllegalArgumentException for payload: $label")
        } catch (_: IllegalArgumentException) {
            // Expected contract violation
        }
    }

    private class RecordingJsonInvoker(
        override val extensionId: String,
        private val responder: suspend (String, JSONObject?) -> String
    ) : JavaScriptJsonInvoker {
        val calls = mutableListOf<Pair<String, JSONObject?>>()

        override suspend fun invokeJson(method: String, request: JSONObject): String {
            calls += method to JSONObject(request.toString())
            return responder(method, request)
        }

        override suspend fun invokeJson(method: String): String {
            calls += method to null
            return responder(method, null)
        }
    }
}
