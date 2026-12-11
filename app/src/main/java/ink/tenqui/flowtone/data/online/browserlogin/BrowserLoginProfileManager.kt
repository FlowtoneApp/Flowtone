package ink.tenqui.flowtone.data.online.browserlogin

import android.content.Context
import android.view.ViewGroup
import android.webkit.ServiceWorkerClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.UiThread
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

internal class BrowserMultiProfileUnsupportedException :
    UnsupportedOperationException("当前系统 WebView 不支持 MULTI_PROFILE 会话隔离")

/**
 * 持久化记录尚未确认彻底删除的 Flowtone 临时网页登录 Profile 名称。
 * 仅保存宿主生成的随机无意义 Profile 标识（`ft_login_ephemeral_<32hex>`），绝不存储任何 URL、域名或 Cookie。
 */
internal class BrowserLoginProfileCleanupStore(
    private val rootDir: File
) {
    private val lock = Any()
    private val ledgerFile: File get() = File(rootDir, LedgerFileName)

    fun pendingProfileNames(): Set<String> = synchronized(lock) {
        readNamesLocked()
    }

    fun recordPendingCleanup(profileName: String) {
        require(isOwnedEphemeralProfileName(profileName)) { "非法临时 Profile 名称" }
        synchronized(lock) {
            val updated = readNamesLocked().toMutableSet()
            if (updated.add(profileName)) {
                writeNamesLocked(updated)
            }
        }
    }

    fun markCleaned(profileName: String) {
        synchronized(lock) {
            val current = readNamesLocked()
            if (profileName !in current) return
            val updated = current - profileName
            writeNamesLocked(updated)
        }
    }

    private fun readNamesLocked(): Set<String> {
        if (!ledgerFile.isFile) return emptySet()
        return runCatching {
            val root = JSONObject(ledgerFile.readText(StandardCharsets.UTF_8))
            val arr = root.optJSONArray("pendingProfiles") ?: JSONArray()
            buildSet {
                for (i in 0 until arr.length()) {
                    val name = arr.optString(i)
                    if (isOwnedEphemeralProfileName(name)) {
                        add(name)
                    }
                }
            }
        }.getOrDefault(emptySet())
    }

    private fun writeNamesLocked(names: Set<String>) {
        if (names.isEmpty()) {
            runCatching { Files.deleteIfExists(ledgerFile.toPath()) }
            return
        }
        rootDir.mkdirs()
        val json = JSONObject()
            .put("format", 1)
            .put("pendingProfiles", JSONArray().apply { names.sorted().forEach(::put) })
        val tmp = File(rootDir, "$LedgerFileName.${UUID.randomUUID()}.tmp")
        try {
            tmp.writeText(json.toString(), StandardCharsets.UTF_8)
            try {
                Files.move(
                    tmp.toPath(),
                    ledgerFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: Exception) {
                Files.move(tmp.toPath(), ledgerFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
        }
    }

    companion object {
        private const val LedgerFileName = "pending-ephemeral-profiles.json"
        const val EphemeralProfilePrefix = "ft_login_ephemeral_"
        private val OwnedProfilePattern = Regex("^ft_login_ephemeral_[0-9a-f]{32}$")

        fun isOwnedEphemeralProfileName(name: String): Boolean =
            name != Profile.DEFAULT_PROFILE_NAME && OwnedProfilePattern.matches(name)

        fun generateEphemeralProfileName(): String =
            EphemeralProfilePrefix + UUID.randomUUID().toString().replace("-", "").lowercase(Locale.ROOT)

        fun from(context: Context): BrowserLoginProfileCleanupStore =
            BrowserLoginProfileCleanupStore(
                context.applicationContext.noBackupFilesDir.resolve("browser-login-profiles")
            )
    }
}

/**
 * 单个登录任务独占的临时 WebView Profile 会话句柄。
 */
internal interface BrowserLoginProfileSession {
    val taskId: Long
    val profileName: String
    val isDestroyed: Boolean

    suspend fun readCookiesForUrl(captureUrl: String): String?

    /**
     * 按 AndroidX WebKit 要求的顺序执行销毁与清理：
     * 1. 停止加载、解绑并 `destroy()` 关联 WebView；
     * 2. 清空当前临时 Profile 下的 Cookie、WebStorage 与站点权限；
     * 3. 调用 `ProfileStore.deleteProfile` 删除临时 Profile；
     * 4. 若底层因引用延迟未能立即物理删除，保留待清理标记供下次应用启动回收，且该 Profile 永不再被复用。
     */
    suspend fun destroyAndDeleteProfile(): Boolean
}

internal interface BrowserLoginProfileManager {
    fun isMultiProfileSupported(): Boolean
    suspend fun createIsolatedSession(taskId: Long): BrowserLoginProfileSession
    suspend fun reapStaleEphemeralProfiles(): Int
}

internal class AndroidWebKitProfileSession(
    override val taskId: Long,
    override val profileName: String,
    private val profile: Profile,
    private val cleanupStore: BrowserLoginProfileCleanupStore,
    private val mainDispatcher: CoroutineDispatcher,
    private val ioDispatcher: CoroutineDispatcher,
    private val onSessionReleased: (String) -> Unit
) : BrowserLoginProfileSession {
    @Volatile
    private var destroyed = false
    private var boundWebView: WebView? = null

    override val isDestroyed: Boolean get() = destroyed

    /**
     * 必须在新建 WebView 首次访问 settings / loadUrl 之前在主线程调用。
     */
    @UiThread
    fun bindFreshWebView(
        webView: WebView,
        navigationPolicy: BrowserLoginNavigationPolicy
    ) {
        check(!destroyed) { "临时登录 Profile 已销毁，禁止重新绑定 WebView" }
        check(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            "当前系统 WebView 不支持 MULTI_PROFILE"
        }
        boundWebView?.takeIf { it !== webView }?.let(::detachAndDestroyViewOnUiThread)

        WebViewCompat.setProfile(webView, profileName)
        val assigned = WebViewCompat.getProfile(webView)
        check(assigned.name == profileName && assigned.name != Profile.DEFAULT_PROFILE_NAME) {
            "WebView Profile 绑定校验失败"
        }

        val cookieManager = profile.cookieManager
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, false)

        runCatching {
            profile.serviceWorkerController.setServiceWorkerClient(
                object : ServiceWorkerClient() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                        val url = request.url?.toString()
                        return if (navigationPolicy.isSubresourceRequestAllowed(url)) {
                            null
                        } else {
                            blockedResourceResponse()
                        }
                    }
                }
            )
        }
        boundWebView = webView
    }

    /**
     * 仅供屏幕旋转等 Activity 配置重建时销毁旧 Activity 关联的 WebView 实例，保留当前活跃任务的临时 Profile。
     */
    @UiThread
    fun detachWebViewForConfigurationChange(webView: WebView) {
        if (boundWebView === webView) {
            boundWebView = null
        }
        detachAndDestroyViewOnUiThread(webView)
    }

    override suspend fun readCookiesForUrl(captureUrl: String): String? =
        withContext(mainDispatcher) {
            if (destroyed) return@withContext null
            runCatching { profile.cookieManager.flush() }
            runCatching { profile.cookieManager.getCookie(captureUrl) }.getOrNull()
        }

    override suspend fun destroyAndDeleteProfile(): Boolean {
        val deleted = withContext(mainDispatcher) {
            if (destroyed) return@withContext false
            destroyed = true
            onSessionReleased(profileName)

            boundWebView?.let { webView ->
                boundWebView = null
                detachAndDestroyViewOnUiThread(webView)
            }

            runCatching {
                profile.serviceWorkerController.setServiceWorkerClient(null)
            }
            clearProfileDataOnUiThread(profile)

            runCatching {
                val store = ProfileStore.getInstance()
                val removed = store.deleteProfile(profileName)
                removed && profileName !in store.allProfileNames
            }.getOrDefault(false)
        }

        if (deleted) {
            withContext(ioDispatcher) {
                cleanupStore.markCleaned(profileName)
            }
        }
        return deleted
    }

    @UiThread
    private fun detachAndDestroyViewOnUiThread(webView: WebView) {
        runCatching {
            webView.stopLoading()
            webView.webChromeClient = null
            webView.webViewClient = WebViewClient()
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.clearHistory()
            webView.clearCache(true)
            webView.removeAllViews()
            webView.destroy()
        }
    }

    companion object {
        internal fun blockedResourceResponse(): WebResourceResponse = WebResourceResponse(
            "text/plain",
            "UTF-8",
            403,
            "Forbidden",
            mapOf("Cache-Control" to "no-store"),
            ByteArrayInputStream(ByteArray(0))
        )

        @UiThread
        internal suspend fun clearProfileDataOnUiThread(profile: Profile) {
            runCatching {
                suspendCancellableCoroutine { cont ->
                    profile.cookieManager.removeAllCookies {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
            runCatching { profile.cookieManager.flush() }
            runCatching { profile.geolocationPermissions.clearAll() }
            if (runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA) }.getOrDefault(false)) {
                runCatching {
                    suspendCancellableCoroutine { cont ->
                        WebStorageCompat.deleteBrowsingData(
                            profile.webStorage,
                            { runnable -> runnable.run() },
                            { if (cont.isActive) cont.resume(Unit) }
                        )
                    }
                }
            } else {
                runCatching { profile.webStorage.deleteAllData() }
            }
        }
    }
}

internal class AndroidWebKitLoginProfileManager(
    private val cleanupStore: BrowserLoginProfileCleanupStore,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : BrowserLoginProfileManager {
    private val activeProfileNames = ConcurrentHashMap.newKeySet<String>()

    override fun isMultiProfileSupported(): Boolean =
        runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        }.getOrDefault(false)

    override suspend fun createIsolatedSession(taskId: Long): BrowserLoginProfileSession {
        if (!isMultiProfileSupported()) {
            throw BrowserMultiProfileUnsupportedException()
        }
        val profileName = generateUniqueProfileName()
        activeProfileNames.add(profileName)
        try {
            withContext(ioDispatcher) {
                cleanupStore.recordPendingCleanup(profileName)
            }
            return withContext(mainDispatcher) {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    throw BrowserMultiProfileUnsupportedException()
                }
                val store = ProfileStore.getInstance()
                check(profileName != Profile.DEFAULT_PROFILE_NAME && profileName !in store.allProfileNames) {
                    "临时登录 Profile 名称冲突"
                }
                val profile = store.getOrCreateProfile(profileName)
                AndroidWebKitProfileSession.clearProfileDataOnUiThread(profile)
                AndroidWebKitProfileSession(
                    taskId = taskId,
                    profileName = profileName,
                    profile = profile,
                    cleanupStore = cleanupStore,
                    mainDispatcher = mainDispatcher,
                    ioDispatcher = ioDispatcher,
                    onSessionReleased = { released -> activeProfileNames.remove(released) }
                )
            }
        } catch (error: Throwable) {
            activeProfileNames.remove(profileName)
            throw error
        }
    }

    override suspend fun reapStaleEphemeralProfiles(): Int {
        val pendingFromLedger = withContext(ioDispatcher) {
            cleanupStore.pendingProfileNames()
        }
        if (!isMultiProfileSupported()) {
            return 0
        }
        val cleanedNames = withContext(mainDispatcher) {
            val store = runCatching { ProfileStore.getInstance() }.getOrNull()
                ?: return@withContext emptySet<String>()
            val existingOwned = store.allProfileNames
                .filter(BrowserLoginProfileCleanupStore::isOwnedEphemeralProfileName)
            val candidates = (pendingFromLedger + existingOwned)
                .filter { name ->
                    BrowserLoginProfileCleanupStore.isOwnedEphemeralProfileName(name) &&
                        name !in activeProfileNames
                }
            if (candidates.isEmpty()) return@withContext emptySet<String>()

            val removed = linkedSetOf<String>()
            for (name in candidates) {
                val existingProfile = runCatching { store.getProfile(name) }.getOrNull()
                if (existingProfile != null) {
                    AndroidWebKitProfileSession.clearProfileDataOnUiThread(existingProfile)
                }
                val isGone = if (name in store.allProfileNames) {
                    runCatching { store.deleteProfile(name) }.getOrDefault(false) &&
                        name !in store.allProfileNames
                } else {
                    true
                }
                if (isGone) {
                    removed += name
                }
            }
            removed
        }

        if (cleanedNames.isNotEmpty()) {
            withContext(ioDispatcher) {
                cleanedNames.forEach(cleanupStore::markCleaned)
            }
        }
        return cleanedNames.size
    }

    private fun generateUniqueProfileName(): String {
        repeat(8) {
            val candidate = BrowserLoginProfileCleanupStore.generateEphemeralProfileName()
            if (candidate !in activeProfileNames) return candidate
        }
        error("无法生成唯一临时 WebView Profile 名称")
    }
}
