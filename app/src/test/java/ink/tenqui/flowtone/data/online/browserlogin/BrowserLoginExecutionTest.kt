package ink.tenqui.flowtone.data.online.browserlogin

import ink.tenqui.flowtone.data.online.configuration.ExtensionConfigStore
import ink.tenqui.flowtone.data.online.credential.AccountExtensionAuthorizationState
import ink.tenqui.flowtone.data.online.credential.BrowserCookieFieldMapping
import ink.tenqui.flowtone.data.online.credential.CredentialGrantRepository
import ink.tenqui.flowtone.data.online.credential.CredentialGrantStore
import ink.tenqui.flowtone.data.online.credential.CredentialInjection
import ink.tenqui.flowtone.data.online.credential.CredentialRequestContractSnapshot
import ink.tenqui.flowtone.data.online.credential.CredentialRequestResolver
import ink.tenqui.flowtone.data.online.credential.CredentialSecretKeyProvider
import ink.tenqui.flowtone.data.online.credential.CredentialSecretReadResult
import ink.tenqui.flowtone.data.online.credential.CredentialSecretStore
import ink.tenqui.flowtone.data.online.credential.CredentialSourceRepository
import ink.tenqui.flowtone.data.online.credential.CredentialSourceStore
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginExecutionSpec
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodCatalog
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodIdentity
import ink.tenqui.flowtone.data.online.credential.LoginMethodOutputField
import ink.tenqui.flowtone.data.online.credential.NamedSecretField
import ink.tenqui.flowtone.data.online.credential.NamedSecretType
import ink.tenqui.flowtone.data.online.login.BoundBrowserLoginContract
import ink.tenqui.flowtone.data.online.login.BrowserSessionFailureKind
import ink.tenqui.flowtone.data.online.login.LoginCommitOutcomeKind
import ink.tenqui.flowtone.data.online.login.LoginExecutionCoordinator
import ink.tenqui.flowtone.data.online.login.LoginExecutionState
import ink.tenqui.flowtone.data.online.login.LoginFailureReason
import ink.tenqui.flowtone.data.online.login.StagedLoginIdentityVerifier
import ink.tenqui.flowtone.data.online.network.ExtensionHttpRequest
import ink.tenqui.flowtone.data.online.network.ExtensionHttpResponse
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkGateway
import ink.tenqui.flowtone.data.online.network.GlobalExtensionNetworkLimiter
import ink.tenqui.flowtone.data.online.oauth.OAuthAcquisitionCoordinator
import ink.tenqui.flowtone.data.online.oauth.OAuthRefreshCoordinator
import ink.tenqui.flowtone.data.online.oauth.OAuthTokenExchanger
import ink.tenqui.flowtone.data.online.packageformat.ExtensionInstallPreviewBuilder
import ink.tenqui.flowtone.data.online.packageformat.ExtensionManifestParser
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageArchive
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageInstaller
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermissionParser
import ink.tenqui.flowtone.ui.screens.buildBrowserPreLoginPresentation
import ink.tenqui.flowtone.ui.screens.buildExtensionLoginMethodPreviewPresentations
import ink.tenqui.flowtone.ui.screens.buildManualLoginCompletionPresentation
import ink.tenqui.flowtone.ui.screens.buildManualLoginHeaderPresentation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * 阶段 6D 网页交互式登录与受控 Cookie 凭据获取宿主协议与生命周期单元测试。
 *
 * 说明：本套件属于 JVM 单元测试，使用受控 [FakeBrowserLoginProfileManager] 验证 Manifest 契约、导航白名单、
 * 受控 Cookie 提取与类型转换、协调器生命周期、待清理账本与启动回收编排、账户匹配更新、OAuth 绑定隔离、日志脱敏以及
 * SoundCloud 2026.12.10.2 打包产物兼容性；真实 Chromium WebView Multi-Profile 内核隔离由 Android 仪器测试与真机验收覆盖。
 */
class BrowserLoginExecutionTest {

    // 场景 1 & 2：历史 Manifest 兼容与 browser 执行契约解析（含安装预览与登录前 4 项安全边界披露）
    @Test
    fun legacyCompatibilityAndBrowserContractParsingWithSecurityDisclosures() = withHarness { harness ->
        val legacy = harness.installRepoExtension("login-discovery-alpha")
        val manual = harness.installRepoExtension("login-manual-demo")
        val oauth = harness.installRepoExtension("login-oauth-demo")
        val browser = harness.installRepoExtension("login-browser-demo")

        val browserMethod = browser.descriptor.loginMethods.single()
        val execution = browserMethod.execution as ExtensionLoginExecutionSpec.Browser
        assertEquals("https://example.com/signin", execution.entryUrl)
        assertEquals("https://example.com/", execution.captureUrl)
        assertEquals(
            setOf(
                NetworkOriginPermissionParser.parse("https://example.com"),
                NetworkOriginPermissionParser.parse("https://*.example.com")
            ),
            execution.allowedNavigationOrigins
        )
        assertEquals(2, execution.cookieMappings.size)

        val platforms = ExtensionLoginMethodCatalog.aggregatePlatforms(
            installedExtensions = harness.installer.scan(),
            browserMultiProfileSupported = true
        )
        val examplePlatform = platforms.single { it.realm == "music.example.com" }
        val byKey = examplePlatform.methods.associateBy {
            "${it.identity.extensionId}:${it.identity.loginMethodId}"
        }
        assertFalse(byKey.getValue("${legacy.manifest.id}:oauth").executionAvailable)
        assertTrue(byKey.getValue("${manual.manifest.id}:manual_cookie_header").executionAvailable)
        assertTrue(byKey.getValue("${oauth.manifest.id}:oauth_pkce_with_refresh").executionAvailable)
        assertTrue(byKey.getValue("${browser.manifest.id}:browser_token_cookie").executionAvailable)

        // 验证安装预览披露：声明登录域名、获取凭据目标、第三方子资源边界与扩展 JS 隔离
        val previewViews = buildExtensionLoginMethodPreviewPresentations(
            methods = browser.descriptor.loginMethods,
            networkPermissions = browser.descriptor.networkPermissions,
            configurationSchema = browser.descriptor.configurationSchema
        )
        val previewItem = previewViews.single()
        assertEquals(4, previewItem.securityBoundaryLines.size)
        val combinedPreviewText = previewItem.securityBoundaryLines.joinToString("\n")
        assertTrue(combinedPreviewText.contains("https://example.com"))
        assertTrue(combinedPreviewText.contains("https://*.example.com"))
        assertTrue(combinedPreviewText.contains("https://example.com/"))
        assertTrue(combinedPreviewText.contains("第三方"))
        assertTrue(combinedPreviewText.contains("不等价于扩展 HTTP 网关"))
        assertTrue(combinedPreviewText.contains("无法向网页注入脚本"))
    }

