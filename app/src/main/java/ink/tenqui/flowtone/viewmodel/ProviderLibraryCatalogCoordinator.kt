package ink.tenqui.flowtone.viewmodel

import android.util.Log
import ink.tenqui.flowtone.core.online.ExtensionTrackRef
import ink.tenqui.flowtone.data.online.DefaultArtistAlbumsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistAlbumsPreviewCount
import ink.tenqui.flowtone.data.online.DefaultArtistPlaylistsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistPlaylistsPreviewCount
import ink.tenqui.flowtone.data.online.DefaultArtistSongsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistSongsPreviewCount
import ink.tenqui.flowtone.data.online.ExtensionManager
import ink.tenqui.flowtone.data.online.ExtensionRuntimeState
import ink.tenqui.flowtone.data.online.LibraryProviderOption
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
import ink.tenqui.flowtone.data.online.normalizeProviderPaginationCursor
import ink.tenqui.flowtone.data.online.providerScopedArtistAlbums
import ink.tenqui.flowtone.data.online.providerScopedArtistPlaylists
import ink.tenqui.flowtone.data.online.providerScopedArtistSongs
import ink.tenqui.flowtone.data.online.sanitizePaginationDiagnosticText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal data class ProviderLibraryState(
    val providerSongs: Map<String, List<ProviderSong>> = emptyMap(),
    val providerAlbums: Map<String, List<ProviderAlbum>> = emptyMap(),
    val providerAlbumSongs: Map<ProviderEntityIdentity, List<ProviderSong>> = emptyMap(),
    val providerArtistSongPages: Map<ProviderEntityIdentity, ProviderPaginatedCollectionState<ProviderSong>> = emptyMap(),
    val providerArtistAlbumPages: Map<ProviderEntityIdentity, ProviderPaginatedCollectionState<ProviderAlbum>> = emptyMap(),
    val providerArtistPlaylistPages: Map<ProviderEntityIdentity, ProviderPaginatedCollectionState<ProviderPlaylist>> = emptyMap(),
    val providerUserPlaylists: Map<String, List<ProviderPlaylist>> = emptyMap(),
    val providerPlaylistDetails: Map<String, ProviderPlaylistDetailState> = emptyMap(),
    val providerLikedSongs: Map<ProviderLikedSongs, ProviderLikedSongsState> = emptyMap(),
    val providerSongLikedStates: Map<ProviderSongLikedStateIdentity, ProviderSongLikedStatus> = emptyMap(),
    val likedStateRuntimeGeneration: Long = -1,
    val likedStateAccountGeneration: Long = -1,
    val libraryProviderOptions: List<LibraryProviderOption> = emptyList(),
    val libraryProviderSourcesResolved: Boolean = false,
    val providerSongCatalogLoadStates: Map<String, ProviderCatalogLoadState> = emptyMap(),
    val providerAlbumCatalogLoadStates: Map<String, ProviderCatalogLoadState> = emptyMap(),
    val providerAlbumSongLoadStates: Map<ProviderEntityIdentity, ProviderCatalogLoadState> = emptyMap(),
    val providerUserPlaylistLoadStates: Map<String, ProviderCatalogLoadState> = emptyMap()
)

private data class ProviderLikedSongStatusCacheKey(
    val providerId: String,
    val runtimeGeneration: Long,
    val accountContextGeneration: Long,
    val opaqueSongId: String
)

private data class CachedProviderLikedSongStatus(
    val status: ProviderSongLikedStatus,
    val lastAttemptAtMillis: Long
)

internal enum class ProviderArtistWorkRequirement {
    All,
    SongsOnly,
    AlbumsOnly,
    PlaylistsOnly
}

internal data class ActiveProviderArtistDemand(
    val identity: ProviderEntityIdentity,
    val requirement: ProviderArtistWorkRequirement,
    val sessionKey: Long = 0L
)

internal data class ActiveProviderAlbumDemand(
    val identity: ProviderEntityIdentity,
    val sessionKey: Long = 0L
)

internal const val ProviderLikedSongStatusBatchSize = 50
internal const val MaxAutoEmptyPageFollows = 2
internal const val MaxQueuePrepConsecutiveEmptyPages = 3
private const val UnknownRetryCooldownMillis = 5_000L
private const val MaxCachedLikedSongStatuses = 500

internal enum class ArtistCollectionKind(val wireKey: String) {
    Songs("artist-songs"),
    Albums("artist-albums"),
    Playlists("artist-playlists")
}

internal data class ArtistPaginationSessionKey(
    val runtimeGeneration: Long,
    val accountContextGeneration: Long,
    val kind: ArtistCollectionKind,
    val identity: ProviderEntityIdentity,
    val requestVersion: Long
)

private data class ArtistPageCallKey(
    val session: ArtistPaginationSessionKey,
    val cursor: String?
)

private class ActiveBrowseSessionState(
    var autoFollowsUsed: Int,
    val trackInitialAutoBudget: Boolean,
    var sessionAddedCount: Int = 0
)

private class ActiveQueuePrepAttachment(
    val listener: ArtistSongsQueuePrepListener,
    var consecutiveEmptyPages: Int = 0
)

private sealed interface ArtistSinglePageOutcome<out T> {
    data class Success<T>(val page: ProviderCollectionPage<T>) : ArtistSinglePageOutcome<T>
    data class Failure(val error: Throwable?) : ArtistSinglePageOutcome<Nothing>
}

internal interface ArtistSongsQueuePrepListener {
    fun onPageLoaded(
        session: ArtistPaginationSessionKey,
        items: List<ProviderSong>,
        pageReceived: Int,
        nextCursor: String?,
        pausedAfterEmptyPages: Boolean
    )

    fun onInvalidCursor(
        session: ArtistPaginationSessionKey,
        items: List<ProviderSong>
    )

    fun onFailed(
        session: ArtistPaginationSessionKey,
        items: List<ProviderSong>
    )

    fun onStale(session: ArtistPaginationSessionKey)
}

internal sealed interface ArtistSongsQueueSessionInspection {
    data class Ready(
        val session: ArtistPaginationSessionKey,
        val pageState: ProviderPaginatedCollectionState<ProviderSong>?
    ) : ArtistSongsQueueSessionInspection

    data class Unavailable(val message: String) : ArtistSongsQueueSessionInspection
}

private class ArtistCollectionSlot<T>(
    val kind: ArtistCollectionKind,
    val capability: AtomicCapabilityId,
    val defaultPageSize: Int,
    val previewTargetCount: Int,
    val dedicatedRequirement: ProviderArtistWorkRequirement,
    val readPages: (ProviderLibraryState) -> Map<ProviderEntityIdentity, ProviderPaginatedCollectionState<T>>,
    val writePages: (
        ProviderLibraryState,
        Map<ProviderEntityIdentity, ProviderPaginatedCollectionState<T>>
    ) -> ProviderLibraryState,
    val sanitizeItems: (List<T>, String) -> List<T>,
    val entityIdentity: (T) -> ProviderEntityIdentity,
    val fetchPage: suspend (
        ProviderLibraryCatalogGateway,
        String,
        ProviderCollectionPageRequest
    ) -> ProviderCollectionPage<T>?
)

