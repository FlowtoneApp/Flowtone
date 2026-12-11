package ink.tenqui.flowtone.data.online.browserlogin

import ink.tenqui.flowtone.data.online.permission.ExtensionNetworkAccessPolicy
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermission
import java.net.IDN
import java.net.InetAddress
import java.net.URI
import java.util.Locale

internal enum class BrowserNavigationBlockKind {
    NonHttpsScheme,
    ExternalAppScheme,
    LocalOrPrivateHost,
    UndeclaredOrigin,
    InvalidUrl
}

internal sealed interface BrowserNavigationDecision {
    data class Allowed(
        val verifiedOriginDisplay: String
    ) : BrowserNavigationDecision

    data class Blocked(
        val kind: BrowserNavigationBlockKind,
        val targetSummary: String,
        val userMessage: String
    ) : BrowserNavigationDecision
}

/**
 * 网页交互式登录的导航与可拦截子资源安全策略：
 * - 顶层页面导航严格限制在扩展声明且经安装权限确认的公网 HTTPS [allowedNavigationOrigins] 白名单内；
 * - 拦截所有非 HTTPS 协议（http / file / content / javascript / data / intent / 自定义应用协议）与本机/私网地址，不自动拉起外部应用；
 * - 可拦截的子资源与 ServiceWorker 请求同样禁止非 HTTPS 协议与本机/私网访问，但允许页面自身引用的公网 HTTPS 静态子资源加载。
 */