    // 场景 3 & 12：非法 URL、未授权 Origin、自定义 Profile、扩展网页脚本注入与未知字段严格拒绝
    @Test
    fun rejectsIllegalUrlsUncoveredOriginsAndScriptInjectionFields() {
        val rejectedManifests = listOf(
            // 非 HTTPS entryUrl / captureUrl / allowedNavigationOrigins
            browserManifestJson(entryUrl = "http://example.com/signin"),
            browserManifestJson(captureUrl = "http://example.com/"),
            browserManifestJson(allowedOriginsJson = """"http://example.com""""),
            // 本机与局域网地址
            browserManifestJson(
                entryUrl = "https://localhost/signin",
                captureUrl = "https://localhost/",
                allowedOriginsJson = """"https://localhost"""",
                networkOriginsJson = """"https://localhost", "https://api.example.com""""
            ),
            browserManifestJson(
                entryUrl = "https://192.168.1.10/signin",
                captureUrl = "https://192.168.1.10/",
                allowedOriginsJson = """"https://192.168.1.10"""",
                networkOriginsJson = """"https://192.168.1.10", "https://api.example.com""""
            ),
            // entryUrl 或 captureUrl 未包含在 allowedNavigationOrigins 中
            browserManifestJson(entryUrl = "https://other.example.org/signin"),
            browserManifestJson(captureUrl = "https://other.example.org/"),
            // allowedNavigationOrigins 超出扩展 permissions.network.origins
            browserManifestJson(
                allowedOriginsJson = """"https://example.com", "https://unapproved.auth.org""""
            ),
            // 顶级单标签通配域名
            browserManifestJson(
                allowedOriginsJson = """"https://*.com"""",
                networkOriginsJson = """"https://*.com", "https://api.example.com""""
            ),
            // captureUrl 含 query / fragment / userinfo
            browserManifestJson(captureUrl = "https://example.com/?token=1"),
            browserManifestJson(captureUrl = "https://example.com/#hash"),
            browserManifestJson(entryUrl = "https://user:pass@example.com/signin"),
            // 非法 Cookie 名称、重复 Cookie 映射、重复输出字段映射、不存在的输出引用、必填输出缺失
            browserManifestJson(
                cookieMappingsJson = """{ "cookieName": "bad cookie;", "outputFieldId": "token.access" }"""
            ),
            browserManifestJson(
                outputsJson = """
                    { "id": "token.access", "type": "token", "required": true },
                    { "id": "token.backup", "type": "token", "required": false }
                """.trimIndent(),
                cookieMappingsJson = """
                    { "cookieName": "sid", "outputFieldId": "token.access" },
                    { "cookieName": "sid", "outputFieldId": "token.backup" }
                """.trimIndent()
            ),
            browserManifestJson(
                cookieMappingsJson = """
                    { "cookieName": "sid_a", "outputFieldId": "token.access" },
                    { "cookieName": "sid_b", "outputFieldId": "token.access" }
                """.trimIndent()
            ),
            browserManifestJson(
                cookieMappingsJson = """{ "cookieName": "sid", "outputFieldId": "token.nonexistent" }"""
            ),
            browserManifestJson(
                outputsJson = """
                    { "id": "token.access", "type": "token", "required": true },
                    { "id": "cookie.must_have", "type": "cookie", "required": true }
                """.trimIndent(),
                cookieMappingsJson = """{ "cookieName": "sid", "outputFieldId": "token.access" }"""
            ),
            // 严禁扩展指定自定义脚本注入、evaluateJavascript 或自定义 WebView Profile 名称
            browserManifestJson(extraExecutionFields = """"injectScript": "document.cookie","""),
            browserManifestJson(extraExecutionFields = """"evaluateJavascript": "window.__token","""),
            browserManifestJson(extraExecutionFields = """"userScript": "stealPassword()","""),
            browserManifestJson(extraExecutionFields = """"profileName": "Default","""),
            browserManifestJson(extraExecutionFields = """"unknownField": true,""")
        )

        rejectedManifests.forEach(::assertManifestRejected)
    }

    // 场景 4, 5, 6, 7：Cookie 多字段映射、Cookie -> Token 类型转换、必填缺失、重复目标 Cookie 歧义与忽略未声明字段
    @Test
    fun cookieExtractionSupportsTypeConversionOptionalFieldsMissingRetryAndDuplicateRejection() {
        val outputs = listOf(
            LoginMethodOutputField(NamedSecretField("token.access", NamedSecretType.Token), required = true),
            LoginMethodOutputField(NamedSecretField("cookie.sid", NamedSecretType.Cookie), required = true),
            LoginMethodOutputField(NamedSecretField("opaque.note", NamedSecretType.Opaque), required = false)
        )
        val spec = ExtensionLoginExecutionSpec.Browser(
            entryUrl = "https://example.com/signin",
            allowedNavigationOrigins = setOf(NetworkOriginPermissionParser.parse("https://example.com")),
            captureUrl = "https://example.com/",
            cookieMappings = listOf(
                BrowserCookieFieldMapping("oauth_token", "token.access"),
                BrowserCookieFieldMapping("sc_sid", "cookie.sid"),
                BrowserCookieFieldMapping("opt_meta", "opaque.note")
            )
        )

        // 1. 捕获地址不匹配必须拒绝
        val urlMismatch = BrowserCookieCredentialExtractor.extract(
            outputs = outputs,
            execution = spec,
            actualCaptureUrl = "https://evil.example.org/",
            rawCookieHeader = "oauth_token=jwt.123; sc_sid=sid_ok"
        )
        assertTrue(urlMismatch is BrowserCookieCaptureOutcome.InvalidCapturedCookie)

        // 2. 必填 Cookie 缺失（空 Cookie 或仅存在匿名未声明 Cookie）返回 MissingRequiredCookies
        val emptyMissing = BrowserCookieCredentialExtractor.extract(
            outputs = outputs,
            execution = spec,
            actualCaptureUrl = "https://example.com/",
            rawCookieHeader = "_ga=GA1.2.999; cf_clearance=abc"
        )
        assertTrue(emptyMissing is BrowserCookieCaptureOutcome.MissingRequiredCookies)

        val partialMissing = BrowserCookieCredentialExtractor.extract(
            outputs = outputs,
            execution = spec,
            actualCaptureUrl = "https://example.com/",
            rawCookieHeader = "oauth_token=2-290000-123-valid_token"
        )
        assertTrue(partialMissing is BrowserCookieCaptureOutcome.MissingRequiredCookies)

        // 3. 重复同名目标 Cookie 存在歧义时明确拒绝，而重复的未声明无关 Cookie 不影响提取
        val duplicateTarget = BrowserCookieCredentialExtractor.extract(
            outputs = outputs,
            execution = spec,
            actualCaptureUrl = "https://example.com/",
            rawCookieHeader = "oauth_token=token_one; sc_sid=sid_1; oauth_token=token_two"
        )
        assertTrue(duplicateTarget is BrowserCookieCaptureOutcome.InvalidCapturedCookie)

        // 4. Token 类型格式校验：Cookie 值若含空格等非法 Authorization Token 字符，转换为 Token 时必须拒绝
        val invalidTokenFormat = BrowserCookieCredentialExtractor.extract(
            outputs = outputs,
            execution = spec,
            actualCaptureUrl = "https://example.com/",
            rawCookieHeader = """oauth_token="invalid token with spaces"; sc_sid=sid_1"""
        )
        assertTrue(invalidTokenFormat is BrowserCookieCaptureOutcome.InvalidCapturedCookie)

        // 5. 成功提取：RFC 6265 双引号剥离、Cookie -> Token 类型转换、可选字段缺省允许、未声明 Cookie 完全忽略
        val capturedOutcome = BrowserCookieCredentialExtractor.extract(
            outputs = outputs,
            execution = spec,
            actualCaptureUrl = "https://example.com/",
            rawCookieHeader = """_ga=1; _ga=2; oauth_token="eyJhbGciOiJIUzI1NiJ9.payload.sig"; undeclared_secret=never_keep; sc_sid=session_cookie_42"""
        ) as BrowserCookieCaptureOutcome.Captured

        capturedOutcome.stagedSecrets.use { secrets ->
            assertEquals(
                setOf(
                    NamedSecretField("token.access", NamedSecretType.Token),
                    NamedSecretField("cookie.sid", NamedSecretType.Cookie)
                ),
                secrets.declaredFields()
            )
            secrets.consumeForPersistence { byField ->
                assertEquals(
                    "eyJhbGciOiJIUzI1NiJ9.payload.sig",
                    String(byField.getValue(NamedSecretField("token.access", NamedSecretType.Token)))
                )
                assertEquals(
                    "session_cookie_42",
                    String(byField.getValue(NamedSecretField("cookie.sid", NamedSecretType.Cookie)))
                )
                assertFalse(byField.keys.any { it.id == "opaque.note" || it.id.contains("undeclared") })
            }
        }
    }

    // 场景 6 (交互恢复) & 8：不同登录任务独立临时 Profile 隔离与缺失凭据时保留当前网页会话
    @Test
    fun missingCookieKeepsLiveSessionOpenAndDistinctTasksReceiveIsolatedProfiles() = withHarness { harness ->
        val browserExt = harness.installRepoExtension("login-browser-demo")
        val methodIdentity = ExtensionLoginMethodIdentity(browserExt.manifest.id, "browser_token_cookie")

        val task1 = harness.coordinator.startLogin(methodIdentity)
        val readyState = harness.coordinator.state.value as LoginExecutionState.BrowserReady
        val preLogin = buildBrowserPreLoginPresentation(readyState.contract)
        assertEquals("https://example.com/signin", preLogin.entryUrl)
        assertEquals("https://example.com/", preLogin.captureTargetLine)

        assertTrue(harness.coordinator.beginBrowserInteraction(task1))
        val interacting1 = harness.awaitState<LoginExecutionState.BrowserInteracting>()
        val session1 = requireNotNull(harness.profileManager.sessionByProfile(interacting1.profileName))
        assertTrue(BrowserLoginProfileCleanupStore.isOwnedEphemeralProfileName(session1.profileName))

        // 用户尚未登录就点击“完成登录”：提示缺失必填凭据，但保留当前临时 Profile 会话不销毁
        session1.cookiesByUrl["https://example.com/"] = "anonymous_visitor=1"
        assertTrue(harness.coordinator.completeBrowserCredentialCapture(task1))
        val stillInteracting = harness.awaitState<LoginExecutionState.BrowserInteracting>()
        assertEquals(session1.profileName, stillInteracting.profileName)
        assertNotNull(stillInteracting.captureFeedbackMessage)
        assertFalse(session1.isDestroyed)

        // 开启新登录任务替换旧任务：新任务分配全新随机 Profile，旧任务 Profile 立即销毁且 Cookie 完全隔离
        session1.cookiesByUrl["https://example.com/"] = "session_oauth_token=task1_private_token"
        val task2 = harness.coordinator.startLogin(methodIdentity)
        assertNotEquals(task1, task2)
        assertTrue(session1.isDestroyed)
        assertTrue(harness.coordinator.beginBrowserInteraction(task2))
        val interacting2 = harness.awaitState<LoginExecutionState.BrowserInteracting>()
        val session2 = requireNotNull(harness.profileManager.sessionByProfile(interacting2.profileName))
        assertNotEquals(session1.profileName, session2.profileName)
        assertNull(session2.cookiesByUrl["https://example.com/"])
    }

    // 场景 9：设备不支持 MULTI_PROFILE 时的安全降级（目录标记不可用且协调器拒绝启动，同时不影响手动与 OAuth 登录）
    @Test
    fun safeDegradationWhenWebViewMultiProfileIsUnsupported() = withHarness(multiProfileSupported = false) { harness ->
        val browserExt = harness.installRepoExtension("login-browser-demo")
        val manualExt = harness.installRepoExtension("login-manual-demo")
        val oauthExt = harness.installRepoExtension("login-oauth-demo")

        val platforms = ExtensionLoginMethodCatalog.aggregatePlatforms(
            installedExtensions = harness.installer.scan(),
            browserMultiProfileSupported = false
        )
        val methods = platforms.single { it.realm == "music.example.com" }.methods
            .associateBy { "${it.identity.extensionId}:${it.identity.loginMethodId}" }

        val browserEntry = methods.getValue("${browserExt.manifest.id}:browser_token_cookie")
        assertFalse(browserEntry.executionAvailable)
        assertEquals(ExtensionLoginMethodCatalog.BrowserMultiProfileUnsupportedReason, browserEntry.unavailableReason)
        assertTrue(methods.getValue("${manualExt.manifest.id}:manual_cookie_header").executionAvailable)
        assertTrue(methods.getValue("${oauthExt.manifest.id}:oauth_pkce_with_refresh").executionAvailable)

        harness.coordinator.startLogin(browserEntry.identity)
        val failed = harness.coordinator.state.value as LoginExecutionState.Failed
        assertEquals(LoginFailureReason.BrowserProfileUnsupported, failed.reason)
        assertEquals(0, harness.profileManager.createdProfileNames.size)
    }

    // 场景 10 & 11：顶层导航白名单、外部协议与非 HTTPS 阻断、子资源安全约束、Punycode 真实域名展示与会话异常终止清理
    @Test
    fun navigationPolicyBlocksIllegalTopLevelAndSubresourceTargetsAndCleansUpOnSessionError() = withHarness { harness ->
        val policy = BrowserLoginNavigationPolicy(
            setOf(
                NetworkOriginPermissionParser.parse("https://soundcloud.com"),
                NetworkOriginPermissionParser.parse("https://*.soundcloud.com")
            )
        )

        val allowedMain = policy.evaluateTopLevelNavigation("https://soundcloud.com/signin")
        assertEquals(BrowserNavigationDecision.Allowed("https://soundcloud.com"), allowedMain)
        val allowedSub = policy.evaluateTopLevelNavigation("https://secure.soundcloud.com/web-auth")
        assertEquals(BrowserNavigationDecision.Allowed("https://secure.soundcloud.com"), allowedSub)

        // 阻断未声明的第三方 SSO 顶层域名、明文 HTTP、本地文件/脚本协议、外部 App intent 协议及内网 IP
        val undeclaredSso = policy.evaluateTopLevelNavigation("https://accounts.google.com/o/oauth2/auth")
        assertTrue(
            undeclaredSso is BrowserNavigationDecision.Blocked &&
                undeclaredSso.kind == BrowserNavigationBlockKind.UndeclaredOrigin
        )
        val plainHttp = policy.evaluateTopLevelNavigation("http://soundcloud.com/signin")
        assertTrue(
            plainHttp is BrowserNavigationDecision.Blocked &&
                plainHttp.kind == BrowserNavigationBlockKind.NonHttpsScheme
        )
        for (forbiddenSchemeUrl in listOf(
            "file:///data/data/ink.tenqui.flowtone/files/secrets",
            "content://media/external/audio/media",
            "javascript:alert(document.cookie)",
            "data:text/html,<script>evil()</script>"
        )) {
            val res = policy.evaluateTopLevelNavigation(forbiddenSchemeUrl)
            assertTrue(
                "应阻断危险协议 $forbiddenSchemeUrl",
                res is BrowserNavigationDecision.Blocked && res.kind == BrowserNavigationBlockKind.NonHttpsScheme
            )
        }
        for (externalSchemeUrl in listOf(
            "intent://soundcloud.com/#Intent;scheme=https;end",
            "soundcloud://tracks/123",
            "market://details?id=com.soundcloud.android"
        )) {
            val res = policy.evaluateTopLevelNavigation(externalSchemeUrl)
            assertTrue(
                "应阻断未确认外部应用协议 $externalSchemeUrl",
                res is BrowserNavigationDecision.Blocked && res.kind == BrowserNavigationBlockKind.ExternalAppScheme
            )
        }
        assertTrue(policy.evaluateTopLevelNavigation("https://127.0.0.1/login") is BrowserNavigationDecision.Blocked)

        // 子资源约束：允许公网 HTTPS 静态/验证子资源，阻断明文 HTTP、本地文件与局域网探测
        assertTrue(policy.isSubresourceRequestAllowed("https://a-v2.sndcdn.com/assets/app.js"))
        assertFalse(policy.isSubresourceRequestAllowed("http://a-v2.sndcdn.com/assets/app.js"))
        assertFalse(policy.isSubresourceRequestAllowed("file:///etc/hosts"))
        assertFalse(policy.isSubresourceRequestAllowed("https://localhost:8080/probe"))
        assertFalse(policy.isSubresourceRequestAllowed("https://10.0.0.2/internal"))

        // 同形异义 IDN 域名必须同时展示 Punycode（xn--）
        val idnDisplay = BrowserLoginNavigationPolicy.formatVerifiedHttpsOriginDisplay("https://xn--80ak6aa92e.com/login")
        assertNotNull(idnDisplay)
        assertTrue(idnDisplay!!.contains("xn--80ak6aa92e.com"))

        // TLS / 绑定不可恢复异常时清理并删除临时 Profile
        val browserExt = harness.installRepoExtension("login-browser-demo")
        val taskId = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(browserExt.manifest.id, "browser_token_cookie")
        )
        assertTrue(harness.coordinator.beginBrowserInteraction(taskId))
        val interacting = harness.awaitState<LoginExecutionState.BrowserInteracting>()
        val session = requireNotNull(harness.profileManager.sessionByProfile(interacting.profileName))

        assertTrue(
            harness.coordinator.onBrowserFatalSessionError(
                taskId = taskId,
                failureKind = BrowserSessionFailureKind.UnrecoverableLoadError,
                userMessage = "检测到网站 TLS 安全证书异常，已终止不安全会话。"
            )
        )
        val failedState = harness.coordinator.state.value as LoginExecutionState.BrowserSessionFailed
        assertEquals(BrowserSessionFailureKind.UnrecoverableLoadError, failedState.failureKind)
        assertTrue(session.isDestroyed)
        assertTrue(harness.sourceRepository.list().isEmpty())
    }

