package ink.tenqui.flowtone.data.online.oauth

import ink.tenqui.flowtone.data.online.configuration.ConfigurationValue
import ink.tenqui.flowtone.data.online.configuration.ExtensionConfigStore
import ink.tenqui.flowtone.data.online.credential.AccountExtensionAuthorizationState
import ink.tenqui.flowtone.data.online.credential.CredentialGrantRepository
import ink.tenqui.flowtone.data.online.credential.CredentialGrantStore
import ink.tenqui.flowtone.data.online.credential.CredentialRequestContractSnapshot
import ink.tenqui.flowtone.data.online.credential.CredentialRequestResolver
import ink.tenqui.flowtone.data.online.credential.CredentialResolutionError
import ink.tenqui.flowtone.data.online.credential.CredentialResolutionException
import ink.tenqui.flowtone.data.online.credential.CredentialSecretKeyProvider
import ink.tenqui.flowtone.data.online.credential.CredentialSecretReadResult
import ink.tenqui.flowtone.data.online.credential.CredentialSecretStore
import ink.tenqui.flowtone.data.online.credential.CredentialSourceRepository
import ink.tenqui.flowtone.data.online.credential.CredentialSourceStore
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginExecutionSpec
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodCatalog
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodIdentity
import ink.tenqui.flowtone.data.online.credential.NamedSecretField
import ink.tenqui.flowtone.data.online.credential.NamedSecretType
import ink.tenqui.flowtone.data.online.credential.OAuthClientIdSource
import ink.tenqui.flowtone.data.online.credential.OAuthRefreshHealthState
import ink.tenqui.flowtone.data.online.login.LoginExecutionCoordinator
import ink.tenqui.flowtone.data.online.login.LoginExecutionState
import ink.tenqui.flowtone.data.online.login.LoginFailureReason
import ink.tenqui.flowtone.data.online.login.OAuthStepFailureKind
import ink.tenqui.flowtone.data.online.login.StagedLoginIdentityVerifier
import ink.tenqui.flowtone.data.online.network.ExtensionHttpMethod
import ink.tenqui.flowtone.data.online.network.ExtensionHttpRequest
import ink.tenqui.flowtone.data.online.network.ExtensionHttpResponse
import ink.tenqui.flowtone.data.online.network.ExtensionHttpTransport
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkClient
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkGateway
import ink.tenqui.flowtone.data.online.network.GlobalExtensionNetworkLimiter
import ink.tenqui.flowtone.data.online.packageformat.ExtensionManifestParser
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageInstaller
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.ui.screens.CredentialHomeAccountItem
import ink.tenqui.flowtone.ui.screens.credentialAccountHomeSubtitle
import ink.tenqui.flowtone.ui.screens.credentialGrantStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.xml.parsers.DocumentBuilderFactory

class OAuthLoginAndRefreshTest {

    // 场景 1：OAuth 契约解析及旧契约兼容（含 config_field Client ID、禁止 clientSecret 及 Secret 配置引用）
    @Test
    fun oauthContractParsingAndLegacyCompatibility() = withHarness { harness ->
        val oauthDemo = harness.installRepoExtension("login-oauth-demo")
        val manualDemo = harness.installRepoExtension("login-manual-demo")
        val legacyAlpha = harness.installRepoExtension("login-discovery-alpha")

        val oauthMethods = oauthDemo.descriptor.loginMethods.associateBy { it.id }
        val refreshMethod = oauthMethods.getValue("oauth_pkce_with_refresh")
        val noRefreshMethod = oauthMethods.getValue("oauth_pkce_no_refresh")
        assertTrue(refreshMethod.execution is ExtensionLoginExecutionSpec.OAuthPkce)
        assertTrue(
            (noRefreshMethod.execution as ExtensionLoginExecutionSpec.OAuthPkce).clientId is
                OAuthClientIdSource.FromConfiguration
        )

        val platforms = ExtensionLoginMethodCatalog.aggregatePlatforms(harness.installer.scan())
        val examplePlatform = platforms.single { it.realm == "music.example.com" }
        val methodsByExtAndId = examplePlatform.methods.associateBy {
            "${it.identity.extensionId}:${it.identity.loginMethodId}"
        }
        assertTrue(methodsByExtAndId.getValue("${oauthDemo.manifest.id}:oauth_pkce_with_refresh").executionAvailable)
        assertTrue(methodsByExtAndId.getValue("${oauthDemo.manifest.id}:oauth_pkce_no_refresh").executionAvailable)
        assertTrue(methodsByExtAndId.getValue("${manualDemo.manifest.id}:manual_cookie_header").executionAvailable)
        assertFalse(methodsByExtAndId.getValue("${legacyAlpha.manifest.id}:oauth").executionAvailable)
        assertFalse(methodsByExtAndId.getValue("${legacyAlpha.manifest.id}:cookie").executionAvailable)

        // 严禁在公开扩展 Manifest 中打包固定 clientSecret
        val withClientSecret = oauthManifestJson(
            extraExecutionFields = """"clientSecret": "leaked-static-secret","""
        )
        assertManifestRejected(withClientSecret)

        // 严禁 clientId 引用 secret 类型的配置字段
        val referencingSecretConfig = oauthManifestJson(
            configurationBlock = """
                "configuration": {
                  "fields": [
                    { "id": "secret_cid", "type": "secret", "label": "私有密钥" }
                  ]
                },
            """.trimIndent(),
            clientIdJson = """{ "kind": "config_field", "fieldId": "secret_cid" }"""
        )
        assertManifestRejected(referencingSecretConfig)
    }

    // 场景 2：HTTPS Origin 与安全关键参数校验
    @Test
    fun httpsOriginAndSecurityCriticalParameterValidation() {
        // 非 HTTPS 端点拒绝
        assertManifestRejected(
            oauthManifestJson(authEndpoint = "http://auth.example.com/oauth2/authorize")
        )
        // 未纳入 permissions.network.origins 的端点拒绝
        assertManifestRejected(
            oauthManifestJson(tokenEndpoint = "https://unlisted.example.com/oauth2/token")
        )
        // 端点携带查询参数企图走私参数时拒绝
        assertManifestRejected(
            oauthManifestJson(authEndpoint = "https://auth.example.com/oauth2/authorize?response_type=token")
        )
        // 非法回调地址拒绝
        assertManifestRejected(
            oauthManifestJson(redirectUri = "https://evil.example.com/callback")
        )
        // 额外参数企图覆盖安全关键字段或注入固定密钥时全部拒绝
        val forbiddenKeys = listOf(
            "state",
            "code_challenge",
            "code_challenge_method",
            "redirect_uri",
            "response_type",
            "client_id",
            "client_secret",
            "grant_type",
            "code",
            "code_verifier",
            "refresh_token",
            "password"
        )
        for (forbiddenKey in forbiddenKeys) {
            assertManifestRejected(
                oauthManifestJson(
                    extraAuthParamsJson = """"$forbiddenKey": "override_attempt""""
                )
            )
            assertManifestRejected(
                oauthManifestJson(
                    extraTokenParamsJson = """"$forbiddenKey": "override_attempt""""
                )
            )
        }
    }

    // 场景 3 & 8：PKCE S256 生成与标准 application/x-www-form-urlencoded Token 交换
    @Test
    fun pkceS256GenerationAndStandardFormUrlEncodedTokenExchange() = withHarness { harness ->
        val oauthExt = harness.installRepoExtension("login-oauth-demo")
        var capturedAuthUrl: String? = null
        var capturedTokenForm: Map<String, String>? = null
        var capturedTokenHeaders: Map<String, String>? = null

        harness.transportRoutes["https://auth.example.com/oauth2/token"] = { req ->
            assertEquals(ExtensionHttpMethod.Post, req.method)
            assertNull(req.credentialRequestId)
            capturedTokenHeaders = req.headers
            capturedTokenForm = parseFormBody(req.body)
            jsonResponse(
                200,
                """{"access_token":"at_pkce_01","refresh_token":"rt_pkce_01","token_type":"Bearer","expires_in":3600}"""
            )
        }
        harness.transportRoutes["https://api.example.com/v1/me"] = { req ->
            assertEquals("Bearer at_pkce_01", req.headers["Authorization"])
            jsonResponse(200, """{"data":{"user":{"id":"u_pkce_1","display_name":"PKCE 用户"}}}""")
        }

        val taskId = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(oauthExt.manifest.id, "oauth_pkce_with_refresh")
        )
        assertTrue(harness.coordinator.state.value is LoginExecutionState.OAuthReadyToAuthorize)
        assertTrue(
            harness.coordinator.beginOAuthBrowserAuthorization(taskId) { url ->
                capturedAuthUrl = url
                true
            }
        )
        assertTrue(harness.coordinator.state.value is LoginExecutionState.AwaitingBrowserCallback)