/** 统一持有曲库请求的去重与刷新版本；Runtime 和集合缓存仍由 ExtensionManager 管理。 */
internal class ProviderLibraryCatalogCoordinator(
    private val scope: CoroutineScope,
    private val gateway: ProviderLibraryCatalogGateway,
    private val onFailure: (title: String, context: String, error: Throwable) -> Unit,
    initialState: ProviderLibraryState = ProviderLibraryState(),
    private val isRefreshing: (String) -> Boolean = { false },
    private val currentTimeMillis: () -> Long = System::currentTimeMillis
) {
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<ProviderLibraryState> = _state.asStateFlow()
    private val providerCollectionLoads = mutableSetOf<String>()
    private val providerRefreshVersions = mutableMapOf<String, Long>()
    private val artistRequestVersions = mutableMapOf<String, Long>()
    private val artistBrowseLoads = mutableSetOf<ArtistPaginationSessionKey>()
    private val activeBrowseSessions = mutableMapOf<ArtistPaginationSessionKey, ActiveBrowseSessionState>()
    private val activeQueuePrepAttachments = mutableMapOf<ArtistPaginationSessionKey, ActiveQueuePrepAttachment>()
    private val activeSessionRunners = mutableMapOf<ArtistPaginationSessionKey, Job>()
    private val activeSessionInFlightCursors = mutableMapOf<ArtistPaginationSessionKey, String?>()
    private val artistCompletedCursors = mutableMapOf<ArtistPaginationSessionKey, MutableSet<String>>()
    private val artistInitialAutoFollowsUsed = mutableMapOf<ArtistPaginationSessionKey, Int>()
    private var activeArtistDemand: ActiveProviderArtistDemand? = null
    private var activeAlbumDemand: ActiveProviderAlbumDemand? = null
    private val requestedProviderCollectionIds = mutableSetOf<String>()
    private val requestedProviderUserPlaylistIds = mutableSetOf<String>()
    private val requestedProviderPlaylists = mutableMapOf<String, ProviderPlaylistSearchItem>()
    private val requestedLikedSongs = mutableSetOf<ProviderLikedSongs>()
    private val likedSongsLoads = mutableMapOf<Pair<Long, ProviderLikedSongs>, Deferred<Boolean>>()
    private val providerLikedSongStatusCache = linkedMapOf<ProviderLikedSongStatusCacheKey, CachedProviderLikedSongStatus>()
    private val providerLikedSongStatusLoads = mutableSetOf<ProviderLikedSongStatusCacheKey>()
    private val requestedProviderLikedSongChecks = linkedMapOf<ProviderSongLikedStateIdentity, ProviderSong>()
    private val likedSongWrites = mutableSetOf<ProviderLikedSongStatusCacheKey>()
    private val likedSongWriteVersions = mutableMapOf<ProviderLikedSongStatusCacheKey, Long>()
    private var stateRuntimeGeneration: Long = gateway.runtimeState.value.generation
    private var autoInvalidatedRuntimeGeneration: Long = -1L

    private fun ensureLikedStateContext(runtime: ExtensionRuntimeState) {
        _state.update { state ->
            if (state.likedStateRuntimeGeneration == runtime.generation &&
                state.likedStateAccountGeneration == runtime.accountContextGeneration) state
            else state.copy(
                providerSongLikedStates = emptyMap(),
                likedStateRuntimeGeneration = runtime.generation,
                likedStateAccountGeneration = runtime.accountContextGeneration
            )
        }
    }

    // 与 ViewModel 的 UI 状态更新一样，这些请求登记仅从主线程访问。
    fun beginRefresh(providerId: String): Long =
        ((providerRefreshVersions[providerId] ?: 0L) + 1L).also {
            providerRefreshVersions[providerId] = it
        }

    fun invalidateRuntime() {
        val currentRuntime = gateway.runtimeState.value
        val preserveCurrentGenerationLoads = !currentRuntime.isReloading &&
            currentRuntime.generation > 0L &&
            autoInvalidatedRuntimeGeneration == currentRuntime.generation
        stateRuntimeGeneration = currentRuntime.generation
        autoInvalidatedRuntimeGeneration = -1L
        val currentAlbumLoadPrefix =
            "${currentRuntime.generation}:${currentRuntime.accountContextGeneration}:album-songs:"
        if (preserveCurrentGenerationLoads) {
            providerCollectionLoads.removeAll { key ->
                !key.startsWith(currentAlbumLoadPrefix)
            }
            artistBrowseLoads.removeAll { session ->
                session.runtimeGeneration != currentRuntime.generation
            }
            activeBrowseSessions.keys.removeAll { session ->
                session.runtimeGeneration != currentRuntime.generation
            }
            activeQueuePrepAttachments.keys.removeAll { session ->
                session.runtimeGeneration != currentRuntime.generation
            }
            cancelAndRemoveSessionRunnersWhere { session ->
                session.runtimeGeneration != currentRuntime.generation
            }
            artistCompletedCursors.keys.removeAll { session ->
                session.runtimeGeneration != currentRuntime.generation
            }
            artistInitialAutoFollowsUsed.keys.removeAll { session ->
                session.runtimeGeneration != currentRuntime.generation
            }
            artistRequestVersions.keys.removeAll { key ->
                !key.startsWith("${currentRuntime.generation}:")
            }
        } else {
            providerCollectionLoads.clear()
            artistRequestVersions.clear()
            artistBrowseLoads.clear()
            activeBrowseSessions.clear()
            activeQueuePrepAttachments.clear()
            cancelAndClearAllSessionRunners()
            artistCompletedCursors.clear()
            artistInitialAutoFollowsUsed.clear()
        }
        likedSongsLoads.clear()
        _state.update { state ->
            val keepCurrentAlbumSongLoads = if (preserveCurrentGenerationLoads) {
                state.providerAlbumSongLoadStates.filter { (id, loadState) ->
                    loadState == ProviderCatalogLoadState.Loading &&
                        providerCollectionLoads.any {
                            it.startsWith(currentAlbumLoadPrefix) && it.endsWith(":${id.stableKey}")
                        }
                }
            } else {
                emptyMap()
            }
            state.copy(
                providerSongs = emptyMap(),
                providerAlbums = emptyMap(),
                providerAlbumSongs = emptyMap(),
                providerArtistSongPages = if (preserveCurrentGenerationLoads) {
                    retainCurrentGenerationArtistLoads(
                        artistSongsSlot,
                        state.providerArtistSongPages,
                        currentRuntime
                    )
                } else {
                    emptyMap()
                },
                providerArtistAlbumPages = if (preserveCurrentGenerationLoads) {
                    retainCurrentGenerationArtistLoads(
                        artistAlbumsSlot,
                        state.providerArtistAlbumPages,
                        currentRuntime
                    )
                } else {
                    emptyMap()
                },
                providerArtistPlaylistPages = if (preserveCurrentGenerationLoads) {
                    retainCurrentGenerationArtistLoads(
                        artistPlaylistsSlot,
                        state.providerArtistPlaylistPages,
                        currentRuntime
                    )
                } else {
                    emptyMap()
                },
                providerUserPlaylists = emptyMap(),
                providerPlaylistDetails = emptyMap(),
                providerLikedSongs = emptyMap(),
                providerSongLikedStates = emptyMap(),
                providerSongCatalogLoadStates = emptyMap(),
                providerAlbumCatalogLoadStates = emptyMap(),
                providerAlbumSongLoadStates = keepCurrentAlbumSongLoads,
                providerUserPlaylistLoadStates = emptyMap(),
                libraryProviderSourcesResolved = false
            )
        }
        providerLikedSongStatusCache.clear()
        providerLikedSongStatusLoads.clear()
        requestedProviderLikedSongChecks.clear()
    }

    private fun syncEntityRuntimeGenerationIfNeeded(runtime: ExtensionRuntimeState) {
        if (runtime.generation <= 0L || runtime.generation == stateRuntimeGeneration) return
        stateRuntimeGeneration = runtime.generation
        autoInvalidatedRuntimeGeneration = runtime.generation
        providerCollectionLoads.removeAll { key -> ":album-songs:" in key }
        artistRequestVersions.clear()
        artistBrowseLoads.clear()
        activeBrowseSessions.clear()
        activeQueuePrepAttachments.clear()
        cancelAndClearAllSessionRunners()
        artistCompletedCursors.clear()
        artistInitialAutoFollowsUsed.clear()
        _state.update { state ->
            state.copy(
                providerAlbumSongs = emptyMap(),
                providerAlbumSongLoadStates = emptyMap(),
                providerArtistSongPages = emptyMap(),
                providerArtistAlbumPages = emptyMap(),
                providerArtistPlaylistPages = emptyMap()
            )
        }
    }

    /** Credential/configuration changes keep the runtime alive but invalidate account-scoped facts. */
    fun invalidateProviderLikedSongStates() {
        likedSongsLoads.values.toList().forEach { it.cancel() }
        likedSongsLoads.clear()
        val currentRuntime = gateway.runtimeState.value
        val currentAlbumLoadPrefix =
            "${currentRuntime.generation}:${currentRuntime.accountContextGeneration}:album-songs:"
        providerCollectionLoads.removeAll { key ->
            (":album-songs:" in key) && !key.startsWith(currentAlbumLoadPrefix)
        }
        artistBrowseLoads.removeAll { session ->
            session.runtimeGeneration != currentRuntime.generation ||
                session.accountContextGeneration != currentRuntime.accountContextGeneration
        }
        activeBrowseSessions.keys.removeAll { session ->
            session.runtimeGeneration != currentRuntime.generation ||
                session.accountContextGeneration != currentRuntime.accountContextGeneration
        }
        activeQueuePrepAttachments.keys.removeAll { session ->
            session.runtimeGeneration != currentRuntime.generation ||
                session.accountContextGeneration != currentRuntime.accountContextGeneration
        }
        cancelAndRemoveSessionRunnersWhere { session ->
            session.runtimeGeneration != currentRuntime.generation ||
                session.accountContextGeneration != currentRuntime.accountContextGeneration
        }
        artistCompletedCursors.keys.removeAll { session ->
            session.runtimeGeneration != currentRuntime.generation ||
                session.accountContextGeneration != currentRuntime.accountContextGeneration
        }
        artistInitialAutoFollowsUsed.keys.removeAll { session ->
            session.runtimeGeneration != currentRuntime.generation ||
                session.accountContextGeneration != currentRuntime.accountContextGeneration
        }
        artistRequestVersions.keys.removeAll { key ->
            key.startsWith("album-songs:") ||
                (!key.startsWith("${currentRuntime.generation}:${currentRuntime.accountContextGeneration}:"))
        }
        providerLikedSongStatusCache.clear()
        providerLikedSongStatusLoads.clear()
        _state.update { state ->
            val keepCurrentAlbumSongLoads = state.providerAlbumSongLoadStates.filter { (id, loadState) ->
                loadState == ProviderCatalogLoadState.Loading &&
                    providerCollectionLoads.any {
                        it.startsWith(currentAlbumLoadPrefix) && it.endsWith(":${id.stableKey}")
                    }
            }
            state.copy(
                providerSongLikedStates = emptyMap(),
                providerLikedSongs = emptyMap(),
                providerAlbumSongs = emptyMap(),
                providerArtistSongPages = retainCurrentGenerationArtistLoads(
                    artistSongsSlot,
                    state.providerArtistSongPages,
                    currentRuntime
                ),
                providerArtistAlbumPages = retainCurrentGenerationArtistLoads(
                    artistAlbumsSlot,
                    state.providerArtistAlbumPages,
                    currentRuntime
                ),
                providerArtistPlaylistPages = retainCurrentGenerationArtistLoads(
                    artistPlaylistsSlot,
                    state.providerArtistPlaylistPages,
                    currentRuntime
                ),
                providerAlbumSongLoadStates = keepCurrentAlbumSongLoads,
                likedStateRuntimeGeneration = -1,
                likedStateAccountGeneration = -1
            )
        }
        requestedProviderLikedSongChecks.values.toList()
            .groupBy(ProviderSong::providerId)
            .values
            .forEach { loadProviderLikedSongStates(it, refresh = true) }
        requestedLikedSongs.toList().forEach { loadProviderLikedSongs(it) }
        activeArtistDemand?.let { fulfillProviderArtistDemand(it, allowFailedReload = true) }
        activeAlbumDemand?.let { fulfillProviderAlbumDemand(it, allowFailedReload = true) }
    }

    fun loadProviderLikedSongStates(songs: List<ProviderSong>, refresh: Boolean = false) {
        songs.asSequence()
            .filter { it.trackRef.extensionId == it.providerId && it.id.isNotBlank() }
            .groupBy(ProviderSong::providerId)
            .forEach { (providerId, providerSongs) ->
                val runtime = gateway.runtimeState.value
                val capabilities = gateway.providerCapabilitiesSnapshot(providerId, runtime)
                if (runtime.generation <= 0L || runtime.isReloading ||
                    capabilities == null ||
                    AtomicCapabilityId.UserLikedSongsCheck !in capabilities
                ) return@forEach
                ensureLikedStateContext(runtime)

                val now = currentTimeMillis()
                val uniqueSongs = providerSongs.distinctBy(ProviderSong::identity)
                val keys = uniqueSongs.associateWith { song ->
                    ProviderLikedSongStatusCacheKey(
                        providerId = providerId,
                        runtimeGeneration = runtime.generation,
                        accountContextGeneration = runtime.accountContextGeneration,
                        opaqueSongId = song.trackRef.opaqueId
                    )
                }
                val requestSongs = mutableListOf<ProviderSong>()
                val visibleStatuses = mutableMapOf<ProviderSongLikedStateIdentity, ProviderSongLikedStatus>()
                uniqueSongs.forEach { song ->
                    val identity = ProviderSongLikedStateIdentity(song.trackRef)
                    val key = requireNotNull(keys[song])
                    val cached = providerLikedSongStatusCache[key]
                    if (cached != null) visibleStatuses[identity] = cached.status
                    val shouldQuery = when {
                        key in providerLikedSongStatusLoads -> false
                        refresh -> true
                        cached == null -> true
                        cached.status == ProviderSongLikedStatus.Unknown ->
                            now - cached.lastAttemptAtMillis >= UnknownRetryCooldownMillis
                        else -> false
                    }
                    if (shouldQuery) {
                        requestSongs += song
                        rememberProviderLikedSongCheck(identity, song)
                        visibleStatuses[identity] = ProviderSongLikedStatus.Unknown
                        cacheProviderLikedSongStatus(
                            key,
                            CachedProviderLikedSongStatus(
                                status = ProviderSongLikedStatus.Unknown,
                                lastAttemptAtMillis = now
                            )
                        )
                        providerLikedSongStatusLoads += key
                    }
                }
                if (visibleStatuses.isNotEmpty()) {
                    _state.update { state ->
                        state.copy(likedStateRuntimeGeneration = runtime.generation, likedStateAccountGeneration = runtime.accountContextGeneration, providerSongLikedStates = boundedProviderSongLikedStates(
                            state.providerSongLikedStates,
                            visibleStatuses
                        ))
                    }
                }
                if (requestSongs.isNotEmpty()) {
                    scope.launch {
                        val pendingSongs = requestSongs.toMutableSet()
                        try {
                            requestSongs.chunked(ProviderLikedSongStatusBatchSize).forEach { batch ->
                                queryProviderLikedSongStatusBatch(
                                    providerId = providerId,
                                    songs = batch,
                                    keys = keys,
                                    runtimeGeneration = runtime.generation,
                                    accountContextGeneration = runtime.accountContextGeneration
                                )
                                pendingSongs.removeAll(batch.toSet())
                            }
                        } finally {
                            pendingSongs.forEach { song ->
                                keys[song]?.let { key ->
                                    providerLikedSongStatusLoads.remove(key)
                                    if (providerLikedSongStatusCache[key]?.status == ProviderSongLikedStatus.Unknown) {
                                        providerLikedSongStatusCache.remove(key)
                                    }
                                }
                            }
                        }
                    }
                }
            }
    }

    /** Future write operations can update the read cache without coupling it to local likes. */
    fun updateProviderLikedSongState(song: ProviderSong, liked: Boolean) {
        val runtime = gateway.runtimeState.value
        if (runtime.isReloading ||
            AtomicCapabilityId.UserLikedSongsCheck !in gateway.providerCapabilities(song.providerId)
        ) return
        ensureLikedStateContext(runtime)
        val status = if (liked) ProviderSongLikedStatus.Liked else ProviderSongLikedStatus.NotLiked
        val key = ProviderLikedSongStatusCacheKey(
            providerId = song.providerId,
            runtimeGeneration = runtime.generation,
            accountContextGeneration = runtime.accountContextGeneration,
            opaqueSongId = song.trackRef.opaqueId
        )
        cacheProviderLikedSongStatus(key, CachedProviderLikedSongStatus(status, currentTimeMillis()))
        rememberProviderLikedSongCheck(ProviderSongLikedStateIdentity(song.trackRef), song)
        _state.update { state ->
            state.copy(
                providerSongLikedStates = boundedProviderSongLikedStates(
                    state.providerSongLikedStates,
                    mapOf(ProviderSongLikedStateIdentity(song.trackRef) to status)
                ),
                likedStateRuntimeGeneration = runtime.generation,
                likedStateAccountGeneration = runtime.accountContextGeneration
            )
        }
    }

    suspend fun setProviderLikedSongState(song: ProviderSong, liked: Boolean, expectedGeneration: Long? = null, expectedAccountGeneration: Long? = null): Boolean {
        val runtime = gateway.runtimeState.value
        if (runtime.isReloading || song.trackRef.extensionId != song.providerId ||
            song.trackRef.opaqueId.isBlank() ||
            (expectedGeneration != null && expectedGeneration != runtime.generation) ||
            (expectedAccountGeneration != null && expectedAccountGeneration != runtime.accountContextGeneration) ||
            AtomicCapabilityId.UserLikedSongsWrite !in gateway.providerCapabilities(song.providerId)
        ) return false
        val key = ProviderLikedSongStatusCacheKey(song.providerId, runtime.generation,
            runtime.accountContextGeneration, song.trackRef.opaqueId)
        if (!likedSongWrites.add(key)) return false
        try {
            val success = try {
                gateway.setProviderLikedSongState(song.providerId, song.trackRef, liked, runtime.generation, runtime.accountContextGeneration)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("FlowtoneLibrary", "Provider liked-song write failed", error)
                false
            }
            val current = gateway.runtimeState.value
            if (!success || current.isReloading || current.generation != runtime.generation ||
                current.accountContextGeneration != runtime.accountContextGeneration) return false
            likedSongWriteVersions[key] = (likedSongWriteVersions[key] ?: 0L) + 1L
            updateProviderLikedSongState(song, liked)
            val collection = ProviderLikedSongs(song.providerId)
            if (AtomicCapabilityId.UserLikedSongsList in gateway.providerCapabilities(song.providerId) &&
                (collection in requestedLikedSongs || collection in _state.value.providerLikedSongs)) {
                likedSongsLoads.remove(runtime.generation to collection)?.cancel()
                requestLikedSongs(collection, runtime.generation, reportFailure = true)
            }
            return true
        } finally {
            likedSongWrites.remove(key)
        }
    }

    private suspend fun queryProviderLikedSongStatusBatch(
        providerId: String,
        songs: List<ProviderSong>,
        keys: Map<ProviderSong, ProviderLikedSongStatusCacheKey>,
        runtimeGeneration: Long,
        accountContextGeneration: Long
    ) {
        val now = currentTimeMillis()
        val writeVersions = songs.associateWith { song -> likedSongWriteVersions[keys[song]] ?: 0L }
        val results = try {
            gateway.getProviderLikedSongStates(providerId, songs.map(ProviderSong::trackRef).distinct())
        } catch (cancelled: CancellationException) {
            songs.forEach { song ->
                keys[song]?.let { key ->
                    providerLikedSongStatusLoads.remove(key)
                    providerLikedSongStatusCache.remove(key)
                }
            }
            throw cancelled
        } catch (error: Throwable) {
            Log.w("FlowtoneLibrary", "Provider $providerId liked-song status check failed", error)
            null
        }
        val runtime = gateway.runtimeState.value
        val isCurrentContext = !runtime.isReloading &&
            runtime.generation == runtimeGeneration &&
            runtime.accountContextGeneration == accountContextGeneration
        songs.forEach { song -> keys[song]?.let(providerLikedSongStatusLoads::remove) }
        if (!isCurrentContext) return

        val resolved = buildMap {
            songs.forEach { song ->
                if ((likedSongWriteVersions[keys[song]] ?: 0L) != writeVersions[song]) return@forEach
                val identity = ProviderSongLikedStateIdentity(song.trackRef)
                val liked = results?.get(song.trackRef)
                val status = when (liked) {
                    true -> ProviderSongLikedStatus.Liked
                    false -> ProviderSongLikedStatus.NotLiked
                    null -> ProviderSongLikedStatus.Unknown
                }
                keys[song]?.let { key ->
                    cacheProviderLikedSongStatus(key, CachedProviderLikedSongStatus(status, now))
                    put(identity, status)
                }
            }
        }
        if (resolved.isNotEmpty()) {
            _state.update { state ->
                state.copy(likedStateRuntimeGeneration = runtime.generation, likedStateAccountGeneration = runtime.accountContextGeneration, providerSongLikedStates = boundedProviderSongLikedStates(
                    state.providerSongLikedStates,
                    resolved
                ))
            }
        }
    }

    private fun rememberProviderLikedSongCheck(identity: ProviderSongLikedStateIdentity, song: ProviderSong) {
        requestedProviderLikedSongChecks.remove(identity)
        requestedProviderLikedSongChecks[identity] = song
        while (requestedProviderLikedSongChecks.size > MaxCachedLikedSongStatuses) {
            val oldest = requestedProviderLikedSongChecks.keys.first()
            requestedProviderLikedSongChecks.remove(oldest)
            providerLikedSongStatusCache.keys.removeAll { key ->
                key.providerId == oldest.providerId && key.opaqueSongId == oldest.opaqueSongId
            }
            _state.update { state ->
                state.copy(providerSongLikedStates = state.providerSongLikedStates - oldest)
            }
        }
    }

    private fun cacheProviderLikedSongStatus(
        key: ProviderLikedSongStatusCacheKey,
        status: CachedProviderLikedSongStatus
    ) {
        providerLikedSongStatusCache.remove(key)
        providerLikedSongStatusCache[key] = status
        while (providerLikedSongStatusCache.size > MaxCachedLikedSongStatuses) {
            val oldestKey = providerLikedSongStatusCache.keys.first()
            providerLikedSongStatusCache.remove(oldestKey)
            val identity = ProviderSongLikedStateIdentity(oldestKey.providerId, oldestKey.opaqueSongId)
            requestedProviderLikedSongChecks.remove(identity)
            _state.update { state ->
                state.copy(providerSongLikedStates = state.providerSongLikedStates - identity)
            }
        }
    }

    private fun boundedProviderSongLikedStates(
        current: Map<ProviderSongLikedStateIdentity, ProviderSongLikedStatus>,
        updates: Map<ProviderSongLikedStateIdentity, ProviderSongLikedStatus>
    ): Map<ProviderSongLikedStateIdentity, ProviderSongLikedStatus> = LinkedHashMap<ProviderSongLikedStateIdentity, ProviderSongLikedStatus>().apply {
        putAll(current)
        putAll(updates)
        while (size > MaxCachedLikedSongStatuses) remove(keys.first())
    }

    fun updateSources(options: List<LibraryProviderOption>, resolved: Boolean) {
        _state.update {
            it.copy(
                libraryProviderOptions = if (resolved) options else it.libraryProviderOptions,
                libraryProviderSourcesResolved = resolved
            )
        }
    }

    private fun reportExtensionContentFailure(title: String, context: String, error: Throwable) {
        onFailure(title, context, error)
    }

    fun reloadRequestedProviderData() {
        requestedProviderCollectionIds.toList().forEach(::loadProviderEntityCollections)
        activeArtistDemand?.let { fulfillProviderArtistDemand(it, allowFailedReload = true) }
        activeAlbumDemand?.let { fulfillProviderAlbumDemand(it, allowFailedReload = true) }
        requestedProviderUserPlaylistIds.toList().forEach(::loadProviderUserPlaylists)
        requestedLikedSongs.toList().forEach { loadProviderLikedSongs(it) }
        requestedProviderPlaylists.values.toList().forEach { playlist ->
            if (gateway.isMusicProviderRuntimeAvailable(playlist.providerId)) {
                loadProviderPlaylist(playlist, preferEmbeddedSongs = false)
            } else {
                _state.update { state ->
                    state.copy(
                        providerPlaylistDetails = state.providerPlaylistDetails +
                            (playlist.identity.stableKey to ProviderPlaylistDetailState(loadFailed = true))
                    )
                }
            }
        }
    }

    suspend fun refreshProviderLibrary(providerId: String, version: Long): Boolean {
        val generation = gateway.runtimeState.value.generation
        if (!gateway.isMusicProviderRuntimeAvailable(providerId)) return false
        val capabilities = gateway.providerCapabilities(providerId)
        var success = true
        suspend fun <T> fetch(label: String, operation: suspend () -> T?): T? {
            return try {
                operation().also { if (it == null) success = false }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                success = false
                Log.w("FlowtoneLibrary", "Provider $providerId $label refresh failed", error)
                null
            }
        }
        val wantsSongs = AtomicCapabilityId.CatalogSongsList in capabilities
        val wantsAlbums = AtomicCapabilityId.CatalogAlbumsList in capabilities
        val wantsPlaylists = AtomicCapabilityId.UserPlaylistsList in capabilities
        val likedSongsRefresh = if (AtomicCapabilityId.UserLikedSongsList in capabilities) {
            val collection = ProviderLikedSongs(providerId)
            requestedLikedSongs += collection
            requestLikedSongs(collection, generation, reportFailure = false)
        } else null
        val songs = if (wantsSongs) fetch("songs") { gateway.getProviderSongs(providerId, refresh = true) } else null
        val albums = if (wantsAlbums) fetch("albums") { gateway.getProviderAlbums(providerId, refresh = true) } else null
        val playlists = if (wantsPlaylists) fetch("playlists") { gateway.getProviderUserPlaylists(providerId) } else null
        val likedSongsLoaded = likedSongsRefresh?.await() ?: true
        val runtimeState = gateway.runtimeState.value
        if (runtimeState.isReloading || runtimeState.generation != generation || providerRefreshVersions[providerId] != version) return false
        _state.update { state ->
            state.copy(
                providerSongs = if (songs != null) state.providerSongs + (providerId to songs) else state.providerSongs,
                providerAlbums = if (albums != null) state.providerAlbums + (providerId to albums) else state.providerAlbums,
                providerUserPlaylists = if (playlists != null) state.providerUserPlaylists + (providerId to playlists) else state.providerUserPlaylists,
                providerSongCatalogLoadStates = if (wantsSongs) state.providerSongCatalogLoadStates +
                    (providerId to if (songs != null || providerId in state.providerSongs) ProviderCatalogLoadState.Loaded else ProviderCatalogLoadState.Failed) else state.providerSongCatalogLoadStates,
                providerAlbumCatalogLoadStates = if (wantsAlbums) state.providerAlbumCatalogLoadStates +
                    (providerId to if (albums != null || providerId in state.providerAlbums) ProviderCatalogLoadState.Loaded else ProviderCatalogLoadState.Failed) else state.providerAlbumCatalogLoadStates,
                providerUserPlaylistLoadStates = if (wantsPlaylists) state.providerUserPlaylistLoadStates +
                    (providerId to if (playlists != null || providerId in state.providerUserPlaylists) ProviderCatalogLoadState.Loaded else ProviderCatalogLoadState.Failed) else state.providerUserPlaylistLoadStates
            )
        }
        return success && likedSongsLoaded
    }

    fun loadProviderLikedSongs(collection: ProviderLikedSongs, refresh: Boolean = false) {
        requestedLikedSongs += collection
        val runtime = gateway.runtimeState.value
        if (runtime.generation <= 0L || runtime.isReloading) return
        val capabilities = gateway.providerCapabilitiesSnapshot(collection.providerId, runtime) ?: return
        if (AtomicCapabilityId.UserLikedSongsList !in capabilities) {
            updateLikedSongs(collection) { ProviderLikedSongsState(loadFailed = true) }
            return
        }
        val previous = _state.value.providerLikedSongs[collection]
        if (previous?.isLoading == true || (!refresh && previous?.songs != null)) return
        requestLikedSongs(collection, runtime.generation, reportFailure = refresh)
    }

    private fun requestLikedSongs(
        collection: ProviderLikedSongs,
        generation: Long,
        reportFailure: Boolean
    ): Deferred<Boolean> {
        val key = generation to collection
        likedSongsLoads[key]?.let { return it }
        val accountGeneration = gateway.runtimeState.value.accountContextGeneration
        updateLikedSongs(collection) { it.copy(isLoading = true, loadFailed = false) }
        lateinit var request: Deferred<Boolean>
        request = scope.async(start = CoroutineStart.LAZY) {
            var songs: List<ProviderSong>? = null
            var failure: Throwable? = null
            try {
                songs = gateway.getProviderLikedSongs(collection)
                songs != null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error
                false
            } finally {
                val registered = likedSongsLoads.remove(key, request)
                val runtime = gateway.runtimeState.value
                if (registered && !runtime.isReloading && runtime.generation == generation &&
                    runtime.accountContextGeneration == accountGeneration) {
                    updateLikedSongs(collection) { previous ->
                        ProviderLikedSongsState(songs = songs ?: previous.songs, loadFailed = songs == null)
                    }
                    if (songs == null && reportFailure) {
                        reportExtensionContentFailure(
                            title = "扩展喜欢列表读取失败",
                            context = "扩展 ID：${collection.providerId}",
                            error = failure ?: IllegalStateException("扩展没有返回喜欢的歌曲列表。")
                        )
                    }
                }
            }
        }
        likedSongsLoads[key] = request
        request.start()
        return request
    }

    private fun updateLikedSongs(
        collection: ProviderLikedSongs,
        update: (ProviderLikedSongsState) -> ProviderLikedSongsState
    ) {
        _state.update { state ->
            val previous = state.providerLikedSongs[collection] ?: ProviderLikedSongsState()
            state.copy(providerLikedSongs = state.providerLikedSongs + (collection to update(previous)))
        }
    }

    fun loadProviderEntityCollections(providerId: String) {
        val normalizedProviderId = providerId.trim()
        if (normalizedProviderId.isEmpty()) return
        requestedProviderCollectionIds += normalizedProviderId
        val requestRuntime = gateway.runtimeState.value
        if (requestRuntime.generation <= 0L || requestRuntime.isReloading) return
        val capabilities = gateway.providerCapabilitiesSnapshot(normalizedProviderId, requestRuntime) ?: return
        val supportsSongCatalog = AtomicCapabilityId.CatalogSongsList in capabilities
        if (!supportsSongCatalog) {
            _state.update { state ->
                state.copy(
                    providerSongCatalogLoadStates = state.providerSongCatalogLoadStates +
                        (normalizedProviderId to ProviderCatalogLoadState.Unavailable)
                )
            }
        }
        if (isRefreshing("extension:$normalizedProviderId")) return
        val refreshVersion = providerRefreshVersions[normalizedProviderId] ?: 0L
        val runtimeGeneration = requestRuntime.generation

        if (supportsSongCatalog) {
            val loadKey = "$runtimeGeneration:song:$normalizedProviderId"
            if (normalizedProviderId in _state.value.providerSongs) {
                _state.update { state ->
                    state.copy(
                        providerSongCatalogLoadStates = state.providerSongCatalogLoadStates +
                            (normalizedProviderId to ProviderCatalogLoadState.Loaded)
                    )
                }
            } else if (providerCollectionLoads.add(loadKey)) {
                _state.update { state ->
                    state.copy(
                        providerSongCatalogLoadStates = state.providerSongCatalogLoadStates +
                            (normalizedProviderId to ProviderCatalogLoadState.Loading)
                    )
                }
                scope.launch {
                    var songs: List<ProviderSong>? = null
                    var failure: Throwable? = null
                    var cancelled = false
                    try {
                        songs = gateway.getProviderSongs(normalizedProviderId)
                    } catch (error: CancellationException) {
                        cancelled = true
                        throw error
                    } catch (error: Throwable) {
                        failure = error
                    } finally {
                        providerCollectionLoads.remove(loadKey)
                        val runtimeState = gateway.runtimeState.value
                        if (!cancelled && !runtimeState.isReloading &&
                            runtimeState.generation == runtimeGeneration &&
                            (providerRefreshVersions[normalizedProviderId] ?: 0L) == refreshVersion
                        ) {
                            if (songs == null) {
                                reportExtensionContentFailure(
                                    title = "扩展歌曲列表读取失败",
                                    context = "扩展 ID：$normalizedProviderId",
                                    error = failure ?: IllegalStateException("扩展声明了歌曲列表能力，但没有返回结果。")
                                )
                            }
                            _state.update { state ->
                                if (songs == null) {
                                    state.copy(
                                        providerSongCatalogLoadStates =
                                            state.providerSongCatalogLoadStates +
                                                (normalizedProviderId to ProviderCatalogLoadState.Failed)
                                    )
                                } else {
                                    state.copy(
                                        providerSongs = state.providerSongs +
                                            (normalizedProviderId to songs),
                                        providerSongCatalogLoadStates =
                                            state.providerSongCatalogLoadStates +
                                                (normalizedProviderId to ProviderCatalogLoadState.Loaded)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (AtomicCapabilityId.CatalogAlbumsList in capabilities) {
            val loadKey = "$runtimeGeneration:album:$normalizedProviderId"
            if (normalizedProviderId in _state.value.providerAlbums) {
                _state.update { state ->
                    state.copy(
                        providerAlbumCatalogLoadStates = state.providerAlbumCatalogLoadStates +
                            (normalizedProviderId to ProviderCatalogLoadState.Loaded)
                    )
                }
            } else if (providerCollectionLoads.add(loadKey)) {
                _state.update { state ->
                    state.copy(
                        providerAlbumCatalogLoadStates = state.providerAlbumCatalogLoadStates +
                            (normalizedProviderId to ProviderCatalogLoadState.Loading)
                    )
                }
                scope.launch {
                    var albums: List<ProviderAlbum>? = null
                    var failure: Throwable? = null
                    var cancelled = false
                    try {
                        albums = gateway.getProviderAlbums(normalizedProviderId)
                    } catch (error: CancellationException) {
                        cancelled = true
                        throw error
                    } catch (error: Throwable) {
                        failure = error
                    } finally {
                        providerCollectionLoads.remove(loadKey)
                        val runtimeState = gateway.runtimeState.value
                        if (!cancelled && !runtimeState.isReloading &&
                            runtimeState.generation == runtimeGeneration &&
                            (providerRefreshVersions[normalizedProviderId] ?: 0L) == refreshVersion
                        ) {
                            if (albums == null) {
                                reportExtensionContentFailure(
                                    title = "扩展专辑列表读取失败",
                                    context = "扩展 ID：$normalizedProviderId",
                                    error = failure ?: IllegalStateException("扩展声明了专辑列表能力，但没有返回结果。")
                                )
                            }
                            _state.update { state ->
                                if (albums == null) {
                                    state.copy(
                                        providerAlbumCatalogLoadStates =
                                            state.providerAlbumCatalogLoadStates +
                                                (normalizedProviderId to ProviderCatalogLoadState.Failed)
                                    )
                                } else {
                                    state.copy(
                                        providerAlbums = state.providerAlbums +
                                            (normalizedProviderId to albums),
                                        providerAlbumCatalogLoadStates =
                                            state.providerAlbumCatalogLoadStates +
                                                (normalizedProviderId to ProviderCatalogLoadState.Loaded)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun loadProviderUserPlaylists(providerId: String) {
        val normalizedProviderId = providerId.trim()
        if (normalizedProviderId.isEmpty()) return
        requestedProviderUserPlaylistIds += normalizedProviderId
        if (isRefreshing("extension:$normalizedProviderId")) return
        val refreshVersion = providerRefreshVersions[normalizedProviderId] ?: 0L
        val requestRuntime = gateway.runtimeState.value
        if (requestRuntime.generation <= 0L || requestRuntime.isReloading) return
        val capabilities = gateway.providerCapabilitiesSnapshot(normalizedProviderId, requestRuntime) ?: return
        if (AtomicCapabilityId.UserPlaylistsList !in capabilities) return

        val runtimeGeneration = requestRuntime.generation
        val loadKey = "$runtimeGeneration:user-playlists:$normalizedProviderId"
        if (normalizedProviderId in _state.value.providerUserPlaylists) {
            _state.update { state ->
                state.copy(
                    providerUserPlaylistLoadStates = state.providerUserPlaylistLoadStates +
                        (normalizedProviderId to ProviderCatalogLoadState.Loaded)
                )
            }
        } else if (providerCollectionLoads.add(loadKey)) {
            _state.update { state ->
                state.copy(
                    providerUserPlaylistLoadStates = state.providerUserPlaylistLoadStates +
                        (normalizedProviderId to ProviderCatalogLoadState.Loading)
                )
            }
            scope.launch {
                var playlists: List<ProviderPlaylist>? = null
                var failure: Throwable? = null
                var cancelled = false
                try {
                    playlists = gateway.getProviderUserPlaylists(normalizedProviderId)
                } catch (error: CancellationException) {
                    cancelled = true
                    throw error
                } catch (error: Throwable) {
                    failure = error
                } finally {
                    providerCollectionLoads.remove(loadKey)
                    val runtimeState = gateway.runtimeState.value
                    if (!cancelled && !runtimeState.isReloading &&
                        runtimeState.generation == runtimeGeneration &&
                        (providerRefreshVersions[normalizedProviderId] ?: 0L) == refreshVersion
                    ) {
                        if (playlists == null) {
                            reportExtensionContentFailure(
                                title = "扩展歌单读取失败",
                                context = "扩展 ID：$normalizedProviderId",
                                error = failure ?: IllegalStateException("扩展声明了用户歌单能力，但没有返回结果。")
                            )
                        }
                        _state.update { state ->
                            if (playlists == null) {
                                state.copy(
                                    providerUserPlaylistLoadStates =
                                        state.providerUserPlaylistLoadStates +
                                            (normalizedProviderId to ProviderCatalogLoadState.Failed)
                                )
                            } else {
                                state.copy(
                                    providerUserPlaylists = state.providerUserPlaylists +
                                        (normalizedProviderId to playlists),
                                    providerUserPlaylistLoadStates =
                                        state.providerUserPlaylistLoadStates +
                                            (normalizedProviderId to ProviderCatalogLoadState.Loaded)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fun loadProviderPlaylist(playlist: ProviderPlaylistSearchItem) {
        val detailKey = playlist.identity.stableKey
        requestedProviderPlaylists[detailKey] = playlist
        loadProviderPlaylist(playlist, preferEmbeddedSongs = true)
    }

    private fun loadProviderPlaylist(
        playlist: ProviderPlaylistSearchItem,
        preferEmbeddedSongs: Boolean
    ) {
        val detailKey = playlist.identity.stableKey
        if (detailKey in _state.value.providerPlaylistDetails) return
        val requestRuntime = gateway.runtimeState.value
        if (requestRuntime.isReloading) return
        if (preferEmbeddedSongs && playlist.songs.isNotEmpty()) {
            _state.update { state ->
                state.copy(
                    providerPlaylistDetails = state.providerPlaylistDetails +
                        (detailKey to ProviderPlaylistDetailState(songs = playlist.songs))
                )
            }
            return
        }
        val runtimeGeneration = requestRuntime.generation
        val loadKey = "$runtimeGeneration:playlist:$detailKey"
        if (!providerCollectionLoads.add(loadKey)) return
        _state.update { state ->
            state.copy(
                providerPlaylistDetails = state.providerPlaylistDetails +
                    (detailKey to ProviderPlaylistDetailState(songs = playlist.songs, isLoading = true))
            )
        }
        scope.launch {
            var songs: List<ProviderSong>? = null
            var failure: Throwable? = null
            var cancelled = false
            try {
                songs = gateway.getProviderPlaylistSongs(
                    playlist.providerId,
                    playlist.id
                )
            } catch (error: CancellationException) {
                cancelled = true
                throw error
            } catch (error: Throwable) {
                failure = error
            } finally {
                providerCollectionLoads.remove(loadKey)
                val runtimeState = gateway.runtimeState.value
                if (!cancelled && !runtimeState.isReloading &&
                    runtimeState.generation == runtimeGeneration
                ) {
                    val effectiveSongs = songs ?: playlist.songs.takeIf { it.isNotEmpty() }
                    val loadFailed = effectiveSongs == null
                    _state.update { state ->
                        state.copy(
                            providerPlaylistDetails = state.providerPlaylistDetails +
                                (detailKey to ProviderPlaylistDetailState(
                                    songs = effectiveSongs.orEmpty(),
                                    loadFailed = loadFailed
                                ))
                        )
                    }
                    if (failure != null || loadFailed) {
                        reportExtensionContentFailure(
                            title = "扩展歌单曲目读取失败",
                            context = "扩展 ID：${playlist.providerId}\n歌单 ID：${playlist.id}",
                            error = failure ?: IllegalStateException("扩展没有返回此歌单的曲目。")
                        )
                    }
                }
            }
        }
    }

    fun setActiveProviderArtistDemand(demand: ActiveProviderArtistDemand?) {
        val changed = activeArtistDemand != demand
        activeArtistDemand = demand
        if (demand != null) {
            fulfillProviderArtistDemand(demand, allowFailedReload = changed)
        }
    }

    fun setActiveProviderAlbumDemand(demand: ActiveProviderAlbumDemand?) {
        val changed = activeAlbumDemand != demand
        activeAlbumDemand = demand
        if (demand != null) {
            fulfillProviderAlbumDemand(demand, allowFailedReload = changed)
        }
    }

    fun retryProviderAlbumSongs(providerId: String, albumId: String) {
        requestProviderAlbumSongs(providerId, albumId, refresh = true, allowFailedReload = true)
    }

    fun retryProviderArtistSongs(providerId: String, artistId: String) {
        retryArtistCollection(artistSongsSlot, providerId, artistId)
    }

    fun retryProviderArtistAlbums(providerId: String, artistId: String) {
        retryArtistCollection(artistAlbumsSlot, providerId, artistId)
    }

    fun retryProviderArtistPlaylists(providerId: String, artistId: String) {
        retryArtistCollection(artistPlaylistsSlot, providerId, artistId)
    }

    fun loadMoreProviderArtistSongs(
        providerId: String,
        artistId: String,
        manual: Boolean = false
    ) {
        requestArtistAppend(artistSongsSlot, providerId, artistId, manual = manual)
    }

    fun loadMoreProviderArtistAlbums(
        providerId: String,
        artistId: String,
        manual: Boolean = false
    ) {
        requestArtistAppend(artistAlbumsSlot, providerId, artistId, manual = manual)
    }

    fun loadMoreProviderArtistPlaylists(
        providerId: String,
        artistId: String,
        manual: Boolean = false
    ) {
        requestArtistAppend(artistPlaylistsSlot, providerId, artistId, manual = manual)
    }

    private fun fulfillProviderAlbumDemand(
        demand: ActiveProviderAlbumDemand,
        allowFailedReload: Boolean
    ) {
        requestProviderAlbumSongs(
            providerId = demand.identity.providerId,
            albumId = demand.identity.remoteId,
            refresh = false,
            allowFailedReload = allowFailedReload
        )
    }

    private fun fulfillProviderArtistDemand(
        demand: ActiveProviderArtistDemand,
        allowFailedReload: Boolean
    ) {
        when (demand.requirement) {
            ProviderArtistWorkRequirement.All -> {
                ensureArtistCollectionInitialLoaded(artistSongsSlot, demand.identity, allowFailedReload)
                ensureArtistCollectionInitialLoaded(artistAlbumsSlot, demand.identity, allowFailedReload)
                ensureArtistCollectionInitialLoaded(artistPlaylistsSlot, demand.identity, allowFailedReload)
            }

            ProviderArtistWorkRequirement.SongsOnly ->
                ensureArtistCollectionInitialLoaded(artistSongsSlot, demand.identity, allowFailedReload)

            ProviderArtistWorkRequirement.AlbumsOnly ->
                ensureArtistCollectionInitialLoaded(artistAlbumsSlot, demand.identity, allowFailedReload)

            ProviderArtistWorkRequirement.PlaylistsOnly ->
                ensureArtistCollectionInitialLoaded(artistPlaylistsSlot, demand.identity, allowFailedReload)
        }
    }

    private fun requestProviderAlbumSongs(
        providerId: String,
        albumId: String,
        refresh: Boolean,
        allowFailedReload: Boolean
    ) {
        val normalizedProviderId = providerId.trim()
        val normalizedAlbumId = albumId.trim()
        if (normalizedProviderId.isEmpty() || normalizedAlbumId.isEmpty()) return
        val identity = ProviderEntityIdentity(normalizedProviderId, normalizedAlbumId)

        val requestRuntime = gateway.runtimeState.value
        if (requestRuntime.generation <= 0L || requestRuntime.isReloading) return
        syncEntityRuntimeGenerationIfNeeded(requestRuntime)
        if (!gateway.isMusicProviderRuntimeAvailable(normalizedProviderId, requestRuntime)) {
            _state.update { state ->
                state.copy(
                    providerAlbumSongLoadStates = state.providerAlbumSongLoadStates +
                        (identity to ProviderCatalogLoadState.Failed)
                )
            }
            return
        }
        val capabilities = gateway.providerCapabilitiesSnapshot(normalizedProviderId, requestRuntime) ?: return
        if (AtomicCapabilityId.AlbumSongsRead !in capabilities) {
            _state.update { state ->
                state.copy(
                    providerAlbumSongLoadStates = state.providerAlbumSongLoadStates +
                        (identity to ProviderCatalogLoadState.Unavailable)
                )
            }
            return
        }
        if (!refresh) {
            if (identity in _state.value.providerAlbumSongs) {
                _state.update { state ->
                    state.copy(
                        providerAlbumSongLoadStates = state.providerAlbumSongLoadStates +
                            (identity to ProviderCatalogLoadState.Loaded)
                    )
                }
                return
            }
            if (!allowFailedReload &&
                _state.value.providerAlbumSongLoadStates[identity] == ProviderCatalogLoadState.Failed
            ) {
                return
            }
        }

        val runtimeGeneration = requestRuntime.generation
        val accountContextGeneration = requestRuntime.accountContextGeneration
        val versionKey = "album-songs:${identity.stableKey}"
        val requestVersion = if (refresh) {
            ((artistRequestVersions[versionKey] ?: 0L) + 1L).also {
                artistRequestVersions[versionKey] = it
            }
        } else {
            artistRequestVersions[versionKey] ?: 0L
        }
        val loadKey = "$runtimeGeneration:$accountContextGeneration:album-songs:$requestVersion:${identity.stableKey}"
        if (!providerCollectionLoads.add(loadKey)) return

        _state.update { state ->
            state.copy(
                providerAlbumSongLoadStates = state.providerAlbumSongLoadStates +
                    (identity to ProviderCatalogLoadState.Loading)
            )
        }
        scope.launch {
            var songs: List<ProviderSong>? = null
            var failure: Throwable? = null
            var cancelled = false
            try {
                songs = gateway.getProviderAlbumSongs(
                    normalizedProviderId,
                    normalizedAlbumId,
                    refresh = refresh
                )
            } catch (error: CancellationException) {
                cancelled = true
                throw error
            } catch (error: Throwable) {
                failure = error
            } finally {
                providerCollectionLoads.remove(loadKey)
                val runtimeState = gateway.runtimeState.value
                if (!cancelled && !runtimeState.isReloading &&
                    runtimeState.generation == runtimeGeneration &&
                    runtimeState.accountContextGeneration == accountContextGeneration &&
                    (artistRequestVersions[versionKey] ?: 0L) == requestVersion
                ) {
                    if (songs == null) {
                        runCatching {
                            Log.w(
                                "FlowtoneLibrary",
                                "Provider $normalizedProviderId album songs load failed",
                                failure
                            )
                        }
                    }
                    _state.update { state ->
                        if (songs == null) {
                            state.copy(
                                providerAlbumSongLoadStates = state.providerAlbumSongLoadStates +
                                    (identity to if (identity in state.providerAlbumSongs) {
                                        ProviderCatalogLoadState.Loaded
                                    } else {
                                        ProviderCatalogLoadState.Failed
                                    })
                            )
                        } else {
                            state.copy(
                                providerAlbumSongs = state.providerAlbumSongs + (identity to songs),
                                providerAlbumSongLoadStates = state.providerAlbumSongLoadStates +
                                    (identity to ProviderCatalogLoadState.Loaded)
                            )
                        }
                    }
                }
            }
        }
    }

    private val artistSongsSlot = ArtistCollectionSlot(
        kind = ArtistCollectionKind.Songs,
        capability = AtomicCapabilityId.ArtistSongsList,
        defaultPageSize = DefaultArtistSongsPageSize,
        previewTargetCount = DefaultArtistSongsPreviewCount,
        dedicatedRequirement = ProviderArtistWorkRequirement.SongsOnly,
        readPages = ProviderLibraryState::providerArtistSongPages,
        writePages = { state, pages -> state.copy(providerArtistSongPages = pages) },
        sanitizeItems = ::providerScopedArtistSongs,
        entityIdentity = ProviderSong::identity,
        fetchPage = ProviderLibraryCatalogGateway::getProviderArtistSongs
    )

    private val artistAlbumsSlot = ArtistCollectionSlot(
        kind = ArtistCollectionKind.Albums,
        capability = AtomicCapabilityId.ArtistAlbumsList,
        defaultPageSize = DefaultArtistAlbumsPageSize,
        previewTargetCount = DefaultArtistAlbumsPreviewCount,
        dedicatedRequirement = ProviderArtistWorkRequirement.AlbumsOnly,
        readPages = ProviderLibraryState::providerArtistAlbumPages,
        writePages = { state, pages -> state.copy(providerArtistAlbumPages = pages) },
        sanitizeItems = ::providerScopedArtistAlbums,
        entityIdentity = ProviderAlbum::identity,
        fetchPage = ProviderLibraryCatalogGateway::getProviderArtistAlbums
    )

    private val artistPlaylistsSlot = ArtistCollectionSlot(
        kind = ArtistCollectionKind.Playlists,
        capability = AtomicCapabilityId.ArtistPlaylistsList,
        defaultPageSize = DefaultArtistPlaylistsPageSize,
        previewTargetCount = DefaultArtistPlaylistsPreviewCount,
        dedicatedRequirement = ProviderArtistWorkRequirement.PlaylistsOnly,
        readPages = ProviderLibraryState::providerArtistPlaylistPages,
        writePages = { state, pages -> state.copy(providerArtistPlaylistPages = pages) },
        sanitizeItems = ::providerScopedArtistPlaylists,
        entityIdentity = ProviderPlaylist::identity,
        fetchPage = ProviderLibraryCatalogGateway::getProviderArtistPlaylists
    )

    private fun <T> retainCurrentGenerationArtistLoads(
        slot: ArtistCollectionSlot<T>,
        pages: Map<ProviderEntityIdentity, ProviderPaginatedCollectionState<T>>,
        runtime: ExtensionRuntimeState
    ): Map<ProviderEntityIdentity, ProviderPaginatedCollectionState<T>> =
        pages.filter { (identity, pageState) ->
            val inFlight = (artistBrowseLoads + activeQueuePrepAttachments.keys).any { session ->
                session.runtimeGeneration == runtime.generation &&
                    session.accountContextGeneration == runtime.accountContextGeneration &&
                    session.kind == slot.kind &&
                    session.identity == identity
            }
            inFlight && (
                pageState.initialLoadState == ProviderCatalogLoadState.Loading ||
                    pageState.appendState == ProviderPaginationAppendState.Loading
                )
        }

    private fun cancelAndClearAllSessionRunners() {
        val jobs = activeSessionRunners.values.toList()
        activeSessionRunners.clear()
        activeSessionInFlightCursors.clear()
        jobs.forEach { it.cancel() }
    }

    private fun cancelAndRemoveSessionRunnersWhere(predicate: (ArtistPaginationSessionKey) -> Boolean) {
        val toRemove = activeSessionRunners.entries.filter { predicate(it.key) }
        toRemove.forEach { (session, job) ->
            activeSessionRunners.remove(session, job)
            activeSessionInFlightCursors.remove(session)
            job.cancel()
        }
    }

    private fun artistVersionKey(
        runtimeGeneration: Long,
        accountContextGeneration: Long,
        kind: ArtistCollectionKind,
        identity: ProviderEntityIdentity
    ): String = "$runtimeGeneration:$accountContextGeneration:${kind.wireKey}:${identity.stableKey}"

    private fun currentArtistRequestVersion(
        runtimeGeneration: Long,
        accountContextGeneration: Long,
        kind: ArtistCollectionKind,
        identity: ProviderEntityIdentity
    ): Long = artistRequestVersions[
        artistVersionKey(runtimeGeneration, accountContextGeneration, kind, identity)
    ] ?: 0L

    private fun nextArtistRequestVersion(
        runtimeGeneration: Long,
        accountContextGeneration: Long,
        kind: ArtistCollectionKind,
        identity: ProviderEntityIdentity
    ): Long {
        val key = artistVersionKey(runtimeGeneration, accountContextGeneration, kind, identity)
        return ((artistRequestVersions[key] ?: 0L) + 1L).also { next ->
            artistRequestVersions[key] = next
        }
    }

    private fun normalizedArtistIdentity(
        providerId: String,
        artistId: String
    ): ProviderEntityIdentity? {
        val normalizedProviderId = providerId.trim()
        val normalizedArtistId = artistId.trim()
        if (normalizedProviderId.isEmpty() || normalizedArtistId.isEmpty()) return null
        return ProviderEntityIdentity(normalizedProviderId, normalizedArtistId)
    }

    private fun <T> updateArtistPageState(
        slot: ArtistCollectionSlot<T>,
        identity: ProviderEntityIdentity,
        pageState: ProviderPaginatedCollectionState<T>
    ) {
        _state.update { state ->
            slot.writePages(state, slot.readPages(state) + (identity to pageState))
        }
    }

    private fun <T> checkArtistRuntimeAndCapability(
        slot: ArtistCollectionSlot<T>,
        identity: ProviderEntityIdentity,
        requestRuntime: ExtensionRuntimeState = gateway.runtimeState.value
    ): ExtensionRuntimeState? {
        if (requestRuntime.generation <= 0L || requestRuntime.isReloading) return null
        syncEntityRuntimeGenerationIfNeeded(requestRuntime)
        if (!gateway.isMusicProviderRuntimeAvailable(identity.providerId, requestRuntime)) {
            val existing = slot.readPages(_state.value)[identity]
            if (existing == null || existing.initialLoadState != ProviderCatalogLoadState.Loaded) {
                updateArtistPageState(
                    slot,
                    identity,
                    ProviderPaginatedCollectionState(initialLoadState = ProviderCatalogLoadState.Failed)
                )
            }
            logLibraryWarn(
                formatArtistPaginationFailure(
                    stage = "coordinator_precheck",
                    providerId = identity.providerId,
                    collectionKind = slot.kind.wireKey,
                    requestedLimit = slot.defaultPageSize,
                    isFirstPage = true,
                    errorType = "ProviderRuntimeUnavailable",
                    message = "MusicProvider runtime is not available",
                    totalLoadedCount = existing?.items?.size ?: 0,
                    hasNext = existing?.hasMore == true,
                    stateLabel = "Failed/Idle"
                )
            )
            return null
        }
        val capabilities = gateway.providerCapabilitiesSnapshot(identity.providerId, requestRuntime)
            ?: return null
        if (slot.capability !in capabilities) {
            updateArtistPageState(
                slot,
                identity,
                ProviderPaginatedCollectionState(initialLoadState = ProviderCatalogLoadState.Unavailable)
            )
            logLibraryDebug(
                formatArtistCapabilityMissing(
                    providerId = identity.providerId,
                    collectionKind = slot.kind.wireKey,
                    generation = requestRuntime.generation,
                    requiredCapability = slot.capability,
                    actualCapabilities = capabilities
                )
            )
            return null
        }
        return requestRuntime
    }

    private fun <T> ensureArtistCollectionInitialLoaded(
        slot: ArtistCollectionSlot<T>,
        identity: ProviderEntityIdentity,
        allowFailedReload: Boolean
    ) {
        val requestRuntime = checkArtistRuntimeAndCapability(slot, identity) ?: return
        val existing = slot.readPages(_state.value)[identity]
        if (existing != null) {
            when (existing.initialLoadState) {
                ProviderCatalogLoadState.Unavailable -> Unit
                ProviderCatalogLoadState.Failed -> if (!allowFailedReload) return
                ProviderCatalogLoadState.Loading -> {
                    val version = currentArtistRequestVersion(
                        requestRuntime.generation,
                        requestRuntime.accountContextGeneration,
                        slot.kind,
                        identity
                    )
                    val session = ArtistPaginationSessionKey(
                        requestRuntime.generation,
                        requestRuntime.accountContextGeneration,
                        slot.kind,
                        identity,
                        version
                    )
                    if (session in artistBrowseLoads) return
                }
                ProviderCatalogLoadState.Loaded -> {
                    if (existing.items.isNotEmpty() || existing.nextCursor == null) return
                    when (existing.appendState) {
                        ProviderPaginationAppendState.Loading,
                        ProviderPaginationAppendState.PausedAfterEmptyPages,
                        ProviderPaginationAppendState.TerminatedByInvalidCursor -> return
                        ProviderPaginationAppendState.Failed -> {
                            if (!allowFailedReload) return
                            startBrowseArtistPagination(
                                slot = slot,
                                identity = identity,
                                runtime = requestRuntime,
                                initialCursor = existing.nextCursor,
                                bumpVersion = false,
                                trackInitialAutoBudget = true
                            )
                            return
                        }
                        ProviderPaginationAppendState.Idle -> {
                            startBrowseArtistPagination(
                                slot = slot,
                                identity = identity,
                                runtime = requestRuntime,
                                initialCursor = existing.nextCursor,
                                bumpVersion = false,
                                trackInitialAutoBudget = true
                            )
                            return
                        }
                    }
                }
            }
        }
        startBrowseArtistPagination(
            slot = slot,
            identity = identity,
            runtime = requestRuntime,
            initialCursor = null,
            bumpVersion = false,
            trackInitialAutoBudget = true
        )
    }

    private fun <T> retryArtistCollection(
        slot: ArtistCollectionSlot<T>,
        providerId: String,
        artistId: String
    ) {
        val identity = normalizedArtistIdentity(providerId, artistId) ?: return
        val requestRuntime = checkArtistRuntimeAndCapability(slot, identity) ?: return
        val existing = slot.readPages(_state.value)[identity]
        if (existing != null &&
            existing.initialLoadState == ProviderCatalogLoadState.Loaded &&
            existing.nextCursor != null &&
            (existing.appendState == ProviderPaginationAppendState.Failed ||
                (existing.items.isEmpty() &&
                    existing.appendState == ProviderPaginationAppendState.PausedAfterEmptyPages))
        ) {
            startBrowseArtistPagination(
                slot = slot,
                identity = identity,
                runtime = requestRuntime,
                initialCursor = existing.nextCursor,
                bumpVersion = false
            )
            return
        }
        startBrowseArtistPagination(
            slot = slot,
            identity = identity,
            runtime = requestRuntime,
            initialCursor = null,
            bumpVersion = true
        )
    }

    private fun <T> requestArtistAppend(
        slot: ArtistCollectionSlot<T>,
        providerId: String,
        artistId: String,
        manual: Boolean
    ) {
        val identity = normalizedArtistIdentity(providerId, artistId) ?: return
        val existing = slot.readPages(_state.value)[identity] ?: return
        if (!isArtistAppendDemandedByActivePage(slot, identity, existing, manual = manual)) return
        val allowed = if (manual) existing.canManualLoadMore else existing.canAutoLoadMore
        if (!allowed) return
        val cursor = existing.nextCursor ?: return
        val requestRuntime = checkArtistRuntimeAndCapability(slot, identity) ?: return
        startBrowseArtistPagination(
            slot = slot,
            identity = identity,
            runtime = requestRuntime,
            initialCursor = cursor,
            bumpVersion = false
        )
    }

    private fun <T> isArtistAppendDemandedByActivePage(
        slot: ArtistCollectionSlot<T>,
        identity: ProviderEntityIdentity,
        existing: ProviderPaginatedCollectionState<T>,
        manual: Boolean
    ): Boolean {
        val demand = activeArtistDemand ?: return false
        if (demand.identity != identity) return false
        if (demand.requirement == slot.dedicatedRequirement) return true
        return manual &&
            demand.requirement == ProviderArtistWorkRequirement.All &&
            existing.items.isEmpty()
    }

    private fun <T> shouldAutoFollowNextArtistPage(
        slot: ArtistCollectionSlot<T>,
        identity: ProviderEntityIdentity,
        totalValidCount: Int,
        addedValidCount: Int
    ): Boolean {
        val demand = activeArtistDemand ?: return false
        if (demand.identity != identity) return false
        return when (demand.requirement) {
            ProviderArtistWorkRequirement.All -> totalValidCount < slot.previewTargetCount
            slot.dedicatedRequirement -> addedValidCount == 0
            else -> false
        }
    }

    private fun <T> startBrowseArtistPagination(
        slot: ArtistCollectionSlot<T>,
        identity: ProviderEntityIdentity,
        runtime: ExtensionRuntimeState,
        initialCursor: String?,
        bumpVersion: Boolean,
        trackInitialAutoBudget: Boolean = false
    ) {
        val requestVersion = if (bumpVersion) {
            nextArtistRequestVersion(
                runtime.generation,
                runtime.accountContextGeneration,
                slot.kind,
                identity
            )
        } else {
            currentArtistRequestVersion(
                runtime.generation,
                runtime.accountContextGeneration,
                slot.kind,
                identity
            )
        }
        val session = ArtistPaginationSessionKey(
            runtimeGeneration = runtime.generation,
            accountContextGeneration = runtime.accountContextGeneration,
            kind = slot.kind,
            identity = identity,
            requestVersion = requestVersion
        )
        val initialAutoFollowsUsed = if (!trackInitialAutoBudget) {
            0
        } else if (initialCursor == null) {
            0
        } else {
            val previousAutoFollows = artistInitialAutoFollowsUsed[session] ?: 0
            if (previousAutoFollows >= MaxAutoEmptyPageFollows) {
                val previous = slot.readPages(_state.value)[identity]
                val baseItems = if (previous?.initialLoadState == ProviderCatalogLoadState.Loaded) {
                    previous.items
                } else {
                    emptyList()
                }
                updateArtistPageState(
                    slot,
                    identity,
                    ProviderPaginatedCollectionState(
                        items = baseItems,
                        nextCursor = initialCursor,
                        initialLoadState = ProviderCatalogLoadState.Loaded,
                        appendState = if (baseItems.isEmpty()) {
                            ProviderPaginationAppendState.PausedAfterEmptyPages
                        } else {
                            ProviderPaginationAppendState.Idle
                        }
                    )
                )
                return
            }
            previousAutoFollows + 1
        }
        if (!artistBrowseLoads.add(session)) return
        activeBrowseSessions[session] = ActiveBrowseSessionState(
            autoFollowsUsed = initialAutoFollowsUsed,
            trackInitialAutoBudget = trackInitialAutoBudget
        )
        if (trackInitialAutoBudget) {
            artistInitialAutoFollowsUsed[session] = initialAutoFollowsUsed
        }
        if (session in activeSessionRunners) {
            return
        }
        if (initialCursor == null) {
            artistCompletedCursors.remove(session)
            updateArtistPageState(
                slot,
                identity,
                ProviderPaginatedCollectionState(initialLoadState = ProviderCatalogLoadState.Loading)
            )
        } else {
            val previous = slot.readPages(_state.value)[identity]
            val baseItems = if (previous?.initialLoadState == ProviderCatalogLoadState.Loaded) {
                previous.items
            } else {
                emptyList()
            }
            updateArtistPageState(
                slot,
                identity,
                ProviderPaginatedCollectionState(
                    items = baseItems,
                    nextCursor = initialCursor,
                    initialLoadState = ProviderCatalogLoadState.Loaded,
                    appendState = ProviderPaginationAppendState.Loading
                )
            )
        }
        launchArtistSessionRunner(slot, session, initialCursor)
    }

    internal fun cancelArtistBrowseLoads(identity: ProviderEntityIdentity) {
        val browseSessions = activeBrowseSessions.keys
            .filter { it.identity == identity }
            .toList()
        browseSessions.forEach { session ->
            artistBrowseLoads.remove(session)
            activeBrowseSessions.remove(session)
            abortSessionRunnerIfOrphaned(slotForKind(session.kind), session)
        }
    }

    internal fun inspectArtistSongsForQueuePrep(
        identity: ProviderEntityIdentity
    ): ArtistSongsQueueSessionInspection {
        val currentRuntime = gateway.runtimeState.value
        if (currentRuntime.generation <= 0L || currentRuntime.isReloading) {
            return ArtistSongsQueueSessionInspection.Unavailable("扩展运行时正在初始化或重载，请稍后重试")
        }
        syncEntityRuntimeGenerationIfNeeded(currentRuntime)
        if (!gateway.isMusicProviderRuntimeAvailable(identity.providerId, currentRuntime)) {
            return ArtistSongsQueueSessionInspection.Unavailable("当前在线音乐来源不可用")
        }
        val capabilities = gateway.providerCapabilitiesSnapshot(identity.providerId, currentRuntime)
            ?: return ArtistSongsQueueSessionInspection.Unavailable("扩展能力状态尚未就绪，请稍后重试")
        if (AtomicCapabilityId.ArtistSongsList !in capabilities) {
            return ArtistSongsQueueSessionInspection.Unavailable("当前在线音乐来源不支持读取艺术家歌曲")
        }
        val version = currentArtistRequestVersion(
            currentRuntime.generation,
            currentRuntime.accountContextGeneration,
            ArtistCollectionKind.Songs,
            identity
        )
        val session = ArtistPaginationSessionKey(
            runtimeGeneration = currentRuntime.generation,
            accountContextGeneration = currentRuntime.accountContextGeneration,
            kind = ArtistCollectionKind.Songs,
            identity = identity,
            requestVersion = version
        )
        return ArtistSongsQueueSessionInspection.Ready(
            session = session,
            pageState = _state.value.providerArtistSongPages[identity]
        )
    }

    internal fun currentArtistSongsPageState(
        identity: ProviderEntityIdentity
    ): ProviderPaginatedCollectionState<ProviderSong>? =
        _state.value.providerArtistSongPages[identity]

    internal fun isArtistSongsSessionValid(session: ArtistPaginationSessionKey): Boolean =
        isArtistSessionCurrent(session)

    internal fun attachArtistSongsQueuePrep(
        session: ArtistPaginationSessionKey,
        listener: ArtistSongsQueuePrepListener
    ): Boolean {
        if (!isArtistSessionCurrent(session)) {
            listener.onStale(session)
            return false
        }
        activeQueuePrepAttachments[session] = ActiveQueuePrepAttachment(
            listener = listener,
            consecutiveEmptyPages = 0
        )
        if (session in activeSessionRunners) {
            return true
        }
        val identity = session.identity
        val existing = artistSongsSlot.readPages(_state.value)[identity]
        val initialCursor = if (existing?.initialLoadState == ProviderCatalogLoadState.Loaded) {
            existing.nextCursor
        } else {
            null
        }
        if (initialCursor == null) {
            artistCompletedCursors.remove(session)
            updateArtistPageState(
                artistSongsSlot,
                identity,
                ProviderPaginatedCollectionState(initialLoadState = ProviderCatalogLoadState.Loading)
            )
        } else {
            updateArtistPageState(
                artistSongsSlot,
                identity,
                ProviderPaginatedCollectionState(
                    items = existing?.items.orEmpty(),
                    nextCursor = initialCursor,
                    initialLoadState = ProviderCatalogLoadState.Loaded,
                    appendState = ProviderPaginationAppendState.Loading
                )
            )
        }
        launchArtistSessionRunner(artistSongsSlot, session, initialCursor)
        return false
    }

    internal fun detachArtistSongsQueuePrep(session: ArtistPaginationSessionKey) {
        activeQueuePrepAttachments.remove(session)
        abortSessionRunnerIfOrphaned(artistSongsSlot, session)
    }

    private fun slotForKind(kind: ArtistCollectionKind): ArtistCollectionSlot<*> = when (kind) {
        ArtistCollectionKind.Songs -> artistSongsSlot
        ArtistCollectionKind.Albums -> artistAlbumsSlot
        ArtistCollectionKind.Playlists -> artistPlaylistsSlot
    }

    private fun <T> abortSessionRunnerIfOrphaned(
        slot: ArtistCollectionSlot<T>,
        session: ArtistPaginationSessionKey
    ) {
        if (session in activeBrowseSessions || session in activeQueuePrepAttachments) return
        val runner = activeSessionRunners.remove(session)
        val abortedCursor = activeSessionInFlightCursors.remove(session)
        runner?.cancel()
        if (runner != null) {
            restoreArtistPageStateAfterAbortedStep(slot, session, abortedCursor)
        }
    }

    /**
     * 单会话共享分页执行器：浏览与显式完整队列准备作为两个独立需求附加到同一会话协程上，
     * 共享在途单页请求与单次归约；任一需求取消或离开页面都不会中断另一有效需求仍在使用的请求。
     */
    private fun <T> launchArtistSessionRunner(
        slot: ArtistCollectionSlot<T>,
        session: ArtistPaginationSessionKey,
        initialCursor: String?
    ) {
        lateinit var runnerJob: Job
        activeSessionInFlightCursors[session] = initialCursor
        runnerJob = scope.launch {
            try {
                var cursorToFetch: String? = initialCursor
                while (true) {
                    activeSessionInFlightCursors[session] = cursorToFetch
                    val outcome = fetchSingleArtistPageOutcome(slot, session, cursorToFetch)
                    val nextCursor = reduceAndAdvanceSessionStep(slot, session, cursorToFetch, outcome)
                        ?: break
                    cursorToFetch = nextCursor
                }
            } finally {
                activeSessionRunners.remove(session, runnerJob)
                if (activeSessionRunners[session] == null) {
                    activeSessionInFlightCursors.remove(session)
                    artistBrowseLoads.remove(session)
                    activeBrowseSessions.remove(session)
                }
            }
        }
        if (runnerJob.isActive) {
            activeSessionRunners[session] = runnerJob
        }
    }

    private fun <T> restoreArtistPageStateAfterAbortedStep(
        slot: ArtistCollectionSlot<T>,
        session: ArtistPaginationSessionKey,
        cursor: String?
    ) {
        if (!isArtistSessionCurrent(session)) return
        val identity = session.identity
        val current = slot.readPages(_state.value)[identity] ?: return
        if (cursor == null) {
            if (current.initialLoadState == ProviderCatalogLoadState.Loading) {
                _state.update { state ->
                    slot.writePages(state, slot.readPages(state) - identity)
                }
            }
        } else if (
            current.initialLoadState == ProviderCatalogLoadState.Loaded &&
            current.appendState == ProviderPaginationAppendState.Loading
        ) {
            updateArtistPageState(
                slot,
                identity,
                current.copy(appendState = ProviderPaginationAppendState.Idle)
            )
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> reduceAndAdvanceSessionStep(
        slot: ArtistCollectionSlot<T>,
        session: ArtistPaginationSessionKey,
        cursor: String?,
        outcome: ArtistSinglePageOutcome<T>
    ): String? {
        if (!isArtistSessionCurrent(session)) {
            activeQueuePrepAttachments.remove(session)?.listener?.onStale(session)
            return null
        }
        val identity = session.identity
        return when (outcome) {
            is ArtistSinglePageOutcome.Failure -> {
                val errorType = outcome.error?.javaClass?.simpleName ?: "NullCollectionPage"
                val previous = slot.readPages(_state.value)[identity]
                val nextState = if (previous != null &&
                    previous.initialLoadState == ProviderCatalogLoadState.Loaded &&
                    cursor != null
                ) {
                    ProviderPaginatedCollectionState(
                        items = previous.items,
                        nextCursor = cursor,
                        initialLoadState = ProviderCatalogLoadState.Loaded,
                        appendState = ProviderPaginationAppendState.Failed
                    )
                } else {
                    ProviderPaginatedCollectionState(
                        initialLoadState = ProviderCatalogLoadState.Failed
                    )
                }
                updateArtistPageState(slot, identity, nextState)
                logLibraryWarn(
                    formatArtistPaginationFailure(
                        stage = "coordinator",
                        providerId = identity.providerId,
                        collectionKind = slot.kind.wireKey,
                        requestedLimit = slot.defaultPageSize,
                        isFirstPage = cursor == null,
                        errorType = errorType,
                        message = outcome.error?.message ?: "Provider returned null collection page",
                        totalLoadedCount = nextState.items.size,
                        hasNext = nextState.hasMore,
                        stateLabel = "${nextState.initialLoadState}/${nextState.appendState}"
                    )
                )
                activeQueuePrepAttachments.remove(session)?.listener?.onFailed(
                    session = session,
                    items = nextState.items as List<ProviderSong>
                )
                null
            }

            is ArtistSinglePageOutcome.Success -> {
                val visited = artistCompletedCursors.getOrPut(session) { mutableSetOf() }
                if (cursor != null) {
                    visited += cursor
                }
                val sanitizedIncoming = slot.sanitizeItems(outcome.page.items, identity.providerId)
                val previousItems = slot.readPages(_state.value)[identity]?.items.orEmpty()
                val mergedItems = mergeDistinctByIdentity(
                    existing = previousItems,
                    incoming = sanitizedIncoming,
                    identitySelector = slot.entityIdentity
                )
                val addedCount = mergedItems.size - previousItems.size
                val nextCursor = normalizeProviderPaginationCursor(outcome.page.nextCursor)
                val isInvalidCursor = nextCursor != null && (nextCursor == cursor || nextCursor in visited)
                if (isInvalidCursor) {
                    logLibraryWarn(
                        "artist.pagination.invalid_cursor provider=${identity.providerId} " +
                            "kind=${slot.kind.wireKey} totalLoaded=${mergedItems.size} " +
                            "cursorLength=${nextCursor.length}"
                    )
                    updateArtistPageState(
                        slot,
                        identity,
                        ProviderPaginatedCollectionState(
                            items = mergedItems,
                            nextCursor = null,
                            initialLoadState = ProviderCatalogLoadState.Loaded,
                            appendState = ProviderPaginationAppendState.TerminatedByInvalidCursor
                        )
                    )
                    activeQueuePrepAttachments.remove(session)?.listener?.onInvalidCursor(
                        session = session,
                        items = mergedItems as List<ProviderSong>
                    )
                    return null
                }

                val queueAttachment = activeQueuePrepAttachments[session]
                var queueContinues = false
                var queuePaused = false
                if (queueAttachment != null && nextCursor != null) {
                    val nextEmptyRun = if (addedCount == 0) {
                        queueAttachment.consecutiveEmptyPages + 1
                    } else {
                        0
                    }
                    queueAttachment.consecutiveEmptyPages = nextEmptyRun
                    if (nextEmptyRun >= MaxQueuePrepConsecutiveEmptyPages) {
                        queuePaused = true
                    } else {
                        queueContinues = true
                    }
                }

                val browseState = activeBrowseSessions[session]
                var browseContinues = false
                var browsePaused = false
                if (browseState != null) {
                    browseState.sessionAddedCount += addedCount
                    val wantsAutoFollow = nextCursor != null &&
                        shouldAutoFollowNextArtistPage(
                            slot = slot,
                            identity = identity,
                            totalValidCount = mergedItems.size,
                            addedValidCount = addedCount
                        )
                    if (wantsAutoFollow && browseState.autoFollowsUsed < MaxAutoEmptyPageFollows) {
                        browseState.autoFollowsUsed += 1
                        if (browseState.trackInitialAutoBudget) {
                            artistInitialAutoFollowsUsed[session] = browseState.autoFollowsUsed
                        }
                        browseContinues = true
                    } else {
                        if (wantsAutoFollow && browseState.sessionAddedCount == 0) {
                            browsePaused = true
                        }
                        activeBrowseSessions.remove(session)
                        artistBrowseLoads.remove(session)
                    }
                }

                val nextAppendState = when {
                    nextCursor == null -> ProviderPaginationAppendState.Idle
                    queueContinues || browseContinues -> ProviderPaginationAppendState.Loading
                    queuePaused || (browsePaused && queueAttachment == null) ->
                        ProviderPaginationAppendState.PausedAfterEmptyPages
                    else -> ProviderPaginationAppendState.Idle
                }
                updateArtistPageState(
                    slot,
                    identity,
                    ProviderPaginatedCollectionState(
                        items = mergedItems,
                        nextCursor = nextCursor,
                        initialLoadState = ProviderCatalogLoadState.Loaded,
                        appendState = nextAppendState
                    )
                )

                if (queueAttachment != null) {
                    if (nextCursor == null || queuePaused) {
                        activeQueuePrepAttachments.remove(session)
                    }
                    queueAttachment.listener.onPageLoaded(
                        session = session,
                        items = mergedItems as List<ProviderSong>,
                        pageReceived = sanitizedIncoming.size,
                        nextCursor = nextCursor,
                        pausedAfterEmptyPages = queuePaused
                    )
                }

                val stillWanted = nextCursor != null &&
                    (session in activeQueuePrepAttachments || session in activeBrowseSessions)
                if (stillWanted) nextCursor else null
            }
        }
    }

    private fun logLibraryDebug(message: String) {
        runCatching {
            Log.d(LibraryLogTag, message)
        }
    }

    private fun logLibraryWarn(message: String) {
        runCatching {
            Log.w(LibraryLogTag, message)
        }
    }

    private suspend fun <T> fetchSingleArtistPageOutcome(
        slot: ArtistCollectionSlot<T>,
        session: ArtistPaginationSessionKey,
        cursor: String?
    ): ArtistSinglePageOutcome<T> = try {
        val page = slot.fetchPage(
            gateway,
            session.identity.providerId,
            ProviderCollectionPageRequest(
                id = session.identity.remoteId,
                limit = slot.defaultPageSize,
                cursor = cursor
            )
        )
        if (page == null) {
            ArtistSinglePageOutcome.Failure(
                IllegalStateException("Provider returned null collection page")
            )
        } else {
            ArtistSinglePageOutcome.Success(page)
        }
    } catch (error: CancellationException) {
        if (!currentCoroutineContext().isActive) {
            throw error
        }
        logLibraryWarn(
            "artist.pagination.unexpected_cancel provider=${session.identity.providerId} " +
                "kind=${slot.kind.wireKey} firstPage=${cursor == null} " +
                "type=${error.javaClass.simpleName} " +
                "message=\"${sanitizePaginationDiagnosticText(error.message)}\""
        )
        ArtistSinglePageOutcome.Failure(
            IllegalStateException("Artist page request cancelled by runtime lifecycle", error)
        )
    } catch (error: Throwable) {
        ArtistSinglePageOutcome.Failure(error)
    }

    private fun isArtistSessionCurrent(session: ArtistPaginationSessionKey): Boolean {
        val runtimeState = gateway.runtimeState.value
        return !runtimeState.isReloading &&
            runtimeState.generation == session.runtimeGeneration &&
            runtimeState.accountContextGeneration == session.accountContextGeneration &&
            currentArtistRequestVersion(
                session.runtimeGeneration,
                session.accountContextGeneration,
                session.kind,
                session.identity
            ) == session.requestVersion
    }

    private fun <T, K> mergeDistinctByIdentity(
        existing: List<T>,
        incoming: List<T>,
        identitySelector: (T) -> K
    ): List<T> {
        if (incoming.isEmpty()) return existing
        if (existing.isEmpty()) return incoming.distinctBy(identitySelector)
        val seen = HashSet<K>(existing.size + incoming.size)
        return buildList(existing.size + incoming.size) {
            for (item in existing) {
                if (seen.add(identitySelector(item))) add(item)
            }
            for (item in incoming) {
                if (seen.add(identitySelector(item))) add(item)
            }
        }
    }
}

/** 隔离 Android Runtime，便于验证共享请求和刷新结果的先后顺序。 */
internal interface ProviderLibraryCatalogGateway {
    val runtimeState: StateFlow<ExtensionRuntimeState>
    fun providerCapabilities(extensionId: String): CanonicalAtomicCapabilitySet
    fun providerCapabilitiesSnapshot(
        extensionId: String,
        runtime: ExtensionRuntimeState = runtimeState.value
    ): CanonicalAtomicCapabilitySet? =
        if (runtime.generation <= 0L || runtime.isReloading) {
            null
        } else {
            runtime.providerCapabilities[extensionId]
                ?: if (runtime.providerIds.isEmpty() && isMusicProviderRuntimeAvailable(extensionId, runtime)) {
                    providerCapabilities(extensionId)
                } else {
                    null
                }
        }
    fun isMusicProviderRuntimeAvailable(extensionId: String): Boolean
    fun isMusicProviderRuntimeAvailable(
        extensionId: String,
        runtime: ExtensionRuntimeState = runtimeState.value
    ): Boolean =
        if (runtime.generation <= 0L || runtime.isReloading) {
            false
        } else if (runtime.providerIds.isNotEmpty() || runtime.providerCapabilities.isNotEmpty()) {
            runtime.isProviderAvailable(extensionId)
        } else {
            isMusicProviderRuntimeAvailable(extensionId)
        }
    suspend fun getProviderSongs(extensionId: String, refresh: Boolean = false): List<ProviderSong>?
    suspend fun getProviderAlbums(extensionId: String, refresh: Boolean = false): List<ProviderAlbum>?
    suspend fun getProviderAlbumSongs(
        extensionId: String,
        albumId: String,
        refresh: Boolean = false
    ): List<ProviderSong>? = null
    suspend fun getProviderArtistSongs(
        extensionId: String,
        request: ProviderCollectionPageRequest
    ): ProviderCollectionPage<ProviderSong>? = null
    suspend fun getProviderArtistAlbums(
        extensionId: String,
        request: ProviderCollectionPageRequest
    ): ProviderCollectionPage<ProviderAlbum>? = null
    suspend fun getProviderArtistPlaylists(
        extensionId: String,
        request: ProviderCollectionPageRequest
    ): ProviderCollectionPage<ProviderPlaylist>? = null
    suspend fun getProviderUserPlaylists(extensionId: String): List<ProviderPlaylist>?
    suspend fun getProviderLikedSongs(collection: ProviderLikedSongs): List<ProviderSong>?
    suspend fun getProviderLikedSongStates(
        extensionId: String,
        trackRefs: List<ExtensionTrackRef>
    ): Map<ExtensionTrackRef, Boolean>? = null
    suspend fun setProviderLikedSongState(extensionId: String, trackRef: ExtensionTrackRef, liked: Boolean, generation: Long, accountContextGeneration: Long): Boolean = false
    suspend fun getProviderPlaylistSongs(extensionId: String, playlistId: String): List<ProviderSong>?
}

internal class ExtensionManagerProviderLibraryCatalogGateway(
    private val extensionManager: ExtensionManager
) : ProviderLibraryCatalogGateway {
    override val runtimeState: StateFlow<ExtensionRuntimeState> = extensionManager.runtimeState

    override fun providerCapabilities(extensionId: String): CanonicalAtomicCapabilitySet =
        extensionManager.providerCapabilities(extensionId)

    override fun providerCapabilitiesSnapshot(
        extensionId: String,
        runtime: ExtensionRuntimeState
    ): CanonicalAtomicCapabilitySet? = runtime.capabilitiesFor(extensionId)

    override fun isMusicProviderRuntimeAvailable(extensionId: String): Boolean =
        extensionManager.isMusicProviderRuntimeAvailable(extensionId)

    override fun isMusicProviderRuntimeAvailable(
        extensionId: String,
        runtime: ExtensionRuntimeState
    ): Boolean = runtime.isProviderAvailable(extensionId)

    override suspend fun getProviderSongs(extensionId: String, refresh: Boolean): List<ProviderSong>? =
        extensionManager.getProviderSongs(extensionId, refresh)

    override suspend fun getProviderAlbums(extensionId: String, refresh: Boolean): List<ProviderAlbum>? =
        extensionManager.getProviderAlbums(extensionId, refresh)

    override suspend fun getProviderAlbumSongs(
        extensionId: String,
        albumId: String,
        refresh: Boolean
    ): List<ProviderSong>? = extensionManager.getProviderAlbumSongs(extensionId, albumId, refresh)

    override suspend fun getProviderArtistSongs(
        extensionId: String,
        request: ProviderCollectionPageRequest
    ): ProviderCollectionPage<ProviderSong>? = extensionManager.getProviderArtistSongs(extensionId, request)

    override suspend fun getProviderArtistAlbums(
        extensionId: String,
        request: ProviderCollectionPageRequest
    ): ProviderCollectionPage<ProviderAlbum>? = extensionManager.getProviderArtistAlbums(extensionId, request)

    override suspend fun getProviderArtistPlaylists(
        extensionId: String,
        request: ProviderCollectionPageRequest
    ): ProviderCollectionPage<ProviderPlaylist>? = extensionManager.getProviderArtistPlaylists(extensionId, request)

    override suspend fun getProviderUserPlaylists(extensionId: String): List<ProviderPlaylist>? =
        extensionManager.getProviderUserPlaylists(extensionId)

    override suspend fun getProviderLikedSongs(collection: ProviderLikedSongs): List<ProviderSong>? =
        extensionManager.getProviderLikedSongs(collection)

    override suspend fun getProviderLikedSongStates(
        extensionId: String,
        trackRefs: List<ExtensionTrackRef>
    ): Map<ExtensionTrackRef, Boolean>? = extensionManager.getProviderLikedSongStates(extensionId, trackRefs)

    override suspend fun setProviderLikedSongState(extensionId: String, trackRef: ExtensionTrackRef, liked: Boolean, generation: Long, accountContextGeneration: Long): Boolean =
        extensionManager.setProviderLikedSongState(extensionId, trackRef, liked, generation, accountContextGeneration)

    override suspend fun getProviderPlaylistSongs(extensionId: String, playlistId: String): List<ProviderSong>? =
        extensionManager.getProviderPlaylistSongs(extensionId, playlistId)
}

private const val LibraryLogTag = "FlowtoneLibrary"

internal fun formatArtistCapabilityMissing(
    providerId: String,
    collectionKind: String,
    generation: Long,
    requiredCapability: AtomicCapabilityId,
    actualCapabilities: CanonicalAtomicCapabilitySet
): String {
    val actual = actualCapabilities.values
        .map(AtomicCapabilityId::value)
        .sorted()
        .joinToString(separator = ",", prefix = "[", postfix = "]")
    return "artist.pagination.capability_missing provider=$providerId kind=$collectionKind " +
        "reason=capability_missing generation=$generation required=${requiredCapability.value} " +
        "actual=$actual"
}

internal fun formatArtistPaginationFailure(
    stage: String,
    providerId: String,
    collectionKind: String,
    requestedLimit: Int,
    isFirstPage: Boolean,
    errorType: String,
    message: String?,
    totalLoadedCount: Int,
    hasNext: Boolean,
    stateLabel: String
): String =
    "artist.pagination.failed stage=$stage provider=$providerId kind=$collectionKind limit=$requestedLimit " +
        "firstPage=$isFirstPage errorType=$errorType " +
        "message=\"${sanitizePaginationDiagnosticText(message)}\" " +
        "total=$totalLoadedCount hasNext=$hasNext state=$stateLabel"