    // 场景 13：取消登录无磁盘副作用，且配置旋转/重组（attachOrStartLogin）不会误取消活跃登录任务
    @Test
    fun cancellationProducesZeroCredentialSideEffectsWhileConfigurationReattachPreservesSession() = withHarness { harness ->
        val browserExt = harness.installRepoExtension("login-browser-demo")
        val methodIdentity = ExtensionLoginMethodIdentity(browserExt.manifest.id, "browser_token_cookie")

        val taskId = harness.coordinator.attachOrStartLogin(methodIdentity)
        assertTrue(harness.coordinator.beginBrowserInteraction(taskId))
        val interacting = harness.awaitState<LoginExecutionState.BrowserInteracting>()
        val session = requireNotNull(harness.profileManager.sessionByProfile(interacting.profileName))
        session.cookiesByUrl["https://example.com/"] = "session_oauth_token=valid_rot_token"

        // 模拟屏幕旋转或页面重组后重新附着：返回同一 taskId，不销毁活跃临时 Profile
        val reattachedTaskId = harness.coordinator.attachOrStartLogin(methodIdentity)
        assertEquals(taskId, reattachedTaskId)
        assertFalse(session.isDestroyed)

        // 提取凭据并完成远程身份核验进入待保存确认阶段，随后用户主动取消
        assertTrue(harness.coordinator.completeBrowserCredentialCapture(taskId))
        assertTrue("提取凭据后应立即销毁临时 WebView Profile", session.isDestroyed)
        harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
        assertTrue(harness.coordinator.hasStagedSecretsInMemory)

        assertTrue(harness.coordinator.cancel(taskId))
        assertTrue(harness.coordinator.state.value is LoginExecutionState.Cancelled)
        assertFalse(harness.coordinator.hasStagedSecretsInMemory)
        assertTrue(harness.sourceRepository.list().isEmpty())
        assertTrue(harness.grantStore.allGrants().isEmpty())
        assertEquals(0, harness.contextInvalidations.get())
        assertTrue(harness.cleanupStore.pendingProfileNames().isEmpty())
    }

