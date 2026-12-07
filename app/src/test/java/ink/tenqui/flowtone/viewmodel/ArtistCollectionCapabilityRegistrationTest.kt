package ink.tenqui.flowtone.viewmodel

import ink.tenqui.flowtone.core.online.ExtensionTrackRef
import ink.tenqui.flowtone.data.online.DefaultArtistAlbumsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistPlaylistsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistSongsPageSize
import ink.tenqui.flowtone.data.online.ExtensionRuntimeState
import ink.tenqui.flowtone.data.online.MusicProvider
import ink.tenqui.flowtone.data.online.ProviderAlbum
import ink.tenqui.flowtone.data.online.ProviderCollectionPage
import ink.tenqui.flowtone.data.online.ProviderCollectionPageRequest
import ink.tenqui.flowtone.data.online.ProviderEntityIdentity
import ink.tenqui.flowtone.data.online.ProviderLikedSongs
import ink.tenqui.flowtone.data.online.ProviderPlaylist
import ink.tenqui.flowtone.data.online.ProviderSong
import ink.tenqui.flowtone.data.online.buildCompletedExtensionRuntimeState
import ink.tenqui.flowtone.data.online.capability.AtomicCapabilityId
import ink.tenqui.flowtone.data.online.capability.CanonicalAtomicCapabilitySet
import ink.tenqui.flowtone.data.online.createRegisteredMusicProvider
import ink.tenqui.flowtone.data.online.packageformat.ExtensionManifestParser
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageArchive
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageInspector
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageInstaller
import ink.tenqui.flowtone.data.online.runtime.JavaScriptJsonInvoker
import ink.tenqui.flowtone.data.online.runtime.JavaScriptMusicProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖从 .flowtone 扩展包 Manifest 声明、解析、安装扫描、Provider 注册、
 * ExtensionRuntimeState 代际快照到 ProviderLibraryCatalogCoordinator 能力检查与分页请求的完整真实链路。
 * 测试中不手动构造 CanonicalAtomicCapabilitySet 注入 Provider 或 Gateway。
 */
class ArtistCollectionCapabilityRegistrationTest {

