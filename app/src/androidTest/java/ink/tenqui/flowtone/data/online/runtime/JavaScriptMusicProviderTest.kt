package ink.tenqui.flowtone.data.online.runtime

import android.content.Context
import androidx.javascriptengine.JavaScriptSandbox
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import ink.tenqui.flowtone.data.online.DefaultArtistAlbumsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistPlaylistsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistSongsPageSize
import ink.tenqui.flowtone.data.online.ExtensionRuntimeState
import ink.tenqui.flowtone.data.online.buildCompletedExtensionRuntimeState
import ink.tenqui.flowtone.data.online.createRegisteredMusicProvider
import ink.tenqui.flowtone.data.online.ProviderAlbum
import ink.tenqui.flowtone.data.online.ProviderArtist
import ink.tenqui.flowtone.data.online.ProviderCollectionPage
import ink.tenqui.flowtone.data.online.ProviderCollectionPageRequest
import ink.tenqui.flowtone.data.online.ProviderEntityIdentity
import ink.tenqui.flowtone.data.online.ProviderLikedSongs
import ink.tenqui.flowtone.data.online.ProviderPlaylist
import ink.tenqui.flowtone.data.online.ProviderSearchCategory
import ink.tenqui.flowtone.data.online.ProviderSearchRequest
import ink.tenqui.flowtone.data.online.ProviderSong
import ink.tenqui.flowtone.data.online.capability.AtomicCapabilityId
import ink.tenqui.flowtone.data.online.capability.CanonicalAtomicCapabilitySet
import ink.tenqui.flowtone.core.online.ExtensionTrackRef
import ink.tenqui.flowtone.core.online.ExtensionPlaybackResourceType
import ink.tenqui.flowtone.playback.PlaybackLinkResolutionFailure
import ink.tenqui.flowtone.playback.playbackFailureDetails
import ink.tenqui.flowtone.playback.resolvePlaybackLink
import ink.tenqui.flowtone.data.online.network.ExtensionHttpRequest
import ink.tenqui.flowtone.data.online.network.ExtensionHttpResponse
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkClient
import ink.tenqui.flowtone.data.online.packageformat.ExtensionManifestParser
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.viewmodel.ActiveProviderArtistDemand
import ink.tenqui.flowtone.viewmodel.ProviderArtistWorkRequirement
import ink.tenqui.flowtone.viewmodel.ProviderCatalogLoadState
import ink.tenqui.flowtone.viewmodel.ProviderLibraryCatalogCoordinator
import ink.tenqui.flowtone.viewmodel.ProviderLibraryCatalogGateway
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.Collections
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JavaScriptMusicProviderTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var host: JavaScriptSandboxHost
    private lateinit var cacheRoot: File
    private val runtimes = mutableListOf<JavaScriptExtensionRuntime>()

    @Before fun setUp() {
        assumeTrue(JavaScriptSandbox.isSupported())
        host = JavaScriptSandboxHost(context)
        cacheRoot = Files.createTempDirectory(context.cacheDir.toPath(), "js-music-cache").toFile()
    }

    @After fun tearDown() {
        runtimes.forEach { it.close() }
        if (::host.isInitialized) host.close()
        if (::cacheRoot.isInitialized) cacheRoot.deleteRecursively()
    }

    @Test fun searchPageSendsRequestAndParsesPage() = runBlocking {
        val provider = provider("""
            globalThis.flowtoneExtension = { async searchPage(request) {
              return { results:[{id:'playlist-1',title:request.keyword + '|' + request.category + '|' + request.cursor + '|' + request.limit,artist:'Creator',category:'playlist',metadata:[{type:'track_count',value:24},{type:'creator',text:'Creator'}]}], nextCursor:'opaque-next' };
            }};
        """.trimIndent())

        val page = provider.searchPage(ProviderSearchRequest("miku", ProviderSearchCategory.Playlist, null, 20))

        assertEquals(listOf("playlist-1"), page.results.map { it.id })
        assertEquals("opaque-next", page.nextCursor)
        assertEquals("miku|playlist|null|20", page.results.single().title)
        assertEquals(
            listOf("track_count", "creator"),
            page.results.single().metadata?.map { it.type }
        )
        assertEquals(24L, page.results.single().metadata?.first()?.value)
    }

    @Test fun searchPageAcceptsNullCursorAndNormalEmptyResults() = runBlocking {
        val provider = provider("""globalThis.flowtoneExtension = { async searchPage() { return {results:[],nextCursor:null}; } };""")
        val page = provider.searchPage(ProviderSearchRequest("miku", ProviderSearchCategory.Single, "opaque"))
        assertTrue(page.results.isEmpty())
        assertNull(page.nextCursor)
    }

    @Test fun songSearchCapabilityDoesNotAuthorizeOtherCategories() = runBlocking {
        val provider = provider(
            script = """
                globalThis.flowtoneExtension = { async searchPage(request) {
                  if (request.category !== 'single') throw new Error('unexpected category');
                  return {results:[{id:'song-1',title:'Song',artist:'Artist',category:'single'}],nextCursor:null};
                }};
            """.trimIndent(),
            capabilities = CanonicalAtomicCapabilitySet.of(AtomicCapabilityId.SearchSongPage)
        )

        assertEquals(1, provider.searchPage(request(ProviderSearchCategory.Single)).results.size)
        assertTrue(provider.searchPage(request(ProviderSearchCategory.Album)).results.isEmpty())
        assertTrue(provider.searchPage(request(ProviderSearchCategory.Playlist)).results.isEmpty())
        assertTrue(provider.searchPage(request(ProviderSearchCategory.User)).results.isEmpty())
    }

    @Test fun albumSearchCapabilityDoesNotAuthorizeSongSearch() = runBlocking {
        val provider = provider(
            script = """
                globalThis.flowtoneExtension = { async searchPage(request) {
                  if (request.category !== 'album') throw new Error('unexpected category');
                  return {results:[{id:'album-1',title:'Album',artist:'Artist',category:'album'}],nextCursor:null};
                }};
            """.trimIndent(),
            capabilities = CanonicalAtomicCapabilitySet.of(AtomicCapabilityId.SearchAlbumPage)
        )

        assertEquals(1, provider.searchPage(request(ProviderSearchCategory.Album)).results.size)
        assertTrue(provider.searchPage(request(ProviderSearchCategory.Single)).results.isEmpty())
    }

    @Test fun undeclaredProviderMethodsAreNotInvoked() = runBlocking {
        val provider = provider(
            script = """
                globalThis.flowtoneExtension = {
                  async getSearchLanding() { throw new Error('landing invoked'); },
                  async getSongs() { throw new Error('songs invoked'); },
                  async getAlbums() { throw new Error('albums invoked'); },
                  async getArtistSongs() { throw new Error('artist songs invoked'); },
                  async getArtistAlbums() { throw new Error('artist albums invoked'); },
                  async getPlaylistSongs() { throw new Error('playlist invoked'); },
                  async getLikedSongs() { throw new Error('liked songs invoked'); },
                  async resolvePersistentSong() { throw new Error('persistent invoked'); },
                  async getPlaybackResource() { throw new Error('playback invoked'); }
                };
            """.trimIndent(),
            capabilities = CanonicalAtomicCapabilitySet.Empty
        )

        assertNull(provider.getSearchLanding())
        assertNull(provider.getSongs())
        assertNull(provider.getAlbums())
        assertNull(provider.getArtistSongs(ProviderCollectionPageRequest("artist-1", 20)))
        assertNull(provider.getArtistAlbums(ProviderCollectionPageRequest("artist-1", 12)))
        assertNull(provider.getPlaylistSongs("playlist-1"))
        assertNull(provider.getLikedSongs())
        assertNull(provider.resolvePersistentSong("persistent-1"))
        assertNull(provider.getPlaybackResource(testSong()))
    }

    @Test fun likedSongsUseTheProviderBoundSongProtocol() = runBlocking {
        val provider = provider(
            script = """
                globalThis.flowtoneExtension = {
                  async getLikedSongs(...args) {
                    if (args.length !== 0) throw new Error('unexpected arguments');
                    const song = {id:'liked-1', title:'Liked Song', artist:'Artist', durationMs:12000,
                      artworkUrl:'https://example.com/art.png', persistentId:'stable-1', sourceHost:'example.com',
                      providerId:'spoofed-provider'};
                    return [song, song];
                  }
                };
            """.trimIndent(),
            capabilities = CanonicalAtomicCapabilitySet.of(AtomicCapabilityId.UserLikedSongsList)
        )
        val song = requireNotNull(provider.getLikedSongs()).single()

        assertEquals(ExtensionTrackRef("example.music", "liked-1"), song.trackRef)
        assertEquals("Liked Song", song.title)
        assertEquals("Artist", song.artist)
        assertEquals(12_000L, song.durationMs)
        assertEquals("https://example.com/art.png", song.artwork?.url)
        assertEquals("stable-1", song.persistentId)
        assertEquals("example.com", song.sourceHost)
        assertNull(provider.getUserPlaylists())
        val runtimeOnly = song.copy(trackRef = ExtensionTrackRef("example.music", "runtime-only"), persistentId = null)
        val selection = ink.tenqui.flowtone.ui.library.providerPlaylistSelectableSongs(listOf(song, runtimeOnly))
        assertEquals(listOf(song, runtimeOnly), selection.map { it.providerSong })
        assertEquals(2, selection.map { it.selectionKey }.toSet().size)
        assertNotNull(selection[0].track)
        assertNull(selection[1].track)
    }

    @Test fun likedSongStateCheckUsesOnlyRequestedProviderTrackIdsAndKeepsMissingResultsUnknown() = runBlocking {
        val provider = provider(
            script = """
                globalThis.flowtoneExtension = {
                  async getLikedSongStates({trackRefs}) {
                    if (trackRefs.map(ref => ref.id).join(',') !== 'liked-1,not-liked-1,missing-1') {
                      throw new Error('unexpected track refs');
                    }
                    return [
                      {id:'liked-1',liked:true},
                      {id:'not-liked-1',liked:false},
                      {id:'not-boolean',liked:'false'},
                      {id:'outside-request',liked:true}
                    ];
                  }
                };
            """.trimIndent(),
            capabilities = CanonicalAtomicCapabilitySet.of(AtomicCapabilityId.UserLikedSongsCheck)
        )
        val liked = ExtensionTrackRef("example.music", "liked-1")
        val notLiked = ExtensionTrackRef("example.music", "not-liked-1")
        val missing = ExtensionTrackRef("example.music", "missing-1")

        val states = requireNotNull(provider.getLikedSongStates(listOf(liked, notLiked, missing, liked)))

        assertEquals(mapOf(liked to true, notLiked to false), states)
    }

    @Test fun undeclaredLikedSongStateMethodIsNotInvoked() = runBlocking {
        val provider = provider(
            script = """globalThis.flowtoneExtension = { async getLikedSongStates() { throw new Error('state check invoked'); } };""",
            capabilities = CanonicalAtomicCapabilitySet.Empty
        )

        assertNull(provider.getLikedSongStates(listOf(ExtensionTrackRef("example.music", "song-1"))))
    }

    @Test fun likedSongWriteRequiresCapabilityAndExplicitSuccess() = runBlocking {
        val script = """
            globalThis.flowtoneExtension = { async setLikedSongState({trackRef, liked}) {
              if (trackRef.id !== 'song-1') throw new Error('unexpected song');
              return {success: liked};
            }};
        """.trimIndent()
        val enabled = provider(script, capabilities = CanonicalAtomicCapabilitySet.of(AtomicCapabilityId.UserLikedSongsWrite))
        val disabled = provider(script, capabilities = CanonicalAtomicCapabilitySet.Empty)
        val ref = ExtensionTrackRef("example.music", "song-1")
        assertTrue(enabled.setLikedSongState(ref, true))
        assertEquals(false, enabled.setLikedSongState(ref, false))
        assertEquals(false, disabled.setLikedSongState(ref, true))
    }

    @Test fun declaredProviderMethodsAreInvoked() = runBlocking {
        val provider = provider(
            script = """
                globalThis.flowtoneExtension = {
                  async getSearchLanding() { return {blocks:[]}; },
                  async getSongs() { return [{id:'song-1',title:'Song',artist:'Artist'}]; },
                  async getAlbums() { return [{id:'album-1',title:'Album',artist:'Artist'}]; },
                  async getArtistSongs({id, limit, cursor}) {
                    return {items:[{id:'artist-song:' + id,title:'Artist Song',artist:'Artist'}],nextCursor:null};
                  },
                  async getArtistAlbums({id, limit, cursor}) {
                    return {items:[{id:'artist-album:' + id,title:'Artist Album',artist:'Artist'}],nextCursor:null};
                  },
                  async getPlaylistSongs() { return [{id:'song-2',title:'Playlist Song',artist:'Artist'}]; },
                  async resolvePersistentSong() { return {id:'song-3',title:'Persistent Song',artist:'Artist'}; },
                  async getPlaybackResource() { return {type:'progressive',url:'https://example.com/song.mp3'}; }
                };
            """.trimIndent(),
            capabilities = CanonicalAtomicCapabilitySet.of(
                AtomicCapabilityId.SearchLandingGet,
                AtomicCapabilityId.CatalogSongsList,
                AtomicCapabilityId.CatalogAlbumsList,
                AtomicCapabilityId.ArtistSongsList,
                AtomicCapabilityId.ArtistAlbumsList,
                AtomicCapabilityId.PlaylistSongsRead,
                AtomicCapabilityId.SongPersistentResolve,
                AtomicCapabilityId.PlaybackResourceResolve
            )
        )

        assertNotNull(provider.getSearchLanding())
        assertEquals("song-1", provider.getSongs()?.single()?.id)
        assertEquals("album-1", provider.getAlbums()?.single()?.id)
        assertEquals(
            "artist-song:opaque:user:42",
            provider.getArtistSongs(ProviderCollectionPageRequest(" opaque:user:42 ", 20))?.items?.single()?.id
        )
        assertEquals(
            "artist-album:opaque:user:42",
            provider.getArtistAlbums(ProviderCollectionPageRequest(" opaque:user:42 ", 12))?.items?.single()?.id
        )
        assertEquals("song-2", provider.getPlaylistSongs("playlist-1")?.single()?.id)
        assertEquals("song-3", provider.resolvePersistentSong("persistent-1")?.id)
        assertNotNull(provider.getPlaybackResource(testSong()))
    }

    @Test fun playbackLinkFailuresFromJavaScriptUseTheSameSafeMessage() = runBlocking {
        val bodies = listOf(
            "return null;",
            "return {type:'progressive',url:'https://'};",
            "throw new Error('private JavaScript diagnostic');"
        )
        for (body in bodies) {
            val provider = provider(
                "globalThis.flowtoneExtension = {async getPlaybackResource() { $body }};"
            )
            val error = runCatching {
                resolvePlaybackLink { provider.getPlaybackResource(testSong()) }
            }.exceptionOrNull()

            assertTrue(error is PlaybackLinkResolutionFailure)
            assertEquals("获取播放链接失败", playbackFailureDetails(error!!))
        }
    }

    @Test fun existingProgressiveAndHlsPlaybackResourcesRemainSupported() = runBlocking {
        for ((type, expected) in listOf(
            "progressive" to ExtensionPlaybackResourceType.Progressive,
            "hls" to ExtensionPlaybackResourceType.Hls
        )) {
            val provider = provider(
                "globalThis.flowtoneExtension = {async getPlaybackResource() { " +
                    "return {type:'$type',url:'https://example.com/stream?token=abc'}; }};"
            )
            val resource = resolvePlaybackLink { provider.getPlaybackResource(testSong()) }

            assertEquals(expected, resource.type)
            assertEquals("https://example.com/stream?token=abc", resource.url)
        }
    }

    @Test fun providerItemMayOmitArtwork() = runBlocking {
        val provider = provider("""
            globalThis.flowtoneExtension = { async searchPage() { return { results:[
              {id:'no-artwork',title:'No artwork',artist:'Creator',category:'user'}
            ], nextCursor:null }; } };
        """.trimIndent())

        val artist = provider.searchPage(ProviderSearchRequest("miku", ProviderSearchCategory.User))
            .results.single() as ProviderArtist
        assertNull(artist.artwork)
        assertNull(artist.largeArtwork)
    }

    @Test fun searchPageIgnoresMalformedAndWrongCategoryItems() = runBlocking {
        val provider = provider("""
            globalThis.flowtoneExtension = { async searchPage() { return { results:[
              {id:'wrong',title:'Wrong',artist:'Artist',category:'single'},
              {id:'bad',title:'',artist:'Artist',category:'playlist'},
              {id:'good',title:'Good',artist:'Artist',category:'playlist'}
            ], nextCursor:null }; } };
        """.trimIndent())
        val page = provider.searchPage(ProviderSearchRequest("miku", ProviderSearchCategory.Playlist))
        assertEquals(listOf("good"), page.results.map { it.id })
    }

    @Test fun metadataMissingAndEmptyRemainDistinguishable() = runBlocking {
        val provider = provider("""
            globalThis.flowtoneExtension = { async searchPage() { return { results:[
              {id:'missing',title:'Missing',artist:'Creator',category:'playlist'},
              {id:'empty',title:'Empty',artist:'Creator',category:'playlist',metadata:[]}
            ], nextCursor:null }; } };
        """.trimIndent())

        val page = provider.searchPage(ProviderSearchRequest("miku", ProviderSearchCategory.Playlist))

        assertEquals(null, page.results.first { it.id == "missing" }.metadata)
        assertEquals(emptyList<Any>(), page.results.first { it.id == "empty" }.metadata)
    }

    @Test fun malformedMetadataItemsAreSkippedAndOrderIsKept() = runBlocking {
        val provider = provider("""
            globalThis.flowtoneExtension = { async searchPage() { return { results:[
              {id:'playlist',title:'Playlist',artist:'Creator',category:'playlist',metadata:[
                {type:'track_count',value:24}, {}, {type:'creator',text:'Creator'},
                {type:'text',text:'custom'}, {type:'ignored',value:1}
              ]}
            ], nextCursor:null }; } };
        """.trimIndent())

        val result = provider.searchPage(ProviderSearchRequest("miku", ProviderSearchCategory.Playlist)).results.single()

        assertEquals(listOf("track_count", "creator", "text"), result.metadata?.map { it.type })
    }

    @Test fun entityCollectionsUseNoArgumentMethodsAndStructuredModels() = runBlocking {
        val provider = provider(
            script = """
                globalThis.flowtoneExtension = {
                  async getSongs() { return [
                    {id:'song-1',title:'Song',artists:[{id:'artist-1',name:'Artist'}],album:{id:'album-1',title:'Album'},durationMs:1234},
                    {id:'song-1',title:'Duplicate'}
                  ]; },
                  async getAlbums() { return [
                    {id:'album-1',title:'Album',artists:[{id:'artist-1',name:'Artist'}],songCount:1},
                    {id:'album-1',title:'Duplicate'}
                  ]; }
                };
            """.trimIndent(),
            capabilities = CanonicalAtomicCapabilitySet.of(
                AtomicCapabilityId.CatalogSongsList,
                AtomicCapabilityId.CatalogAlbumsList
            )
        )

        val song = provider.getSongs()?.single() as ProviderSong
        val album = provider.getAlbums()?.single() as ProviderAlbum

        assertEquals("song-1", song.id)
        assertEquals("artist-1", song.artists.single().remoteId)
        assertEquals("album-1", song.album?.remoteId)
        assertEquals(1234L, song.durationMs)
        assertEquals("album-1", album.id)
        assertEquals("artist-1", album.artists.single().remoteId)
        assertEquals(1, album.songCount)
    }

    @Test fun unavailableCollectionsDoNotInvokeMissingMethods() = runBlocking {
        val provider = provider("globalThis.flowtoneExtension = {};")

        assertNull(provider.getSongs())
        assertNull(provider.getAlbums())
    }

    @Test fun searchAndCollectionMergeEntityMetadataByField() = runBlocking {
        val provider = provider(
            script = """
                globalThis.flowtoneExtension = {
                  async searchPage() { return {results:[
                    {id:'song-1',title:'Song',artist:'Artist',artworkUrl:'https://example.com/song.jpg',category:'single'}
                  ],nextCursor:null}; },
                  async getSongs() { return [
                    {id:'song-1',title:'Song',artist:'Artist',durationMs:9876}
                  ]; }
                };
            """.trimIndent(),
            capabilities = CanonicalAtomicCapabilitySet.of(AtomicCapabilityId.CatalogSongsList)
        )

        val searchSong = provider.searchPage(
            ProviderSearchRequest("song", ProviderSearchCategory.Single)
        ).results.single() as ProviderSong
        val collectionSong = provider.getSongs()?.single() as ProviderSong

        assertEquals(searchSong.identity, collectionSong.identity)
        assertEquals(searchSong.artwork, collectionSong.artwork)
        assertEquals(9876L, collectionSong.durationMs)
    }

    @Test fun artistOverviewConcurrentCollectionPagesDispatchHttpOverRealAndroidIsolateAndLoadIntoCoordinator() = runBlocking {
        val observedPaths = Collections.synchronizedList(mutableListOf<String>())
        val network = object : ExtensionNetworkClient {
            override suspend fun execute(request: ExtensionHttpRequest): ExtensionHttpResponse {
                val uri = URI(request.url)
                observedPaths += "${uri.path}?${uri.rawQuery.orEmpty()}"
                val body = when (uri.path) {
                    "/search/users" -> """
                        {"collection":[{
                          "kind":"user",
                          "id":7,
                          "urn":"soundcloud:users:7",
                          "username":"seven-artist",
                          "avatar_url":"https://example.com/avatar-7-large.jpg",
                          "visuals":{"visuals":[{"visual_url":"https://example.com/banner-7.jpg"}]}
                        }],"next_href":null}
                    """.trimIndent()
                    "/users/7/tracks" -> {
                        if (uri.rawQuery.orEmpty().contains("offset=p2")) {
                            """
                                {"collection":[
                                  ${
                                (703..711).joinToString(",") { id ->
                                    """{"kind":"track","id":$id,"title":"Song $id","streamable":true,"duration":180000}"""
                                }
                            }
                                ],"next_href":"https://example.com/users/7/tracks?offset=p3&limit=50"}
                            """.trimIndent()
                        } else {
                            """
                                {"collection":[
                                  {"kind":"track","id":701,"title":"Real Isolate Song","streamable":true,"duration":180000},
                                  {"kind":"track","id":702,"title":"Blocked Song","streamable":true,"policy":"BLOCK"}
                                ],"next_href":"https://example.com/users/7/tracks?offset=p2&limit=50"}
                            """.trimIndent()
                        }
                    }
                    "/users/7/albums" -> """
                        {"collection":[
                          {"kind":"album","urn":"soundcloud:albums:801","title":"Real Isolate Album","track_count":6}
                        ],"next_href":null}
                    """.trimIndent()
                    "/users/7/playlists" -> """
                        {"collection":[
                          {"kind":"playlist","is_album":true,"id":801,"title":"Album Filtered Out","track_count":6},
                          {"kind":"playlist","is_album":false,"id":901,"title":"Real Public Playlist","track_count":4}
                        ],"next_href":null}
                    """.trimIndent()
                    else -> error("Unexpected HTTP path: ${uri.path}")
                }
                return ExtensionHttpResponse(
                    200,
                    mapOf("Content-Type" to listOf("application/json")),
                    body.encodeToByteArray()
                )
            }
        }

        val capabilities = CanonicalAtomicCapabilitySet.of(
            AtomicCapabilityId.SearchArtistPage,
            AtomicCapabilityId.ArtistSongsList,
            AtomicCapabilityId.ArtistAlbumsList,
            AtomicCapabilityId.ArtistPlaylistsList
        )
        val provider = provider(
            script = """
                (() => {
                  "use strict";
                  const API_BASE = "https://example.com";
                  const cachedUsers = new Map();

                  function nonEmptyString(v) { return typeof v === "string" && v.trim() ? v.trim() : null; }
                  function numericId(v, entity) {
                    const text = nonEmptyString(v);
                    if (!text) return null;
                    const m = new RegExp("^soundcloud:" + entity + ":(\\d+)$").exec(text);
                    return m ? m[1] : (/^\d+$/.test(text) ? text : null);
                  }
                  async function apiGet(url) {
                    const res = await flowtone.http.request({ method: "GET", url });
                    if (res.status < 200 || res.status >= 300) throw new Error("HTTP_" + res.status);
                    return JSON.parse(res.body);
                  }
                  async function fetchArtistCollectionPage(request, endpoint, defaultLimit, mapItem) {
                    const userNumeric = numericId(request && request.id, "users");
                    if (!userNumeric) throw new Error("SoundCloud artist ID rejected");
                    const limit = Number.isFinite(Number(request && request.limit)) ? Number(request.limit) : defaultLimit;
                    const cursor = nonEmptyString(request && request.cursor);
                    const path = "/users/" + encodeURIComponent(userNumeric) + "/" + endpoint;
                    const url = cursor || (API_BASE + path + "?limit=" + limit + "&linked_partitioning=1");
                    const data = await apiGet(url);
                    const owner = cachedUsers.get(userNumeric) || { username: "Unknown" };
                    const items = [];
                    for (const entry of (data.collection || [])) {
                      const mapped = mapItem(entry, owner);
                      if (mapped) items.push(mapped);
                    }
                    return { items, nextCursor: nonEmptyString(data.next_href) };
                  }

                  globalThis.flowtoneExtension = Object.freeze({
                    async searchPage(request) {
                      const data = await apiGet(API_BASE + "/search/users?q=" + encodeURIComponent(request.keyword) + "&limit=" + request.limit);
                      const results = (data.collection || []).map(u => {
                        cachedUsers.set(String(u.id), u);
                        return {
                          id: "soundcloud:users:" + u.id,
                          title: u.username,
                          artist: u.username,
                          category: "user",
                          artworkUrl: u.avatar_url,
                          bannerUrl: u.visuals && u.visuals.visuals[0] && u.visuals.visuals[0].visual_url
                        };
                      });
                      return { results, nextCursor: null };
                    },
                    getArtistSongs: (req) => fetchArtistCollectionPage(req, "tracks", 50, (t, owner) => {
                      if (t.policy === "BLOCK" || t.streamable === false) return null;
                      return { id: "soundcloud:tracks:" + t.id, title: t.title, artist: owner.username, sourceHost: "example.com" };
                    }),
                    getArtistAlbums: (req) => fetchArtistCollectionPage(req, "albums", 30, (a, owner) => {
                      const num = numericId(a.urn, "albums") || String(a.id || "");
                      return num ? { id: "soundcloud:albums:" + num, title: a.title, artist: owner.username, songCount: a.track_count } : null;
                    }),
                    getArtistPlaylists: (req) => fetchArtistCollectionPage(req, "playlists", 30, (p, owner) => {
                      if (p.is_album === true) return null;
                      return { id: "soundcloud:playlists:" + p.id, title: p.title, creator: owner.username, songCount: p.track_count };
                    })
                  });
                })();
            """.trimIndent(),
            capabilities = capabilities,
            network = network
        )

        val searchPage = provider.searchPage(
            ProviderSearchRequest("seven", ProviderSearchCategory.User, limit = 20)
        )
        val artist = searchPage.results.single() as ProviderArtist
        assertEquals("soundcloud:users:7", artist.id)

        val gateway = RealRuntimeTestGateway(provider)
        val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
        coordinator.setActiveProviderArtistDemand(
            ActiveProviderArtistDemand(artist.identity, ProviderArtistWorkRequirement.All)
        )

        val settled = withTimeout(5_000L) {
            coordinator.state.first { state ->
                val songs = state.providerArtistSongPages[artist.identity]
                val albums = state.providerArtistAlbumPages[artist.identity]
                val playlists = state.providerArtistPlaylistPages[artist.identity]
                songs?.initialLoadState == ProviderCatalogLoadState.Loaded &&
                    !songs.isLoadingMore &&
                    albums?.initialLoadState == ProviderCatalogLoadState.Loaded &&
                    !albums.isLoadingMore &&
                    playlists?.initialLoadState == ProviderCatalogLoadState.Loaded &&
                    !playlists.isLoadingMore
            }
        }

        assertEquals(
            listOf("soundcloud:tracks:701") + (703..711).map { "soundcloud:tracks:$it" },
            settled.providerArtistSongPages.getValue(artist.identity).items.map { it.id }
        )
        assertEquals(
            "https://example.com/users/7/tracks?offset=p3&limit=50",
            settled.providerArtistSongPages.getValue(artist.identity).nextCursor
        )
        assertEquals(listOf("soundcloud:albums:801"), settled.providerArtistAlbumPages.getValue(artist.identity).items.map { it.id })
        assertEquals(
            listOf("soundcloud:playlists:901"),
            settled.providerArtistPlaylistPages.getValue(artist.identity).items.map { it.identity.remoteId }
        )
        assertTrue(observedPaths.contains("/users/7/tracks?limit=50&linked_partitioning=1"))
        assertTrue(observedPaths.contains("/users/7/tracks?offset=p2&limit=50"))
        assertTrue(observedPaths.contains("/users/7/albums?limit=30&linked_partitioning=1"))
        assertTrue(observedPaths.contains("/users/7/playlists?limit=30&linked_partitioning=1"))
    }

    @Test fun preHttpJavaScriptErrorsPropagateAsFailedStateInsteadOfDisguisingAsEmptyCollection() = runBlocking {
        val capabilities = CanonicalAtomicCapabilitySet.of(
            AtomicCapabilityId.ArtistSongsList,
            AtomicCapabilityId.ArtistAlbumsList
        )
        val provider = provider(
            script = """
                globalThis.flowtoneExtension = {
                  async getArtistSongs(request) {
                    if (!/^soundcloud:users:\d+$/.test(String(request && request.id || ""))) {
                      throw new Error("SoundCloud artist ID rejected");
                    }
                    return { items: [], nextCursor: null };
                  },
                  async getArtistAlbums() {
                    // Simulate referencing an unprovided global in Android bare V8 isolate before HTTP
                    return nonExistentNodeOrBrowserGlobal.parse("https://example.com");
                  }
                };
            """.trimIndent(),
            capabilities = capabilities
        )

        try {
            provider.getArtistSongs(ProviderCollectionPageRequest("soundcloud:albums:42", DefaultArtistSongsPageSize))
            fail("Expected invalid artist ID error from real JS isolate")
        } catch (_: Throwable) {
            // Expected
        }

        val gateway = RealRuntimeTestGateway(provider)
        val coordinator = ProviderLibraryCatalogCoordinator(this, gateway, { _, _, _ -> })
        val invalidIdentity = ProviderEntityIdentity("example.music", "soundcloud:albums:42")
        coordinator.setActiveProviderArtistDemand(
            ActiveProviderArtistDemand(invalidIdentity, ProviderArtistWorkRequirement.All)
        )

        val settled = withTimeout(5_000L) {
            coordinator.state.first { state ->
                state.providerArtistSongPages[invalidIdentity]?.initialLoadState == ProviderCatalogLoadState.Failed &&
                    state.providerArtistAlbumPages[invalidIdentity]?.initialLoadState == ProviderCatalogLoadState.Failed
            }
        }
        assertFalse(settled.providerArtistSongPages.getValue(invalidIdentity).isTrulyEmpty)
        assertFalse(settled.providerArtistAlbumPages.getValue(invalidIdentity).isTrulyEmpty)
    }

    private fun request(category: ProviderSearchCategory) =
        ProviderSearchRequest(keyword = "query", category = category)

    private fun testSong() = ProviderSong(
        trackRef = ExtensionTrackRef("example.music", "song-1"),
        title = "Song",
        artist = "Artist"
    )

    private suspend fun provider(
        script: String,
        capabilities: CanonicalAtomicCapabilitySet = DefaultCapabilities,
        network: ExtensionNetworkClient = unusedNetwork()
    ): JavaScriptMusicProvider {
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "js-music-provider").toFile()
        directory.resolve("main.js").writeText(script)
        val capabilityJson = capabilities.values.joinToString(",") { "\"${it.value}\"" }
        val descriptor = ExtensionManifestParser.parseNormalized(
            """
                {"formatVersion":2,"id":"example.music","name":"Example","version":"1","author":"Test",
                "entry":"main.js","capabilities":[$capabilityJson],"musicSources":["example.com"],
                "permissions":{"network":{"origins":["https://example.com"]}}}
            """.trimIndent()
        )
        val installed = InstalledExtension(descriptor, directory, true)
        val runtime = JavaScriptExtensionRuntime(installed, requireNotNull(host.createIsolate()), network, ExtensionPrivateCache(cacheRoot))
        runtime.start()
        runtimes += runtime
        return requireNotNull(createRegisteredMusicProvider(installed, runtime))
    }

    private class RealRuntimeTestGateway(
        private val provider: JavaScriptMusicProvider
    ) : ProviderLibraryCatalogGateway {
        override val runtimeState = MutableStateFlow(
            buildCompletedExtensionRuntimeState(
                generation = 1L,
                accountContextGeneration = 0L,
                installedExtensionCount = 1,
                providers = mapOf("example.music" to provider)
            )
        )
        override fun providerCapabilities(extensionId: String): CanonicalAtomicCapabilitySet =
            runtimeState.value.capabilitiesFor(extensionId) ?: CanonicalAtomicCapabilitySet.Empty
        override fun providerCapabilitiesSnapshot(
            extensionId: String,
            runtime: ExtensionRuntimeState
        ): CanonicalAtomicCapabilitySet? = runtime.capabilitiesFor(extensionId)
        override fun isMusicProviderRuntimeAvailable(extensionId: String): Boolean =
            runtimeState.value.isProviderAvailable(extensionId)
        override fun isMusicProviderRuntimeAvailable(
            extensionId: String,
            runtime: ExtensionRuntimeState
        ): Boolean = runtime.isProviderAvailable(extensionId)
        override suspend fun getProviderSongs(extensionId: String, refresh: Boolean): List<ProviderSong>? =
            provider.getSongs()
        override suspend fun getProviderAlbums(extensionId: String, refresh: Boolean): List<ProviderAlbum>? =
            provider.getAlbums()
        override suspend fun getProviderArtistSongs(
            extensionId: String,
            request: ProviderCollectionPageRequest
        ): ProviderCollectionPage<ProviderSong>? = provider.getArtistSongs(request)
        override suspend fun getProviderArtistAlbums(
            extensionId: String,
            request: ProviderCollectionPageRequest
        ): ProviderCollectionPage<ProviderAlbum>? = provider.getArtistAlbums(request)
        override suspend fun getProviderArtistPlaylists(
            extensionId: String,
            request: ProviderCollectionPageRequest
        ): ProviderCollectionPage<ProviderPlaylist>? = provider.getArtistPlaylists(request)
        override suspend fun getProviderUserPlaylists(extensionId: String): List<ProviderPlaylist>? =
            provider.getUserPlaylists()
        override suspend fun getProviderLikedSongs(collection: ProviderLikedSongs): List<ProviderSong>? =
            provider.getLikedSongs()
        override suspend fun getProviderPlaylistSongs(extensionId: String, playlistId: String): List<ProviderSong>? =
            provider.getPlaylistSongs(playlistId)
    }

    private fun unusedNetwork() = object : ExtensionNetworkClient {
        override suspend fun execute(request: ExtensionHttpRequest) = ExtensionHttpResponse(200, emptyMap(), ByteArray(0))
    }

    private companion object {
        val DefaultCapabilities = CanonicalAtomicCapabilitySet.of(
            AtomicCapabilityId.SearchSongPage,
            AtomicCapabilityId.SearchAlbumPage,
            AtomicCapabilityId.SearchPlaylistPage,
            AtomicCapabilityId.SearchArtistPage,
            AtomicCapabilityId.SearchLandingGet,
            AtomicCapabilityId.PlaylistSongsRead,
            AtomicCapabilityId.SongPersistentResolve,
            AtomicCapabilityId.PlaybackResourceResolve
        )
    }
}