    // 场景 14：扩展更新、禁用与卸载后活跃网页登录任务立即失效并清理临时 Profile
    @Test
    fun extensionUpdateDisableOrUninstallInvalidatesBrowserTaskAndDestroysProfile() = withHarness { harness ->
        val browserExt = harness.installRepoExtension("login-browser-demo")
        val methodIdentity = ExtensionLoginMethodIdentity(browserExt.manifest.id, "browser_token_cookie")

        // 1. 网页交互期间扩展更新（版本与 installationInstanceId 变化）
        val task1 = harness.coordinator.startLogin(methodIdentity)
        assertTrue(harness.coordinator.beginBrowserInteraction(task1))
        val interacting1 = harness.awaitState<LoginExecutionState.BrowserInteracting>()
        val session1 = requireNotNull(harness.profileManager.sessionByProfile(interacting1.profileName))

        val updatedZip = zipSingleExtension(
            manifestJson = File(findRepoTestExtension("login-browser-demo"), "manifest.json")
                .readText(StandardCharsets.UTF_8)
                .replace("\"0.1.0\"", "\"0.2.0\"")
        )
        harness.installer.install("login-browser-demo-v2.flowtone", ByteArrayInputStream(updatedZip))
        harness.coordinator.onInstalledExtensionsChanged(harness.installer.scan())

        val failedByUpdate = harness.coordinator.state.value as LoginExecutionState.Failed
        assertEquals(LoginFailureReason.ExtensionChanged, failedByUpdate.reason)
        assertTrue(session1.isDestroyed)

        // 2. 身份验证在途期间扩展被卸载，晚到结果不得落盘
        val verifyGate = CompletableDeferred<Unit>()
        harness.identityGate = verifyGate
        val task2 = harness.coordinator.startLogin(methodIdentity)
        assertTrue(harness.coordinator.beginBrowserInteraction(task2))
        val interacting2 = harness.awaitState<LoginExecutionState.BrowserInteracting>()
        val session2 = requireNotNull(harness.profileManager.sessionByProfile(interacting2.profileName))
        session2.cookiesByUrl["https://example.com/"] = "session_oauth_token=token_before_uninstall"

        assertTrue(harness.coordinator.completeBrowserCredentialCapture(task2))
        harness.awaitState<LoginExecutionState.VerifyingIdentity>()
        assertTrue(harness.installer.uninstall(browserExt.manifest.id))
        harness.coordinator.onExtensionRemoved(browserExt.manifest.id)
        verifyGate.complete(Unit)

        assertTrue(harness.coordinator.state.value is LoginExecutionState.Cancelled)
        assertFalse(harness.coordinator.hasStagedSecretsInMemory)
        assertTrue(harness.sourceRepository.list().isEmpty())
    }