    @Test
    fun fullChain_manifestToParsingToProviderRegistrationToCoordinatorAndCollectionRequests() = runBlocking {
        withTimeout(5_000L) {
            val root = Files.createTempDirectory("flowtone-cap-chain-").toFile()
            try {
                val manifestText = realisticArtistProviderManifestJson(
                    extensionId = "demo.online",
                    version = "2026.12.07.1",
                    capabilities = listOf(
                        "user.playlists.list",
                        "user.liked.songs.list",
                        "user.liked.songs.check",
                        "album.songs.read",
                        "artist.songs.list",
                        "artist.albums.list",
                        "artist.playlists.list",
                        "playlist.songs.read",
                        "playback.resource.resolve",
                        "song.persistent.resolve",
                        "search.song.page",
                        "search.album.page",
                        "search.playlist.page",
                        "search.artist.page",
                        "search.landing.get"
                    )
                )

                // 1. 实际打包 Manifest 声明三个艺术家能力
                val archiveBytes = buildFlowtonePackageBytes(manifestText)
                val archiveFile = root.resolve("demo-2026.12.07.1.flowtone").apply {
                    writeBytes(archiveBytes)
                }
                val unpackDir = root.resolve("validated")
                val prepared = ExtensionPackageArchive.validateArchive(archiveFile, unpackDir)
                val rawCapabilities = JSONObject(
                    unpackDir.resolve("manifest.json").readText(StandardCharsets.UTF_8)
                ).getJSONArray("capabilities").let { array ->
                    List(array.length()) { array.getString(it) }
                }
                assertTrue("artist.songs.list" in rawCapabilities)
                assertTrue("artist.albums.list" in rawCapabilities)
                assertTrue("artist.playlists.list" in rawCapabilities)

                // 2. Manifest 解析后保留三个能力
                val parsedDescriptor = ExtensionManifestParser.parseNormalized(
                    unpackDir.resolve("manifest.json").readText(StandardCharsets.UTF_8)
                )
                assertEquals(prepared.descriptor, parsedDescriptor)
                assertTrue(parsedDescriptor.unknownAtomicCapabilityIds.isEmpty())
                assertTrue(AtomicCapabilityId.ArtistSongsList in parsedDescriptor.canonicalCapabilities)
                assertTrue(AtomicCapabilityId.ArtistAlbumsList in parsedDescriptor.canonicalCapabilities)
                assertTrue(AtomicCapabilityId.ArtistPlaylistsList in parsedDescriptor.canonicalCapabilities)

                // 3. 经真实 Inspector + Installer 安装与扫描后，Provider 注册保留三个能力
                val inspector = ExtensionPackageInspector(root.resolve("previews"))
                val installer = ExtensionPackageInstaller(root.resolve("extensions"))
                val preview = inspector.inspect(
                    fileName = "demo-2026.12.07.1.flowtone",
                    source = ByteArrayInputStream(archiveBytes)
                )
                inspector.consumeSnapshot(requireNotNull(preview.snapshotHandle)) { fileName, input ->
                    installer.install(fileName, input)
                }

                val harness = RealRegistrationGatewayHarness(installer)
                harness.reloadRuntime(generation = 1L)
                val registeredProvider = requireNotNull(harness.registeredProvider("demo.online"))
                assertTrue(AtomicCapabilityId.ArtistSongsList in registeredProvider.capabilities)
                assertTrue(AtomicCapabilityId.ArtistAlbumsList in registeredProvider.capabilities)
                assertTrue(AtomicCapabilityId.ArtistPlaylistsList in registeredProvider.capabilities)

                // 4. Coordinator 从运行时代际快照正确读取三个能力
                val snapshotCapabilities = requireNotNull(
                    harness.gateway.providerCapabilitiesSnapshot("demo.online", harness.gateway.runtimeState.value)
                )
                assertTrue(AtomicCapabilityId.ArtistSongsList in snapshotCapabilities)
                assertTrue(AtomicCapabilityId.ArtistAlbumsList in snapshotCapabilities)
                assertTrue(AtomicCapabilityId.ArtistPlaylistsList in snapshotCapabilities)

                // 5. 声明能力后实际发起三个集合请求并进入 Loaded
                val coordinator = ProviderLibraryCatalogCoordinator(
                    scope = this,
                    gateway = harness.gateway,
                    onFailure = { _, _, _ -> }
                )
                val artistIdentity = ProviderEntityIdentity("demo.online", "demo:users:42")
                coordinator.setActiveProviderArtistDemand(
                    ActiveProviderArtistDemand(
                        identity = artistIdentity,
                        requirement = ProviderArtistWorkRequirement.All,
                        sessionKey = 1L
                    )
                )
                yield()

                assertEquals(
                    listOf(
                        "getArtistSongs" to DefaultArtistSongsPageSize,
                        "getArtistAlbums" to DefaultArtistAlbumsPageSize,
                        "getArtistPlaylists" to DefaultArtistPlaylistsPageSize
                    ),
                    harness.invocationsFor("demo.online").map { it.method to it.request.getInt("limit") }
                )
                val state = coordinator.state.value
                assertEquals(
                    ProviderCatalogLoadState.Loaded,
                    state.providerArtistSongPages.getValue(artistIdentity).initialLoadState
                )
                assertEquals(
                    listOf("demo:tracks:1"),
                    state.providerArtistSongPages.getValue(artistIdentity).items.map { it.id }
                )
                assertEquals(
                    ProviderCatalogLoadState.Loaded,
                    state.providerArtistAlbumPages.getValue(artistIdentity).initialLoadState
                )
                assertEquals(
                    listOf("demo:albums:1"),
                    state.providerArtistAlbumPages.getValue(artistIdentity).items.map { it.id }
                )
                assertEquals(
                    ProviderCatalogLoadState.Loaded,
                    state.providerArtistPlaylistPages.getValue(artistIdentity).initialLoadState
                )
                assertEquals(
                    listOf("demo:playlists:1"),
                    state.providerArtistPlaylistPages.getValue(artistIdentity).items.map { it.identity.remoteId }
                )
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun undeclaredCapabilities_areStillRejectedAndDiagnosticOutputIncludesActualCapabilities() = runBlocking {
        withTimeout(5_000L) {
            val root = Files.createTempDirectory("flowtone-cap-undeclared-").toFile()
            try {
                val installer = ExtensionPackageInstaller(root.resolve("extensions"))
                // 仅声明搜索歌手与读取歌手歌曲，不声明专辑与歌单能力
                val archiveBytes = buildFlowtonePackageBytes(
                    realisticArtistProviderManifestJson(
                        extensionId = "partial.online",
                        version = "1.0.0",
                        capabilities = listOf(
                            "search.artist.page",
                            "artist.songs.list",
                            "playback.resource.resolve"
                        )
                    )
                )
                installer.install("partial-1.0.0.flowtone", ByteArrayInputStream(archiveBytes))

                val harness = RealRegistrationGatewayHarness(installer)
                harness.reloadRuntime(generation = 1L)
                val coordinator = ProviderLibraryCatalogCoordinator(this, harness.gateway, { _, _, _ -> })
                val artistIdentity = ProviderEntityIdentity("partial.online", "partial:users:9")

                // 6. 未声明的能力必须被正确拒绝为 Unavailable，且不调用对应 JS 方法
                coordinator.setActiveProviderArtistDemand(
                    ActiveProviderArtistDemand(artistIdentity, ProviderArtistWorkRequirement.All, sessionKey = 1L)
                )
                yield()

                assertEquals(
                    listOf("getArtistSongs"),
                    harness.invocationsFor("partial.online").map { it.method }
                )
                val state = coordinator.state.value
                assertEquals(
                    ProviderCatalogLoadState.Loaded,
                    state.providerArtistSongPages.getValue(artistIdentity).initialLoadState
                )
                assertEquals(
                    ProviderCatalogLoadState.Unavailable,
                    state.providerArtistAlbumPages.getValue(artistIdentity).initialLoadState
                )
                assertEquals(
                    ProviderCatalogLoadState.Unavailable,
                    state.providerArtistPlaylistPages.getValue(artistIdentity).initialLoadState
                )

                val actualSnapshot = requireNotNull(
                    harness.gateway.providerCapabilitiesSnapshot("partial.online", harness.gateway.runtimeState.value)
                )
                val diagLine = formatArtistCapabilityMissing(
                    providerId = "partial.online",
                    collectionKind = "artist-albums",
                    generation = harness.gateway.runtimeState.value.generation,
                    requiredCapability = AtomicCapabilityId.ArtistAlbumsList,
                    actualCapabilities = actualSnapshot
                )
                assertTrue(diagLine.contains("provider=partial.online"))
                assertTrue(diagLine.contains("generation=1"))
                assertTrue(diagLine.contains("required=artist.albums.list"))
                assertTrue(
                    diagLine.contains(
                        "actual=[artist.songs.list,playback.resource.resolve,search.artist.page]"
                    )
                )
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun coldStart_uninitializedAndReloadingStatesDoNotPoisonWithUnavailableAndLoadAfterInitialize() = runBlocking {
        withTimeout(5_000L) {
            val root = Files.createTempDirectory("flowtone-cap-coldstart-").toFile()
            try {
                val installer = ExtensionPackageInstaller(root.resolve("extensions"))
                installer.install(
                    "coldstart.flowtone",
                    ByteArrayInputStream(
                        buildFlowtonePackageBytes(
                            realisticArtistProviderManifestJson(
                                extensionId = "cold.online",
                                version = "1.0.0",
                                capabilities = listOf(
                                    "search.artist.page",
                                    "artist.songs.list",
                                    "artist.albums.list",
                                    "artist.playlists.list"
                                )
                            )
                        )
                    )
                )

                // 7. 冷启动：初始状态 generation = 0, isReloading = false（尚未完成 initialize()）
                val harness = RealRegistrationGatewayHarness(installer)
                assertEquals(0L, harness.gateway.runtimeState.value.generation)
                assertFalse(harness.gateway.runtimeState.value.isReloading)

                val coordinator = ProviderLibraryCatalogCoordinator(this, harness.gateway, { _, _, _ -> })
                val artistIdentity = ProviderEntityIdentity("cold.online", "cold:users:1")
                coordinator.setActiveProviderArtistDemand(
                    ActiveProviderArtistDemand(artistIdentity, ProviderArtistWorkRequirement.All, sessionKey = 1L)
                )
                yield()

                // 未初始化期间不得错误写入 Unavailable 或 Failed
                assertNull(coordinator.state.value.providerArtistSongPages[artistIdentity])
                assertNull(coordinator.state.value.providerArtistAlbumPages[artistIdentity])
                assertNull(coordinator.state.value.providerArtistPlaylistPages[artistIdentity])
                assertTrue(harness.invocationsFor("cold.online").isEmpty())

                // 进入 generation = 1 重载中（isReloading = true）同样不污染状态
                harness.beginReload(generation = 1L)
                coordinator.invalidateRuntime()
                coordinator.reloadRequestedProviderData()
                yield()
                assertNull(coordinator.state.value.providerArtistSongPages[artistIdentity])
                assertTrue(harness.invocationsFor("cold.online").isEmpty())

                // initialize() 完成发布 generation = 1 快照后正常发起全部三类请求
                harness.completeReload(generation = 1L)
                coordinator.reloadRequestedProviderData()
                yield()

                assertEquals(
                    setOf("getArtistSongs", "getArtistAlbums", "getArtistPlaylists"),
                    harness.invocationsFor("cold.online").map { it.method }.toSet()
                )
                assertEquals(
                    ProviderCatalogLoadState.Loaded,
                    coordinator.state.value.providerArtistSongPages.getValue(artistIdentity).initialLoadState
                )
                assertEquals(
                    ProviderCatalogLoadState.Loaded,
                    coordinator.state.value.providerArtistAlbumPages.getValue(artistIdentity).initialLoadState
                )
                assertEquals(
                    ProviderCatalogLoadState.Loaded,
                    coordinator.state.value.providerArtistPlaylistPages.getValue(artistIdentity).initialLoadState
                )
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun extensionUpdate_refreshesCapabilitiesAndRecoversFromUnavailableUnderBothDispatchOrders() = runBlocking {
        withTimeout(5_000L) {
            for (directDemandBeforeViewModelInvalidate in listOf(false, true)) {
                val root = Files.createTempDirectory("flowtone-cap-update-").toFile()
                try {
                    val inspector = ExtensionPackageInspector(root.resolve("previews"))
                    val installer = ExtensionPackageInstaller(root.resolve("extensions"))

                    // 旧版扩展未声明任何 artist.*.list 能力
                    val v1Bytes = buildFlowtonePackageBytes(
                        realisticArtistProviderManifestJson(
                            extensionId = "updatable.online",
                            version = "2026.11.10.2",
                            capabilities = listOf(
                                "search.artist.page",
                                "catalog.songs.list",
                                "playback.resource.resolve"
                            )
                        )
                    )
                    installer.install("updatable-v1.flowtone", ByteArrayInputStream(v1Bytes))

                    val harness = RealRegistrationGatewayHarness(installer)
                    harness.reloadRuntime(generation = 1L)
                    val coordinator = ProviderLibraryCatalogCoordinator(this, harness.gateway, { _, _, _ -> })
                    val artistIdentity = ProviderEntityIdentity("updatable.online", "updatable:users:77")

                    coordinator.setActiveProviderArtistDemand(
                        ActiveProviderArtistDemand(artistIdentity, ProviderArtistWorkRequirement.All, sessionKey = 1L)
                    )
                    yield()
                    assertEquals(
                        ProviderCatalogLoadState.Unavailable,
                        coordinator.state.value.providerArtistSongPages.getValue(artistIdentity).initialLoadState
                    )
                    assertEquals(
                        ProviderCatalogLoadState.Unavailable,
                        coordinator.state.value.providerArtistAlbumPages.getValue(artistIdentity).initialLoadState
                    )
                    assertEquals(
                        ProviderCatalogLoadState.Unavailable,
                        coordinator.state.value.providerArtistPlaylistPages.getValue(artistIdentity).initialLoadState
                    )
                    assertTrue(harness.invocationsFor("updatable.online").isEmpty())

                    // 8. 经真实 Inspector + Installer 更新至新版 Manifest（新增三个艺术家集合能力）
                    val v2Bytes = buildFlowtonePackageBytes(
                        realisticArtistProviderManifestJson(
                            extensionId = "updatable.online",
                            version = "2026.12.07.1",
                            capabilities = listOf(
                                "search.artist.page",
                                "album.songs.read",
                                "artist.songs.list",
                                "artist.albums.list",
                                "artist.playlists.list",
                                "playback.resource.resolve"
                            )
                        )
                    )
                    val existingDescriptors = installer.scan().map { it.descriptor }
                    val updatePreview = inspector.inspect(
                        fileName = "updatable-v2.flowtone",
                        source = ByteArrayInputStream(v2Bytes),
                        installedExtensions = existingDescriptors
                    )
                    assertTrue(updatePreview.isUpdate)
                    inspector.consumeSnapshot(requireNotNull(updatePreview.snapshotHandle)) { fileName, input ->
                        installer.install(fileName, input)
                    }

                    harness.reloadRuntime(generation = 2L)
                    if (directDemandBeforeViewModelInvalidate) {
                        // 模拟 confirmExtensionInstall 同步调用 syncActiveProviderDemands 早于 ViewModel collect
                        coordinator.setActiveProviderArtistDemand(
                            ActiveProviderArtistDemand(
                                artistIdentity,
                                ProviderArtistWorkRequirement.All,
                                sessionKey = 2L
                            )
                        )
                        coordinator.invalidateRuntime()
                        coordinator.reloadRequestedProviderData()
                    } else {
                        coordinator.invalidateRuntime()
                        coordinator.reloadRequestedProviderData()
                    }
                    yield()

                    assertEquals(
                        listOf("getArtistSongs", "getArtistAlbums", "getArtistPlaylists"),
                        harness.invocationsFor("updatable.online").map { it.method }
                    )
                    assertEquals(
                        ProviderCatalogLoadState.Loaded,
                        coordinator.state.value.providerArtistSongPages.getValue(artistIdentity).initialLoadState
                    )
                    assertEquals(
                        ProviderCatalogLoadState.Loaded,
                        coordinator.state.value.providerArtistAlbumPages.getValue(artistIdentity).initialLoadState
                    )
                    assertEquals(
                        ProviderCatalogLoadState.Loaded,
                        coordinator.state.value.providerArtistPlaylistPages.getValue(artistIdentity).initialLoadState
                    )
                } finally {
                    root.deleteRecursively()
                }
            }
        }
    }

    @Test
    fun runtimeGenerationChanges_atomicallyUpdateCapabilitySnapshotsAndPreserveAccountContextCopies() = runBlocking {
        withTimeout(5_000L) {
            val root = Files.createTempDirectory("flowtone-cap-generations-").toFile()
            try {
                val installer = ExtensionPackageInstaller(root.resolve("extensions"))
                installer.install(
                    "gen1.flowtone",
                    ByteArrayInputStream(
                        buildFlowtonePackageBytes(
                            realisticArtistProviderManifestJson(
                                extensionId = "gen.online",
                                version = "1.0.0",
                                capabilities = listOf(
                                    "artist.songs.list",
                                    "artist.albums.list",
                                    "artist.playlists.list"
                                )
                            )
                        )
                    )
                )

                val harness = RealRegistrationGatewayHarness(installer)
                harness.reloadRuntime(generation = 1L)
                val gen1Snapshot = harness.gateway.runtimeState.value
                assertEquals(
                    setOf(
                        AtomicCapabilityId.ArtistSongsList,
                        AtomicCapabilityId.ArtistAlbumsList,
                        AtomicCapabilityId.ArtistPlaylistsList
                    ),
                    requireNotNull(gen1Snapshot.capabilitiesFor("gen.online")).values
                )

                // 账户上下文代际递增（copy）必须保留当前运行时代际的能力快照
                harness.bumpAccountContextGeneration()
                val gen1Account1Snapshot = harness.gateway.runtimeState.value
                assertEquals(1L, gen1Account1Snapshot.accountContextGeneration)
                assertEquals(
                    gen1Snapshot.capabilitiesFor("gen.online"),
                    gen1Account1Snapshot.capabilitiesFor("gen.online")
                )

                // 9. 运行时代际变化（generation = 2 移除 artist.albums.list）后，能力快照同步更新；
                // 且先前捕获的 gen1Snapshot 不可变快照不受 reloading 状态影响
                installer.install(
                    "gen2.flowtone",
                    ByteArrayInputStream(
                        buildFlowtonePackageBytes(
                            realisticArtistProviderManifestJson(
                                extensionId = "gen.online",
                                version = "2.0.0",
                                capabilities = listOf(
                                    "artist.songs.list",
                                    "artist.playlists.list"
                                )
                            )
                        )
                    )
                )
                harness.beginReload(generation = 2L)
                assertNull(harness.gateway.runtimeState.value.capabilitiesFor("gen.online"))
                assertTrue(AtomicCapabilityId.ArtistAlbumsList in requireNotNull(gen1Snapshot.capabilitiesFor("gen.online")))

                harness.completeReload(generation = 2L)
                val coordinator = ProviderLibraryCatalogCoordinator(this, harness.gateway, { _, _, _ -> })
                val identity = ProviderEntityIdentity("gen.online", "gen:users:5")
                coordinator.setActiveProviderArtistDemand(
                    ActiveProviderArtistDemand(identity, ProviderArtistWorkRequirement.All, sessionKey = 1L)
                )
                yield()

                assertEquals(
                    ProviderCatalogLoadState.Loaded,
                    coordinator.state.value.providerArtistSongPages.getValue(identity).initialLoadState
                )
                assertEquals(
                    ProviderCatalogLoadState.Unavailable,
                    coordinator.state.value.providerArtistAlbumPages.getValue(identity).initialLoadState
                )
                assertEquals(
                    ProviderCatalogLoadState.Loaded,
                    coordinator.state.value.providerArtistPlaylistPages.getValue(identity).initialLoadState
                )
                assertEquals(
                    listOf("getArtistSongs", "getArtistPlaylists"),
                    harness.invocationsFor("gen.online").map { it.method }
                )
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun transientMissingCapabilitySnapshot_doesNotMarkUnavailableOrPermanentlyBlockLoading() = runBlocking {
        withTimeout(5_000L) {
            val root = Files.createTempDirectory("flowtone-cap-transient-").toFile()
            try {
                val installer = ExtensionPackageInstaller(root.resolve("extensions"))
                installer.install(
                    "transient.flowtone",
                    ByteArrayInputStream(
                        buildFlowtonePackageBytes(
                            realisticArtistProviderManifestJson(
                                extensionId = "transient.online",
                                version = "1.0.0",
                                capabilities = listOf(
                                    "artist.songs.list",
                                    "artist.albums.list",
                                    "artist.playlists.list"
                                )
                            )
                        )
                    )
                )

                val harness = RealRegistrationGatewayHarness(installer)
                harness.reloadRuntime(generation = 1L)
                val fullSnapshot = harness.gateway.runtimeState.value

                // 10. 模拟暂时缺少能力快照（provider 已在 providerIds 中但 providerCapabilities 尚未同步到位）
                harness.setRuntimeState(fullSnapshot.copy(providerCapabilities = emptyMap()))
                val coordinator = ProviderLibraryCatalogCoordinator(this, harness.gateway, { _, _, _ -> })
                val identity = ProviderEntityIdentity("transient.online", "transient:users:88")

                coordinator.setActiveProviderArtistDemand(
                    ActiveProviderArtistDemand(identity, ProviderArtistWorkRequirement.All, sessionKey = 1L)
                )
                yield()

                // 不得被误判为 capability_missing / Unavailable
                assertNull(coordinator.state.value.providerArtistSongPages[identity])
                assertNull(coordinator.state.value.providerArtistAlbumPages[identity])
                assertNull(coordinator.state.value.providerArtistPlaylistPages[identity])
                assertTrue(harness.invocationsFor("transient.online").isEmpty())

                // 能力快照就绪后（即便在同一 generation 内），按需重载可正常发起请求并成功加载
                harness.setRuntimeState(fullSnapshot)
                coordinator.reloadRequestedProviderData()
                yield()

                assertEquals(
                    listOf("getArtistSongs", "getArtistAlbums", "getArtistPlaylists"),
                    harness.invocationsFor("transient.online").map { it.method }
                )
                assertEquals(
                    ProviderCatalogLoadState.Loaded,
                    coordinator.state.value.providerArtistSongPages.getValue(identity).initialLoadState
                )
                assertEquals(
                    ProviderCatalogLoadState.Loaded,
                    coordinator.state.value.providerArtistAlbumPages.getValue(identity).initialLoadState
                )
                assertEquals(
                    ProviderCatalogLoadState.Loaded,
                    coordinator.state.value.providerArtistPlaylistPages.getValue(identity).initialLoadState
                )
            } finally {
                root.deleteRecursively()
            }
        }
    }

    private data class RecordedJsInvocation(
        val extensionId: String,
        val method: String,
        val request: JSONObject
    )

    /**
     * 使用生产环境的 ExtensionPackageInstaller.scan() -> createRegisteredMusicProvider ->
     * buildCompletedExtensionRuntimeState 注册链路，网关仅从 ExtensionRuntimeState 快照读取可用性与能力。
     */
    private class RealRegistrationGatewayHarness(
        private val installer: ExtensionPackageInstaller
    ) {
        private val providers = linkedMapOf<String, JavaScriptMusicProvider>()
        private val invocations = mutableListOf<RecordedJsInvocation>()
        private val mutableRuntimeState = MutableStateFlow(ExtensionRuntimeState())
        private var accountGeneration = 0L

        val gateway: ProviderLibraryCatalogGateway = object : ProviderLibraryCatalogGateway {
            override val runtimeState = mutableRuntimeState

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
                providers[extensionId]?.getSongs()

            override suspend fun getProviderAlbums(extensionId: String, refresh: Boolean): List<ProviderAlbum>? =
                providers[extensionId]?.getAlbums()

            override suspend fun getProviderArtistSongs(
                extensionId: String,
                request: ProviderCollectionPageRequest
            ): ProviderCollectionPage<ProviderSong>? = providers[extensionId]?.getArtistSongs(request)

            override suspend fun getProviderArtistAlbums(
                extensionId: String,
                request: ProviderCollectionPageRequest
            ): ProviderCollectionPage<ProviderAlbum>? = providers[extensionId]?.getArtistAlbums(request)

            override suspend fun getProviderArtistPlaylists(
                extensionId: String,
                request: ProviderCollectionPageRequest
            ): ProviderCollectionPage<ProviderPlaylist>? = providers[extensionId]?.getArtistPlaylists(request)

            override suspend fun getProviderUserPlaylists(extensionId: String): List<ProviderPlaylist>? =
                providers[extensionId]?.getUserPlaylists()

            override suspend fun getProviderLikedSongs(collection: ProviderLikedSongs): List<ProviderSong>? =
                providers[collection.providerId]?.getLikedSongs()

            override suspend fun getProviderPlaylistSongs(
                extensionId: String,
                playlistId: String
            ): List<ProviderSong>? = providers[extensionId]?.getPlaylistSongs(playlistId)
        }

        fun registeredProvider(extensionId: String): JavaScriptMusicProvider? = providers[extensionId]

        fun invocationsFor(extensionId: String): List<RecordedJsInvocation> =
            invocations.filter { it.extensionId == extensionId }

        fun setRuntimeState(state: ExtensionRuntimeState) {
            mutableRuntimeState.value = state
        }

        fun beginReload(generation: Long) {
            providers.clear()
            mutableRuntimeState.value = ExtensionRuntimeState(
                generation = generation,
                accountContextGeneration = accountGeneration,
                isReloading = true
            )
        }

        fun completeReload(generation: Long) {
            providers.clear()
            val scanned = installer.scan()
            scanned.forEach { installed ->
                val prefix = installed.manifest.id.substringBefore('.')
                val invoker = StubJsonInvoker(installed.manifest.id, prefix, invocations)
                createRegisteredMusicProvider(installed, invoker)?.let { provider ->
                    providers[installed.manifest.id] = provider
                }
            }
            @Suppress("UNCHECKED_CAST")
            mutableRuntimeState.value = buildCompletedExtensionRuntimeState(
                generation = generation,
                accountContextGeneration = accountGeneration,
                installedExtensionCount = scanned.size,
                providers = providers as Map<String, MusicProvider>
            )
        }

        fun reloadRuntime(generation: Long) {
            beginReload(generation)
            completeReload(generation)
        }

        fun bumpAccountContextGeneration() {
            accountGeneration += 1L
            mutableRuntimeState.value = mutableRuntimeState.value.copy(
                accountContextGeneration = accountGeneration
            )
        }
    }

    private class StubJsonInvoker(
        override val extensionId: String,
        private val idPrefix: String,
        private val sink: MutableList<RecordedJsInvocation>
    ) : JavaScriptJsonInvoker {
        override suspend fun invokeJson(method: String, request: JSONObject): String {
            sink += RecordedJsInvocation(extensionId, method, JSONObject(request.toString()))
            return when (method) {
                "getArtistSongs" -> JSONObject()
                    .put(
                        "items",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "$idPrefix:tracks:1")
                                .put("title", "Track 1")
                                .put("artist", "Artist")
                        )
                    )
                    .put("nextCursor", JSONObject.NULL)
                    .toString()

                "getArtistAlbums" -> JSONObject()
                    .put(
                        "items",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "$idPrefix:albums:1")
                                .put("title", "Album 1")
                                .put("artist", "Artist")
                        )
                    )
                    .put("nextCursor", JSONObject.NULL)
                    .toString()

                "getArtistPlaylists" -> JSONObject()
                    .put(
                        "items",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "$idPrefix:playlists:1")
                                .put("title", "Playlist 1")
                                .put("creator", "Artist")
                        )
                    )
                    .put("nextCursor", JSONObject.NULL)
                    .toString()

                else -> "[]"
            }
        }

        override suspend fun invokeJson(method: String): String {
            sink += RecordedJsInvocation(extensionId, method, JSONObject())
            return "[]"
        }
    }

    private fun realisticArtistProviderManifestJson(
        extensionId: String,
        version: String,
        capabilities: List<String>
    ): String = JSONObject()
        .put("formatVersion", 2)
        .put("id", extensionId)
        .put("name", "Test Online Provider")
        .put("version", version)
        .put("author", "Flowtone Test")
        .put("description", "Capability registration chain test package")
        .put("entry", "main.js")
        .put("capabilities", JSONArray(capabilities))
        .put("musicSources", JSONArray(listOf("example.com")))
        .put(
            "permissions",
            JSONObject().put(
                "network",
                JSONObject().put("origins", JSONArray(listOf("https://example.com")))
            )
        )
        .toString(2)

    private fun buildFlowtonePackageBytes(manifestJson: String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifestJson.toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("main.js"))
            zip.write("globalThis.flowtoneExtension = {};".toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
        }
        return output.toByteArray()
    }
}
