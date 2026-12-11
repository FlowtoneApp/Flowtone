package ink.tenqui.flowtone.ui.screens

import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import ink.tenqui.flowtone.data.online.browserlogin.AndroidWebKitProfileSession
import ink.tenqui.flowtone.data.online.browserlogin.BrowserLoginNavigationPolicy
import ink.tenqui.flowtone.data.online.browserlogin.BrowserLoginProfileSession
import ink.tenqui.flowtone.data.online.browserlogin.BrowserNavigationDecision
import ink.tenqui.flowtone.data.online.login.BoundBrowserLoginContract
import ink.tenqui.flowtone.data.online.login.BrowserSessionFailureKind
import ink.tenqui.flowtone.ui.components.FlowtoneModalOverlayShell
import ink.tenqui.flowtone.ui.components.FlowtoneModalPanel
import ink.tenqui.flowtone.ui.components.OptionGroup
import java.util.concurrent.atomic.AtomicBoolean

internal data class BrowserPreLoginPresentation(
    val entryUrl: String,
    val allowedOriginsLine: String,
    val captureTargetLine: String,
    val thirdPartyResourceNotice: String,
    val scriptBoundaryNotice: String
)

internal fun buildBrowserPreLoginPresentation(
    contract: BoundBrowserLoginContract
): BrowserPreLoginPresentation {
    val origins = contract.execution.allowedNavigationOrigins
        .map(Any::toString)
        .sorted()
        .joinToString("、")
    return BrowserPreLoginPresentation(
        entryUrl = contract.execution.entryUrl,
        allowedOriginsLine = origins,
        captureTargetLine = contract.execution.captureUrl,
        thirdPartyResourceNotice = "网页在独立临时 WebView Profile 中运行平台自身登录脚本时，可能加载该网页引用的公网 HTTPS 第三方静态或人机验证资源；WebView 网络栈不等价于扩展 HTTP 网关的完整 Origin 隔离。",
        scriptBoundaryNotice = "网页中仅执行目标网站自身的 JavaScript；扩展脚本无法访问或控制 WebView、无法注入网页脚本，也无法直接读取浏览器 Cookie。点击“完成登录”后，宿主仅按声明从目标地址提取所需会话字段并立即销毁临时网页 Profile。"
    )
}

@Composable
internal fun CredentialBrowserPreLoginCard(
    presentation: BrowserPreLoginPresentation,
    modifier: Modifier = Modifier
) {
    OptionGroup(
        title = "网页登录与安全边界说明",
        modifier = modifier
    ) {
        Text(
            text = "登录入口：${presentation.entryUrl}",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = "允许的顶层导航域名：${presentation.allowedOriginsLine}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp)
        )
        Text(
            text = "允许获取凭据的目标：${presentation.captureTargetLine}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp)
        )
        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            modifier = Modifier.padding(vertical = 10.dp)
        )
        Text(
            text = presentation.thirdPartyResourceNotice,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = presentation.scriptBoundaryNotice,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp)
        )
    }
}

@Composable
internal fun CredentialBrowserSessionFailedCard(
    failureKind: BrowserSessionFailureKind,
    userMessage: String,
    onReopenSession: () -> Unit,
    modifier: Modifier = Modifier
) {
    val title = when (failureKind) {
        BrowserSessionFailureKind.RenderProcessGone -> "网页渲染会话已重置"
        BrowserSessionFailureKind.ProfileCreationFailed -> "临时登录会话初始化失败"
        BrowserSessionFailureKind.UnrecoverableLoadError -> "网页登录会话异常终止"
    }
    OptionGroup(
        title = title,
        modifier = modifier
    ) {
        Text(
            text = userMessage,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.End
        ) {
            Button(onClick = onReopenSession) {
                Text("重新开启网页登录")
            }
        }
    }
}

/**
 * 承载平台交互式网页登录的全屏宿主容器（挂载于应用顶层 FlowtoneModalOverlayHost，不侵入 PageTransitionHost 与播放器生命周期）。
 */
