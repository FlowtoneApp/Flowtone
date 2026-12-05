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
        assertNull(provider.getArtistSongs(artist.id))
        assertNull(provider.getArtistAlbums(artist.id))
        assertNull(provider.getSongs())
        assertNull(provider.getAlbums())
        assertEquals(listOf("searchPage"), invoker.calls.map { it.first })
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
