package ink.tenqui.flowtone.data.online

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import ink.tenqui.flowtone.core.model.normalizeMusicSourceHost
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkGateway
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkClient
import ink.tenqui.flowtone.data.online.network.ExtensionStreamClient
import ink.tenqui.flowtone.data.online.image.ExtensionImageFetcher
import ink.tenqui.flowtone.data.online.image.ExtensionImageKeyer
import ink.tenqui.flowtone.data.online.image.ExtensionImageLoadFailure
import ink.tenqui.flowtone.data.online.image.ExtensionImageNetworkHost
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageInstaller
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageInspector
import ink.tenqui.flowtone.data.online.packageformat.ExtensionInstallPreview
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageSnapshotHandle
import ink.tenqui.flowtone.data.online.packageformat.ExtensionProviderVisualResolver
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.browserlogin.AndroidWebKitLoginProfileManager
import ink.tenqui.flowtone.data.online.browserlogin.BrowserLoginProfileCleanupStore
import ink.tenqui.flowtone.data.online.scriptlogin.AndroidXLoginJsEngineFactory
import ink.tenqui.flowtone.data.online.scriptlogin.DefaultScriptLoginSessionFactory
import ink.tenqui.flowtone.data.online.capability.AtomicCapabilityId
import ink.tenqui.flowtone.data.online.capability.CanonicalAtomicCapabilitySet
import ink.tenqui.flowtone.data.online.capability.ExtensionRuntimeCapabilityPolicy
import ink.tenqui.flowtone.data.online.runtime.ExtensionResultCache
import ink.tenqui.flowtone.data.online.runtime.ExtensionPrivateCache
import ink.tenqui.flowtone.data.online.configuration.ExtensionConfigStore
import ink.tenqui.flowtone.data.online.credential.AggregatedLoginPlatform
import ink.tenqui.flowtone.data.online.credential.CredentialGrantRepository
import ink.tenqui.flowtone.data.online.credential.CredentialGrantStore
import ink.tenqui.flowtone.data.online.credential.CredentialRequestResolver
import ink.tenqui.flowtone.data.online.credential.CredentialSourceRepository
import ink.tenqui.flowtone.data.online.credential.CredentialResolutionException
import ink.tenqui.flowtone.data.online.credential.CredentialResolutionError
import ink.tenqui.flowtone.data.online.credential.CredentialGrantLifecycleLocks
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginExecutionSpec
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodCatalog
import ink.tenqui.flowtone.data.online.login.LoginExecutionCoordinator
import ink.tenqui.flowtone.data.online.login.StagedLoginIdentityVerifier
import ink.tenqui.flowtone.data.online.oauth.OAuthRefreshCoordinator
import ink.tenqui.flowtone.data.online.oauth.OAuthTokenExchanger
import ink.tenqui.flowtone.data.online.runtime.JavaScriptArtistAvatarExtension
import ink.tenqui.flowtone.data.online.runtime.JavaScriptArtistMetadataExtension
import ink.tenqui.flowtone.data.online.runtime.JavaScriptExtensionRuntime
import ink.tenqui.flowtone.data.online.runtime.JavaScriptMusicProvider
import ink.tenqui.flowtone.data.search.SearchProviderOption
import ink.tenqui.flowtone.data.online.runtime.JavaScriptSandboxHost
import ink.tenqui.flowtone.core.online.ExtensionPlaybackResource
import ink.tenqui.flowtone.core.online.ExtensionTrackRef
import ink.tenqui.flowtone.core.online.ExtensionPlaybackResourceType
import ink.tenqui.flowtone.core.online.ArtistAvatar
import ink.tenqui.flowtone.core.online.ArtistMetadata
import ink.tenqui.flowtone.core.online.ExtensionImage
import ink.tenqui.flowtone.data.online.playback.ExtensionMediaDataSource
import ink.tenqui.flowtone.data.online.playback.ExtensionMediaSourceFactory
import ink.tenqui.flowtone.data.online.playback.ExtensionPlaybackContentCache
import ink.tenqui.flowtone.data.online.playback.ExtensionPlaybackResourceStore
import ink.tenqui.flowtone.data.online.playback.ExtensionStreamNetworkHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import coil3.EventListener
import coil3.ImageLoader
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.svg.SvgDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException

enum class ExtensionRuntimeReloadReason(val logValue: String) {
    Initialize("initialize"),
    Install("install"),
    Update("update"),
    Delete("delete"),
    Manual("manual")
}

data class ExtensionRuntimeState(
    val generation: Long = 0L,
    /** Changes when account credentials/configuration changes without replacing the JS runtime. */
    val accountContextGeneration: Long = 0L,
    val isReloading: Boolean = false,
    val installedExtensionCount: Int = 0,
    val providerIds: Set<String> = emptySet(),
    val providerCapabilities: Map<String, CanonicalAtomicCapabilitySet> = emptyMap(),
    val lastReloadErrorType: String? = null
) {
    val isInitialized: Boolean
        get() = generation > 0L && !isReloading

    fun isProviderAvailable(extensionId: String): Boolean =
        isInitialized && extensionId in providerIds

    fun capabilitiesFor(extensionId: String): CanonicalAtomicCapabilitySet? =
        if (!isInitialized) null else providerCapabilities[extensionId]
}

internal fun createRegisteredMusicProvider(
    installed: InstalledExtension,
    runtime: ink.tenqui.flowtone.data.online.runtime.JavaScriptJsonInvoker
): JavaScriptMusicProvider? {
    val capabilities = installed.descriptor.canonicalCapabilities
    val requirements = ExtensionRuntimeCapabilityPolicy.registrationRequirements(capabilities)
    if (!requirements.musicProvider) return null
    return JavaScriptMusicProvider(
        runtime = runtime,
        musicSources = installed.manifest.musicSources.toSet(),
        capabilities = capabilities
    )
}

internal fun buildCompletedExtensionRuntimeState(
    generation: Long,
    accountContextGeneration: Long,
    installedExtensionCount: Int,
    providers: Map<String, MusicProvider>
): ExtensionRuntimeState {
    val snapshotCapabilities = providers.entries.associate { (extensionId, provider) ->
        extensionId to provider.capabilities
    }
    return ExtensionRuntimeState(
        generation = generation,
        accountContextGeneration = accountContextGeneration,
        isReloading = false,
        installedExtensionCount = installedExtensionCount,
        providerIds = snapshotCapabilities.keys.toSet(),
        providerCapabilities = snapshotCapabilities
    )
}

