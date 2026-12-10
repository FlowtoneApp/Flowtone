package ink.tenqui.flowtone.data.online.oauth

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent

internal fun interface OAuthBrowserLauncher {
    fun launchAuthorizationUrl(context: Context, authorizationUrl: String): Boolean
}

/**
 * 标准 RFC 8252 外部用户代理启动器：
 * 优先使用 Chrome Custom Tabs（禁用分享菜单避免外泄 state / code_challenge），不可用时回退系统外部浏览器；
 * 严禁使用应用内嵌 WebView 执行 OAuth 授权。
 */
internal object AndroidOAuthBrowserLauncher : OAuthBrowserLauncher {
    override fun launchAuthorizationUrl(context: Context, authorizationUrl: String): Boolean {
        val uri = runCatching { Uri.parse(authorizationUrl) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) {
            return false
        }

        val customTabsPackage = runCatching {
            CustomTabsClient.getPackageName(context, null)
        }.getOrNull()
        if (!customTabsPackage.isNullOrBlank()) {
            val launchedCustomTab = runCatching {
                val customTabsIntent = CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                    .setUrlBarHidingEnabled(false)
                    .build()
                customTabsIntent.intent.setPackage(customTabsPackage)
                if (context !is Activity) {
                    customTabsIntent.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                customTabsIntent.launchUrl(context, uri)
            }.isSuccess
            if (launchedCustomTab) return true
        }

        return runCatching {
            val browserIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(browserIntent)
        }.isSuccess
    }
}