@Composable
internal fun CredentialBrowserFullScreenOverlay(
    taskId: Long,
    profileName: String,
    contract: BoundBrowserLoginContract,
    profileSession: BrowserLoginProfileSession?,
    hostActivity: Activity?,
    isCapturingCredentials: Boolean,
    captureFeedbackMessage: String?,
    onClearCaptureFeedback: () -> Unit,
    onCompleteCapture: () -> Unit,
    onConfirmCancel: () -> Unit,
    onRenderProcessGone: () -> Unit,
    onUnrecoverableSessionError: (String) -> Unit
) {
    val navigationPolicy = remember(contract.execution.allowedNavigationOrigins) {
        BrowserLoginNavigationPolicy(contract.execution.allowedNavigationOrigins)
    }
    val initialVerifiedOrigin = remember(contract.execution.entryUrl) {
        BrowserLoginNavigationPolicy.formatVerifiedHttpsOriginDisplay(contract.execution.entryUrl)
            ?: contract.execution.entryUrl
    }

    var verifiedOriginDisplay by remember(taskId, profileName) { mutableStateOf(initialVerifiedOrigin) }
    var isPageLoading by remember(taskId, profileName) { mutableStateOf(true) }
    var pageLoadProgress by remember(taskId, profileName) { mutableIntStateOf(0) }
    var securityNoticeMessage by remember(taskId, profileName) { mutableStateOf<String?>(null) }
    var pageLoadErrorMessage by remember(taskId, profileName) { mutableStateOf<String?>(null) }
    var hasTlsWarning by remember(taskId, profileName) { mutableStateOf(false) }
    var showExitConfirmDialog by remember(taskId, profileName) { mutableStateOf(false) }
    var webViewRef by remember(taskId, profileName) { mutableStateOf<WebView?>(null) }

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val sessionActiveFlag = remember(taskId, profileName) { AtomicBoolean(true) }
    val latestOnRenderProcessGone by rememberUpdatedState(onRenderProcessGone)
    val latestOnUnrecoverableError by rememberUpdatedState(onUnrecoverableSessionError)
    val latestOnClearCaptureFeedback by rememberUpdatedState(onClearCaptureFeedback)

    DisposableEffect(taskId, profileName) {
        sessionActiveFlag.set(true)
        onDispose {
            sessionActiveFlag.set(false)
        }
    }

    fun requestExitBrowserLogin() {
        if (isCapturingCredentials) return
        showExitConfirmDialog = true
    }

    BackHandler(enabled = true) {
        when {
            showExitConfirmDialog -> showExitConfirmDialog = false
            isCapturingCredentials -> Unit
            webViewRef?.canGoBack() == true -> webViewRef?.goBack()
            else -> showExitConfirmDialog = true
        }
    }

    FlowtoneModalOverlayShell(
        visible = true,
        scrimMaxAlpha = 0.6f,
        panelStartScale = 0.99f,
        panelExitScale = 0.995f,
        shadowSafePadding = 0.dp,
        transitionKey = "browser_login_${taskId}_$profileName",
        onDismissRequest = {}
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .imePadding()
                ) {
                    // 顶部真实网站域名安全栏：始终从 WebView 当前实际 HTTPS URL 解析域名（含 Punycode 可见化）
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(
                                onClick = ::requestExitBrowserLogin,
                                enabled = !isCapturingCredentials
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "取消网页登录"
                                )
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 4.dp)
                            ) {
                                Text(
                                    text = "${contract.platformName} · ${contract.methodLabel}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(top = 2.dp)
                                ) {
                                    Icon(
                                        imageVector = if (hasTlsWarning) {
                                            Icons.Rounded.WarningAmber
                                        } else {
                                            Icons.Rounded.Lock
                                        },
                                        contentDescription = null,
                                        tint = if (hasTlsWarning) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        },
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = verifiedOriginDisplay,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (hasTlsWarning) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            IconButton(
                                onClick = {
                                    securityNoticeMessage = null
                                    pageLoadErrorMessage = null
                                    hasTlsWarning = false
                                    latestOnClearCaptureFeedback()
                                    val view = webViewRef
                                    if (view != null) {
                                        if (view.url.isNullOrBlank()) {
                                            view.loadUrl(contract.execution.entryUrl)
                                        } else {
                                            view.reload()
                                        }
                                    }
                                },
                                enabled = !isCapturingCredentials
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "刷新网页"
                                )
                            }
                        }
                    }

                    if (isCapturingCredentials) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else if (isPageLoading) {
                        if (pageLoadProgress in 1..99) {
                            LinearProgressIndicator(
                                progress = { pageLoadProgress / 100f },
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    } else {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    }

                    val bannerMessage = captureFeedbackMessage
                        ?: securityNoticeMessage
                        ?: pageLoadErrorMessage
                    if (bannerMessage != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = bannerMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(
                                    onClick = {
                                        if (captureFeedbackMessage != null) {
                                            latestOnClearCaptureFeedback()
                                        }
                                        securityNoticeMessage = null
                                        pageLoadErrorMessage = null
                                    }
                                ) {
                                    Text("知道了")
                                }
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        val androidSession = profileSession as? AndroidWebKitProfileSession
                        if (androidSession != null &&
                            !androidSession.isDestroyed &&
                            androidSession.taskId == taskId &&
                            androidSession.profileName == profileName
                        ) {
                            key(taskId, profileName) {
                                HardenedProfileBoundWebView(
                                    contract = contract,
                                    androidSession = androidSession,
                                    navigationPolicy = navigationPolicy,
                                    hostActivity = hostActivity,
                                    mainHandler = mainHandler,
                                    sessionActiveFlag = sessionActiveFlag,
                                    onWebViewReady = { webViewRef = it },
                                    onVerifiedOriginChanged = { origin ->
                                        verifiedOriginDisplay = origin
                                    },
                                    onLoadingStateChanged = { loading, progress ->
                                        isPageLoading = loading
                                        pageLoadProgress = progress
                                    },
                                    onPageStarted = {
                                        pageLoadErrorMessage = null
                                    },
                                    onSecurityNotice = { message, tlsError ->
                                        securityNoticeMessage = message
                                        if (tlsError) {
                                            hasTlsWarning = true
                                        }
                                    },
                                    onPageLoadError = { message ->
                                        if (securityNoticeMessage == null) {
                                            pageLoadErrorMessage = message
                                        }
                                    },
                                    onRenderProcessGone = {
                                        webViewRef = null
                                        latestOnRenderProcessGone()
                                    },
                                    onBindingFailed = { reason ->
                                        webViewRef = null
                                        latestOnUnrecoverableError(reason)
                                    },
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        } else {
                            Box(
                                modifier = Modifier.fillMaxSize().padding(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "正在连接独立临时网页会话…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = "完成网站账号登录后，请点击下方“完成登录”提取会话凭据。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 8.dp)
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                OutlinedButton(
                                    onClick = ::requestExitBrowserLogin,
                                    enabled = !isCapturingCredentials,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                ) {
                                    Text("取消")
                                }
                                Button(
                                    onClick = onCompleteCapture,
                                    enabled = !isCapturingCredentials,
                                    modifier = Modifier.weight(1.45f).heightIn(min = 48.dp)
                                ) {
                                    Text(if (isCapturingCredentials) "正在提取凭据…" else "完成登录")
                                }
                            }
                        }
                    }
                }
            }

            if (showExitConfirmDialog) {
                val scrimInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.52f))
                        .clickable(
                            interactionSource = scrimInteraction,
                            indication = null,
                            onClick = { showExitConfirmDialog = false }
                        )
                        .padding(horizontal = 24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    FlowtoneModalPanel(
                        maxWidth = 420.dp
                    ) {
                        Text(
                            text = "取消网页登录？",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "退出后将立即销毁当前独立临时网页会话并清理该会话的浏览数据，不会保存任何账户凭据。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 10.dp)
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 18.dp),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = { showExitConfirmDialog = false }) {
                                Text("继续登录")
                            }
                            Button(
                                onClick = {
                                    showExitConfirmDialog = false
                                    onConfirmCancel()
                                },
                                modifier = Modifier.padding(start = 8.dp)
                            ) {
                                Text("取消登录")
                            }
                        }
                    }
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun HardenedProfileBoundWebView(
    contract: BoundBrowserLoginContract,
    androidSession: AndroidWebKitProfileSession,
    navigationPolicy: BrowserLoginNavigationPolicy,
    hostActivity: Activity?,
    mainHandler: Handler,
    sessionActiveFlag: AtomicBoolean,
    onWebViewReady: (WebView?) -> Unit,
    onVerifiedOriginChanged: (String) -> Unit,
    onLoadingStateChanged: (Boolean, Int) -> Unit,
    onPageStarted: () -> Unit,
    onSecurityNotice: (String, Boolean) -> Unit,
    onPageLoadError: (String) -> Unit,
    onRenderProcessGone: () -> Unit,
    onBindingFailed: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var createdWebView by remember { mutableStateOf<WebView?>(null) }

    DisposableEffect(androidSession, hostActivity) {
        onDispose {
            createdWebView?.let { webView ->
                createdWebView = null
                onWebViewReady(null)
                // 屏幕旋转时仅解绑销毁旧 Activity 关联的 WebView View 实例，保留活跃登录任务的临时 Profile。
                androidSession.detachWebViewForConfigurationChange(webView)
            }
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { viewContext ->
            if ((viewContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
                runCatching { WebView.setWebContentsDebuggingEnabled(false) }
            }
            val webView = WebView(viewContext).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                isFocusable = true
                isFocusableInTouchMode = true
            }

            // 必须在首次访问 WebSettings 或执行 loadUrl 之前绑定该登录任务专属的临时 Profile。
            val boundOk = runCatching {
                androidSession.bindFreshWebView(webView, navigationPolicy)
            }
            if (boundOk.isFailure) {
                runCatching { webView.destroy() }
                mainHandler.post {
                    onBindingFailed("无法将网页容器绑定至独立临时会话，已拒绝加载网页。")
                }
                return@AndroidView WebView(viewContext).apply {
                    visibility = android.view.View.GONE
                }
            }

            configureHardenedWebSettings(webView.settings)

            webView.setDownloadListener { _, _, _, _, _ ->
                if (!sessionActiveFlag.get()) return@setDownloadListener
                mainHandler.post {
                    onSecurityNotice("出于安全限制，网页登录容器已阻止文件下载。", false)
                }
            }

            webView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    if (!sessionActiveFlag.get() || androidSession.isDestroyed) {
                        view?.stopLoading()
                        return true
                    }
                    val url = request?.url?.toString()
                    if (request?.isForMainFrame == true) {
                        return when (val decision = navigationPolicy.evaluateTopLevelNavigation(url)) {
                            is BrowserNavigationDecision.Allowed -> {
                                onVerifiedOriginChanged(decision.verifiedOriginDisplay)
                                false
                            }
                            is BrowserNavigationDecision.Blocked -> {
                                onSecurityNotice(decision.userMessage, false)
                                true
                            }
                        }
                    }
                    return !navigationPolicy.isSubresourceRequestAllowed(url)
                }

                @Deprecated("Deprecated in Android API 24")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    if (!sessionActiveFlag.get() || androidSession.isDestroyed) {
                        view?.stopLoading()
                        return true
                    }
                    return when (val decision = navigationPolicy.evaluateTopLevelNavigation(url)) {
                        is BrowserNavigationDecision.Allowed -> {
                            onVerifiedOriginChanged(decision.verifiedOriginDisplay)
                            false
                        }
                        is BrowserNavigationDecision.Blocked -> {
                            onSecurityNotice(decision.userMessage, false)
                            true
                        }
                    }
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    if (!sessionActiveFlag.get() || androidSession.isDestroyed) {
                        return AndroidWebKitProfileSession.blockedResourceResponse()
                    }
                    val url = request?.url?.toString()
                    if (request?.isForMainFrame == true) {
                        return when (val decision = navigationPolicy.evaluateTopLevelNavigation(url)) {
                            is BrowserNavigationDecision.Allowed -> null
                            is BrowserNavigationDecision.Blocked -> {
                                mainHandler.post {
                                    if (sessionActiveFlag.get()) {
                                        onSecurityNotice(decision.userMessage, false)
                                    }
                                }
                                AndroidWebKitProfileSession.blockedResourceResponse()
                            }
                        }
                    }
                    return if (navigationPolicy.isSubresourceRequestAllowed(url)) {
                        null
                    } else {
                        AndroidWebKitProfileSession.blockedResourceResponse()
                    }
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    if (!sessionActiveFlag.get()) return
                    onPageStarted()
                    onLoadingStateChanged(true, 10)
                    BrowserLoginNavigationPolicy.formatVerifiedHttpsOriginDisplay(url ?: view?.url)
                        ?.let(onVerifiedOriginChanged)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!sessionActiveFlag.get()) return
                    onLoadingStateChanged(false, 100)
                    BrowserLoginNavigationPolicy.formatVerifiedHttpsOriginDisplay(view?.url ?: url)
                        ?.let(onVerifiedOriginChanged)
                }

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    if (!sessionActiveFlag.get()) return
                    BrowserLoginNavigationPolicy.formatVerifiedHttpsOriginDisplay(view?.url ?: url)
                        ?.let(onVerifiedOriginChanged)
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: SslErrorHandler?,
                    error: SslError?
                ) {
                    // 严禁调用 handler.proceed() 忽略 TLS 证书异常。
                    handler?.cancel()
                    view?.stopLoading()
                    if (!sessionActiveFlag.get()) return
                    onLoadingStateChanged(false, 0)
                    onSecurityNotice("检测到网站 TLS 安全证书异常，已拒绝不安全的加密连接。", true)
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (!sessionActiveFlag.get()) return
                    if (request?.isForMainFrame == true) {
                        onLoadingStateChanged(false, 0)
                        onPageLoadError("网页加载未完成，请检查网络连接后点击右上角刷新重试。")
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    createdWebView = null
                    mainHandler.post {
                        onRenderProcessGone()
                    }
                    // 返回 true 由宿主安全接管，防止 WebView 渲染进程崩溃连带终止应用与后台音乐播放。
                    return true
                }
            }

            webView.webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (!sessionActiveFlag.get()) return
                    onLoadingStateChanged(newProgress < 100, newProgress)
                }

                override fun onPermissionRequest(request: PermissionRequest?) {
                    request?.deny()
                }

                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?,
                    callback: GeolocationPermissions.Callback?
                ) {
                    callback?.invoke(origin, false, false)
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<android.net.Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    filePathCallback?.onReceiveValue(null)
                    if (sessionActiveFlag.get()) {
                        onSecurityNotice("网页登录容器不支持上传本地文件。", false)
                    }
                    return false
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    // 严禁创建未绑定安全策略的新 WebView 窗口绕过导航边界；若用户点击了受白名单允许的同域链接，在当前受控窗口内跳转。
                    if (!sessionActiveFlag.get() || !isUserGesture) return false
                    val candidateUrl = view?.hitTestResult?.extra
                    if (!candidateUrl.isNullOrBlank()) {
                        when (val decision = navigationPolicy.evaluateTopLevelNavigation(candidateUrl)) {
                            is BrowserNavigationDecision.Allowed -> {
                                onVerifiedOriginChanged(decision.verifiedOriginDisplay)
                                view.loadUrl(candidateUrl)
                            }
                            is BrowserNavigationDecision.Blocked -> {
                                onSecurityNotice(decision.userMessage, false)
                            }
                        }
                    }
                    return false
                }

                override fun onJsAlert(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    if (!sessionActiveFlag.get()) {
                        result?.cancel()
                        return true
                    }
                    return super.onJsAlert(view, url, message, result)
                }

                override fun onJsConfirm(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    if (!sessionActiveFlag.get()) {
                        result?.cancel()
                        return true
                    }
                    return super.onJsConfirm(view, url, message, result)
                }

                override fun onJsPrompt(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    defaultValue: String?,
                    result: JsPromptResult?
                ): Boolean {
                    if (!sessionActiveFlag.get()) {
                        result?.cancel()
                        return true
                    }
                    return super.onJsPrompt(view, url, message, defaultValue, result)
                }
            }

            createdWebView = webView
            onWebViewReady(webView)

            when (val entryCheck = navigationPolicy.evaluateTopLevelNavigation(contract.execution.entryUrl)) {
                is BrowserNavigationDecision.Allowed -> {
                    onVerifiedOriginChanged(entryCheck.verifiedOriginDisplay)
                    webView.loadUrl(contract.execution.entryUrl)
                }
                is BrowserNavigationDecision.Blocked -> {
                    onSecurityNotice(entryCheck.userMessage, false)
                }
            }
            webView
        }
    )
}

@SuppressLint("SetJavaScriptEnabled")
private fun configureHardenedWebSettings(settings: WebSettings) {
    // 仅允许目标平台网页自身执行正常登录脚本与 DOM Storage；绝不注册 addJavascriptInterface 或执行扩展注入脚本。
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    @Suppress("DEPRECATION")
    settings.allowFileAccessFromFileURLs = false
    @Suppress("DEPRECATION")
    settings.allowUniversalAccessFromFileURLs = false
    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
    settings.javaScriptCanOpenWindowsAutomatically = false
    settings.setSupportMultipleWindows(true)
    @Suppress("DEPRECATION")
    settings.saveFormData = false
    @Suppress("DEPRECATION")
    settings.savePassword = false
    settings.setGeolocationEnabled(false)
    settings.mediaPlaybackRequiresUserGesture = true
    settings.setSupportZoom(true)
    settings.builtInZoomControls = false
    settings.displayZoomControls = false
}