/** 安装、扫描、运行和卸载外部脚本扩展的应用级所有者。 */
class ExtensionManager private constructor(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val installer = ExtensionPackageInstaller(appContext.filesDir.resolve("extensions"))
    private val inspector = ExtensionPackageInspector(
        appContext.cacheDir.resolve("extension-install-previews")
    )
    private val sandboxHost = JavaScriptSandboxHost(appContext)
    private val gateway = ExtensionNetworkGateway()
    private val avatarResultCache = ExtensionResultCache()
    private val persistentAvatarCache = ArtistAvatarPersistentCache(appContext.filesDir.resolve("extension-data"))
    private val persistentArtistMetadataCache = ArtistMetadataPersistentCache(
        appContext.filesDir.resolve("extension-data")
    )
    private val privateCache = ExtensionPrivateCache(appContext.filesDir.resolve("extension-data"))
    private val configStore = ExtensionConfigStore.from(appContext)
    private val credentialGrantStore = CredentialGrantStore.from(appContext)
    private val credentialSourceRepository = CredentialSourceRepository.from(appContext)
    private val credentialGrantRepository = CredentialGrantRepository(
        credentialGrantStore,
        credentialSourceRepository
    )
    private val credentialRequestResolver = CredentialRequestResolver(
        credentialGrantStore, credentialSourceRepository
    ) { id -> installer.scan().firstOrNull { it.manifest.id == id } }
    private val oauthTokenExchanger = OAuthTokenExchanger(gateway = gateway)
    private val oauthRefreshCoordinator = OAuthRefreshCoordinator(
        grants = credentialGrantStore,
        sources = credentialSourceRepository,
        tokenExchanger = oauthTokenExchanger,
        currentInstalled = { id -> installer.scan().firstOrNull { it.manifest.id == id } },
        configStore = configStore
    )
    private val browserLoginProfileManager = AndroidWebKitLoginProfileManager(
        cleanupStore = BrowserLoginProfileCleanupStore.from(appContext)
    )
    private val scriptLoginSessionFactory = DefaultScriptLoginSessionFactory(
        engineFactory = AndroidXLoginJsEngineFactory(sandboxHost),
        gateway = gateway,
        configStore = configStore
    )
    internal val loginExecutionCoordinator = LoginExecutionCoordinator(
        sourceRepository = credentialSourceRepository,
        installedExtensions = ::installedExtensions,
        onAccountContextChanged = ::invalidateCredentialContext,
        grantRepository = credentialGrantRepository,
        identityVerifier = StagedLoginIdentityVerifier(gateway = gateway),
        oauthTokenExchanger = oauthTokenExchanger,
        configStore = configStore,
        browserProfileManager = browserLoginProfileManager,
        scriptSessionFactory = scriptLoginSessionFactory,
        isScriptSandboxSupported = sandboxHost::isScriptLoginRuntimeSupported
    )
    private val mutex = Mutex()
    private val accountContextGeneration = AtomicLong()
    private val runtimeLifecycle = ExtensionRuntimeLifecycle { requestGeneration, currentGeneration ->
        Log.d(
            LogTag,
            "extension.runtime.result.discarded requestGeneration=$requestGeneration currentGeneration=$currentGeneration"
        )
    }
    private val _runtimeState = MutableStateFlow(ExtensionRuntimeState())
    private val runtimes = mutableMapOf<String, JavaScriptExtensionRuntime>()
    private val musicProviders = ConcurrentHashMap<String, JavaScriptMusicProvider>()
    private val networkClients = ConcurrentHashMap<String, ExtensionNetworkClient>()
    private val streamClients = ConcurrentHashMap<String, ExtensionStreamClient>()
    private val playbackResources = ExtensionPlaybackResourceStore()
    @UnstableApi
    private val playbackContentCacheDelegate = lazy {
        runCatching {
            ExtensionPlaybackContentCache(appContext, extensionMediaDataSourceFactory())
        }.onFailure { error ->
            Log.w(LogTag, "extension.playback.cache.unavailable", error)
        }.getOrNull()
    }
    private val playbackContentCache by playbackContentCacheDelegate
    private val presentationCache = ConcurrentHashMap<String, ProviderSong>()
    private val searchLandingCache = ConcurrentHashMap<String, ProviderSearchLanding>()
    private val songCollectionCache = ProviderCollectionSessionCache<ProviderSong>()
    private val albumCollectionCache = ProviderCollectionSessionCache<ProviderAlbum>()
    private val albumSongCollectionCache = ProviderCollectionSessionCache<ProviderSong>()
    @Volatile
    private var cachedInstalledSnapshot: List<InstalledExtension>? = null
    @Volatile
    private var cachedLoginPlatforms: List<AggregatedLoginPlatform>? = null
    private var initialized = false
    private val _extensionImageFailures = MutableSharedFlow<ExtensionImageLoadFailure>(
        extraBufferCapacity = 32
    )
    internal val extensionImageFailures: SharedFlow<ExtensionImageLoadFailure> =
        _extensionImageFailures.asSharedFlow()
    val runtimeState: StateFlow<ExtensionRuntimeState> = _runtimeState.asStateFlow()
    private val artistAvatarRegistry = ArtistAvatarExtensionRegistry(
        resultCache = avatarResultCache,
        persistentCache = persistentAvatarCache
    )
    private val artistMetadataRegistry = ArtistMetadataExtensionRegistry(
        persistentCache = persistentArtistMetadataCache
    )
    val extensionImageLoader: ImageLoader by lazy {
        ImageLoader.Builder(appContext)
            .components {
                add(SvgDecoder.Factory())
                add(ExtensionImageKeyer)
                add(ExtensionImageFetcher.Factory(ExtensionImageNetworkHost(::streamClientFor)))
            }
            .eventListenerFactory {
                object : EventListener() {
                    override fun onError(request: ImageRequest, result: ErrorResult) {
                        val image = request.data as? ExtensionImage ?: return
                        _extensionImageFailures.tryEmit(
                            ExtensionImageLoadFailure(image, result.throwable)
                        )
                    }
                }
            }
            .build()
    }

    suspend fun initialize() = mutex.withLock {
        if (initialized) return@withLock
        // 旧调试包曾把内置扩展写入 filesDir；移除随包资源不会卸载这个副本。
        val retiredExtensionId = "debug.provider.ui-regression-fixture"
        withContext(Dispatchers.IO) {
            CredentialGrantLifecycleLocks.withExtension(retiredExtensionId) {
                credentialGrantStore.deleteForExtension(retiredExtensionId)
                check(installer.uninstall(retiredExtensionId)) { "无法清理已停用的内置调试扩展" }
            }
            configStore.delete(retiredExtensionId)
            credentialSourceRepository.list().forEach { source ->
                runCatching { credentialSourceRepository.recoverAccountSecretStorage(source.id) }
            }
        }
        runCatching { browserLoginProfileManager.reapStaleEphemeralProfiles() }
            .onFailure { error ->
                Log.w(
                    LogTag,
                    "extension.login.browser_profile.reap_failed type=${error.javaClass.simpleName}"
                )
            }
        check(
            reloadRuntimeLocked(
                ExtensionRuntimeReloadReason.Initialize,
                clearExtensionDataFor = setOf(retiredExtensionId)
            )
        ) {
            "扩展运行环境初始化失败"
        }
        initialized = true
    }

    suspend fun install(uri: Uri): InstalledExtension = mutex.withLock {
        val name = requireNotNull(displayName(uri)) { "无法确认扩展包文件名" }
        require(name.endsWith(".flowtone", ignoreCase = true)) { "请选择 .flowtone 扩展包" }
        withContext(NonCancellable) {
            val installedIdsBefore = installer.scan().mapTo(mutableSetOf()) { it.manifest.id }
            val installed = withContext(Dispatchers.IO) {
                requireNotNull(appContext.contentResolver.openInputStream(uri)) { "无法读取扩展包" }
                    .use { input -> installer.install(name, input) }
            }
            withContext(Dispatchers.IO) {
                CredentialGrantLifecycleLocks.withExtension(installed.manifest.id) {
                    credentialGrantStore.reconcileExtension(
                        installed.manifest.id,
                        installed.installationInstanceId ?: "",
                        installed.descriptor.credentialRequests
                    )
                }
            }
            val reason = if (installed.manifest.id in installedIdsBefore) {
                ExtensionRuntimeReloadReason.Update
            } else {
                ExtensionRuntimeReloadReason.Install
            }
            check(reloadRuntimeLocked(reason)) { "扩展已写入，但运行环境重载失败" }
            installed.copy(runtimeAvailable = runtimes.containsKey(installed.manifest.id))
        }
    }

    suspend fun inspect(uri: Uri): ExtensionInstallPreview = mutex.withLock {
        val name = requireNotNull(displayName(uri)) { "无法确认扩展包文件名" }
        require(name.endsWith(".flowtone", ignoreCase = true)) { "请选择 .flowtone 扩展包" }
        withContext(Dispatchers.IO) {
            val installed = installer.scan().map { it.descriptor }
            requireNotNull(appContext.contentResolver.openInputStream(uri)) { "无法读取扩展包" }
                .use { input -> inspector.inspect(name, input, installed) }
        }
    }

    /** 安装 inspect 时生成的同一份不可变快照，不再访问原始 DocumentsProvider URI。 */
    suspend fun install(handle: ExtensionPackageSnapshotHandle): InstalledExtension = mutex.withLock {
        withContext(NonCancellable) {
            val installedIdsBefore = installer.scan().mapTo(mutableSetOf()) { it.manifest.id }
            val installed = withContext(Dispatchers.IO) {
                inspector.consumeSnapshot(handle) { fileName, input ->
                    installer.install(fileName, input)
                }
            }
            withContext(Dispatchers.IO) {
                CredentialGrantLifecycleLocks.withExtension(installed.manifest.id) {
                    credentialGrantStore.reconcileExtension(
                        installed.manifest.id,
                        installed.installationInstanceId ?: "",
                        installed.descriptor.credentialRequests
                    )
                }
            }
            val reason = if (installed.manifest.id in installedIdsBefore) {
                ExtensionRuntimeReloadReason.Update
            } else {
                ExtensionRuntimeReloadReason.Install
            }
            check(reloadRuntimeLocked(reason)) { "扩展已写入，但运行环境重载失败" }
            installed.copy(runtimeAvailable = runtimes.containsKey(installed.manifest.id))
        }
    }

    fun discardInstallPreview(handle: ExtensionPackageSnapshotHandle) {
        inspector.discard(handle)
    }

    fun installedExtensions(): List<InstalledExtension> = installer.scan().map {
        it.copy(runtimeAvailable = runtimes.containsKey(it.manifest.id))
    }

    /** 供 UI 在后台线程读取已加载的扩展快照；未初始化时执行一次扫描并缓存，后续随扩展安装/更新/卸载自动刷新。 */
    fun installedExtensionsSnapshot(): List<InstalledExtension> =
        cachedInstalledSnapshot ?: installedExtensions().also { snapshot ->
            cachedInstalledSnapshot = snapshot
            cachedLoginPlatforms = aggregateLoginPlatforms(snapshot)
        }

    /** 基于已安装扩展快照派生按 realm 聚合后的登录平台与方法列表。 */
    fun loginPlatforms(): List<AggregatedLoginPlatform> =
        cachedLoginPlatforms ?: aggregateLoginPlatforms(installedExtensionsSnapshot())
            .also { cachedLoginPlatforms = it }

    private fun aggregateLoginPlatforms(snapshot: List<InstalledExtension>): List<AggregatedLoginPlatform> =
        ExtensionLoginMethodCatalog.aggregatePlatforms(
            installedExtensions = snapshot,
            browserMultiProfileSupported = browserLoginProfileManager.isMultiProfileSupported(),
            scriptSandboxSupported = sandboxHost.isScriptLoginRuntimeSupported()
        )

    suspend fun uninstall(extensionId: String): Boolean = mutex.withLock {
        withContext(NonCancellable) {
            // Serialize grant creation against the last cleanup and remove the install identity.
            val removed = withContext(Dispatchers.IO) {
                CredentialGrantLifecycleLocks.withExtension(extensionId) {
                    credentialGrantStore.deleteForExtension(extensionId)
                    installer.uninstall(extensionId)
                }
            }
            if (!removed) return@withContext false
            loginExecutionCoordinator.onExtensionRemoved(extensionId)
            check(
                reloadRuntimeLocked(
                    reason = ExtensionRuntimeReloadReason.Delete,
                    clearExtensionDataFor = setOf(extensionId)
                )
            ) { "扩展已删除，但运行环境重载失败" }
            withContext(Dispatchers.IO) { configStore.delete(extensionId) }
            true
        }
    }

    suspend fun reloadRuntime(
        reason: ExtensionRuntimeReloadReason = ExtensionRuntimeReloadReason.Manual
    ): Boolean = mutex.withLock { reloadRuntimeLocked(reason) }

    /** Refreshes one running isolate's Host-owned ordinary configuration snapshot. */
    internal suspend fun refreshRuntimeConfiguration(extensionId: String): Boolean = mutex.withLock {
        invalidateCredentialContext()
        loginExecutionCoordinator.onInstalledExtensionsChanged(installedExtensionsSnapshot())
        val runtime = runtimes[extensionId] ?: return@withLock false
        runtimeLifecycle.execute { runtime.refreshConfiguration() }
    }

    internal fun handleOAuthCallbackUri(rawUri: String?): Boolean =
        loginExecutionCoordinator.onOAuthRedirectUriReceived(rawUri)

    /** Invalidates account-scoped in-memory results after a credential source or grant changes. */
    internal fun invalidateCredentialContext() {
        albumSongCollectionCache.clearAll()
        synchronized(accountContextGeneration) {
            val nextGeneration = accountContextGeneration.incrementAndGet()
            _runtimeState.update { it.copy(accountContextGeneration = nextGeneration) }
        }
    }

    /** 由 Flowtone Host 调用；JS 只提供资源字段，扩展身份不从 JS 参数读取。 */
    internal fun createPlaybackMediaItem(
        extensionId: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        mimeType: String? = null,
        type: ExtensionPlaybackResourceType = ExtensionPlaybackResourceType.Progressive,
        mediaId: String = url
    ): MediaItem {
        require(streamClients.containsKey(extensionId)) { "扩展未运行：$extensionId" }
        val resourceUri = playbackResources.register(
            ExtensionPlaybackResource(
                extensionId = extensionId,
                url = url,
                headers = headers,
                mimeType = mimeType,
                type = type
            )
        )
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(resourceUri)
            .setMimeType(
                mimeType ?: if (type == ExtensionPlaybackResourceType.Hls) {
                    MimeTypes.APPLICATION_M3U8
                } else {
                    null
                }
            )
            .build()
    }

    fun extensionMediaDataSourceFactory(): ExtensionMediaDataSource.Factory {
        return ExtensionMediaDataSource.Factory(
            resources = playbackResources,
            host = ExtensionStreamNetworkHost(::streamClientFor)
        )
    }

    /** 在线曲目只保存 Host 绑定的 track ref；播放资源由所属 runtime 按需解析。 */
    internal suspend fun resolvePlaybackResource(
        song: ProviderSong
    ): ExtensionPlaybackResource? =
        runtimeLifecycle.execute {
            val provider = musicProviders[song.trackRef.extensionId] ?: return@execute null
            if (AtomicCapabilityId.PlaybackResourceResolve !in provider.capabilities) {
                return@execute null
            }
            providerCall { provider.getPlaybackResource(song) }
                .onFailure { error ->
                    Log.w(
                        LogTag,
                        "extension.playback.resolve.failed extension=${song.trackRef.extensionId}",
                        error
                    )
                }
                .getOrThrow() ?: return@execute null
        }

    internal fun createPlaybackMediaItem(
        song: ProviderSong,
        resource: ExtensionPlaybackResource
    ): MediaItem {
        require(resource.extensionId == song.trackRef.extensionId) {
            "播放资源扩展 ID 与歌曲来源不匹配"
        }
        return runCatching {
            createPlaybackMediaItem(
                extensionId = song.trackRef.extensionId,
                url = resource.url,
                headers = resource.headers,
                mimeType = resource.mimeType,
                type = resource.type,
                mediaId = song.trackRef.opaqueId
            )
        }.onFailure { error ->
            Log.w(
                LogTag,
                "extension.playback.mediaItem.failed extension=${song.trackRef.extensionId}",
                error
            )
        }.getOrThrow()
    }

    internal suspend fun createPlaybackMediaItem(song: ProviderSong): MediaItem? {
        val resource = resolvePlaybackResource(song) ?: return null
        return createPlaybackMediaItem(song, resource)
    }

    @UnstableApi
    internal suspend fun preloadPlaybackContent(
        mediaItem: MediaItem,
        resource: ExtensionPlaybackResource,
        percentage: Int
    ): Long {
        if (resource.type != ExtensionPlaybackResourceType.Progressive) return 0L
        return playbackContentCache?.preloadPrefix(mediaItem, percentage) ?: 0L
    }

    /** All 仅合并每个 Provider 的第一页；跨 Provider cursor 留待后续设计。 */
    internal suspend fun searchMusicProviders(request: ProviderSearchRequest): ProviderSearchCallResult =
        runtimeLifecycle.execute {
            val calls = musicProviders.toMap()
                .filterValues { provider ->
                    ExtensionRuntimeCapabilityPolicy.supportsSearch(
                        provider.capabilities,
                        request.category
                    )
                }
                .map { (extensionId, provider) ->
                    extensionId to providerCall { provider.searchPage(request) }
                }
            val failures = calls.mapNotNull { (extensionId, result) ->
                result.exceptionOrNull()?.let { error ->
                    ProviderSearchFailure(extensionId, error)
                }
            }
            failures.forEach { failure ->
                Log.w(
                    LogTag,
                    "extension.music.search.page.failed extension=${failure.extensionId} " +
                        "category=${request.category}",
                    failure.exception
                )
            }
            val pages = calls.mapNotNull { (extensionId, result) ->
                result.getOrNull()?.also { page ->
                    Log.d(
                        LogTag,
                        "extension.music.search.page.success extension=$extensionId " +
                            "category=${request.category} results=${page.results.size} " +
                            "hasNextCursor=${page.nextCursor != null} " +
                            "nextCursorLength=${page.nextCursor?.length ?: 0}"
                    )
                }
            }
            if (pages.isEmpty() && failures.isNotEmpty()) {
                return@execute ProviderSearchCallResult.Failure(
                    exception = failures.first().exception,
                    failures = failures
                )
            }
            ProviderSearchCallResult.Success(
                page = ProviderSearchPage(results = pages.flatMap(ProviderSearchPage::results)),
                failures = failures
            )
        }

    internal suspend fun searchMusicProvider(
        extensionId: String,
        request: ProviderSearchRequest
    ): ProviderSearchCallResult = runtimeLifecycle.execute {
        val provider = musicProviders[extensionId]
            ?: return@execute ProviderSearchCallResult.Failure(NoSuchElementException("Provider not found"))
        if (!ExtensionRuntimeCapabilityPolicy.supportsSearch(provider.capabilities, request.category)) {
            return@execute ProviderSearchCallResult.Success(ProviderSearchPage(emptyList()))
        }
        providerCall { provider.searchPage(request) }
            .fold(
                onSuccess = { page ->
                    Log.d(
                        LogTag,
                        "extension.music.search.page.success extension=$extensionId " +
                            "category=${request.category} results=${page.results.size} " +
                            "hasNextCursor=${page.nextCursor != null} " +
                            "nextCursorLength=${page.nextCursor?.length ?: 0}"
                    )
                    ProviderSearchCallResult.Success(page)
                },
                onFailure = { error ->
                    Log.w(LogTag, "extension.music.search.page.failed extension=$extensionId category=${request.category} type=${error.javaClass.simpleName}")
                    ProviderSearchCallResult.Failure(
                        exception = error,
                        failures = listOf(ProviderSearchFailure(extensionId, error))
                    )
                }
            )
    }

    /** 当前运行且可读取账号歌单或喜欢集合的扩展来源。 */
    internal fun availableLibraryProviderOptions(): List<LibraryProviderOption> {
        if (_runtimeState.value.isReloading) return emptyList()
        return installedExtensions()
            .asSequence()
            .mapNotNull { installed ->
                val provider = musicProviders[installed.manifest.id] ?: return@mapNotNull null
                if (!installed.runtimeAvailable) return@mapNotNull null
                val supportsSongs = AtomicCapabilityId.CatalogSongsList in provider.capabilities
                val supportsAlbums = AtomicCapabilityId.CatalogAlbumsList in provider.capabilities
                val supportsPlaylists = AtomicCapabilityId.UserPlaylistsList in provider.capabilities
                val supportsLikedSongs = AtomicCapabilityId.UserLikedSongsList in provider.capabilities
                if (!supportsPlaylists && !supportsLikedSongs) return@mapNotNull null
                LibraryProviderOption(
                    extensionId = installed.manifest.id,
                    name = installed.manifest.name,
                    sourceTypeLabel = installed.manifest.sourceTypeLabel,
                    color = installed.manifest.color,
                    visual = ExtensionProviderVisualResolver.resolve(installed),
                    supportsSongs = supportsSongs,
                    supportsAlbums = supportsAlbums,
                    supportsPlaylists = supportsPlaylists,
                    supportsLikedSongs = supportsLikedSongs
                )
            }
            .sortedWith(
                compareBy<LibraryProviderOption, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
                    .thenBy(LibraryProviderOption::extensionId)
            )
            .toList()
    }

    /** 当前已运行且声明至少一项 MusicProvider Atomic capability 的 Provider。 */
    internal fun availableMusicProviderOptions(): List<SearchProviderOption> =
        installedExtensions()
            .asSequence()
            .filter { installed ->
                val provider = musicProviders[installed.manifest.id]
                installed.runtimeAvailable && provider != null &&
                    ExtensionRuntimeCapabilityPolicy.requiresMusicProviderRuntime(provider.capabilities)
            }
            .map {
                SearchProviderOption(
                    extensionId = it.manifest.id,
                    name = it.manifest.name,
                    color = it.manifest.color,
                    visual = ExtensionProviderVisualResolver.resolve(it)
                )
            }
            .sortedBy(SearchProviderOption::name)
            .toList()

    internal suspend fun getSearchLanding(extensionId: String): ProviderSearchLanding? =
        runtimeLifecycle.execute {
            searchLandingCache[extensionId]?.let { return@execute it }
            val provider = musicProviders[extensionId] ?: return@execute null
            if (AtomicCapabilityId.SearchLandingGet !in provider.capabilities) return@execute null
            provider.getSearchLanding()?.also { searchLandingCache[extensionId] = it }
        }

    internal fun providerCapabilities(extensionId: String): CanonicalAtomicCapabilitySet =
        _runtimeState.value.capabilitiesFor(extensionId) ?: CanonicalAtomicCapabilitySet.Empty

    internal suspend fun getProviderSongs(extensionId: String, refresh: Boolean = false): List<ProviderSong>? =
        runtimeLifecycle.execute {
            val provider = musicProviders[extensionId] ?: return@execute null
            if (AtomicCapabilityId.CatalogSongsList !in provider.capabilities) return@execute null
            try {
                if (refresh) {
                    songCollectionCache.refresh(extensionId) { provider.getSongs()?.let(::dedupeProviderSongs) }
                } else {
                    songCollectionCache.getOrLoad(extensionId) { provider.getSongs()?.let(::dedupeProviderSongs) }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                Log.w(LogTag, "extension.music.songs.failed extension=$extensionId", error)
                throw error
            }
        }

    internal suspend fun getProviderAlbums(extensionId: String, refresh: Boolean = false): List<ProviderAlbum>? =
        runtimeLifecycle.execute {
            val provider = musicProviders[extensionId] ?: return@execute null
            if (AtomicCapabilityId.CatalogAlbumsList !in provider.capabilities) return@execute null
            try {
                if (refresh) {
                    albumCollectionCache.refresh(extensionId) { provider.getAlbums()?.let(::dedupeProviderAlbums) }
                } else {
                    albumCollectionCache.getOrLoad(extensionId) { provider.getAlbums()?.let(::dedupeProviderAlbums) }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                Log.w(LogTag, "extension.music.albums.failed extension=$extensionId", error)
                throw error
            }
        }

    internal suspend fun getProviderAlbumSongs(
        extensionId: String,
        albumId: String,
        refresh: Boolean = false
    ): List<ProviderSong>? = runtimeLifecycle.execute {
        val normalizedExtensionId = extensionId.trim().takeIf(String::isNotEmpty) ?: return@execute null
        val normalizedAlbumId = albumId.trim().takeIf(String::isNotEmpty) ?: return@execute null
        val runtimeSnapshot = _runtimeState.value
        if (runtimeSnapshot.isReloading) return@execute null
        val provider = musicProviders[normalizedExtensionId] ?: return@execute null
        if (AtomicCapabilityId.AlbumSongsRead !in provider.capabilities) return@execute null
        val cacheKey = buildArtistCollectionCacheKey(
            extensionId = normalizedExtensionId,
            generation = runtimeSnapshot.generation,
            accountContextGeneration = runtimeSnapshot.accountContextGeneration,
            artistId = normalizedAlbumId
        )
        val loadCurrent: suspend () -> List<ProviderSong>? = {
            val loaded = provider.getAlbumSongs(normalizedAlbumId)
                ?.let { providerScopedAlbumSongs(it, normalizedExtensionId) }
            val currentRuntime = _runtimeState.value
            if (!currentRuntime.isReloading &&
                currentRuntime.generation == runtimeSnapshot.generation &&
                currentRuntime.accountContextGeneration == runtimeSnapshot.accountContextGeneration
            ) {
                loaded
            } else {
                null
            }
        }
        try {
            if (refresh) {
                albumSongCollectionCache.refresh(cacheKey, loadCurrent)
            } else {
                albumSongCollectionCache.getOrLoad(cacheKey, loadCurrent)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Log.w(LogTag, "extension.music.album_songs.failed extension=$normalizedExtensionId", error)
            throw error
        }
    }

    internal suspend fun getProviderArtistSongs(
        extensionId: String,
        request: ProviderCollectionPageRequest
    ): ProviderCollectionPage<ProviderSong>? = loadProviderArtistPage(
        extensionId = extensionId,
        request = request,
        capability = AtomicCapabilityId.ArtistSongsList,
        logEvent = "artist_songs",
        load = { provider, normalized -> provider.getArtistSongs(normalized) },
        sanitize = ::providerScopedArtistSongs
    )

    internal suspend fun getProviderArtistAlbums(
        extensionId: String,
        request: ProviderCollectionPageRequest
    ): ProviderCollectionPage<ProviderAlbum>? = loadProviderArtistPage(
        extensionId = extensionId,
        request = request,
        capability = AtomicCapabilityId.ArtistAlbumsList,
        logEvent = "artist_albums",
        load = { provider, normalized -> provider.getArtistAlbums(normalized) },
        sanitize = ::providerScopedArtistAlbums
    )

    internal suspend fun getProviderArtistPlaylists(
        extensionId: String,
        request: ProviderCollectionPageRequest
    ): ProviderCollectionPage<ProviderPlaylist>? = loadProviderArtistPage(
        extensionId = extensionId,
        request = request,
        capability = AtomicCapabilityId.ArtistPlaylistsList,
        logEvent = "artist_playlists",
        load = { provider, normalized -> provider.getArtistPlaylists(normalized) },
        sanitize = ::providerScopedArtistPlaylists
    )

    private suspend fun <T> loadProviderArtistPage(
        extensionId: String,
        request: ProviderCollectionPageRequest,
        capability: AtomicCapabilityId,
        logEvent: String,
        load: suspend (MusicProvider, ProviderCollectionPageRequest) -> ProviderCollectionPage<T>?,
        sanitize: (List<T>, String) -> List<T>
    ): ProviderCollectionPage<T>? = runtimeLifecycle.execute {
        val normalizedExtensionId = extensionId.trim().takeIf(String::isNotEmpty)
            ?: throw IllegalArgumentException("Extension ID must not be blank")
        val normalizedArtistId = request.id.trim().takeIf(String::isNotEmpty)
            ?: throw IllegalArgumentException("Artist ID must not be blank")
        val runtimeSnapshot = _runtimeState.value
        if (runtimeSnapshot.isReloading) return@execute null
        val provider = musicProviders[normalizedExtensionId]
            ?: throw IllegalStateException("MusicProvider runtime unavailable: $normalizedExtensionId")
        if (capability !in provider.capabilities) {
            Log.w(
                LogTag,
                "extension.music.$logEvent.capability_missing extension=$normalizedExtensionId " +
                    "capability=${capability.value}"
            )
            return@execute null
        }
        val coercedLimit = coerceProviderCollectionPageLimit(request.limit)
        val normalizedRequest = ProviderCollectionPageRequest(
            id = normalizedArtistId,
            limit = coercedLimit,
            cursor = normalizeProviderPaginationCursor(request.cursor)
        )
        val loaded = try {
            load(provider, normalizedRequest)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            val safeMessage = sanitizePaginationDiagnosticText(error.message)
            Log.w(
                LogTag,
                "extension.music.$logEvent.failed extension=$normalizedExtensionId " +
                    "type=${error.javaClass.simpleName} message=\"$safeMessage\""
            )
            throw error
        } ?: return@execute null
        val currentRuntime = _runtimeState.value
        if (currentRuntime.isReloading ||
            currentRuntime.generation != runtimeSnapshot.generation ||
            currentRuntime.accountContextGeneration != runtimeSnapshot.accountContextGeneration
        ) {
            return@execute null
        }
        ProviderCollectionPage(
            items = sanitize(loaded.items, normalizedExtensionId),
            nextCursor = normalizeProviderPaginationCursor(loaded.nextCursor)
        )
    }

    internal suspend fun getProviderPlaylistSongs(
        extensionId: String,
        playlistId: String
    ): List<ProviderSong>? = runtimeLifecycle.execute {
        val provider = musicProviders[extensionId] ?: return@execute null
        if (AtomicCapabilityId.PlaylistSongsRead !in provider.capabilities) return@execute null
        try {
            provider.getPlaylistSongs(playlistId)?.let(::dedupeProviderSongs)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Log.w(
                LogTag,
                "extension.music.playlist.failed extension=$extensionId",
                error
            )
            throw error
        }
    }

    internal suspend fun getProviderUserPlaylists(extensionId: String): List<ProviderPlaylist>? =
        runtimeLifecycle.execute {
            val provider = musicProviders[extensionId] ?: return@execute null
            if (AtomicCapabilityId.UserPlaylistsList !in provider.capabilities) return@execute null
            try {
                provider.getUserPlaylists()?.let(::dedupeProviderPlaylists)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                Log.w(
                    LogTag,
                    "extension.music.user_playlists.failed extension=$extensionId",
                    error
                )
                throw error
            }
        }

    internal suspend fun getProviderLikedSongs(collection: ProviderLikedSongs): List<ProviderSong>? =
        runtimeLifecycle.execute {
            val provider = musicProviders[collection.providerId] ?: return@execute null
            if (AtomicCapabilityId.UserLikedSongsList !in provider.capabilities) return@execute null
            provider.getLikedSongs()?.let { songs ->
                require(songs.all { it.providerId == collection.providerId }) {
                    "喜欢列表包含其他来源的歌曲"
                }
                dedupeProviderSongs(songs)
            }
        }

    internal suspend fun setProviderLikedSongState(
        extensionId: String,
        trackRef: ExtensionTrackRef,
        liked: Boolean,
        generation: Long,
        accountContextGeneration: Long
    ): Boolean = runtimeLifecycle.execute {
        val runtime = _runtimeState.value
        if (runtime.isReloading || runtime.generation != generation ||
            runtime.accountContextGeneration != accountContextGeneration) return@execute false
        val provider = musicProviders[extensionId] ?: return@execute false
        if (AtomicCapabilityId.UserLikedSongsWrite !in provider.capabilities) return@execute false
        require(trackRef.extensionId == extensionId && trackRef.opaqueId.isNotBlank())
        provider.setLikedSongState(trackRef, liked)
    }

    internal suspend fun getProviderLikedSongStates(
        extensionId: String,
        trackRefs: List<ExtensionTrackRef>
    ): Map<ExtensionTrackRef, Boolean>? = runtimeLifecycle.execute {
        val provider = musicProviders[extensionId] ?: return@execute null
        if (AtomicCapabilityId.UserLikedSongsCheck !in provider.capabilities) return@execute null
        require(trackRefs.all { it.extensionId == extensionId }) {
            "喜欢状态查询不能混合不同来源的歌曲"
        }
        val requested = trackRefs.distinct()
        if (requested.isEmpty()) return@execute emptyMap()
        provider.getLikedSongStates(requested)?.let { results ->
            val allowed = requested.toSet()
            require(results.keys.all { it in allowed }) {
                "喜欢状态查询返回了请求范围之外的歌曲"
            }
            results
        }
    }

    internal suspend fun getProviderHomePlaylistRecommendations(
        extensionId: String
    ): List<ProviderPlaylist>? = runtimeLifecycle.execute {
        val provider = musicProviders[extensionId] ?: return@execute null
        if (AtomicCapabilityId.HomePlaylistRecommendationsGet !in provider.capabilities) return@execute null
        try {
            provider.getHomePlaylistRecommendations()?.let(::dedupeProviderPlaylists)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Log.w(
                LogTag,
                "extension.music.home_playlist_recommendations.failed extension=$extensionId",
                error
            )
            throw error
        }
    }

    internal suspend fun findArtistAvatar(songTitle: String, artistName: String): ArtistAvatar? =
        runtimeLifecycle.execute { artistAvatarRegistry.findArtistAvatar(songTitle, artistName) }

    internal suspend fun findArtistMetadata(artistName: String): ArtistMetadata? =
        runtimeLifecycle.execute { artistMetadataRegistry.findArtistMetadata(artistName) }

    @UnstableApi
    fun extensionMediaSourceFactory(context: Context): MediaSource.Factory {
        val extensionDataSourceFactory = extensionMediaDataSourceFactory()
        val fallbackDataSourceFactory = DefaultDataSource.Factory(
            context,
            playbackContentCache?.playbackDataSourceFactory ?: extensionDataSourceFactory
        )
        return ExtensionMediaSourceFactory(
            resources = playbackResources,
            extensionDataSourceFactory = extensionDataSourceFactory,
            fallbackFactory = DefaultMediaSourceFactory(fallbackDataSourceFactory)
        )
    }

    private suspend fun reloadRuntimeLocked(
        reason: ExtensionRuntimeReloadReason,
        clearExtensionDataFor: Set<String> = emptySet()
    ): Boolean = withContext(NonCancellable) {
        val oldProviderCount = musicProviders.size
        val generation = runtimeLifecycle.beginReload()
        _runtimeState.value = ExtensionRuntimeState(
            generation = generation,
            accountContextGeneration = accountContextGeneration.get(),
            isReloading = true
        )
        Log.i(
            LogTag,
            "extension.runtime.reload.started generation=$generation reason=${reason.logValue} oldProviders=$oldProviderCount"
        )
        try {
            disposeRuntime(clearExtensionDataFor, clearPlaybackResources = false)
            sandboxHost.close()
            Log.i(
                LogTag,
                "extension.runtime.dispose.completed generation=$generation oldProviders=$oldProviderCount"
            )
            val installed = withContext(Dispatchers.IO) { installer.scan() }
            var createdRuntimes = 0
            installed.forEach { extension ->
                if (load(extension)) createdRuntimes += 1
            }
            if (installed.any { ext -> ext.descriptor.loginMethods.any { it.execution is ExtensionLoginExecutionSpec.Script } }) {
                sandboxHost.ensureScriptLoginSupportVerified()
            }
            val snapshot = installed.map { extension ->
                extension.copy(runtimeAvailable = runtimes.containsKey(extension.manifest.id))
            }
            cachedInstalledSnapshot = snapshot
            cachedLoginPlatforms = aggregateLoginPlatforms(snapshot)
            loginExecutionCoordinator.onInstalledExtensionsChanged(snapshot)
            runtimeLifecycle.completeReload(generation)
            _runtimeState.value = buildCompletedExtensionRuntimeState(
                generation = generation,
                accountContextGeneration = accountContextGeneration.get(),
                installedExtensionCount = installed.size,
                providers = musicProviders
            )
            Log.i(
                LogTag,
                "extension.runtime.reload.succeeded generation=$generation reason=${reason.logValue} " +
                    "scanned=${installed.size} runtimes=$createdRuntimes providers=${musicProviders.size}"
            )
            true
        } catch (error: Throwable) {
            cachedInstalledSnapshot = null
            cachedLoginPlatforms = null
            runCatching { loginExecutionCoordinator.onInstalledExtensionsChanged(installedExtensions()) }
            disposeRuntime(clearExtensionDataFor = emptySet(), clearPlaybackResources = false)
            sandboxHost.close()
            runtimeLifecycle.completeReload(generation)
            _runtimeState.value = ExtensionRuntimeState(
                generation = generation,
                accountContextGeneration = accountContextGeneration.get(),
                lastReloadErrorType = error.javaClass.simpleName
            )
            Log.e(
                LogTag,
                "extension.runtime.reload.failed generation=$generation reason=${reason.logValue} " +
                    "type=${error.javaClass.simpleName}"
            )
            false
        }
    }

    private fun disposeRuntime(
        clearExtensionDataFor: Set<String>,
        clearPlaybackResources: Boolean
    ) {
        val extensionIds = buildSet {
            addAll(runtimes.keys)
            addAll(musicProviders.keys)
            addAll(networkClients.keys)
            addAll(streamClients.keys)
            addAll(clearExtensionDataFor)
        }
        extensionIds.forEach { id ->
            runCatching {
                stop(
                    id = id,
                    clearExtensionData = id in clearExtensionDataFor,
                    clearPlaybackResources = clearPlaybackResources
                )
            }.onFailure { error ->
                Log.w(
                    LogTag,
                    "extension.runtime.dispose.item.failed extension=$id type=${error.javaClass.simpleName}"
                )
            }
        }
    }

    private suspend fun load(installed: InstalledExtension): Boolean {
        val capabilities = installed.descriptor.canonicalCapabilities
        val requirements = ExtensionRuntimeCapabilityPolicy.registrationRequirements(capabilities)
        if (!requirements.requiresRuntime) return false
        val isolate = sandboxHost.createIsolate() ?: return false
        val networkClient = gateway.createCredentialClientFor(
            extensionId = installed.manifest.id,
            capability = "host_api",
            allowedPermissions = installed.descriptor.networkPermissions,
            preFlight = { requestId, url ->
                val instanceId = installed.installationInstanceId
                if (!instanceId.isNullOrBlank()) {
                    oauthRefreshCoordinator.ensureFreshForAuthorizedRequest(
                        callerExtensionId = installed.manifest.id,
                        callerInstallationInstanceId = instanceId,
                        requestId = requestId,
                        targetUrl = url
                    )
                }
            },
            commit = { admission, requestId, url ->
                val instanceId = installed.installationInstanceId
                    ?: throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_NOT_AUTHORIZED)
                credentialRequestResolver.commit(admission, installed.manifest.id, instanceId, requestId, url)
            }
        )
        val streamClient = gateway.createStreamClientFor(
            extensionId = installed.manifest.id,
            capability = "media_stream",
            allowedPermissions = installed.descriptor.networkPermissions
        )
        val runtime = JavaScriptExtensionRuntime(
            installed = installed,
            isolate = isolate,
            network = networkClient,
            privateCache = privateCache,
            configStore = configStore
        )
        return runCatching { runtime.start() }
            .onSuccess {
                runtimes[installed.manifest.id] = runtime
                networkClients[installed.manifest.id] = networkClient
                streamClients[installed.manifest.id] = streamClient
                if (requirements.artistAvatar) {
                    artistAvatarRegistry.install(JavaScriptArtistAvatarExtension(runtime))
                }
                if (requirements.artistMetadata) {
                    artistMetadataRegistry.install(JavaScriptArtistMetadataExtension(runtime))
                }
                createRegisteredMusicProvider(installed, runtime)?.let { provider ->
                    musicProviders[installed.manifest.id] = provider
                }
            }
            .onFailure { error ->
                Log.w(
                    LogTag,
                    "extension.runtime.load.failed extension=${installed.manifest.id} type=${error.javaClass.simpleName}"
                )
                runtime.close()
            }
            .isSuccess
    }

    private fun stop(
        id: String,
        clearExtensionData: Boolean = false,
        clearPlaybackResources: Boolean = true
    ) {
        disposeStep(id, "artistAvatar") {
            artistAvatarRegistry.uninstall(id, clearPersistentCache = clearExtensionData)
        }
        disposeStep(id, "artistMetadata") {
            artistMetadataRegistry.uninstall(id, clearPersistentCache = clearExtensionData)
        }
        musicProviders.remove(id)
        networkClients.remove(id)
        streamClients.remove(id)
        disposeStep(id, "runtime") { runtimes.remove(id)?.close() }
        if (clearPlaybackResources) playbackResources.clear(id)
        presentationCache.entries.removeIf { (_, song) -> song.trackRef.extensionId == id }
        searchLandingCache.remove(id)
        songCollectionCache.clear(id)
        albumCollectionCache.clear(id)
        val entityPrefix = "$id\u0000"
        albumSongCollectionCache.clearMatching { it.startsWith(entityPrefix) }
        if (clearExtensionData) {
            disposeStep(id, "privateCache") { privateCache.deleteForUninstall(id) }
        }
    }

    private inline fun disposeStep(id: String, step: String, block: () -> Unit) {
        runCatching(block).onFailure { error ->
            Log.w(
                LogTag,
                "extension.runtime.dispose.step.failed extension=$id step=$step type=${error.javaClass.simpleName}"
            )
        }
    }

    private fun networkClientFor(extensionId: String): ExtensionNetworkClient? = networkClients[extensionId]

    private fun streamClientFor(extensionId: String): ExtensionStreamClient? = streamClients[extensionId]

    /**
     * 以 manifest 的 musicSources 选择当前 Provider。排序后的 extension ID 是当前简单且确定的
     * 选择规则；未来可在此处替换为用户偏好或显式优先级。
     */
    internal suspend fun resolvePersistentSong(
        sourceHost: String,
        persistentId: String
    ): ProviderSong? = runtimeLifecycle.execute {
        val provider = selectMusicProviderForSource(musicProviders.toMap(), sourceHost)
            ?: return@execute null
        if (AtomicCapabilityId.SongPersistentResolve !in provider.capabilities) {
            return@execute null
        }
        providerCall { provider.resolvePersistentSong(persistentId) }
            .onFailure { error ->
                Log.w(LogTag, "extension.music.persistent.resolve.failed type=${error.javaClass.simpleName}")
            }
            .getOrNull()
    }

    internal suspend fun resolvePersistentPlaylistSong(
        entry: ink.tenqui.flowtone.core.model.PersistentTrack.Online
    ): PersistentSongResolution = runtimeLifecycle.execute {
        resolvePersistentSongWithProviders(musicProviders.toMap(), entry)
    }

    /** 只 hydrate presentation，不会获取播放资源。 */
    internal suspend fun hydratePersistentPresentation(
        entry: ink.tenqui.flowtone.core.model.PersistentTrack.Online
    ): ProviderSong? = runtimeLifecycle.execute {
        presentationCache[entry.identityKey]?.let { return@execute it }
        val resolution = resolvePersistentSongWithProviders(musicProviders.toMap(), entry)
        (resolution as? PersistentSongResolution.Resolved)?.song?.also {
            presentationCache[entry.identityKey] = it
        }
    }

    /** Runtime provider 引用只能在所属扩展仍运行时复用。 */
    internal fun isMusicProviderRuntimeAvailable(extensionId: String): Boolean =
        _runtimeState.value.isProviderAvailable(extensionId)

    private suspend fun <T> providerCall(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        Result.failure(error)
    }

    private fun displayName(uri: Uri): String? {
        return appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }

    override fun close() {
        loginExecutionCoordinator.close()
        oauthRefreshCoordinator.close()
        runtimeLifecycle.close()
        disposeRuntime(clearExtensionDataFor = emptySet(), clearPlaybackResources = true)
        privateCache.flushDirty()
        extensionImageLoader.shutdown()
        if (playbackContentCacheDelegate.isInitialized()) playbackContentCache?.close()
        sandboxHost.close()
    }

    companion object {
        private const val LogTag = "FlowtoneExtension"
        @Volatile private var instance: ExtensionManager? = null
        fun get(context: Context): ExtensionManager = instance ?: synchronized(this) {
            instance ?: ExtensionManager(context).also { instance = it }
        }
    }
}

internal fun selectMusicProviderForSource(
    providers: Map<String, MusicProvider>,
    sourceHost: String
): MusicProvider? {
    val normalizedSource = normalizeMusicSourceHost(sourceHost)
    return providers.entries
        .sortedBy(Map.Entry<String, MusicProvider>::key)
        .firstOrNull { (_, provider) ->
            AtomicCapabilityId.SongPersistentResolve in provider.capabilities &&
                normalizedSource in provider.musicSources.map(::normalizeMusicSourceHost)
        }
        ?.value
}

internal suspend fun resolvePersistentSongWithProviders(
    providers: Map<String, MusicProvider>,
    track: ink.tenqui.flowtone.core.model.PersistentTrack.Online
): PersistentSongResolution {
    val provider = selectMusicProviderForSource(providers, track.sourceHost)
        ?: return PersistentSongResolution.ProviderMissing(track)
    val song = try {
        provider.resolvePersistentSong(track.persistentId)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Throwable) {
        null
    }
    return song?.let(PersistentSongResolution::Resolved)
        ?: PersistentSongResolution.Unresolved(track).also {
            // TODO: Future persistent track recovery:
            // direct resolve -> cached metadata fuzzy search -> high-confidence rebind -> unavailable.
        }
}

internal fun buildArtistCollectionCacheKey(
    extensionId: String,
    generation: Long,
    accountContextGeneration: Long,
    artistId: String
): String = "$extensionId\u0000$generation\u0000$accountContextGeneration\u0000$artistId"