        val authUri = URI(requireNotNull(capturedAuthUrl))
        assertEquals("https", authUri.scheme)
        assertEquals("auth.example.com", authUri.host)
        assertEquals("/oauth2/authorize", authUri.path)
        val authQuery = parseFormString(authUri.rawQuery)
        assertEquals("code", authQuery["response_type"])
        assertEquals("flowtone-demo-public-client", authQuery["client_id"])
        assertEquals(FlowtoneOAuthRedirectUris.Primary, authQuery["redirect_uri"])
        assertEquals("S256", authQuery["code_challenge_method"])
        assertEquals("profile.read library.read", authQuery["scope"])
        assertEquals("consent", authQuery["prompt"])
        val state = requireNotNull(authQuery["state"])
        val challenge = requireNotNull(authQuery["code_challenge"])
        assertTrue(state.length >= 43)
        assertTrue(challenge.length >= 43)

        assertTrue(
            harness.coordinator.onOAuthRedirectUriReceived(
                "ink.tenqui.flowtone:/oauth/callback?code=auth_code_123&state=$state"
            )
        )
        val awaitingSave = harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
        assertEquals("u_pkce_1", awaitingSave.verifiedIdentity?.remoteAccountId)

        val form = requireNotNull(capturedTokenForm)
        assertEquals("authorization_code", form["grant_type"])
        assertEquals("auth_code_123", form["code"])
        assertEquals("flowtone-demo-public-client", form["client_id"])
        assertEquals(FlowtoneOAuthRedirectUris.Primary, form["redirect_uri"])
        val verifier = requireNotNull(form["code_verifier"])
        assertEquals(challenge, OAuthAcquisitionCoordinator.pkceS256Challenge(verifier))
        assertEquals(
            "application/x-www-form-urlencoded;charset=UTF-8",
            capturedTokenHeaders?.get("Content-Type")
        )
    }

    // 场景 4 & 5：state 及回调 URI 校验、正常回调、错误回调与回调重放防护
    @Test
    fun callbackUriStateValidationErrorHandlingAndReplayProtection() = withHarness { harness ->
        val oauthExt = harness.installRepoExtension("login-oauth-demo")
        val tokenExchangeCount = AtomicInteger(0)
        harness.transportRoutes["https://auth.example.com/oauth2/token"] = {
            tokenExchangeCount.incrementAndGet()
            jsonResponse(200, """{"access_token":"at_cb_1","token_type":"Bearer","expires_in":1800}""")
        }
        harness.transportRoutes["https://api.example.com/v1/me"] = {
            jsonResponse(200, """{"data":{"user":{"id":"u_cb_1","display_name":"Callback User"}}}""")
        }

        // 无活跃会话时安全拒绝外部回调
        assertFalse(
            harness.coordinator.onOAuthRedirectUriReceived(
                "ink.tenqui.flowtone:/oauth/callback?code=orphan&state=none"
            )
        )

        // 错误回调：access_denied
        val deniedTask = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(oauthExt.manifest.id, "oauth_pkce_with_refresh")
        )
        var deniedState = ""
        assertTrue(
            harness.coordinator.beginOAuthBrowserAuthorization(deniedTask) { url ->
                deniedState = parseFormString(URI(url).rawQuery).getValue("state")
                true
            }
        )
        assertTrue(
            harness.coordinator.onOAuthRedirectUriReceived(
                "ink.tenqui.flowtone:/oauth/callback?error=access_denied&state=$deniedState"
            )
        )
        val deniedFailed = harness.coordinator.state.value as LoginExecutionState.OAuthExchangeFailed
        assertEquals(OAuthStepFailureKind.AccessDenied, deniedFailed.failureKind)

        // 用户点击“重新打开浏览器”发起新会话；验证伪造回调不破坏在途真实会话，且真实回调不可重放
        var validState = ""
        assertTrue(
            harness.coordinator.beginOAuthBrowserAuthorization(deniedTask) { url ->
                validState = parseFormString(URI(url).rawQuery).getValue("state")
                true
            }
        )
        assertNotEquals(deniedState, validState)

        // 伪造 scheme / host / path / fragment / 重复参数 / 错误 state 均被拒绝且保留当前等待会话
        assertFalse(harness.coordinator.onOAuthRedirectUriReceived("https://example.com/oauth/callback?code=1&state=$validState"))
        assertFalse(harness.coordinator.onOAuthRedirectUriReceived("ink.tenqui.flowtone://oauth/callback?code=1&state=$validState"))
        assertFalse(harness.coordinator.onOAuthRedirectUriReceived("ink.tenqui.flowtone:/other?code=1&state=$validState"))
        assertFalse(harness.coordinator.onOAuthRedirectUriReceived("ink.tenqui.flowtone:/oauth/callback?code=1&state=$validState#frag"))
        assertFalse(harness.coordinator.onOAuthRedirectUriReceived("ink.tenqui.flowtone:/oauth/callback?code=1&code=2&state=$validState"))
        assertFalse(harness.coordinator.onOAuthRedirectUriReceived("ink.tenqui.flowtone:/oauth/callback?code=1&state=wrong_state"))
        assertTrue(harness.coordinator.state.value is LoginExecutionState.AwaitingBrowserCallback)

        val validCallback = "ink.tenqui.flowtone:/oauth/callback?code=good_code&state=$validState"
        assertTrue(harness.coordinator.onOAuthRedirectUriReceived(validCallback))
        harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
        assertEquals(1, tokenExchangeCount.get())

        // 重放完全相同的回调 URI 必须被拒绝，不触发第二次 Token 交换
        assertFalse(harness.coordinator.onOAuthRedirectUriReceived(validCallback))
        assertEquals(1, tokenExchangeCount.get())
    }

    // 场景 6 & 7：会话取消、超时、进程重启隔离，以及扩展更新/卸载后的回调拒绝
    @Test
    fun sessionCancellationTimeoutProcessRestartAndExtensionLifecycleInvalidation() = withHarness { harness ->
        val oauthExt = harness.installRepoExtension("login-oauth-demo")
        val method = ExtensionLoginMethodIdentity(oauthExt.manifest.id, "oauth_pkce_with_refresh")

        // 1. 用户主动取消后，旧浏览器回调被拒绝
        val cancelTask = harness.coordinator.startLogin(method)
        var cancelledState = ""
        harness.coordinator.beginOAuthBrowserAuthorization(cancelTask) { url ->
            cancelledState = parseFormString(URI(url).rawQuery).getValue("state")
            true
        }
        assertTrue(harness.coordinator.cancel(cancelTask))
        assertFalse(
            harness.coordinator.onOAuthRedirectUriReceived(
                "ink.tenqui.flowtone:/oauth/callback?code=late_code&state=$cancelledState"
            )
        )

        // 2. 会话超时（> 5 分钟）后收到回调安全失败
        val expireTask = harness.coordinator.startLogin(method)
        var expireState = ""
        harness.coordinator.beginOAuthBrowserAuthorization(expireTask) { url ->
            expireState = parseFormString(URI(url).rawQuery).getValue("state")
            true
        }
        harness.clockMillis.addAndGet(6 * 60_000L)
        assertTrue(
            harness.coordinator.onOAuthRedirectUriReceived(
                "ink.tenqui.flowtone:/oauth/callback?code=expired_code&state=$expireState"
            )
        )
        val expiredResult = harness.coordinator.state.value as LoginExecutionState.OAuthExchangeFailed
        assertEquals(OAuthStepFailureKind.SessionExpired, expiredResult.failureKind)

        // 3. 模拟进程被杀死重启：新协调器实例不持久化 state / PKCE verifier，旧回调安全拒绝
        val preKillTask = harness.coordinator.startLogin(method)
        var preKillState = ""
        harness.coordinator.beginOAuthBrowserAuthorization(preKillTask) { url ->
            preKillState = parseFormString(URI(url).rawQuery).getValue("state")
            true
        }
        val restartedCoordinator = harness.newCoordinatorInstance()
        try {
            assertEquals(LoginExecutionState.Idle, restartedCoordinator.state.value)
            assertFalse(
                restartedCoordinator.onOAuthRedirectUriReceived(
                    "ink.tenqui.flowtone:/oauth/callback?code=after_kill&state=$preKillState"
                )
            )
        } finally {
            restartedCoordinator.close()
        }

        // 4. 扩展在等待浏览器回调期间更新版本或卸载：立即拒绝回调且不发起 Token 交换
        val tokenCalled = AtomicInteger(0)
        harness.transportRoutes["https://auth.example.com/oauth2/token"] = {
            tokenCalled.incrementAndGet()
            jsonResponse(200, """{"access_token":"at_never","token_type":"Bearer"}""")
        }
        val updateTask = harness.coordinator.startLogin(method)
        var updateState = ""
        harness.coordinator.beginOAuthBrowserAuthorization(updateTask) { url ->
            updateState = parseFormString(URI(url).rawQuery).getValue("state")
            true
        }
        // 原地更新扩展版本
        val updatedManifest = File(findRepoTestExtension("login-oauth-demo"), "manifest.json")
            .readText()
            .replace(""""version": "0.1.0"""", """"version": "0.2.0"""")
        harness.installPackagedExtension("login-oauth-demo-v2.flowtone", updatedManifest)
        assertFalse(
            harness.coordinator.onOAuthRedirectUriReceived(
                "ink.tenqui.flowtone:/oauth/callback?code=after_update&state=$updateState"
            )
        )
        val failedAfterUpdate = harness.coordinator.state.value as LoginExecutionState.Failed
        assertEquals(LoginFailureReason.ExtensionChanged, failedAfterUpdate.reason)
        assertEquals(0, tokenCalled.get())

        // 卸载后同样拒绝回调
        val uninstallTask = harness.coordinator.startLogin(method)
        var uninstallState = ""
        harness.coordinator.beginOAuthBrowserAuthorization(uninstallTask) { url ->
            uninstallState = parseFormString(URI(url).rawQuery).getValue("state")
            true
        }
        assertTrue(harness.installer.uninstall(oauthExt.manifest.id))
        harness.coordinator.onExtensionRemoved(oauthExt.manifest.id)
        assertFalse(
            harness.coordinator.onOAuthRedirectUriReceived(
                "ink.tenqui.flowtone:/oauth/callback?code=after_uninstall&state=$uninstallState"
            )
        )
        assertEquals(0, tokenCalled.get())
    }

    // 场景 9：Token 响应异常（重定向/错误状态/非法 JSON/非法有效期/不支持的 token_type）与敏感日志脱敏
    @Test
    fun tokenResponseValidationAndSensitiveLogRedaction() = withHarness { harness ->
        val oauthExt = harness.installRepoExtension("login-oauth-demo")
        val method = ExtensionLoginMethodIdentity(oauthExt.manifest.id, "oauth_pkce_with_refresh")
        val secretCode = "super_secret_auth_code_999"
        val secretAccess = "super_secret_access_token_999"
        val secretRefresh = "super_secret_refresh_token_999"

        val malformedPayloads = listOf(
            302 to """{"Location":"https://evil.example.com"}""",
            400 to """{"error":"invalid_grant","error_description":"echo $secretCode $secretRefresh"}""",
            200 to """not-a-json-object""",
            200 to """{"access_token":"$secretAccess","token_type":"MAC","expires_in":3600}""",
            200 to """{"access_token":"$secretAccess","token_type":"Bearer","expires_in":0}""",
            200 to """{"access_token":"$secretAccess","token_type":"Bearer","expires_in":"forever"}""",
            200 to """{"token_type":"Bearer","expires_in":3600}"""
        )

        for ((status, payload) in malformedPayloads) {
            harness.transportRoutes["https://auth.example.com/oauth2/token"] = {
                val headers = if (status == 302) {
                    mapOf("Location" to listOf("https://auth.example.com/redirected"))
                } else {
                    emptyMap()
                }
                ExtensionHttpResponse(status, headers, payload.toByteArray(StandardCharsets.UTF_8))
            }
            val taskId = harness.coordinator.startLogin(method)
            var state = ""
            harness.coordinator.beginOAuthBrowserAuthorization(taskId) { url ->
                state = parseFormString(URI(url).rawQuery).getValue("state")
                true
            }
            assertTrue(
                harness.coordinator.onOAuthRedirectUriReceived(
                    "ink.tenqui.flowtone:/oauth/callback?code=$secretCode&state=$state"
                )
            )
            val failed = harness.awaitState<LoginExecutionState.OAuthExchangeFailed>()
            assertFalse(failed.userMessage.contains(secretCode))
            assertFalse(failed.userMessage.contains(secretAccess))
            assertFalse(failed.userMessage.contains(secretRefresh))
            assertFalse(failed.toString().contains(secretAccess))
        }

        val combinedLogs = harness.gatewayLogs.joinToString("\n")
        assertFalse(combinedLogs.contains(secretCode))
        assertFalse(combinedLogs.contains(secretAccess))
        assertFalse(combinedLogs.contains(secretRefresh))
    }

    // 场景 10：不包含 Refresh Token 的登录（含扩展配置 Client ID、未知有效期不视为永久有效、已知过期后要求重登）
    @Test
    fun loginWithoutRefreshTokenAndUnknownExpiryHandling() = withHarness { harness ->
        val oauthExt = harness.installRepoExtension("login-oauth-demo")
        // 通过非敏感配置设置公共 Client ID
        harness.configStore.save(
            oauthExt.manifest.id,
            oauthExt.descriptor.configurationSchema,
            mapOf("public_client_id" to ConfigurationValue.StringValue("custom-public-cid-42"))
        )

        var usedClientId: String? = null
        harness.transportRoutes["https://auth.example.com/oauth2/token"] = { req ->
            val form = parseFormBody(req.body)
            usedClientId = form["client_id"]
            // 第一次不返回 expires_in，也不返回 refresh_token
            jsonResponse(200, """{"access_token":"at_single_unknown_exp","token_type":"Bearer"}""")
        }
        harness.transportRoutes["https://api.example.com/v1/me"] = {
            jsonResponse(200, """{"data":{"user":{"id":"u_norefresh_1","display_name":"NoRefresh User"}}}""")
        }

        val savedUnknownExp = harness.completeOAuthNewAccountLogin(
            extensionId = oauthExt.manifest.id,
            loginMethodId = "oauth_pkce_no_refresh",
            accountLabel = "无刷新未知过期账户"
        )
        assertEquals("custom-public-cid-42", usedClientId)
        assertNotNull(savedUnknownExp.oauthBinding)
        assertFalse(savedUnknownExp.oauthBinding!!.refreshable)
        // 未知有效期必须为 null，绝不能伪造为 Long.MAX_VALUE
        assertNull(savedUnknownExp.oauthBinding!!.accessTokenExpiresAtEpochMillis)

        // 第二次：带明确 expires_in=60 且无 Refresh Token；过期后拒绝注入并提示需要重新登录
        harness.transportRoutes["https://auth.example.com/oauth2/token"] = {
            jsonResponse(200, """{"access_token":"at_single_60s","token_type":"Bearer","expires_in":60}""")
        }
        harness.transportRoutes["https://api.example.com/v1/me"] = {
            jsonResponse(200, """{"data":{"user":{"id":"u_norefresh_2","display_name":"Expiring User"}}}""")
        }
        val savedExpiring = harness.completeOAuthNewAccountLogin(
            extensionId = oauthExt.manifest.id,
            loginMethodId = "oauth_pkce_no_refresh",
            accountLabel = "单次限时账户"
        )
        val requestDef = oauthExt.descriptor.credentialRequests.single()
        harness.authorizeAccount(oauthExt, requestDef.id, savedExpiring.id)

        harness.transportRoutes["https://api.example.com/v1/library"] = { req ->
            jsonResponse(200, """{"auth":"${req.headers["Authorization"]}"}""")
        }
        val client = harness.createExtensionBusinessClient(oauthExt)
        val okResp = runBlocking {
            client.execute(
                ExtensionHttpRequest(
                    method = ExtensionHttpMethod.Get,
                    url = "https://api.example.com/v1/library",
                    credentialRequestId = requestDef.id
                )
            )
        }
        assertTrue(String(okResp.body, StandardCharsets.UTF_8).contains("Bearer at_single_60s"))

        // 推进时钟超过 60 秒：无 Refresh Token 的账户必须失效并表达需要重新登录
        harness.clockMillis.addAndGet(61_000L)
        assertTrue(harness.sourceRepository.isOAuthReauthRequired(savedExpiring))
        val evaluation = harness.grantRepository.evaluate(oauthExt, requestDef.id)
        assertTrue(evaluation.reauthRequired)
        assertTrue(credentialGrantStatus(evaluation).contains("登录已过期"))

        try {
            runBlocking {
                client.execute(
                    ExtensionHttpRequest(
                        method = ExtensionHttpMethod.Get,
                        url = "https://api.example.com/v1/library",
                        credentialRequestId = requestDef.id
                    )
                )
            }
            fail("已过期且不可刷新的 OAuth 令牌不能继续发送认证请求")
        } catch (expected: CredentialResolutionException) {
            assertEquals(CredentialResolutionError.CREDENTIAL_UNAVAILABLE, expected.code)
        }
    }

    // 场景 11、12 & 13：身份验证与账户保存复用（不自动创建 Grant）、同一账户重新登录更新、多账户严格隔离
    @Test
    fun identityVerificationSaveReuseReloginUpdateAndMultiAccountIsolation() = withHarness { harness ->
        val oauthExt = harness.installRepoExtension("login-oauth-demo")
        val musicExtA = harness.installMusicConsumerExtension("music.consumer.alpha", "音乐扩展 Alpha")
        val musicExtB = harness.installMusicConsumerExtension("music.consumer.beta", "音乐扩展 Beta")

        // 登录账户 1（user_101）
        harness.stubOAuthAndIdentity(
            accessToken = "at_u101_v1",
            refreshToken = "rt_u101_v1",
            expiresIn = 120,
            remoteUserId = "user_101",
            displayName = "Alice"
        )
        val account1 = harness.completeOAuthNewAccountLogin(
            extensionId = oauthExt.manifest.id,
            loginMethodId = "oauth_pkce_with_refresh",
            accountLabel = "Alice 主账户"
        )
        // 登录成功不自动创建任何 CredentialGrant
        assertTrue(harness.grantStore.allGrants().isEmpty())
        assertEquals("named-v1", account1.oauthBinding?.secretGeneration)

        // 登录账户 2（user_202）
        harness.stubOAuthAndIdentity(
            accessToken = "at_u202_v1",
            refreshToken = "rt_u202_v1",
            expiresIn = 3600,
            remoteUserId = "user_202",
            displayName = "Bob"
        )
        val account2 = harness.completeOAuthNewAccountLogin(
            extensionId = oauthExt.manifest.id,
            loginMethodId = "oauth_pkce_with_refresh",
            accountLabel = "Bob 独立账户"
        )
        assertNotEquals(account1.id, account2.id)

        // 显式将 Alpha 授权给账户 1，将 Beta 授权给账户 2
        harness.authorizeAccount(musicExtA, "api_bearer", account1.id)
        harness.authorizeAccount(musicExtB, "api_bearer", account2.id)

        // 同一远程账户 user_101 重新通过 OAuth 登录并选择更新已有账户
        harness.stubOAuthAndIdentity(
            accessToken = "at_u101_v2",
            refreshToken = "rt_u101_v2",
            expiresIn = 3600,
            remoteUserId = "user_101",
            displayName = "Alice Updated"
        )
        val taskId = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(oauthExt.manifest.id, "oauth_pkce_with_refresh")
        )
        var state = ""
        harness.coordinator.beginOAuthBrowserAuthorization(taskId) { url ->
            state = parseFormString(URI(url).rawQuery).getValue("state")
            true
        }
        assertTrue(
            harness.coordinator.onOAuthRedirectUriReceived(
                "ink.tenqui.flowtone:/oauth/callback?code=relogin_code&state=$state"
            )
        )
        val confirmState = harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
        assertEquals(1, confirmState.matchedAccounts.size)
        assertEquals(account1.id, confirmState.matchedAccounts.single().source.id)

        val updatedAccount1 = harness.coordinator.confirmUpdateExistingAccount(taskId, account1.id).getOrThrow()
        assertEquals(account1.id, updatedAccount1.id)
        assertEquals("Alice 主账户", updatedAccount1.label)
        assertTrue(updatedAccount1.oauthBinding!!.secretGeneration.startsWith("gen-"))

        // 验证 Alpha 既有授权保留且读取新令牌，而账户 2（Beta）完全不受影响
        val seenAuthByExt = Collections.synchronizedMap(mutableMapOf<String, String>())
        harness.transportRoutes["https://api.example.com/v1/feed"] = { req ->
            seenAuthByExt[req.headers["X-Ext"].orEmpty()] = req.headers["Authorization"].orEmpty()
            jsonResponse(200, """{"ok":true}""")
        }
        runBlocking {
            harness.createExtensionBusinessClient(musicExtA).execute(
                ExtensionHttpRequest(
                    method = ExtensionHttpMethod.Get,
                    url = "https://api.example.com/v1/feed",
                    headers = mapOf("X-Ext" to "alpha"),
                    credentialRequestId = "api_bearer"
                )
            )
            harness.createExtensionBusinessClient(musicExtB).execute(
                ExtensionHttpRequest(
                    method = ExtensionHttpMethod.Get,
                    url = "https://api.example.com/v1/feed",
                    headers = mapOf("X-Ext" to "beta"),
                    credentialRequestId = "api_bearer"
                )
            )
        }
        assertEquals("Bearer at_u101_v2", seenAuthByExt["alpha"])
        assertEquals("Bearer at_u202_v1", seenAuthByExt["beta"])
    }

    // 场景 14、15、16 & 23：并发 single-flight 刷新合并、Refresh Token 轮换、未返回新 Refresh Token 保留旧令牌、刷新不影响播放代际
    @Test
    fun concurrentSingleFlightRefreshTokenRotationPreservationAndAccountContextIsolation() = withHarness(
        limiter = GlobalExtensionNetworkLimiter(maxActiveRequests = 2, maxInFlightRequests = 8)
    ) { harness ->
        val oauthExt = harness.installRepoExtension("login-oauth-demo")
        val musicExt = harness.installMusicConsumerExtension("music.consumer.player", "音乐播放扩展")

        harness.stubOAuthAndIdentity(
            accessToken = "at_initial",
            refreshToken = "rt_gen_1",
            expiresIn = 120,
            remoteUserId = "u_refresh_1",
            displayName = "Refresh User"
        )
        val account = harness.completeOAuthNewAccountLogin(
            extensionId = oauthExt.manifest.id,
            loginMethodId = "oauth_pkce_with_refresh",
            accountLabel = "自动刷新账户"
        )
        harness.authorizeAccount(musicExt, "api_bearer", account.id)
        val generationAfterLogin = harness.accountContextGeneration.get()

        // 推进时钟至临近过期窗口（120s 有效期，提前 40s 进入刷新窗口 -> +90s 已需按需刷新）
        harness.clockMillis.addAndGet(90_000L)

        val refreshRequests = AtomicInteger(0)
        val usedRefreshTokens = Collections.synchronizedList(mutableListOf<String>())
        val refreshEntered = CountDownLatch(1)
        val allowRefreshReturn = CountDownLatch(1)

        // 第一次刷新：8 个并发业务请求（填满 maxInFlightRequests=8）同时触发，必须合并为单次刷新且不死锁，并完成 Refresh Token 轮换
        harness.transportRoutes["https://auth.example.com/oauth2/token"] = { req ->
            val form = parseFormBody(req.body)
            assertEquals("refresh_token", form["grant_type"])
            assertEquals("flowtone-demo-public-client", form["client_id"])
            usedRefreshTokens += form.getValue("refresh_token")
            refreshRequests.incrementAndGet()
            refreshEntered.countDown()
            assertTrue(allowRefreshReturn.await(5, TimeUnit.SECONDS))
            jsonResponse(
                200,
                """{"access_token":"at_refreshed_1","refresh_token":"rt_gen_2","token_type":"Bearer","expires_in":120}"""
            )
        }
        val businessAuthHeaders = Collections.synchronizedList(mutableListOf<String>())
        harness.transportRoutes["https://api.example.com/v1/tracks"] = { req ->
            businessAuthHeaders += req.headers["Authorization"].orEmpty()
            jsonResponse(200, """{"items":[]}""")
        }

        val client = harness.createExtensionBusinessClient(musicExt)
        runBlocking {
            val jobs = (1..8).map { index ->
                async(Dispatchers.IO) {
                    if (index == 2) {
                        assertTrue(refreshEntered.await(5, TimeUnit.SECONDS))
                        allowRefreshReturn.countDown()
                    }
                    client.execute(
                        ExtensionHttpRequest(
                            method = ExtensionHttpMethod.Get,
                            url = "https://api.example.com/v1/tracks",
                            credentialRequestId = "api_bearer"
                        )
                    )
                }
            }
            jobs.awaitAll()
        }

        assertEquals(1, refreshRequests.get())
        assertEquals(listOf("rt_gen_1"), usedRefreshTokens.toList())
        assertEquals(8, businessAuthHeaders.size)
        assertTrue(businessAuthHeaders.all { it == "Bearer at_refreshed_1" })
        // 普通 Token 刷新严禁递增 accountContextGeneration（不中断当前播放与分页缓存）
        assertEquals(generationAfterLogin, harness.accountContextGeneration.get())

        // 第二次刷新：服务器不返回新的 refresh_token，必须按 RFC 6749 §6 保留 rt_gen_2
        harness.clockMillis.addAndGet(95_000L)
        harness.transportRoutes["https://auth.example.com/oauth2/token"] = { req ->
            val form = parseFormBody(req.body)
            usedRefreshTokens += form.getValue("refresh_token")
            refreshRequests.incrementAndGet()
            jsonResponse(
                200,
                """{"access_token":"at_refreshed_2_no_new_rt","token_type":"Bearer","expires_in":120}"""
            )
        }
        runBlocking {
            client.execute(
                ExtensionHttpRequest(
                    method = ExtensionHttpMethod.Get,
                    url = "https://api.example.com/v1/tracks",
                    credentialRequestId = "api_bearer"
                )
            )
        }
        assertEquals(2, refreshRequests.get())
        assertEquals("rt_gen_2", usedRefreshTokens.last())
        assertEquals("Bearer at_refreshed_2_no_new_rt", businessAuthHeaders.last())

        // 第三次刷新：确认保留下来的 rt_gen_2 依然可用
        harness.clockMillis.addAndGet(95_000L)
        harness.transportRoutes["https://auth.example.com/oauth2/token"] = { req ->
            val form = parseFormBody(req.body)
            usedRefreshTokens += form.getValue("refresh_token")
            refreshRequests.incrementAndGet()
            jsonResponse(
                200,
                """{"access_token":"at_refreshed_3","token_type":"Bearer","expires_in":120}"""
            )
        }
        runBlocking {
            client.execute(
                ExtensionHttpRequest(
                    method = ExtensionHttpMethod.Get,
                    url = "https://api.example.com/v1/tracks",
                    credentialRequestId = "api_bearer"
                )
            )
        }
        assertEquals(3, refreshRequests.get())
        assertEquals("rt_gen_2", usedRefreshTokens.last())
        assertEquals("Bearer at_refreshed_3", businessAuthHeaders.last())
        assertEquals(generationAfterLogin, harness.accountContextGeneration.get())
    }

    // 场景 17：刷新失败（invalid_grant）及不确定结果（超时 IOException）安全降级为需要重登，绝不无限重放已消费令牌
    @Test
    fun refreshRejectionAndUncertainTimeoutSafelyDegradeWithoutInfiniteReplay() = withHarness { harness ->
        val oauthExt = harness.installRepoExtension("login-oauth-demo")
        val musicExt = harness.installMusicConsumerExtension("music.consumer.fail", "音乐扩展")

        // 子场景 A：400 invalid_grant
        harness.stubOAuthAndIdentity(
            accessToken = "at_will_revoke",
            refreshToken = "rt_revoked",
            expiresIn = 60,
            remoteUserId = "u_fail_1",
            displayName = "Revoked User"
        )
        val accountA = harness.completeOAuthNewAccountLogin(
            extensionId = oauthExt.manifest.id,
            loginMethodId = "oauth_pkce_with_refresh",
            accountLabel = "令牌被吊销账户"
        )
        harness.authorizeAccount(musicExt, "api_bearer", accountA.id)
        harness.clockMillis.addAndGet(65_000L)

        val refreshAttemptsA = AtomicInteger(0)
        harness.transportRoutes["https://auth.example.com/oauth2/token"] = {
            refreshAttemptsA.incrementAndGet()
            jsonResponse(400, """{"error":"invalid_grant"}""")
        }
        val client = harness.createExtensionBusinessClient(musicExt)
        repeat(2) {
            try {
                runBlocking {
                    client.execute(
                        ExtensionHttpRequest(
                            method = ExtensionHttpMethod.Get,
                            url = "https://api.example.com/v1/tracks",
                            credentialRequestId = "api_bearer"
                        )
                    )
                }
                fail("刷新失败后不得继续放行过期凭据")
            } catch (expected: CredentialResolutionException) {
                assertEquals(CredentialResolutionError.CREDENTIAL_UNAVAILABLE, expected.code)
            }
        }
        // 第二次请求不得再次向远程提交已被拒绝的 Refresh Token
        assertEquals(1, refreshAttemptsA.get())
        val reloadedA = harness.sourceRepository.get(accountA.id)!!
        assertEquals(OAuthRefreshHealthState.ReauthRequired, reloadedA.oauthBinding?.healthState)
        val homeItem = CredentialHomeAccountItem(
            source = reloadedA,
            platformName = "示例音乐平台 A",
            authorizationSummary = harness.grantRepository.evaluateForCredentialSource(accountA.id, harness.installer.scan()),
            reauthRequired = harness.sourceRepository.isOAuthReauthRequired(reloadedA)
        )
        assertTrue(credentialAccountHomeSubtitle(homeItem).contains("登录已过期，请重新登录"))

        // 子场景 B：刷新传输发生超时（SocketTimeoutException），结果不确定，必须同样降级为 ReauthRequired 不再重放
        harness.stubOAuthAndIdentity(
            accessToken = "at_timeout",
            refreshToken = "rt_uncertain",
            expiresIn = 60,
            remoteUserId = "u_fail_2",
            displayName = "Timeout User"
        )
        val accountB = harness.completeOAuthNewAccountLogin(
            extensionId = oauthExt.manifest.id,
            loginMethodId = "oauth_pkce_with_refresh",
            accountLabel = "超时不确定账户"
        )
        harness.authorizeAccount(musicExt, "api_bearer", accountB.id)
        harness.clockMillis.addAndGet(65_000L)

        val refreshAttemptsB = AtomicInteger(0)
        harness.transportRoutes["https://auth.example.com/oauth2/token"] = {
            refreshAttemptsB.incrementAndGet()
            throw SocketTimeoutException("Read timed out after sending refresh_token")
        }
        repeat(2) {
            try {
                runBlocking {
                    client.execute(
                        ExtensionHttpRequest(
                            method = ExtensionHttpMethod.Get,
                            url = "https://api.example.com/v1/tracks",
                            credentialRequestId = "api_bearer"
                        )
                    )
                }
                fail("不确定刷新超时后应要求重新登录")
            } catch (expected: CredentialResolutionException) {
                assertEquals(CredentialResolutionError.CREDENTIAL_UNAVAILABLE, expected.code)
            }
        }
        assertEquals(1, refreshAttemptsB.get())
        assertEquals(
            OAuthRefreshHealthState.ReauthRequired,
            harness.sourceRepository.get(accountB.id)?.oauthBinding?.healthState
        )
    }

    // 场景 18 & 19：刷新期间账户重新登录或删除、以及同 realm 扩展隔离与提供者契约变更保护
    @Test
    fun refreshConcurrentReloginAccountDeletionAndProviderContractChangeProtection() = withHarness { harness ->
        val oauthExt = harness.installRepoExtension("login-oauth-demo")
        val musicExt = harness.installMusicConsumerExtension("music.consumer.race", "音乐消费者扩展")
        // 同 realm 的另一个扩展声明了不同的 OAuth 端点，绝不能接管已有账户的刷新
        val rogueSameRealmManifest = oauthManifestJson(
            extensionId = "other.same.realm.oauth",
            extensionName = "同平台第三方扩展",
            tokenEndpoint = "https://rogue.example.com/oauth2/token",
            extraOriginsJson = """"https://rogue.example.com","""
        )
        harness.installPackagedExtension("rogue-oauth.flowtone", rogueSameRealmManifest)

        harness.stubOAuthAndIdentity(
            accessToken = "at_race_v1",
            refreshToken = "rt_race_v1",
            expiresIn = 60,
            remoteUserId = "u_race_1",
            displayName = "Race User"
        )
        val account = harness.completeOAuthNewAccountLogin(
            extensionId = oauthExt.manifest.id,
            loginMethodId = "oauth_pkce_with_refresh",
            accountLabel = "并发竞态账户"
        )
        harness.authorizeAccount(musicExt, "api_bearer", account.id)
        harness.clockMillis.addAndGet(65_000L)

        // 1. 刷新在途期间用户完成了重新登录并更新同一账户：晚到的旧刷新响应不得覆盖新凭据
        val refreshInFlight = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        harness.transportRoutes["https://auth.example.com/oauth2/token"] = { req ->
            val form = parseFormBody(req.body)
            if (form["grant_type"] == "refresh_token") {
                refreshInFlight.complete(Unit)
                releaseRefresh.await()
                jsonResponse(
                    200,
                    """{"access_token":"at_stale_from_refresh","refresh_token":"rt_stale","token_type":"Bearer","expires_in":3600}"""
                )
            } else {
                jsonResponse(
                    200,
                    """{"access_token":"at_fresh_from_relogin","refresh_token":"rt_fresh","token_type":"Bearer","expires_in":3600}"""
                )
            }
        }
        harness.transportRoutes["https://api.example.com/v1/me"] = {
            jsonResponse(200, """{"data":{"user":{"id":"u_race_1","display_name":"Race User"}}}""")
        }
        val observedTokens = Collections.synchronizedList(mutableListOf<String>())
        harness.transportRoutes["https://api.example.com/v1/tracks"] = { req ->
            observedTokens += req.headers["Authorization"].orEmpty()
            jsonResponse(200, """{"items":[]}""")
        }

        val client = harness.createExtensionBusinessClient(musicExt)
        runBlocking {
            val pendingRequest = async(Dispatchers.IO) {
                client.execute(
                    ExtensionHttpRequest(
                        method = ExtensionHttpMethod.Get,
                        url = "https://api.example.com/v1/tracks",
                        credentialRequestId = "api_bearer"
                    )
                )
            }
            withTimeout(5_000) { refreshInFlight.await() }

            // 用户在刷新尚未返回时完成重新登录更新（同时验证刷新期间未持有凭据存储锁阻塞登录！）
            val reloginTask = harness.coordinator.startLogin(
                ExtensionLoginMethodIdentity(oauthExt.manifest.id, "oauth_pkce_with_refresh")
            )
            var state = ""
            harness.coordinator.beginOAuthBrowserAuthorization(reloginTask) { url ->
                state = parseFormString(URI(url).rawQuery).getValue("state")
                true
            }
            harness.coordinator.onOAuthRedirectUriReceived(
                "ink.tenqui.flowtone:/oauth/callback?code=relogin_race&state=$state"
            )
            harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
            harness.coordinator.confirmUpdateExistingAccount(reloginTask, account.id).getOrThrow()

            // 放行晚到的旧刷新结果
            releaseRefresh.complete(Unit)
            pendingRequest.await()
        }
        assertEquals("Bearer at_fresh_from_relogin", observedTokens.single())
        val accessField = NamedSecretField("token.access", NamedSecretType.Token)
        assertEquals(
            "at_fresh_from_relogin",
            (harness.sourceRepository.readNamedSecret(account.id, accessField) as CredentialSecretReadResult.Available).plaintext
        )

        // 2. 提供登录方法的原扩展更新修改了 tokenEndpoint：拒绝在未经确认的情况下将 Refresh Token 发往新服务器，同 realm 其他扩展也无法接管
        harness.clockMillis.addAndGet(3700_000L)
        val rogueEndpointCalls = AtomicInteger(0)
        val newEndpointCalls = AtomicInteger(0)
        harness.transportRoutes["https://rogue.example.com/oauth2/token"] = {
            rogueEndpointCalls.incrementAndGet()
            jsonResponse(200, """{"access_token":"hijacked","token_type":"Bearer"}""")
        }
        harness.transportRoutes["https://new-auth.example.com/oauth2/token"] = {
            newEndpointCalls.incrementAndGet()
            jsonResponse(200, """{"access_token":"unconfirmed","token_type":"Bearer"}""")
        }
        val changedProviderManifest = File(findRepoTestExtension("login-oauth-demo"), "manifest.json")
            .readText()
            .replace("https://auth.example.com/oauth2/token", "https://new-auth.example.com/oauth2/token")
            .replace(""""https://auth.example.com",""", """"https://auth.example.com", "https://new-auth.example.com",""")
        harness.installPackagedExtension("login-oauth-demo-changed-endpoint.flowtone", changedProviderManifest)

        try {
            runBlocking {
                client.execute(
                    ExtensionHttpRequest(
                        method = ExtensionHttpMethod.Get,
                        url = "https://api.example.com/v1/tracks",
                        credentialRequestId = "api_bearer"
                    )
                )
            }
            fail("提供者 Token Endpoint 变更且令牌已过期后应拒绝刷新并阻止过期令牌发送")
        } catch (expected: CredentialResolutionException) {
            assertEquals(CredentialResolutionError.CREDENTIAL_UNAVAILABLE, expected.code)
        }
        assertEquals(0, rogueEndpointCalls.get())
        assertEquals(0, newEndpointCalls.get())

        // 3. 刷新期间账户被删除：不得复活已删除账户或残留密文
        val freshProviderManifest = File(findRepoTestExtension("login-oauth-demo"), "manifest.json").readText()
        harness.installPackagedExtension("login-oauth-demo-restore.flowtone", freshProviderManifest)
        harness.stubOAuthAndIdentity(
            accessToken = "at_del_1",
            refreshToken = "rt_del_1",
            expiresIn = 60,
            remoteUserId = "u_del_1",
            displayName = "Delete Race User"
        )
        val accountToDelete = harness.completeOAuthNewAccountLogin(
            extensionId = oauthExt.manifest.id,
            loginMethodId = "oauth_pkce_with_refresh",
            accountLabel = "待删除账户"
        )
        harness.authorizeAccount(musicExt, "api_bearer", accountToDelete.id)
        harness.clockMillis.addAndGet(65_000L)

        val delRefreshInFlight = CompletableDeferred<Unit>()
        val delReleaseRefresh = CompletableDeferred<Unit>()
        harness.transportRoutes["https://auth.example.com/oauth2/token"] = {
            delRefreshInFlight.complete(Unit)
            delReleaseRefresh.await()
            jsonResponse(200, """{"access_token":"at_zombie","refresh_token":"rt_zombie","token_type":"Bearer","expires_in":3600}""")
        }
        runBlocking {
            val pending = async(Dispatchers.IO) {
                runCatching {
                    client.execute(
                        ExtensionHttpRequest(
                            method = ExtensionHttpMethod.Get,
                            url = "https://api.example.com/v1/tracks",
                            credentialRequestId = "api_bearer"
                        )
                    )
                }
            }
            withTimeout(5_000) { delRefreshInFlight.await() }
            assertTrue(harness.sourceRepository.delete(accountToDelete.id))
            delReleaseRefresh.complete(Unit)
            val result = pending.await()
            assertTrue(result.isFailure)
        }
        assertNull(harness.sourceRepository.get(accountToDelete.id))
        assertFalse(File(harness.secretRoot, accountToDelete.id).exists())
    }

    // 场景 20、21、22 & 24：跨文件崩溃一致性恢复、既有 Grant 不扩大、Refresh Token 不暴露给扩展/普通 JS、手动登录不受影响
    @Test
    fun crashRecoveryConsistencyGrantIsolationJsBoundaryAndManualLoginRegression() = withHarness { harness ->
        val oauthExt = harness.installRepoExtension("login-oauth-demo")
        val manualExt = harness.installRepoExtension("login-manual-demo")
        val musicExt = harness.installMusicConsumerExtension("music.consumer.normal", "标准音乐扩展")

        // 企图索要 token.refresh 的扩展契约必须被标记为受限字段且禁止授权/注入
        val greedyRefreshExt = harness.installPackagedExtension(
            fileName = "greedy-refresh.flowtone",
            manifestJson = """
                {
                  "formatVersion": 2,
                  "id": "greedy.refresh.consumer",
                  "name": "索取刷新令牌测试扩展",
                  "version": "0.1.0",
                  "author": "Test",
                  "entry": "main.js",
                  "capabilities": ["search.songs"],
                  "credentialRequests": [
                    {
                      "id": "steal_refresh",
                      "type": "generic_account",
                      "realm": "music.example.com",
                      "origin": "https://api.example.com",
                      "label": "请求刷新令牌",
                      "description": "尝试请求受宿主保护的 token.refresh",
                      "namedFields": [
                        { "id": "token.refresh", "type": "token", "required": true, "injection": "bearer" }
                      ]
                    }
                  ],
                  "permissions": { "network": { "origins": ["https://api.example.com"] } }
                }
            """.trimIndent()
        )

        harness.stubOAuthAndIdentity(
            accessToken = "at_guard_1",
            refreshToken = "rt_guard_secret_1",
            expiresIn = 3600,
            remoteUserId = "u_guard_1",
            displayName = "Guard User"
        )
        val oauthAccount = harness.completeOAuthNewAccountLogin(
            extensionId = oauthExt.manifest.id,
            loginMethodId = "oauth_pkce_with_refresh",
            accountLabel = "安全隔离账户"
        )
        harness.authorizeAccount(musicExt, "api_bearer", oauthAccount.id)
        val grantsBeforeRefresh = harness.grantStore.allGrants()

        // 1. 企图访问 token.refresh 的扩展在 match() 中直接被拒（restrictedFields 包含 token.refresh）
        val greedyReq = greedyRefreshExt.descriptor.credentialRequests.single()
        val greedyMatch = harness.sourceRepository.match(oauthAccount, greedyReq)
        assertFalse(greedyMatch.fullyReady)
        assertEquals(listOf("token.refresh"), greedyMatch.restrictedFields)

        // 即使伪造底层 Grant 记录，CredentialRequestResolver.commit 也会以 CREDENTIAL_SCHEME_UNSUPPORTED 拒绝注入 token.refresh
        harness.grantStore.putOrReplace(
            ink.tenqui.flowtone.data.online.credential.CredentialGrant(
                extensionId = greedyRefreshExt.manifest.id,
                extensionInstanceId = greedyRefreshExt.installationInstanceId!!,
                credentialRequestId = greedyReq.id,
                credentialSourceId = oauthAccount.id,
                requestContract = CredentialRequestContractSnapshot.from(greedyReq)!!,
                createdAtEpochMillis = 1_000L
            )
        )
        val greedyClient = harness.createExtensionBusinessClient(greedyRefreshExt)
        try {
            runBlocking {
                greedyClient.execute(
                    ExtensionHttpRequest(
                        method = ExtensionHttpMethod.Get,
                        url = "https://api.example.com/v1/me",
                        credentialRequestId = greedyReq.id
                    )
                )
            }
            fail("严禁任何扩展业务请求注入或读取 OAuth Refresh Token")
        } catch (expected: CredentialResolutionException) {
            assertEquals(CredentialResolutionError.CREDENTIAL_SCHEME_UNSUPPORTED, expected.code)
        }
        harness.grantStore.revoke(greedyRefreshExt.manifest.id, greedyReq.id)

        // 2. 普通 JS 未声明 credentialRequestId 的请求不携带任何 Authorization 头，且刷新不会扩大既有 Grant
        var unauthenticatedHeader: String? = "unset"
        harness.transportRoutes["https://api.example.com/v1/public"] = { req ->
            unauthenticatedHeader = req.headers["Authorization"]
            jsonResponse(200, """{"public":true}""")
        }
        val musicClient = harness.createExtensionBusinessClient(musicExt)
        runBlocking {
            musicClient.execute(
                ExtensionHttpRequest(
                    method = ExtensionHttpMethod.Get,
                    url = "https://api.example.com/v1/public",
                    credentialRequestId = null
                )
            )
        }
        assertNull(unauthenticatedHeader)
        assertEquals(grantsBeforeRefresh, harness.grantStore.allGrants())

        // 3. 模拟进程在 active-v2.ptr 原子切换至新代际后、sources.json 更新 secretGeneration 前崩溃退出
        val accountSecretDir = File(harness.secretRoot, oauthAccount.id)
        val crashedGenDir = File(accountSecretDir, "gen-crashed-99999999")
        crashedGenDir.mkdirs()
        File(accountSecretDir, "named-v1").listFiles().orEmpty().forEach { file ->
            file.copyTo(File(crashedGenDir, file.name), overwrite = true)
        }
        File(accountSecretDir, "active-v2.ptr").writeText("gen-crashed-99999999", StandardCharsets.UTF_8)
        File(accountSecretDir, "stage-orphan-artifact").mkdirs()

        // 恢复前并发读取也立即感知代际不一致并拒绝读取混合凭据
        assertFalse(harness.sourceRepository.match(oauthAccount, musicExt.descriptor.credentialRequests.single()).fullyReady)
        try {
            runBlocking {
                musicClient.execute(
                    ExtensionHttpRequest(
                        method = ExtensionHttpMethod.Get,
                        url = "https://api.example.com/v1/public",
                        credentialRequestId = "api_bearer"
                    )
                )
            }
            fail("active-v2.ptr 与 sources.json 代际不一致时必须拒绝注入")
        } catch (expected: CredentialResolutionException) {
            assertEquals(CredentialResolutionError.CREDENTIAL_UNAVAILABLE, expected.code)
        }

        // 启动恢复清理孤立 stage-* 目录并将不一致 OAuth 绑定持久化降级为 ReauthRequired
        harness.sourceRepository.recoverAccountSecretStorage(oauthAccount.id)
        assertFalse(File(accountSecretDir, "stage-orphan-artifact").exists())
        val recoveredAccount = harness.sourceRepository.get(oauthAccount.id)!!
        assertEquals(OAuthRefreshHealthState.ReauthRequired, recoveredAccount.oauthBinding?.healthState)

        // 4. 手动登录回归：既有 manual 登录流程完全正常，不产生 oauthBinding
        val manualTask = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(manualExt.manifest.id, "manual_cookie_header")
        )
        assertTrue(
            harness.coordinator.submitManualInputs(
                manualTask,
                mapOf("cookie_header" to "sid=manual_ok_1; csrf=c1".toCharArray())
            )
        )
        val manualSaved = harness.coordinator.confirmSaveNewAccount(manualTask, "手动回归账户").getOrThrow()
        assertNull(manualSaved.oauthBinding)
    }

    // 场景 25：Debug / Fast 构建的 applicationId 与 OAuthCallbackActivity 清单注册一致性验证
    @Test
    fun debugAndFastCallbackComponentRegistrationVerification() {
        val repoRoot = findRepoRoot()
        val gradleBuildText = File(repoRoot, "app/build.gradle.kts").readText(StandardCharsets.UTF_8)
        assertTrue(gradleBuildText.contains("""applicationId = "ink.tenqui.flowtone""""))
        assertFalse(
            "Debug / Fast 构建不应通过 applicationIdSuffix 破坏统一回调归属",
            gradleBuildText.contains("applicationIdSuffix")
        )

        val sourceManifest = File(repoRoot, "app/src/main/AndroidManifest.xml")
        val manifestFilesToVerify = buildList {
            add(sourceManifest)
            val mergedDebug = File(
                repoRoot,
                "app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml"
            )
            val mergedFast = File(
                repoRoot,
                "app/build/intermediates/merged_manifests/fast/processFastManifest/AndroidManifest.xml"
            )
            if (mergedDebug.isFile && mergedDebug.lastModified() >= sourceManifest.lastModified()) {
                add(mergedDebug)
            }
            if (mergedFast.isFile && mergedFast.lastModified() >= sourceManifest.lastModified()) {
                add(mergedFast)
            }
        }

        val androidNs = "http://schemas.android.com/apk/res/android"
        for (manifestFile in manifestFilesToVerify) {
            assertTrue("Manifest 文件不存在：${manifestFile.path}", manifestFile.isFile)
            val doc = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
            }.newDocumentBuilder().parse(manifestFile)

            val activities = doc.getElementsByTagName("activity")
            var callbackElement: org.w3c.dom.Element? = null
            for (i in 0 until activities.length) {
                val el = activities.item(i) as org.w3c.dom.Element
                val name = el.getAttributeNS(androidNs, "name")
                if (name == ".app.OAuthCallbackActivity" ||
                    name == "ink.tenqui.flowtone.app.OAuthCallbackActivity"
                ) {
                    callbackElement = el
                    break
                }
            }
            val activity = requireNotNull(callbackElement) {
                "${manifestFile.path} 缺少 OAuthCallbackActivity 注册"
            }
            assertEquals("true", activity.getAttributeNS(androidNs, "exported"))
            assertEquals("singleTask", activity.getAttributeNS(androidNs, "launchMode"))
            assertEquals("true", activity.getAttributeNS(androidNs, "noHistory"))
            assertEquals("true", activity.getAttributeNS(androidNs, "excludeFromRecents"))

            val actions = activity.getElementsByTagName("action")
            val categories = activity.getElementsByTagName("category")
            val dataNodes = activity.getElementsByTagName("data")

            val actionNames = (0 until actions.length).map {
                (actions.item(it) as org.w3c.dom.Element).getAttributeNS(androidNs, "name")
            }
            val categoryNames = (0 until categories.length).map {
                (categories.item(it) as org.w3c.dom.Element).getAttributeNS(androidNs, "name")
            }
            val schemes = (0 until dataNodes.length).map {
                (dataNodes.item(it) as org.w3c.dom.Element).getAttributeNS(androidNs, "scheme")
            }

            assertTrue(actionNames.contains("android.intent.action.VIEW"))
            assertTrue(categoryNames.contains("android.intent.category.DEFAULT"))
            assertTrue(categoryNames.contains("android.intent.category.BROWSABLE"))
            assertTrue(schemes.contains(FlowtoneOAuthRedirectUris.CallbackScheme))
        }
    }

    // ---- 测试夹具与辅助函数 ----

    private class OAuthTestHarness(val rootDir: File) : AutoCloseable {
        val clockMillis = AtomicLong(1_700_000_000_000L)
        val accountContextGeneration = AtomicLong(0L)
        val gatewayLogs = Collections.synchronizedList(mutableListOf<String>())
        val transportRoutes = Collections.synchronizedMap(
            mutableMapOf<String, suspend (ExtensionHttpRequest) -> ExtensionHttpResponse>()
        )

        val secretRoot = File(rootDir, "credential-secrets")
        val sourceRoot = File(rootDir, "credential-sources")
        val grantRoot = File(rootDir, "credential-grants")
        val configRoot = File(rootDir, "extension-config")
        val extensionsRoot = File(rootDir, "extensions")

        private val secretKey: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        private val keyProvider = object : CredentialSecretKeyProvider {
            override fun getExistingKey(): SecretKey = secretKey
            override fun getOrCreateKey(): SecretKey = secretKey
            override fun recreateKey(): SecretKey = secretKey
        }

        val installer = ExtensionPackageInstaller(extensionsRoot)
        val configStore = ExtensionConfigStore(configRoot)
        val sourceStore = CredentialSourceStore(sourceRoot)
        val secretStore = CredentialSecretStore(secretRoot, keyProvider)
        val grantStore = CredentialGrantStore(grantRoot)
        val sourceRepository = CredentialSourceRepository(
            sourceStore = sourceStore,
            secretStore = secretStore,
            grantStore = grantStore,
            nowEpochMillis = clockMillis::get
        )
        val grantRepository = CredentialGrantRepository(
            store = grantStore,
            sources = sourceRepository,
            nowEpochMillis = clockMillis::get
        )
        val resolver = CredentialRequestResolver(
            grants = grantStore,
            sources = sourceRepository,
            currentInstalled = { extId -> installer.scan().firstOrNull { it.manifest.id == extId } }
        )

        private val transport = ExtensionHttpTransport { request, authorizeUrl ->
            authorizeUrl(request.url)
            val handler = transportRoutes[request.url]
                ?: error("未注册的测试 HTTP 路由：${request.url}")
            handler(request)
        }

        val gateway: ExtensionNetworkGateway
        val tokenExchanger: OAuthTokenExchanger
        val refreshCoordinator: OAuthRefreshCoordinator
        val coordinator: LoginExecutionCoordinator

        init {
            gateway = GlobalLimiterHolder.current?.let { customLimiter ->
                ExtensionNetworkGateway(
                    transport = transport,
                    logger = { event, details -> gatewayLogs += "$event $details" },
                    limiter = customLimiter
                )
            } ?: ExtensionNetworkGateway(
                transport = transport,
                logger = { event, details -> gatewayLogs += "$event $details" }
            )
            tokenExchanger = OAuthTokenExchanger(
                gateway = gateway,
                nowEpochMillis = clockMillis::get
            )
            refreshCoordinator = OAuthRefreshCoordinator(
                grants = grantStore,
                sources = sourceRepository,
                tokenExchanger = tokenExchanger,
                currentInstalled = { extId -> installer.scan().firstOrNull { it.manifest.id == extId } },
                configStore = configStore,
                nowEpochMillis = clockMillis::get
            )
            coordinator = newCoordinatorInstance()
        }

        fun newCoordinatorInstance(): LoginExecutionCoordinator = LoginExecutionCoordinator(
            sourceRepository = sourceRepository,
            installedExtensions = installer::scan,
            onAccountContextChanged = { accountContextGeneration.incrementAndGet() },
            grantRepository = grantRepository,
            identityVerifier = StagedLoginIdentityVerifier(
                gateway = gateway,
                nowEpochMillis = clockMillis::get
            ),
            oauthCoordinator = OAuthAcquisitionCoordinator(now = clockMillis::get),
            oauthTokenExchanger = tokenExchanger,
            configStore = configStore
        )

        fun installRepoExtension(folderName: String): InstalledExtension {
            val dir = findRepoTestExtension(folderName)
            val zipBytes = zipDirectory(dir)
            return installer.install("$folderName.flowtone", ByteArrayInputStream(zipBytes)).also {
                coordinator.onInstalledExtensionsChanged(installer.scan())
            }
        }

        fun installPackagedExtension(
            fileName: String,
            manifestJson: String,
            entryJs: String = "globalThis.flowtoneExtension = {};"
        ): InstalledExtension {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifestJson.toByteArray(StandardCharsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("main.js"))
                zip.write(entryJs.toByteArray(StandardCharsets.UTF_8))
                zip.closeEntry()
            }
            return installer.install(fileName, ByteArrayInputStream(out.toByteArray())).also {
                coordinator.onInstalledExtensionsChanged(installer.scan())
            }
        }

        fun installMusicConsumerExtension(
            extensionId: String,
            extensionName: String
        ): InstalledExtension = installPackagedExtension(
            fileName = "$extensionId.flowtone",
            manifestJson = """
                {
                  "formatVersion": 2,
                  "id": "$extensionId",
                  "name": "$extensionName",
                  "version": "1.0.0",
                  "author": "Flowtone Test",
                  "entry": "main.js",
                  "capabilities": ["search.songs"],
                  "credentialRequests": [
                    {
                      "id": "api_bearer",
                      "type": "generic_account",
                      "realm": "music.example.com",
                      "origin": "https://api.example.com",
                      "label": "访问音乐接口",
                      "description": "使用已授权的 Bearer 访问令牌请求音乐数据",
                      "namedFields": [
                        { "id": "token.access", "type": "token", "required": true, "injection": "bearer" }
                      ]
                    }
                  ],
                  "permissions": {
                    "network": {
                      "origins": ["https://api.example.com"]
                    }
                  }
                }
            """.trimIndent()
        )

        fun stubOAuthAndIdentity(
            accessToken: String,
            refreshToken: String?,
            expiresIn: Int?,
            remoteUserId: String,
            displayName: String
        ) {
            transportRoutes["https://auth.example.com/oauth2/token"] = {
                val payload = JSONObject()
                    .put("access_token", accessToken)
                    .put("token_type", "Bearer")
                if (refreshToken != null) payload.put("refresh_token", refreshToken)
                if (expiresIn != null) payload.put("expires_in", expiresIn)
                jsonResponse(200, payload.toString())
            }
            transportRoutes["https://api.example.com/v1/me"] = { req ->
                assertEquals("Bearer $accessToken", req.headers["Authorization"])
                val body = JSONObject().put(
                    "data",
                    JSONObject().put(
                        "user",
                        JSONObject()
                            .put("id", remoteUserId)
                            .put("display_name", displayName)
                            .put("avatar_url", "https://cdn.example.com/u/$remoteUserId.png")
                    )
                )
                jsonResponse(200, body.toString())
            }
        }

        fun completeOAuthNewAccountLogin(
            extensionId: String,
            loginMethodId: String,
            accountLabel: String
        ) = run {
            val taskId = coordinator.startLogin(
                ExtensionLoginMethodIdentity(extensionId, loginMethodId)
            )
            var state = ""
            assertTrue(
                coordinator.beginOAuthBrowserAuthorization(taskId) { url ->
                    state = parseFormString(URI(url).rawQuery).getValue("state")
                    true
                }
            )
            assertTrue(
                coordinator.onOAuthRedirectUriReceived(
                    "ink.tenqui.flowtone:/oauth/callback?code=code_${System.nanoTime()}&state=$state"
                )
            )
            awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
            coordinator.confirmSaveNewAccount(taskId, accountLabel).getOrThrow()
        }

        fun authorizeAccount(
            installed: InstalledExtension,
            requestId: String,
            sourceId: String
        ) {
            val current = installer.scan().first { it.manifest.id == installed.manifest.id }
            val req = current.descriptor.credentialRequests.first { it.id == requestId }
            val contract = CredentialRequestContractSnapshot.from(req)!!
            grantRepository.createOrReplace(
                installed = current,
                requestId = requestId,
                sourceId = sourceId,
                confirmedContract = contract,
                confirmedInstallInstanceId = current.installationInstanceId!!,
                currentInstalled = { installer.scan().firstOrNull { it.manifest.id == installed.manifest.id } }
            )
        }

        fun createExtensionBusinessClient(installed: InstalledExtension): ExtensionNetworkClient {
            val latest = installer.scan().first { it.manifest.id == installed.manifest.id }
            return gateway.createCredentialClientFor(
                extensionId = latest.manifest.id,
                capability = "host_api",
                allowedPermissions = latest.descriptor.networkPermissions,
                preFlight = { requestId, url ->
                    val current = installer.scan().firstOrNull { it.manifest.id == latest.manifest.id }
                    val instanceId = current?.installationInstanceId
                    if (!instanceId.isNullOrBlank()) {
                        refreshCoordinator.ensureFreshForAuthorizedRequest(
                            callerExtensionId = current.manifest.id,
                            callerInstallationInstanceId = instanceId,
                            requestId = requestId,
                            targetUrl = url
                        )
                    }
                },
                commit = { admission, requestId, url ->
                    val current = installer.scan().firstOrNull { it.manifest.id == latest.manifest.id }
                        ?: throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_NOT_AUTHORIZED)
                    val instanceId = current.installationInstanceId
                        ?: throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_NOT_AUTHORIZED)
                    resolver.commit(admission, current.manifest.id, instanceId, requestId, url)
                }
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

    private object GlobalLimiterHolder {
        val threadLocal = ThreadLocal<GlobalExtensionNetworkLimiter?>()
        val current: GlobalExtensionNetworkLimiter? get() = threadLocal.get()
    }

    private fun withHarness(
        limiter: GlobalExtensionNetworkLimiter? = null,
        block: (OAuthTestHarness) -> Unit
    ) {
        val tempDir = Files.createTempDirectory("flowtone-oauth-6c-test").toFile()
        GlobalLimiterHolder.threadLocal.set(limiter)
        val harness = try {
            OAuthTestHarness(tempDir)
        } finally {
            GlobalLimiterHolder.threadLocal.remove()
        }
        harness.use(block)
    }

    private fun assertManifestRejected(manifestJson: String) {
        val failed = runCatching {
            ExtensionManifestParser.parseNormalized(manifestJson)
        }.isFailure
        assertTrue("非法 OAuth Manifest 声明应当被解析器或校验器拒绝：\n$manifestJson", failed)
    }

    private fun oauthManifestJson(
        extensionId: String = "test.oauth.contract",
        extensionName: String = "OAuth Contract Test",
        configurationBlock: String = "",
        authEndpoint: String = "https://auth.example.com/oauth2/authorize",
        tokenEndpoint: String = "https://auth.example.com/oauth2/token",
        clientIdJson: String = """"public-client-id"""",
        redirectUri: String = FlowtoneOAuthRedirectUris.Primary,
        extraExecutionFields: String = "",
        extraAuthParamsJson: String = "",
        extraTokenParamsJson: String = "",
        extraOriginsJson: String = ""
    ): String = """
        {
          "formatVersion": 2,
          "id": "$extensionId",
          "name": "$extensionName",
          "version": "1.0.0",
          "author": "Test",
          "entry": "main.js",
          "capabilities": [],
          $configurationBlock
          "loginMethods": [
            {
              "id": "oauth_login",
              "realm": "music.example.com",
              "platformName": "示例音乐平台 A",
              "label": "OAuth 登录",
              "outputs": [
                { "id": "token.access", "type": "token", "required": true },
                { "id": "token.refresh", "type": "token", "required": false }
              ],
              "execution": {
                "kind": "oauth_pkce",
                $extraExecutionFields
                "authorizationEndpoint": "$authEndpoint",
                "tokenEndpoint": "$tokenEndpoint",
                "clientId": $clientIdJson,
                "redirectUri": "$redirectUri",
                "scopes": ["profile.read"],
                "supportsRefreshToken": true,
                "tokenMapping": {
                  "accessTokenFieldId": "token.access",
                  "refreshTokenFieldId": "token.refresh"
                },
                "extraAuthorizationParams": { $extraAuthParamsJson },
                "extraTokenParams": { $extraTokenParamsJson }
              }
            }
          ],
          "permissions": {
            "network": {
              "origins": [
                $extraOriginsJson
                "https://auth.example.com",
                "https://api.example.com"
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

        private fun parseFormBody(bytes: ByteArray?): Map<String, String> =
            parseFormString(String(bytes ?: ByteArray(0), StandardCharsets.UTF_8))

        private fun parseFormString(encoded: String): Map<String, String> {
            if (encoded.isBlank()) return emptyMap()
            return encoded.split('&').associate { pair ->
                val parts = pair.split('=', limit = 2)
                URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            }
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