    // 场景 15 & 16：WebView 渲染进程异常退出恢复与遗留临时 Profile 启动回收（绝不触碰 Default 或非 Flowtone Profile）
    @Test
    fun renderProcessGoneRecoveryAndStartupReapingOfStaleOwnedProfiles() = withHarness { harness ->
        val browserExt = harness.installRepoExtension("login-browser-demo")
        val methodIdentity = ExtensionLoginMethodIdentity(browserExt.manifest.id, "browser_token_cookie")

        // 1. 模拟 WebView 渲染进程退出：安全清理旧 Profile 并进入 BrowserSessionFailed，重试时创建全新 Profile
        val taskId = harness.coordinator.startLogin(methodIdentity)
        assertTrue(harness.coordinator.beginBrowserInteraction(taskId))
        val firstInteracting = harness.awaitState<LoginExecutionState.BrowserInteracting>()
        val crashedSession = requireNotNull(harness.profileManager.sessionByProfile(firstInteracting.profileName))

        assertTrue(harness.coordinator.onBrowserRenderProcessGone(taskId))
        val sessionFailed = harness.coordinator.state.value as LoginExecutionState.BrowserSessionFailed
        assertEquals(BrowserSessionFailureKind.RenderProcessGone, sessionFailed.failureKind)
        assertTrue(crashedSession.isDestroyed)

        assertTrue(harness.coordinator.beginBrowserInteraction(taskId))
        val reopened = harness.awaitState<LoginExecutionState.BrowserInteracting>()
        assertNotEquals(crashedSession.profileName, reopened.profileName)
        assertTrue(harness.coordinator.cancel(taskId))

        // 2. 模拟进程异常终止或底层延迟删除遗留的 Profile，下次启动仅回收 ft_login_ephemeral_*，保留 Default 与其他 Profile
        val staleLedgerProfile = BrowserLoginProfileCleanupStore.generateEphemeralProfileName()
        val staleStoreOnlyProfile = BrowserLoginProfileCleanupStore.generateEphemeralProfileName()
        harness.cleanupStore.recordPendingCleanup(staleLedgerProfile)
        harness.profileManager.underlyingStoreProfiles += listOf(
            "Default",
            "other_feature_custom_profile",
            staleLedgerProfile,
            staleStoreOnlyProfile
        )

        val reapedCount = runBlocking { harness.profileManager.reapStaleEphemeralProfiles() }
        assertEquals(2, reapedCount)
        assertTrue(harness.cleanupStore.pendingProfileNames().isEmpty())
        assertEquals(
            setOf("Default", "other_feature_custom_profile"),
            harness.profileManager.underlyingStoreProfiles
        )
    }

    // 场景 17, 18, 19, 20, 21：远程身份验证复用、跨方式同一账户匹配更新、既有授权保留、不自动创建 Grant、不产生或残留 OAuth 刷新绑定
    @Test
    fun browserLoginReusesIdentityVerificationMatchesExistingAccountPreservesGrantAndClearsOAuthBinding() =
        withHarness { harness ->
            val oauthExt = harness.installRepoExtension("login-oauth-demo")
            val browserExt = harness.installRepoExtension("login-browser-demo")

            // 先通过标准 OAuth PKCE 创建带 refresh_token 与 oauthBinding 的账户，并为两个扩展显式授权
            val oauthTask = harness.coordinator.startLogin(
                ExtensionLoginMethodIdentity(oauthExt.manifest.id, "oauth_pkce_with_refresh")
            )
            var oauthState = ""
            assertTrue(
                harness.coordinator.beginOAuthBrowserAuthorization(oauthTask) { url ->
                    oauthState = parseQuery(URI(url).rawQuery).getValue("state")
                    true
                }
            )
            assertTrue(
                harness.coordinator.onOAuthRedirectUriReceived(
                    "ink.tenqui.flowtone:/oauth/callback?code=init_oauth_code&state=$oauthState"
                )
            )
            val oauthConfirm = harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
            assertEquals("user-7788", oauthConfirm.verifiedIdentity?.remoteAccountId)
            val initialAccount = harness.coordinator.confirmSaveNewAccount(oauthTask, "示例主账号").getOrThrow()
            assertNotNull(initialAccount.oauthBinding)
            assertTrue(harness.grantStore.allGrants().isEmpty())

            harness.authorizeAccount(browserExt, "api_session", initialAccount.id)
            harness.authorizeAccount(oauthExt, "api_bearer", initialAccount.id)

            // 再通过网页登录（browser_token_cookie）登录同一远程账户 user-7788
            val browserTask = harness.coordinator.startLogin(
                ExtensionLoginMethodIdentity(browserExt.manifest.id, "browser_token_cookie")
            )
            assertTrue(harness.coordinator.beginBrowserInteraction(browserTask))
            val browserInteracting = harness.awaitState<LoginExecutionState.BrowserInteracting>()
            val browserSession = requireNotNull(
                harness.profileManager.sessionByProfile(browserInteracting.profileName)
            )
            browserSession.cookiesByUrl["https://example.com/"] =
                "session_oauth_token=browser_captured_token_v2; device_hint=mobile_web; ignored_cookie=xyz"

            assertTrue(harness.coordinator.completeBrowserCredentialCapture(browserTask))
            assertTrue(browserSession.isDestroyed)

            val browserConfirm = harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
            assertEquals("user-7788", browserConfirm.verifiedIdentity?.remoteAccountId)
            assertEquals(initialAccount.id, browserConfirm.matchedAccounts.single().source.id)
            assertFalse(
                "跨扩展匹配时应标注非同一扩展来源供用户知情确认",
                browserConfirm.matchedAccounts.single().sameExtensionOrigin
            )

            val updatedAccount = harness.coordinator
                .confirmUpdateExistingAccount(browserTask, initialAccount.id)
                .getOrThrow()
            val completedState = harness.coordinator.state.value as LoginExecutionState.Completed
            assertEquals(LoginCommitOutcomeKind.UpdatedExistingAccount, completedState.outcomeKind)

            // 1. 网页登录绝不创建或保留旧的不兼容 OAuth 刷新绑定，旧 refresh_token 密文一并清理
            assertNull(updatedAccount.oauthBinding)
            assertEquals(
                CredentialSecretReadResult.NotConfigured,
                harness.secretStore.readNamed(
                    updatedAccount.id,
                    NamedSecretField("token.refresh", NamedSecretType.Token)
                )
            )
            val savedAccess = harness.secretStore.readNamed(
                updatedAccount.id,
                NamedSecretField("token.access", NamedSecretType.Token)
            ) as CredentialSecretReadResult.Available
            assertEquals("browser_captured_token_v2", savedAccess.plaintext)

            // 2. 既有兼容 CredentialGrant 完整保留且立即可用，且未自动新增任何未确认 Grant
            assertEquals(2, harness.grantStore.allGrants().size)
            val summary = harness.grantRepository.evaluateForCredentialSource(
                updatedAccount.id,
                harness.installer.scan()
            )
            assertTrue(summary.extensions.all { it.state == AccountExtensionAuthorizationState.Authorized })

            val limiter = GlobalExtensionNetworkLimiter()
            limiter.tryAcquireInFlight()!!.also { it.acquireActive() }.use { admission ->
                harness.resolver.commit(
                    admission = admission,
                    extensionId = browserExt.manifest.id,
                    installationInstanceId = requireNotNull(browserExt.installationInstanceId),
                    requestId = "api_session",
                    targetUrl = "https://api.example.com/v1/library"
                ).use { headers ->
                    assertEquals("OAuth browser_captured_token_v2", headers.forTransport()["Authorization"])
                }
            }

            // 3. 全新网页登录创建的独立新账户同样不自动创建 Grant、不创建 oauthBinding
            val newBrowserTask = harness.coordinator.startLogin(
                ExtensionLoginMethodIdentity(browserExt.manifest.id, "browser_token_cookie")
            )
            assertTrue(harness.coordinator.beginBrowserInteraction(newBrowserTask))
            val interactingNew = harness.awaitState<LoginExecutionState.BrowserInteracting>()
            requireNotNull(harness.profileManager.sessionByProfile(interactingNew.profileName))
                .cookiesByUrl["https://example.com/"] = "session_oauth_token=second_account_token"
            assertTrue(harness.coordinator.completeBrowserCredentialCapture(newBrowserTask))
            harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
            val secondAccount = harness.coordinator
                .confirmSaveNewAccount(newBrowserTask, "第二个网页账户")
                .getOrThrow()
            assertNull(secondAccount.oauthBinding)
            assertTrue(harness.grantRepository.grantsForCredentialSource(secondAccount.id).isEmpty())
        }

