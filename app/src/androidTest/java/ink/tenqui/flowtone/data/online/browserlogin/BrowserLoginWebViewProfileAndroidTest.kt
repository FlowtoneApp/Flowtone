package ink.tenqui.flowtone.data.online.browserlogin

import android.content.Context
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermissionParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.file.Files

/**
 * Android 仪器级测试（需在搭载 Android System WebView 的真实设备或 Android 运行时上执行，不替代真机完整交互验收）：
 * 验证 AndroidX WebKit `MULTI_PROFILE` 能力检测、真实 `ProfileStore` 临时 Profile 创建与默认 Profile 隔离、
 * WebView 绑定校验、会话清理删除以及遗留 `ft_login_ephemeral_*` 启动回收。
 */
@RunWith(AndroidJUnit4::class)
class BrowserLoginWebViewProfileAndroidTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun realWebKitMultiProfileIsolationOrSafeDegradation() = runBlocking {
        val tempLedgerDir = Files.createTempDirectory(context.cacheDir.toPath(), "browser-profile-test-").toFile()
        try {
            val cleanupStore = BrowserLoginProfileCleanupStore(tempLedgerDir)
            val manager = AndroidWebKitLoginProfileManager(cleanupStore = cleanupStore)
            val supported = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
            assertEquals(supported, manager.isMultiProfileSupported())

            if (!supported) {
                try {
                    manager.createIsolatedSession(taskId = 1L)
                    fail("不支持 MULTI_PROFILE 的运行时必须拒绝创建网页登录会话")
                } catch (_: BrowserMultiProfileUnsupportedException) {
                    // 安全降级符合预期
                }
                assertEquals(0, manager.reapStaleEphemeralProfiles())
                return@runBlocking
            }

            val sessionA = manager.createIsolatedSession(taskId = 101L) as AndroidWebKitProfileSession
            val sessionB = manager.createIsolatedSession(taskId = 102L) as AndroidWebKitProfileSession
            assertNotEquals(Profile.DEFAULT_PROFILE_NAME, sessionA.profileName)
            assertNotEquals(Profile.DEFAULT_PROFILE_NAME, sessionB.profileName)
            assertNotEquals(sessionA.profileName, sessionB.profileName)
            assertTrue(sessionA.profileName in cleanupStore.pendingProfileNames())
            assertTrue(sessionB.profileName in cleanupStore.pendingProfileNames())

            val policy = BrowserLoginNavigationPolicy(
                setOf(NetworkOriginPermissionParser.parse("https://example.com"))
            )

            withContext(Dispatchers.Main.immediate) {
                val webViewA = WebView(context)
                sessionA.bindFreshWebView(webViewA, policy)
                assertEquals(sessionA.profileName, WebViewCompat.getProfile(webViewA).name)

                val profileA = requireNotNull(ProfileStore.getInstance().getProfile(sessionA.profileName))
                profileA.cookieManager.setCookie("https://example.com/", "session_oauth_token=token_from_A")
                profileA.cookieManager.flush()

                // 默认 Profile 与另一个登录任务的临时 Profile 均不得读取到 sessionA 的 Cookie
                val defaultCookies = ProfileStore.getInstance()
                    .getOrCreateProfile(Profile.DEFAULT_PROFILE_NAME)
                    .cookieManager
                    .getCookie("https://example.com/")
                assertFalse(defaultCookies.orEmpty().contains("token_from_A"))
            }

            val cookiesInA = sessionA.readCookiesForUrl("https://example.com/")
            val cookiesInB = sessionB.readCookiesForUrl("https://example.com/")
            assertTrue(cookiesInA.orEmpty().contains("session_oauth_token=token_from_A"))
            assertNull(cookiesInB)

            sessionA.destroyAndDeleteProfile()
            sessionB.destroyAndDeleteProfile()
            assertTrue(sessionA.isDestroyed)
            assertTrue(sessionB.isDestroyed)

            // 模拟上次进程崩溃遗留的 Flowtone 专属临时 Profile，验证启动回收不会触碰非 Flowtone Profile
            val crashLeftoverName = BrowserLoginProfileCleanupStore.generateEphemeralProfileName()
            cleanupStore.recordPendingCleanup(crashLeftoverName)
            withContext(Dispatchers.Main.immediate) {
                ProfileStore.getInstance().getOrCreateProfile(crashLeftoverName)
            }
            val reaped = manager.reapStaleEphemeralProfiles()
            assertTrue(reaped >= 1)
            assertFalse(crashLeftoverName in cleanupStore.pendingProfileNames())
        } finally {
            tempLedgerDir.deleteRecursively()
        }
    }
}
