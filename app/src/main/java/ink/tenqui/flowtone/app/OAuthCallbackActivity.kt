package ink.tenqui.flowtone.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import ink.tenqui.flowtone.data.online.ExtensionManager
import ink.tenqui.flowtone.data.online.oauth.FlowtoneOAuthRedirectUris

/**
 * 接收外部浏览器 OAuth PKCE 授权重定向的无界面入口 Activity。
 * 回调 URI 全程作为不可信外部输入交由进程内协调器单次核验消费：
 * - 不记录原始 URI、授权码或 state；
 * - 不将授权码或任何查询参数转发至 MainActivity Intent 或普通导航参数；
 * - 无活跃登录会话或伪造回调时直接静默结束，不拉起主界面。
 */
class OAuthCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dispatchIncomingCallback(intent)
        finish()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        dispatchIncomingCallback(intent)
        finish()
    }

    private fun dispatchIncomingCallback(incoming: Intent?) {
        if (incoming?.action != Intent.ACTION_VIEW) return
        val data = incoming.data ?: return
        if (!data.scheme.equals(FlowtoneOAuthRedirectUris.CallbackScheme, ignoreCase = false) ||
            data.authority != null ||
            data.path != FlowtoneOAuthRedirectUris.CallbackPath
        ) {
            return
        }
        val rawUri = incoming.dataString ?: return
        val handled = runCatching {
            ExtensionManager.get(applicationContext).handleOAuthCallbackUri(rawUri)
        }.getOrDefault(false)

        if (handled) {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            )
        }
    }
}