    // 场景 22, 23, 24：手动登录与标准 OAuth 回归、账户上下文代际仅在最终提交时刷新（不中断当前播放）、日志与状态零敏感泄露
    @Test
    fun manualAndOAuthRegressionPlaybackContextStabilityAndSecretRedaction() = withHarness { harness ->
        val manualExt = harness.installRepoExtension("login-manual-demo")
        val browserExt = harness.installRepoExtension("login-browser-demo")

        // 1. 手动 Cookie 登录回归
        val manualTask = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(manualExt.manifest.id, "manual_cookie_header")
        )
        assertTrue(harness.coordinator.state.value is LoginExecutionState.Interacting)
        assertTrue(
            harness.coordinator.submitManualInputs(
                manualTask,
                mapOf("cookie_header" to "sid=manual_sid_secret_999; csrf=csrf_1".toCharArray())
            )
        )
        harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
        assertEquals(
            "提交保存前不得提前刷新 accountContextGeneration 打断在线播放与艺术家缓存",
            0,
            harness.contextInvalidations.get()
        )
        val manualSaved = harness.coordinator.confirmSaveNewAccount(manualTask, "手动回归账户").getOrThrow()
        assertEquals(1, harness.contextInvalidations.get())
        assertNotNull(manualSaved.id)

        // 2. 网页登录全过程检查：打开、交互、提取、验证期间均不触发 accountContextGeneration，且所有状态与日志不含敏感令牌
        val sensitiveToken = "2-998877-super_secret_web_oauth_token_do_not_leak"
        val observedStateStrings = mutableListOf<String>()
        val browserTask = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(browserExt.manifest.id, "browser_token_cookie")
        )
        observedStateStrings += harness.coordinator.state.value.toString()
        val browserReady = harness.coordinator.state.value as LoginExecutionState.BrowserReady
        val headerView = buildManualLoginHeaderPresentation(browserReady.contract)
        assertTrue(headerView.localHandlingNotice.contains("独立临时 WebView"))

        assertTrue(harness.coordinator.beginBrowserInteraction(browserTask))
        val interacting = harness.awaitState<LoginExecutionState.BrowserInteracting>()
        observedStateStrings += interacting.toString()

        // 检查磁盘上的待清理 Profile 账本文件仅含随机 ft_login_ephemeral_ 名称，不含域名或 Cookie
        val ledgerContent = harness.profileLedgerDir.walkTopDown()
            .filter { it.isFile }
            .joinToString("\n") { it.readText(StandardCharsets.UTF_8) }
        assertTrue(ledgerContent.contains(interacting.profileName))
        assertFalse(ledgerContent.contains("example.com"))
        assertFalse(ledgerContent.contains(sensitiveToken))

        requireNotNull(harness.profileManager.sessionByProfile(interacting.profileName))
            .cookiesByUrl["https://example.com/"] = "session_oauth_token=$sensitiveToken; extra_secret=hidden_val"
        assertTrue(harness.coordinator.completeBrowserCredentialCapture(browserTask))
        val awaiting = harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
        observedStateStrings += awaiting.toString()
        assertEquals("仅完成网页提取与核验尚未确认保存时不得刷新账户上下文", 1, harness.contextInvalidations.get())

        val browserSaved = harness.coordinator.confirmSaveNewAccount(browserTask, "网页安全测试账户").getOrThrow()
        val completed = harness.coordinator.state.value as LoginExecutionState.Completed
        observedStateStrings += completed.toString()
        val completionView = buildManualLoginCompletionPresentation(
            contract = completed.contract,
            savedAccount = browserSaved,
            outcomeKind = completed.outcomeKind
        )
        assertEquals("凭据已验证并保存", completionView.title)
        assertEquals(2, harness.contextInvalidations.get())

        val allDiagnostics = (observedStateStrings + harness.gatewayLogs).joinToString("\n")
        assertFalse("状态或日志不得泄露会话令牌", allDiagnostics.contains(sensitiveToken))
        assertFalse("状态或日志不得泄露未声明 Cookie 值", allDiagnostics.contains("hidden_val"))
    }

    // 场景 25：独立打包的 SoundCloud 2026.12.10.2 扩展包契约与网页登录闭环兼容性校验
    @Test
    fun packagedSoundCloud202612102ArchiveSupportsBrowserAndManualLoginIntoUnifiedAccount() = withHarness { harness ->
        val packageFile = File("C:/Users/Chenq/FlowtoneExtensions/soundcloud/dist/SoundCloud-2026.12.10.2.flowtone")
        assertTrue("SoundCloud 2026.12.10.2 安装包应已生成：${packageFile.path}", packageFile.isFile)

        val unpackDir = Files.createTempDirectory(harness.rootDir.toPath(), "sc-unpack-").toFile()
        val prepared = ExtensionPackageArchive.validateArchive(packageFile, unpackDir)
        assertEquals("soundcloud.music", prepared.descriptor.identity.id)
        assertEquals("2026.12.10.2", prepared.descriptor.manifest.version)

        val preview = ExtensionInstallPreviewBuilder.fromDescriptor(prepared.descriptor)
        assertEquals(2, preview.loginMethods.size)
        val previewPresentations = buildExtensionLoginMethodPreviewPresentations(
            methods = preview.loginMethods,
            networkPermissions = preview.networkPermissions,
            configurationSchema = preview.configurationSchema
        )
        assertEquals(4, previewPresentations.first { it.label == "网页登录" }.securityBoundaryLines.size)

        val installedSc = packageFile.inputStream().use { input ->
            harness.installer.install(packageFile.name, input)
        }
        val scBrowserTask = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(installedSc.manifest.id, "browser_login")
        )
        assertTrue(harness.coordinator.beginBrowserInteraction(scBrowserTask))
        val scInteracting = harness.awaitState<LoginExecutionState.BrowserInteracting>()
        assertEquals("https://soundcloud.com/signin", scInteracting.contract.execution.entryUrl)
        assertEquals("https://soundcloud.com/", scInteracting.contract.execution.captureUrl)

        val scToken = "2-295000-55667788-soundcloud_browser_session"
        requireNotNull(harness.profileManager.sessionByProfile(scInteracting.profileName))
            .cookiesByUrl["https://soundcloud.com/"] = "sc_anonymous_id=123; oauth_token=$scToken"

        assertTrue(harness.coordinator.completeBrowserCredentialCapture(scBrowserTask))
        val scConfirm = harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
        assertEquals("55667788", scConfirm.verifiedIdentity?.remoteAccountId)
        assertEquals("SoundCloud Web Listener", scConfirm.verifiedIdentity?.displayName)

        val scAccount = harness.coordinator.confirmSaveNewAccount(scBrowserTask, "SoundCloud 网页账户").getOrThrow()
        assertNull(scAccount.oauthBinding)
        harness.authorizeAccount(installedSc, "account_session", scAccount.id)

        val limiter = GlobalExtensionNetworkLimiter()
        limiter.tryAcquireInFlight()!!.also { it.acquireActive() }.use { admission ->
            harness.resolver.commit(
                admission = admission,
                extensionId = "soundcloud.music",
                installationInstanceId = requireNotNull(installedSc.installationInstanceId),
                requestId = "account_session",
                targetUrl = "https://api-v2.soundcloud.com/me"
            ).use { headers ->
                assertEquals("OAuth $scToken", headers.forTransport()["Authorization"])
            }
        }
    }

    private class FakeProfileSession(
        override val taskId: Long,
        override val profileName: String,
        private val cleanupStore: BrowserLoginProfileCleanupStore,
        private val onDestroyed: (String) -> Unit
    ) : BrowserLoginProfileSession {
        val cookiesByUrl = ConcurrentHashMap<String, String>()
        @Volatile
        private var destroyed = false

        override val isDestroyed: Boolean get() = destroyed

        override suspend fun readCookiesForUrl(captureUrl: String): String? {
            if (destroyed) return null
            return cookiesByUrl[captureUrl]
        }

        override suspend fun destroyAndDeleteProfile(): Boolean {
            if (destroyed) return false
            destroyed = true
            cookiesByUrl.clear()
            onDestroyed(profileName)
            cleanupStore.markCleaned(profileName)
            return true
        }
    }

    private class FakeBrowserLoginProfileManager(
        private val cleanupStore: BrowserLoginProfileCleanupStore,
        @Volatile var multiProfileSupported: Boolean = true
    ) : BrowserLoginProfileManager {
        val createdProfileNames = Collections.synchronizedList(mutableListOf<String>())
        val underlyingStoreProfiles = linkedSetOf("Default")
        private val sessions = ConcurrentHashMap<String, FakeProfileSession>()

        fun sessionByProfile(profileName: String): FakeProfileSession? = sessions[profileName]

        override fun isMultiProfileSupported(): Boolean = multiProfileSupported

        override suspend fun createIsolatedSession(taskId: Long): BrowserLoginProfileSession {
            if (!multiProfileSupported) throw BrowserMultiProfileUnsupportedException()
            val profileName = BrowserLoginProfileCleanupStore.generateEphemeralProfileName()
            cleanupStore.recordPendingCleanup(profileName)
            createdProfileNames += profileName
            underlyingStoreProfiles += profileName
            val session = FakeProfileSession(
                taskId = taskId,
                profileName = profileName,
                cleanupStore = cleanupStore,
                onDestroyed = { removed -> underlyingStoreProfiles.remove(removed) }
            )
            sessions[profileName] = session
            return session
        }

        override suspend fun reapStaleEphemeralProfiles(): Int {
            if (!multiProfileSupported) return 0
            val activeNames = sessions.values.filterNot { it.isDestroyed }.mapTo(hashSetOf()) { it.profileName }
            val candidates = (cleanupStore.pendingProfileNames() + underlyingStoreProfiles)
                .filter { name ->
                    BrowserLoginProfileCleanupStore.isOwnedEphemeralProfileName(name) &&
                        name !in activeNames
                }
            candidates.forEach { name ->
                underlyingStoreProfiles.remove(name)
                cleanupStore.markCleaned(name)
            }
            return candidates.size
        }
    }

    private class BrowserTestHarness(
        val rootDir: File,
        multiProfileSupported: Boolean
    ) : AutoCloseable {
        val installer = ExtensionPackageInstaller(File(rootDir, "extensions"))
        val configStore = ExtensionConfigStore(File(rootDir, "configs"))
        val grantStore = CredentialGrantStore(File(rootDir, "grants"))
        val sourceStore = CredentialSourceStore(File(rootDir, "sources"))
        val profileLedgerDir = File(rootDir, "browser-login-profiles")
        val cleanupStore = BrowserLoginProfileCleanupStore(profileLedgerDir)
        val profileManager = FakeBrowserLoginProfileManager(cleanupStore, multiProfileSupported)
        val contextInvalidations = AtomicInteger(0)
        val gatewayLogs = Collections.synchronizedList(mutableListOf<String>())
        @Volatile
        var identityGate: CompletableDeferred<Unit>? = null

        private val secretKey: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val secretStore = CredentialSecretStore(
            File(rootDir, "secrets"),
            object : CredentialSecretKeyProvider {
                override fun getExistingKey(): SecretKey = secretKey
                override fun getOrCreateKey(): SecretKey = secretKey
                override fun recreateKey(): SecretKey = secretKey
            }
        )
        val sourceRepository = CredentialSourceRepository(sourceStore, secretStore, grantStore)
        val grantRepository = CredentialGrantRepository(grantStore, sourceRepository)
        val resolver = CredentialRequestResolver(grantStore, sourceRepository) { extId ->
            installer.scan().firstOrNull { it.manifest.id == extId }
        }

        val gateway = ExtensionNetworkGateway(
            transport = { request: ExtensionHttpRequest, authorizeUrl ->
                authorizeUrl(request.url)
                when {
                    request.url == "https://auth.example.com/oauth2/token" -> {
                        jsonResponse(
                            200,
                            """
                                {
                                  "access_token": "oauth_initial_access_token",
                                  "refresh_token": "oauth_initial_refresh_token",
                                  "token_type": "Bearer",
                                  "expires_in": 3600
                                }
                            """.trimIndent()
                        )
                    }
                    request.url == "https://api.example.com/v1/me" -> {
                        identityGate?.await()
                        val auth = request.headers["Authorization"].orEmpty()
                        if (auth.startsWith("Bearer ") || auth.startsWith("OAuth ")) {
                            jsonResponse(
                                200,
                                """
                                    {
                                      "data": {
                                        "user": {
                                          "id": "user-7788",
                                          "display_name": "示例平台音乐迷",
                                          "avatar_url": "https://cdn.example.com/u7788.png"
                                        }
                                      }
                                    }
                                """.trimIndent()
                            )
                        } else {
                            jsonResponse(401, """{"error":"unauthorized"}""")
                        }
                    }
                    request.url == "https://api-v2.soundcloud.com/me" -> {
                        val auth = request.headers["Authorization"].orEmpty()
                        if (auth.startsWith("OAuth ")) {
                            jsonResponse(
                                200,
                                """
                                    {
                                      "id": 55667788,
                                      "username": "SoundCloud Web Listener",
                                      "avatar_url": "https://i1.sndcdn.com/avatars-55667788-large.jpg"
                                    }
                                """.trimIndent()
                            )
                        } else {
                            jsonResponse(401, """{"error":"invalid_oauth"}""")
                        }
                    }
                    else -> jsonResponse(404, """{"error":"not_found"}""")
                }
            },
            logger = { tag, msg -> gatewayLogs += "$tag:$msg" }
        )

        val tokenExchanger = OAuthTokenExchanger(gateway = gateway)
        val refreshCoordinator = OAuthRefreshCoordinator(
            grants = grantStore,
            sources = sourceRepository,
            tokenExchanger = tokenExchanger,
            currentInstalled = { extId -> installer.scan().firstOrNull { it.manifest.id == extId } },
            configStore = configStore
        )

        val coordinator = LoginExecutionCoordinator(
            sourceRepository = sourceRepository,
            installedExtensions = { installer.scan() },
            onAccountContextChanged = { contextInvalidations.incrementAndGet() },
            grantRepository = grantRepository,
            identityVerifier = StagedLoginIdentityVerifier(gateway = gateway),
            oauthCoordinator = OAuthAcquisitionCoordinator(),
            oauthTokenExchanger = tokenExchanger,
            configStore = configStore,
            browserProfileManager = profileManager,
            verificationDispatcher = Dispatchers.Unconfined
        )

        fun installRepoExtension(folderName: String): InstalledExtension {
            val dir = findRepoTestExtension(folderName)
            val bytes = zipDirectory(dir)
            return installer.install("$folderName.flowtone", ByteArrayInputStream(bytes))
        }

        fun authorizeAccount(
            installed: InstalledExtension,
            requestId: String,
            sourceId: String
        ) {
            val current = installer.scan().first { it.manifest.id == installed.manifest.id }
            val req = current.descriptor.credentialRequests.first { it.id == requestId }
            val contract = requireNotNull(CredentialRequestContractSnapshot.from(req))
            grantRepository.createOrReplace(
                installed = current,
                requestId = requestId,
                sourceId = sourceId,
                confirmedContract = contract,
                confirmedInstallInstanceId = requireNotNull(current.installationInstanceId),
                currentInstalled = { installer.scan().firstOrNull { it.manifest.id == installed.manifest.id } }
            )
        }

        inline fun <reified S : LoginExecutionState> awaitState(): S = runBlocking {
            withTimeout(5_000) {
                coordinator.state.first { it is S } as S
            }
        }

        override fun close() {
            coordinator.close()
            refreshCoordinator.close()
            rootDir.deleteRecursively()
        }
    }

    private fun withHarness(
        multiProfileSupported: Boolean = true,
        block: suspend (BrowserTestHarness) -> Unit
    ) {
        val tempDir = Files.createTempDirectory("flowtone-browser-6d-test").toFile()
        BrowserTestHarness(tempDir, multiProfileSupported).use { harness ->
            runBlocking { block(harness) }
        }
    }

    private fun assertManifestRejected(manifestJson: String) {
        val failed = runCatching {
            ExtensionManifestParser.parseNormalized(manifestJson)
        }.isFailure
        assertTrue("非法 browser Manifest 声明应当被解析器或校验器拒绝：\n$manifestJson", failed)
    }

    private fun browserManifestJson(
        entryUrl: String = "https://example.com/signin",
        allowedOriginsJson: String = """"https://example.com", "https://*.example.com"""",
        captureUrl: String = "https://example.com/",
        outputsJson: String = """{ "id": "token.access", "type": "token", "required": true }""",
        cookieMappingsJson: String = """{ "cookieName": "session_token", "outputFieldId": "token.access" }""",
        networkOriginsJson: String = """"https://example.com", "https://*.example.com", "https://api.example.com"""",
        extraExecutionFields: String = ""
    ): String = """
        {
          "formatVersion": 2,
          "id": "test.browser.contract",
          "name": "Browser Contract Test",
          "version": "1.0.0",
          "author": "Test",
          "entry": "main.js",
          "capabilities": [],
          "loginMethods": [
            {
              "id": "browser_login",
              "realm": "music.example.com",
              "platformName": "示例音乐平台 A",
              "label": "网页登录",
              "outputs": [
                $outputsJson
              ],
              "execution": {
                "kind": "browser",
                $extraExecutionFields
                "entryUrl": "$entryUrl",
                "allowedNavigationOrigins": [
                  $allowedOriginsJson
                ],
                "captureUrl": "$captureUrl",
                "cookieMappings": [
                  $cookieMappingsJson
                ]
              }
            }
          ],
          "permissions": {
            "network": {
              "origins": [
                $networkOriginsJson
              ]
            }
          }
        }
    """.trimIndent()

    companion object {
        private fun jsonResponse(statusCode: Int, jsonBody: String): ExtensionHttpResponse =
            ExtensionHttpResponse(
                statusCode = statusCode,
                headers = mapOf("Content-Type" to listOf("application/json")),
                body = jsonBody.toByteArray(StandardCharsets.UTF_8)
            )

        private fun parseQuery(encoded: String): Map<String, String> {
            if (encoded.isBlank()) return emptyMap()
            return encoded.split('&').associate { pair ->
                val parts = pair.split('=', limit = 2)
                URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            }
        }

        private fun zipSingleExtension(manifestJson: String): ByteArray {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifestJson.toByteArray(StandardCharsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("main.js"))
                zip.write("globalThis.flowtoneExtension = {};\n".toByteArray(StandardCharsets.UTF_8))
                zip.closeEntry()
            }
            return out.toByteArray()
        }

        private fun zipDirectory(directory: File): ByteArray {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                directory.walkTopDown()
                    .filter { it.isFile }
                    .forEach { file ->
                        val relative = file.relativeTo(directory).invariantSeparatorsPath
                        zip.putNextEntry(ZipEntry(relative))
                        zip.write(file.readBytes())
                        zip.closeEntry()
                    }
            }
            return out.toByteArray()
        }

        private fun findRepoRoot(): File {
            var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
            while (dir != null) {
                if (File(dir, "settings.gradle.kts").isFile && File(dir, "app/build.gradle.kts").isFile) {
                    return dir
                }
                dir = dir.parentFile
            }
            error("无法定位仓库根目录")
        }

        private fun findRepoTestExtension(name: String): File {
            val target = File(findRepoRoot(), "extensions/$name")
            check(target.isDirectory) { "未找到独立测试扩展目录：${target.path}" }
            return target
        }
    }
}