internal class BrowserLoginNavigationPolicy(
    private val allowedNavigationOrigins: Set<NetworkOriginPermission>
) {
    private val topLevelAccessPolicy = ExtensionNetworkAccessPolicy(allowedNavigationOrigins)

    fun evaluateTopLevelNavigation(rawUrl: String?): BrowserNavigationDecision {
        if (rawUrl.isNullOrBlank() ||
            rawUrl.length > MaxNavigationUrlLength ||
            rawUrl.any(Char::isISOControl)
        ) {
            return BrowserNavigationDecision.Blocked(
                kind = BrowserNavigationBlockKind.InvalidUrl,
                targetSummary = "<invalid>",
                userMessage = "已阻断格式异常的网页跳转地址。"
            )
        }
        val trimmed = rawUrl.trim()
        val leadingScheme = LeadingSchemePattern.find(trimmed)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
            ?: return BrowserNavigationDecision.Blocked(
                kind = BrowserNavigationBlockKind.InvalidUrl,
                targetSummary = "<missing-scheme>",
                userMessage = "已阻断缺少安全协议的网页跳转。"
            )

        if (leadingScheme in BlockedDocumentSchemes) {
            return BrowserNavigationDecision.Blocked(
                kind = BrowserNavigationBlockKind.NonHttpsScheme,
                targetSummary = leadingScheme,
                userMessage = "已阻断不安全的本地或脚本协议跳转（$leadingScheme:）。"
            )
        }
        if (leadingScheme == "http") {
            val httpHost = runCatching { URI(trimmed).host?.lowercase(Locale.ROOT) }.getOrNull() ?: "http"
            return BrowserNavigationDecision.Blocked(
                kind = BrowserNavigationBlockKind.NonHttpsScheme,
                targetSummary = httpHost,
                userMessage = "网页登录仅允许加密的 HTTPS 连接，已阻断明文 HTTP 跳转。"
            )
        }
        if (leadingScheme != "https") {
            return BrowserNavigationDecision.Blocked(
                kind = BrowserNavigationBlockKind.ExternalAppScheme,
                targetSummary = leadingScheme,
                userMessage = "已阻断跳往外部应用或非网页协议的请求（$leadingScheme:），未启动外部应用。"
            )
        }

        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: return BrowserNavigationDecision.Blocked(
                kind = BrowserNavigationBlockKind.InvalidUrl,
                targetSummary = "<malformed>",
                userMessage = "已阻断无法解析的网页跳转地址。"
            )
        if (uri.rawUserInfo != null || uri.host.isNullOrBlank()) {
            return BrowserNavigationDecision.Blocked(
                kind = BrowserNavigationBlockKind.InvalidUrl,
                targetSummary = "<invalid-authority>",
                userMessage = "已阻断包含异常认证前缀或缺少域名的网页地址。"
            )
        }
        val host = uri.host.trimEnd('.').lowercase(Locale.ROOT)
        if (isLocalOrPrivateHost(host)) {
            return BrowserNavigationDecision.Blocked(
                kind = BrowserNavigationBlockKind.LocalOrPrivateHost,
                targetSummary = host,
                userMessage = "已阻断指向本机或局域网的网页访问。"
            )
        }
        val displayOrigin = formatVerifiedHttpsOrigin(uri) ?: "https://$host"
        val allowed = runCatching {
            topLevelAccessPolicy.requireAllowed(trimmed)
        }.isSuccess
        if (!allowed) {
            return BrowserNavigationDecision.Blocked(
                kind = BrowserNavigationBlockKind.UndeclaredOrigin,
                targetSummary = displayOrigin,
                userMessage = "已拦截未在当前登录方式中声明的外部域名（$displayOrigin）。若平台第三方单点登录要求外部浏览器，请改用该平台自身账号登录或其他已支持的登录方式。"
            )
        }
        return BrowserNavigationDecision.Allowed(verifiedOriginDisplay = displayOrigin)
    }

    /**
     * 对 WebView `shouldInterceptRequest`（非主框架子资源）与 `ServiceWorkerClient` 执行协议与私网防护：
     * 仅放行公网 HTTPS 请求，阻断明文 HTTP、file/content 本地资源及本机/局域网探测。
     */
    fun isSubresourceRequestAllowed(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank() ||
            rawUrl.length > MaxNavigationUrlLength ||
            rawUrl.any(Char::isISOControl)
        ) {
            return false
        }
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true) ||
            uri.rawUserInfo != null ||
            uri.host.isNullOrBlank()
        ) {
            return false
        }
        val host = uri.host.trimEnd('.').lowercase(Locale.ROOT)
        if (uri.port != -1 && uri.port !in 1..65535) return false
        return !isLocalOrPrivateHost(host)
    }

    companion object {
        const val MaxNavigationUrlLength = 4096
        private val LeadingSchemePattern = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):")
        private val BlockedDocumentSchemes = setOf(
            "file",
            "content",
            "javascript",
            "data",
            "about",
            "blob",
            "filesystem"
        )

        /**
         * 从真实导航 URL 提取供顶部安全地址栏展示的真实 HTTPS 域名。
         * 若域名包含 Punycode（`xn--`），同时展示 Unicode 与 ASCII Punycode，防止同形异义域名欺骗。
         */
        fun formatVerifiedHttpsOriginDisplay(rawUrl: String?): String? {
            if (rawUrl.isNullOrBlank() || rawUrl.length > MaxNavigationUrlLength || rawUrl.any(Char::isISOControl)) {
                return null
            }
            val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
            return formatVerifiedHttpsOrigin(uri)
        }

        private fun formatVerifiedHttpsOrigin(uri: URI): String? {
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) {
                return null
            }
            val asciiHost = runCatching {
                IDN.toASCII(uri.host.trimEnd('.'), IDN.ALLOW_UNASSIGNED).lowercase(Locale.ROOT)
            }.getOrDefault(uri.host.trimEnd('.').lowercase(Locale.ROOT))
            val unicodeHost = runCatching {
                IDN.toUnicode(asciiHost, IDN.ALLOW_UNASSIGNED)
            }.getOrDefault(asciiHost)
            val hostLabel = if (unicodeHost != asciiHost || asciiHost.contains("xn--")) {
                if (unicodeHost != asciiHost) "$unicodeHost ($asciiHost)" else asciiHost
            } else {
                asciiHost
            }
            val portSuffix = if (uri.port != -1 && uri.port != 443) ":${uri.port}" else ""
            return "https://$hostLabel$portSuffix"
        }

        internal fun isLocalOrPrivateHost(host: String): Boolean {
            if (host == "localhost" || host.endsWith(".localhost")) return true
            val isIpLiteral = host.all { it.isDigit() || it == '.' } || ':' in host
            if (!isIpLiteral) return false
            val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return true
            return address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress
        }
    }
}
