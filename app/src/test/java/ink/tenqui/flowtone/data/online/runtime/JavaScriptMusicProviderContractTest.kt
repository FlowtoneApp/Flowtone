package ink.tenqui.flowtone.data.online.runtime

import ink.tenqui.flowtone.core.online.ExtensionTrackRef
import ink.tenqui.flowtone.data.online.ProviderArtist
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
import org.junit.Test

class JavaScriptMusicProviderContractTest {
    @Test
    fun artistSongsAndAlbumsPassOpaqueRemoteArtistIdAndBindProviderIdentity() = runBlocking {
        val invoker = RecordingJsonInvoker("mock.provider") { method, request ->
            val id = requireNotNull(request).getString("id")
            when (method) {
                "getArtistSongs" -> JSONArray()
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
                    .toString()

                "getArtistAlbums" -> JSONArray()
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
        val songs = requireNotNull(provider.getArtistSongs("  $opaqueArtistId  "))
        val albums = requireNotNull(provider.getArtistAlbums("  $opaqueArtistId  "))

        assertEquals(
            listOf(
                "getArtistSongs" to opaqueArtistId,
                "getArtistAlbums" to opaqueArtistId
            ),
            invoker.calls.map { (method, payload) -> method to payload?.getString("id") }
        )
        assertEquals(1, songs.size)
        assertEquals(ExtensionTrackRef("mock.provider", "song-for-$opaqueArtistId"), songs.single().trackRef)
        assertEquals("Different Stage Name", songs.single().artist)
        assertEquals(1, albums.size)
        assertEquals(ProviderEntityIdentity("mock.provider", "album-for-$opaqueArtistId"), albums.single().identity)
        assertEquals(6, albums.single().songCount)

        assertNull(provider.getArtistSongs("   "))
        assertNull(provider.getArtistAlbums(""))
        assertEquals(2, invoker.calls.size)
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
                    .put("nextCursor", JSONObject.NULL)
                    .toString()

                else -> throw AssertionError("Undeclared method invoked: $method")
            }
        }
        val provider = JavaScriptMusicProvider(
            runtime = invoker,
            capabilities = CanonicalAtomicCapabilitySet.of(AtomicCapabilityId.SearchArtistPage)
        )

        val searchPage = provider.searchPage(
            ProviderSearchRequest(keyword = "Legacy", category = ProviderSearchCategory.User)
        )
        val artist = searchPage.results.single() as ProviderArtist
        assertEquals("remote-artist-uuid", artist.id)
        assertNull(provider.getAlbumSongs("remote-album-uuid"))
        assertNull(provider.getArtistSongs(artist.id))
        assertNull(provider.getArtistAlbums(artist.id))
        assertNull(provider.getArtistPlaylists(artist.id))
        assertNull(provider.getSongs())
        assertNull(provider.getAlbums())
        assertEquals(listOf("searchPage"), invoker.calls.map { it.first })
    }

    @Test
    fun albumSongsAndArtistPlaylistsPassOpaqueIdsPreserveAlbumOrderAndStayIsolatedFromUserPlaylists() = runBlocking {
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
                    val artistId = requireNotNull(request).getString("id")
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
        val artistPlaylists = requireNotNull(provider.getArtistPlaylists("  $opaqueArtistId  "))

        assertEquals(
            listOf(
                "getAlbumSongs" to opaqueAlbumId,
                "getArtistPlaylists" to opaqueArtistId
            ),
            invoker.calls.map { (method, payload) -> method to payload?.getString("id") }
        )
        // Exact order, multi-artist track, and reprise duplicate are preserved
        assertEquals(
            listOf("track-intro", "track-guest", "track-intro"),
            albumSongs.map { it.id }
        )
        assertEquals(
            listOf("Album Owner", "Guest Artist", "Album Owner"),
            albumSongs.map { it.artist }
        )
        assertEquals(1, artistPlaylists.size)
        assertEquals(
            ProviderEntityIdentity("mock.provider", "pl-for-$opaqueArtistId"),
            artistPlaylists.single().identity
        )
        assertEquals("Target User", artistPlaylists.single().creator)
        assertEquals(12, artistPlaylists.single().songCount)

        // UserPlaylistsList was not declared -> must return null without calling getUserPlaylists
        assertNull(provider.getUserPlaylists())
        assertNull(provider.getAlbumSongs("   "))
        assertNull(provider.getArtistPlaylists(""))
        assertEquals(2, invoker.calls.size)
    }

    @Test
    fun artistCapabilitiesAreAuthorizedIndependentlyFromCatalogAndFromEachOther() = runBlocking {
        val invoker = RecordingJsonInvoker("partial.artist") { method, request ->
            if (method == "getArtistSongs") {
                JSONArray().put(
                    JSONObject()
                        .put("id", "s-${request?.getString("id")}")
                        .put("title", "Track")
                        .put("artist", "Artist")
                ).toString()
            } else {
                throw AssertionError("Unexpected method: $method")
            }
        }
        val provider = JavaScriptMusicProvider(
            runtime = invoker,
            capabilities = CanonicalAtomicCapabilitySet.of(AtomicCapabilityId.ArtistSongsList)
        )

        assertEquals("s-artist-a", provider.getArtistSongs("artist-a")?.single()?.id)
        assertNull(provider.getArtistAlbums("artist-a"))
        assertNull(provider.getSongs())
        assertNull(provider.getAlbums())
        assertTrue(invoker.calls.all { it.first == "getArtistSongs" })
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
