package ink.tenqui.flowtone.data.online.login

import ink.tenqui.flowtone.data.online.credential.AccountExtensionAuthorizationState
import ink.tenqui.flowtone.data.online.credential.CredentialGrantRepository
import ink.tenqui.flowtone.data.online.credential.CredentialGrantStore
import ink.tenqui.flowtone.data.online.credential.CredentialRequestContractSnapshot
import ink.tenqui.flowtone.data.online.credential.CredentialRequestResolver
import ink.tenqui.flowtone.data.online.credential.CredentialResolutionError
import ink.tenqui.flowtone.data.online.credential.CredentialResolutionException
import ink.tenqui.flowtone.data.online.credential.CredentialSecretKeyProvider
import ink.tenqui.flowtone.data.online.credential.CredentialSecretReadResult
import ink.tenqui.flowtone.data.online.credential.CredentialSecretState
import ink.tenqui.flowtone.data.online.credential.CredentialSecretStore
import ink.tenqui.flowtone.data.online.credential.CredentialSourceInput
import ink.tenqui.flowtone.data.online.credential.CredentialSourceRepository
import ink.tenqui.flowtone.data.online.credential.CredentialSourceStore
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodCatalog
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodIdentity
import ink.tenqui.flowtone.data.online.credential.NamedSecretField
import ink.tenqui.flowtone.data.online.credential.NamedSecretType
import ink.tenqui.flowtone.data.online.credential.VerifiedRemoteAccountIdentity
import ink.tenqui.flowtone.data.online.network.ExtensionHttpMethod
import ink.tenqui.flowtone.data.online.network.ExtensionHttpRequest
import ink.tenqui.flowtone.data.online.network.ExtensionHttpResponse
import ink.tenqui.flowtone.data.online.network.ExtensionHttpTransport
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkGateway
import ink.tenqui.flowtone.data.online.network.GlobalExtensionNetworkLimiter
import ink.tenqui.flowtone.data.online.packageformat.ExtensionManifestParser
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageInspector
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageInstaller
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.ui.screens.LoginSaveModeSelection
import ink.tenqui.flowtone.ui.screens.buildLoginEligibleExtensionItems
import ink.tenqui.flowtone.ui.screens.buildManualLoginCompletionPresentation
import ink.tenqui.flowtone.ui.screens.buildMatchedAccountCandidatePresentations
import ink.tenqui.flowtone.ui.screens.defaultLoginSaveModeSelection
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
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class IdentityVerificationLoginTest {

    // 场景 1 & 2：旧无验证 manual 方法继续保持“凭据已保存，尚未验证”；合法身份验证契约正确解析并标记可执行
    @Test
    fun legacyUnverifiedManualMethodAndValidIdentityVerificationContractCoexist() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val methodsById = demo.descriptor.loginMethods.associateBy { it.id }
        assertNull(methodsById.getValue("manual_cookie_header").identityVerification)
        assertNotNull(methodsById.getValue("manual_verified_session").identityVerification)

        val platforms = ExtensionLoginMethodCatalog.aggregatePlatforms(harness.installer.scan())
        assertTrue(platforms.single().methods.all { it.executionAvailable })

        // 旧 manual_cookie_header 不触发任何网络请求，保持“凭据已保存，尚未验证”
        val legacyTask = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(demo.manifest.id, "manual_cookie_header")
        )
        assertTrue(
            harness.coordinator.submitManualInputs(
                legacyTask,
                mapOf("cookie_header" to "sid=legacy_local_only".toCharArray())
            )
        )
        assertEquals(0, harness.capturedRequests.size)
        val awaiting = harness.awaitVerificationSettled() as LoginExecutionState.AwaitingSaveConfirmation
        assertNull(awaiting.verifiedIdentity)
        assertTrue(awaiting.matchedAccounts.isEmpty())

        val saved = harness.coordinator.confirmSaveNewAccount(legacyTask, "未验证本地号").getOrThrow()
        assertNull(saved.remoteIdentity)
        val completed = harness.coordinator.state.value as LoginExecutionState.Completed
        val presentation = buildManualLoginCompletionPresentation(
            completed.contract,
            saved,
            completed.outcomeKind
        )
        assertEquals("凭据已保存", presentation.title)
        assertTrue(presentation.summaryText.contains("凭据已保存，尚未验证"))
    }

    // 场景 3：非法 Origin、未授权域名、非法字段引用、注入类型不匹配、违禁请求头及非静态 JSON 路径全部被拒绝
    @Test
    fun invalidOriginsUnauthorizedHostsBadFieldReferencesAndUnsafeJsonPathsAreRejected() {
        // 3a. HTTP 明文接口、localhost、私网 IP 均被拒绝
        for (badUrl in listOf(
            "http://api.example.com/me",
            "https://localhost/me",
            "https://127.0.0.1/me",
            "https://192.168.1.10/me",
            "https://user:pass@api.example.com/me",
            "https://api.example.com/me#frag"
        )) {
            assertManifestRejected(
                verifiedManualManifest(
                    verifyUrl = badUrl,
                    allowedOrigins = listOf("https://api.example.com")
                )
            )
        }

        // 3b. HTTPS 接口不属于扩展 permissions.network.origins
        assertManifestRejected(
            verifiedManualManifest(
                verifyUrl = "https://unapproved.example.com/me",
                allowedOrigins = listOf("https://api.example.com")
            )
        )

        // 3c. 引用未声明输出字段
        assertManifestRejected(
            verifiedManualManifest(
                injectionsJson = """[{"fieldId":"token.nonexistent","injection":"bearer"}]"""
            )
        )

        // 3d. Cookie 输出错误使用 bearer 注入，或 Token 输出错误使用 cookie 注入
        assertManifestRejected(
            verifiedManualManifest(
                injectionsJson = """[{"fieldId":"cookie.session_id","injection":"bearer"}]"""
            )
        )
        assertManifestRejected(
            verifiedManualManifest(
                injectionsJson = """[{"fieldId":"token.access","injection":"cookie","cookieName":"tok"}]"""
            )
        )

        // 3e. 仅注入可选输出字段（未注入任何必填输出字段）
        assertManifestRejected(
            verifiedManualManifest(
                injectionsJson = """[{"fieldId":"token.access","injection":"bearer"}]"""
            )
        )

        // 3f. 静态 headers 中包含受管违禁头 Authorization / Cookie
        assertManifestRejected(
            verifiedManualManifest(
                headersJson = """{"Authorization":"Bearer hardcoded"}"""
            )
        )

        // 3g. 非受限 JSON 路径（递归下降、通配符、数组下标、函数表达式、缺少 $. 前缀）
        for (unsafePath in listOf(
            "id",
            "$..id",
            "$.*",
            "$.users[0].id",
            "$.users[?(@.active)].id",
            "$.getId()",
            "$.a.b.c.d.e.f.g.h.i"
        )) {
            assertManifestRejected(
                verifiedManualManifest(accountIdPath = unsafePath)
            )
        }
    }

    // 场景 4 & 5 & 12：暂存凭据经网关安全注入（零临时账户、零临时 Grant、日志零明文），提取身份并保存新账户
    @Test
    fun stagedCredentialsInjectSafelyExtractVerifiedIdentityAndPersistNewAccount() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        harness.clockMillis.set(1_765_000_123_000L)
        harness.enqueueJsonResponse(
            statusCode = 200,
            json = """
                {
                  "data": {
                    "user": {
                      "id": 908172,
                      "display_name": "Flowtone 听众",
                      "avatar_url": "https://cdn.example.com/avatars/908172.png"
                    }
                  }
                }
            """.trimIndent()
        ) { req ->
            // 验证请求发出时刻：尚未创建任何正式 CredentialSource，也无任何临时 CredentialGrant！
            assertTrue(harness.sourceRepository.list().isEmpty())
            assertTrue(harness.grantStore.allGrants().isEmpty())
            assertEquals("https://api.example.com/v1/me", req.url)
            assertEquals("sid=staged_sid_secret_01", req.headers["Cookie"])
            assertEquals("Bearer staged_bearer_tok_02", req.headers["Authorization"])
            assertEquals("application/json", req.headers["Accept"])
        }

        val taskId = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(demo.manifest.id, "manual_verified_session")
        )
        assertTrue(
            harness.coordinator.submitManualInputs(
                taskId,
                mapOf(
                    "cookie_header" to "sid=staged_sid_secret_01; csrf=staged_csrf_03".toCharArray(),
                    "access_token" to "staged_bearer_tok_02".toCharArray()
                )
            )
        )

        val awaiting = harness.awaitVerificationSettled() as LoginExecutionState.AwaitingSaveConfirmation
        val identity = requireNotNull(awaiting.verifiedIdentity)
        assertEquals("908172", identity.remoteAccountId)
        assertEquals("Flowtone 听众", identity.displayName)
        assertEquals("https://cdn.example.com/avatars/908172.png", identity.avatarUrl)
        assertEquals(1_765_000_123_000L, identity.verifiedAtEpochMillis)
        assertEquals(demo.manifest.id, identity.verifiedByExtensionId)
        assertEquals("manual_verified_session", identity.verifiedByLoginMethodId)
        assertTrue(awaiting.matchedAccounts.isEmpty())

        // 网关日志绝不包含暂存凭据或响应体内容
        assertTrue(harness.gatewayLogs.isNotEmpty())
        assertTrue(harness.gatewayLogs.none {
            it.contains("staged_sid_secret_01") ||
                it.contains("staged_bearer_tok_02") ||
                it.contains("Flowtone 听众")
        })

        // 用户确认保存新账户后，身份快照与全部具名密文落盘，且无隐式 Grant
        val saved = harness.coordinator.confirmSaveNewAccount(taskId, "我的验证主号").getOrThrow()
        assertEquals(identity, saved.remoteIdentity)
        assertEquals(identity, harness.sourceRepository.get(saved.id)?.remoteIdentity)
        assertEquals(
            "staged_sid_secret_01",
            harness.readPlaintext(saved.id, NamedSecretField("cookie.session_id", NamedSecretType.Cookie))
        )
        assertEquals(
            "staged_csrf_03",
            harness.readPlaintext(saved.id, NamedSecretField("cookie.csrf_token", NamedSecretType.Cookie))
        )
        assertEquals(
            "staged_bearer_tok_02",
            harness.readPlaintext(saved.id, NamedSecretField("token.access", NamedSecretType.Token))
        )
        assertTrue(harness.grantStore.allGrants().isEmpty())
    }

    // 场景 6：401 / 403 认证失败阻断登录成功，允许返回重新录入新凭据完成验证
    @Test
    fun http401And403FailAuthenticationAndAllowReEnteringValidCredentials() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val method = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_verified_session")
        val taskId = harness.coordinator.startLogin(method)

        for (authErrorStatus in listOf(401, 403)) {
            harness.enqueueJsonResponse(authErrorStatus, """{"error":"unauthorized"}""")
            if (harness.coordinator.state.value is LoginExecutionState.IdentityVerificationFailed) {
                assertTrue(harness.coordinator.returnToInputEditing(taskId))
            }
            assertTrue(
                harness.coordinator.submitManualInputs(
                    taskId,
                    mapOf(
                        "cookie_header" to "sid=invalid_sid_$authErrorStatus".toCharArray(),
                        "access_token" to CharArray(0)
                    )
                )
            )
            val failed = harness.awaitVerificationSettled() as LoginExecutionState.IdentityVerificationFailed
            assertEquals(IdentityVerificationFailureKind.AuthenticationFailed, failed.failureKind)
            assertFalse(failed.userMessage.contains("invalid_sid"))
            // 验证失败状态下尝试强行保存必须被拒绝
            assertTrue(harness.coordinator.confirmSaveNewAccount(taskId, "非法提交").isFailure)
            assertTrue(harness.sourceRepository.list().isEmpty())
        }

        // 用户点击“重新录入凭据”，输入有效凭据后成功通过验证
        assertTrue(harness.coordinator.returnToInputEditing(taskId))
        assertFalse(harness.coordinator.hasStagedSecretsInMemory)
        harness.enqueueJsonResponse(200, """{"data":{"user":{"id":"u_recovered","display_name":"恢复成功"}}}""")
        assertTrue(
            harness.coordinator.submitManualInputs(
                taskId,
                mapOf(
                    "cookie_header" to "sid=recovered_valid_sid".toCharArray(),
                    "access_token" to CharArray(0)
                )
            )
        )
        val awaiting = harness.awaitVerificationSettled() as LoginExecutionState.AwaitingSaveConfirmation
        assertEquals("u_recovered", awaiting.verifiedIdentity?.remoteAccountId)
    }

    // 场景 7：网络异常与 5xx 失败允许直接利用暂存凭据“重试验证”而无需重新粘贴
    @Test
    fun networkFailurePreservesStagedSecretsAndAllowsExplicitRetry() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val taskId = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(demo.manifest.id, "manual_verified_session")
        )

        harness.enqueueFailure(IOException("Simulated DNS timeout"))
        assertTrue(
            harness.coordinator.submitManualInputs(
                taskId,
                mapOf(
                    "cookie_header" to "sid=retryable_sid_777".toCharArray(),
                    "access_token" to CharArray(0)
                )
            )
        )
        val failed1 = harness.awaitVerificationSettled() as LoginExecutionState.IdentityVerificationFailed
        assertEquals(IdentityVerificationFailureKind.NetworkError, failed1.failureKind)
        assertTrue(harness.coordinator.hasStagedSecretsInMemory)
        assertEquals(0, harness.accountContextChangedCount.get())

        // 第一次重试遇到 503，仍归类为 NetworkError 并允许再次重试
        harness.enqueueJsonResponse(503, """{"error":"service_unavailable"}""")
        assertTrue(harness.coordinator.retryIdentityVerification(taskId))
        val failed2 = harness.awaitVerificationSettled() as LoginExecutionState.IdentityVerificationFailed
        assertEquals(IdentityVerificationFailureKind.NetworkError, failed2.failureKind)

        // 第二次重试网络恢复返回 200，原暂存凭据准确注入并进入待保存态
        harness.enqueueJsonResponse(200, """{"data":{"user":{"id":"u_after_retry","display_name":"重试用户"}}}""") { req ->
            assertEquals("sid=retryable_sid_777", req.headers["Cookie"])
        }
        assertTrue(harness.coordinator.retryIdentityVerification(taskId))
        val awaiting = harness.awaitVerificationSettled() as LoginExecutionState.AwaitingSaveConfirmation
        assertEquals("u_after_retry", awaiting.verifiedIdentity?.remoteAccountId)
    }

    // 场景 8：响应结构不符、重定向阻断、非 HTTPS 头像及缺少可靠远程账户 ID 分类拦截
    @Test
    fun malformedResponsesBlockedRedirectsAndMissingRemoteAccountIdAreClassifiedCorrectly() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val method = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_verified_session")
        val taskId = harness.coordinator.startLogin(method)

        fun submitOnceAndExpectFailure(statusCode: Int, body: String): IdentityVerificationFailureKind {
            if (harness.coordinator.state.value !is LoginExecutionState.Interacting) {
                assertTrue(harness.coordinator.returnToInputEditing(taskId))
            }
            harness.enqueueJsonResponse(statusCode, body)
            assertTrue(
                harness.coordinator.submitManualInputs(
                    taskId,
                    mapOf(
                        "cookie_header" to "sid=probe_sid".toCharArray(),
                        "access_token" to CharArray(0)
                    )
                )
            )
            return (harness.awaitVerificationSettled() as LoginExecutionState.IdentityVerificationFailed).failureKind
        }

        // 8a. 302 重定向不自动跟随并拒绝作为验证成功
        assertEquals(
            IdentityVerificationFailureKind.MalformedResponse,
            submitOnceAndExpectFailure(302, "")
        )
        // 8b. 非 JSON 正文
        assertEquals(
            IdentityVerificationFailureKind.MalformedResponse,
            submitOnceAndExpectFailure(200, "<html>not json</html>")
        )
        // 8c. 字段类型错误（display_name 返回嵌套对象）
        assertEquals(
            IdentityVerificationFailureKind.MalformedResponse,
            submitOnceAndExpectFailure(200, """{"data":{"user":{"id":"u1","display_name":{"bad":1}}}}""")
        )
        // 8d. 头像返回不安全的 http:// 地址
        assertEquals(
            IdentityVerificationFailureKind.MalformedResponse,
            submitOnceAndExpectFailure(
                200,
                """{"data":{"user":{"id":"u1","avatar_url":"http://cdn.example.com/a.png"}}}"""
            )
        )
        // 8e. 缺少或为空白的远程账户 ID -> MissingRemoteAccountId
        assertEquals(
            IdentityVerificationFailureKind.MissingRemoteAccountId,
            submitOnceAndExpectFailure(200, """{"data":{"user":{"display_name":"只有昵称没有ID"}}}""")
        )
        assertEquals(
            IdentityVerificationFailureKind.MissingRemoteAccountId,
            submitOnceAndExpectFailure(200, """{"data":{"user":{"id":"   ","display_name":"空白ID"}}}""")
        )
        assertTrue(harness.sourceRepository.list().isEmpty())
    }

    // 场景 9 & 10：验证期间取消任务及新任务替换旧任务时，晚到的网络响应被严格隔离
    @Test
    fun cancellingOrReplacingInFlightVerificationIsolatesLateNetworkResponses() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val method = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_verified_session")

        // 9. 验证途中用户主动取消
        val entered1 = CompletableDeferred<Unit>()
        val gate1 = CompletableDeferred<ExtensionHttpResponse>()
        harness.enqueueDeferred(gate1, entered1)
        val task1 = harness.coordinator.startLogin(method)
        assertTrue(
            harness.coordinator.submitManualInputs(
                task1,
                mapOf(
                    "cookie_header" to "sid=in_flight_cancel_sid".toCharArray(),
                    "access_token" to CharArray(0)
                )
            )
        )
        runBlocking { withTimeout(5_000) { entered1.await() } }
        assertTrue(harness.coordinator.state.value is LoginExecutionState.VerifyingIdentity)
        assertTrue(harness.coordinator.cancel(task1))
        assertTrue(harness.coordinator.state.value is LoginExecutionState.Cancelled)
        assertFalse(harness.coordinator.hasStagedSecretsInMemory)

        // 即使底层响应晚到完成，也不得改变 Cancelled 状态或恢复暂存数据
        gate1.complete(
            ExtensionHttpResponse(
                200,
                emptyMap(),
                """{"data":{"user":{"id":"late_cancelled_user"}}}""".toByteArray()
            )
        )
        assertTrue(harness.coordinator.state.value is LoginExecutionState.Cancelled)
        assertFalse(harness.coordinator.hasStagedSecretsInMemory)

        // 10. 验证途中发起新登录任务替换旧任务，旧任务的晚到响应不得污染新任务
        val enteredOld = CompletableDeferred<Unit>()
        val gateOld = CompletableDeferred<ExtensionHttpResponse>()
        harness.enqueueDeferred(gateOld, enteredOld)
        val oldTask = harness.coordinator.startLogin(method)
        assertTrue(
            harness.coordinator.submitManualInputs(
                oldTask,
                mapOf(
                    "cookie_header" to "sid=old_in_flight".toCharArray(),
                    "access_token" to CharArray(0)
                )
            )
        )
        runBlocking { withTimeout(5_000) { enteredOld.await() } }
        assertEquals(oldTask, (harness.coordinator.state.value as LoginExecutionState.VerifyingIdentity).taskId)

        val newTask = harness.coordinator.startLogin(method)
        assertNotEquals(oldTask, newTask)
        assertTrue(harness.coordinator.state.value is LoginExecutionState.Interacting)

        gateOld.complete(
            ExtensionHttpResponse(
                200,
                emptyMap(),
                """{"data":{"user":{"id":"stale_old_user"}}}""".toByteArray()
            )
        )
        val stillInteracting = harness.coordinator.state.value as LoginExecutionState.Interacting
        assertEquals(newTask, stillInteracting.taskId)
        assertTrue(harness.sourceRepository.list().isEmpty())
    }

    // 场景 11：验证途中或待确认更新阶段扩展更新、卸载或禁用后任务立即失效
    @Test
    fun extensionUpdateDisableOrUninstallDuringVerificationOrBeforeUpdateInvalidatesTask() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val method = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_verified_session")

        // 11a. 验证请求在途期间扩展被禁用
        val enteredInFlight = CompletableDeferred<Unit>()
        val inFlight = CompletableDeferred<ExtensionHttpResponse>()
        harness.enqueueDeferred(inFlight, enteredInFlight)
        val task1 = harness.coordinator.startLogin(method)
        assertTrue(
            harness.coordinator.submitManualInputs(
                task1,
                mapOf(
                    "cookie_header" to "sid=disable_mid_verify".toCharArray(),
                    "access_token" to CharArray(0)
                )
            )
        )
        runBlocking { withTimeout(5_000) { enteredInFlight.await() } }
        harness.extensionEnabled.set(false)
        harness.coordinator.onInstalledExtensionsChanged(harness.installer.scan())
        val failed1 = harness.coordinator.state.value as LoginExecutionState.Failed
        assertEquals(LoginFailureReason.ExtensionChanged, failed1.reason)
        assertFalse(harness.coordinator.hasStagedSecretsInMemory)
        inFlight.complete(
            ExtensionHttpResponse(200, emptyMap(), """{"data":{"user":{"id":"u1"}}}""".toByteArray())
        )

        // 11b. 已通过验证进入待更新确认态后，扩展版本更新导致任务失效且无法提交更新
        harness.extensionEnabled.set(true)
        harness.enqueueJsonResponse(200, """{"data":{"user":{"id":"u_update_target","display_name":"测试号"}}}""")
        val seedTask = harness.coordinator.startLogin(method)
        assertTrue(
            harness.coordinator.submitManualInputs(
                seedTask,
                mapOf("cookie_header" to "sid=seed_sid".toCharArray(), "access_token" to CharArray(0))
            )
        )
        harness.awaitVerificationSettled()
        val existingAccount = harness.coordinator.confirmSaveNewAccount(seedTask, "原始账户").getOrThrow()

        harness.enqueueJsonResponse(200, """{"data":{"user":{"id":"u_update_target","display_name":"测试号"}}}""")
        val updateTask = harness.coordinator.startLogin(method)
        assertTrue(
            harness.coordinator.submitManualInputs(
                updateTask,
                mapOf("cookie_header" to "sid=new_sid_blocked".toCharArray(), "access_token" to CharArray(0))
            )
        )
        assertEquals(1, (harness.awaitVerificationSettled() as LoginExecutionState.AwaitingSaveConfirmation).matchedAccounts.size)

        // 提交前升级扩展版本（未触发通知前直接尝试提交也必须被 verifyBeforeCommit 拦截！）
        val upgradedManifest = findRepoTestExtension("login-manual-demo")
            .resolve("manifest.json")
            .readText()
            .replace("\"0.2.0\"", "\"0.3.0\"")
        harness.installCustomManifest("login-manual-demo-v3", upgradedManifest)

        val blockedAttempt = harness.coordinator.confirmUpdateExistingAccount(updateTask, existingAccount.id)
        assertTrue(blockedAttempt.isFailure)
        assertEquals(
            "seed_sid",
            harness.readPlaintext(existingAccount.id, NamedSecretField("cookie.session_id", NamedSecretType.Cookie))
        )
    }

    // 场景 13 & 14 & 15 & 16：同一远程账户匹配（含跨扩展警告与另存为新账户）、同名不同 ID 隔离、跨 Realm 隔离、旧无身份账户保护
    @Test
    fun accountMatchingEnforcesRealmAndRemoteIdIsolatesSameNameDifferentRealmLegacyAndCrossExtension() =
        withHarness { harness ->
            val demo = harness.installRepoExtension("login-manual-demo")
            val method = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_verified_session")

            // 预置 A：旧版无 remoteIdentity 的同 realm 同名账户（绝不可被自动匹配或覆盖！）
            val legacyAccount = harness.sourceRepository.save(
                id = null,
                input = CredentialSourceInput(label = "Alice", realm = "music.example.com")
            )
            harness.sourceRepository.putNamedSecret(
                legacyAccount.id,
                NamedSecretField("cookie.session_id", NamedSecretType.Cookie),
                "legacy_untouched_sid"
            )

            // 预置 B：不同 realm 但拥有完全相同 remoteAccountId ("user_42") 的账户（跨 Realm 严格隔离！）
            val otherRealmManifest = verifiedManualManifest(
                id = "test.other.realm.login",
                realm = "other-platform.example.org",
                verifyUrl = "https://api.example.com/v1/other-me"
            )
            val otherExt = harness.installCustomManifest("other-realm", otherRealmManifest)
            harness.enqueueJsonResponse(200, """{"id":"user_42","username":"Alice"}""")
            val otherRealmTask = harness.coordinator.startLogin(
                ExtensionLoginMethodIdentity(otherExt.manifest.id, "verified_method")
            )
            assertTrue(
                harness.coordinator.submitManualInputs(
                    otherRealmTask,
                    mapOf("sid_in" to "other_realm_sid".toCharArray(), "tok_in" to "other_tok".toCharArray())
                )
            )
            harness.awaitVerificationSettled()
            val otherRealmAccount = harness.coordinator.confirmSaveNewAccount(otherRealmTask, "跨平台同名同ID号").getOrThrow()

            // 预置 C：同 realm 下真实已核验的 user_42 账户
            harness.enqueueJsonResponse(
                200,
                """{"data":{"user":{"id":"user_42","display_name":"Alice"}}}"""
            )
            val createTask = harness.coordinator.startLogin(method)
            assertTrue(
                harness.coordinator.submitManualInputs(
                    createTask,
                    mapOf("cookie_header" to "sid=alice_42_v1".toCharArray(), "access_token" to CharArray(0))
                )
            )
            // 此时虽然已有 legacyAccount("Alice") 和 otherRealmAccount("user_42")，但匹配列表必须为空！
            val createConfirm = harness.awaitVerificationSettled() as LoginExecutionState.AwaitingSaveConfirmation
            assertTrue(createConfirm.matchedAccounts.isEmpty())
            val alice42 = harness.coordinator.confirmSaveNewAccount(createTask, "Alice 主账户").getOrThrow()

            // 场景 14：同 realm、同名昵称 "Alice"、相同头像，但远程 ID 为 "user_99" -> 绝不匹配 alice42！
            harness.enqueueJsonResponse(
                200,
                """{"data":{"user":{"id":"user_99","display_name":"Alice"}}}"""
            )
            val sameNameDiffIdTask = harness.coordinator.startLogin(method)
            assertTrue(
                harness.coordinator.submitManualInputs(
                    sameNameDiffIdTask,
                    mapOf("cookie_header" to "sid=alice_99_sid".toCharArray(), "access_token" to CharArray(0))
                )
            )
            val diffIdConfirm = harness.awaitVerificationSettled() as LoginExecutionState.AwaitingSaveConfirmation
            assertTrue(diffIdConfirm.matchedAccounts.isEmpty())
            // 尝试强行传入 alice42.id 或 legacyAccount.id 执行更新必须被拒绝
            assertTrue(harness.coordinator.confirmUpdateExistingAccount(sameNameDiffIdTask, alice42.id).isFailure)
            assertTrue(harness.coordinator.confirmUpdateExistingAccount(sameNameDiffIdTask, legacyAccount.id).isFailure)
            harness.coordinator.cancel(sameNameDiffIdTask)

            // 场景 13a：同一扩展再次登录 user_42（即使平台昵称改为 "Alice 新昵称"）-> 精确匹配 alice42
            harness.enqueueJsonResponse(
                200,
                """{"data":{"user":{"id":"user_42","display_name":"Alice 新昵称"}}}"""
            )
            val sameAccountTask = harness.coordinator.startLogin(method)
            assertTrue(
                harness.coordinator.submitManualInputs(
                    sameAccountTask,
                    mapOf("cookie_header" to "sid=alice_42_copy_sid".toCharArray(), "access_token" to CharArray(0))
                )
            )
            val matchedState = harness.awaitVerificationSettled() as LoginExecutionState.AwaitingSaveConfirmation
            assertEquals(listOf(alice42.id), matchedState.matchedAccounts.map { it.source.id })
            assertTrue(matchedState.matchedAccounts.single().sameExtensionOrigin)
            assertEquals(
                LoginSaveModeSelection.UpdateExisting(alice42.id),
                defaultLoginSaveModeSelection(matchedState.matchedAccounts)
            )
            // 用户也可以明确选择“另存为新账户”而不覆盖原账户
            val savedCopy = harness.coordinator.confirmSaveNewAccount(sameAccountTask, "Alice 独立副本").getOrThrow()
            assertNotEquals(alice42.id, savedCopy.id)
            assertEquals(
                "alice_42_v1",
                harness.readPlaintext(alice42.id, NamedSecretField("cookie.session_id", NamedSecretType.Cookie))
            )

            // 场景 13b：另一扩展声明同 realm 返回 user_42 -> 标记跨扩展来源，UI 默认不预选覆盖并输出警告文案
            val secondLoginExt = harness.installCustomManifest(
                "second-same-realm",
                verifiedManualManifest(
                    id = "test.second.same_realm",
                    realm = "music.example.com",
                    verifyUrl = "https://api.example.com/v1/me2"
                )
            )
            harness.enqueueJsonResponse(200, """{"id":"user_42","username":"Alice"}""")
            val crossExtTask = harness.coordinator.startLogin(
                ExtensionLoginMethodIdentity(secondLoginExt.manifest.id, "verified_method")
            )
            assertTrue(
                harness.coordinator.submitManualInputs(
                    crossExtTask,
                    mapOf("sid_in" to "cross_ext_sid".toCharArray(), "tok_in" to "cross_tok".toCharArray())
                )
            )
            val crossConfirm = harness.awaitVerificationSettled() as LoginExecutionState.AwaitingSaveConfirmation
            assertEquals(2, crossConfirm.matchedAccounts.size)
            assertTrue(crossConfirm.matchedAccounts.all { !it.sameExtensionOrigin })
            assertEquals(
                LoginSaveModeSelection.SaveAsNew,
                defaultLoginSaveModeSelection(crossConfirm.matchedAccounts)
            )
            val candidateViews = buildMatchedAccountCandidatePresentations(
                crossConfirm.contract,
                crossConfirm.matchedAccounts
            )
            assertTrue(candidateViews.all { it.crossExtensionWarning != null })
            harness.coordinator.cancel(crossExtTask)

            // 旧无身份账户与跨 Realm 账户全程毫发无损
            assertEquals(
                "legacy_untouched_sid",
                harness.readPlaintext(legacyAccount.id, NamedSecretField("cookie.session_id", NamedSecretType.Cookie))
            )
            assertEquals(
                "other_realm_sid",
                harness.readPlaintext(otherRealmAccount.id, NamedSecretField("cookie.session_id", NamedSecretType.Cookie))
            )
        }

    // 场景 17 & 21 & 22 & 23：更新已有账户保留兼容 Grant、清理本次未产出的旧可选字段、保留无关具名字段、缺失必需字段的授权自动暂停、不新增/扩大 Grant、代际准确递增
    @Test
    fun updatingExistingAccountRetainsCompatibleGrantsClearsStaleOptionalsPreservesUnrelatedFieldsAndSuspendsIncompleteGrants() =
        withHarness { harness ->
            val demo = harness.installRepoExtension("login-manual-demo")
            val betaCookieExt = harness.installRepoExtension("login-discovery-beta")
            val bearerMusicExt = harness.installCustomManifest(
                "bearer-music-ext",
                musicExtensionRequiringBearerManifest()
            )
            val method = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_verified_session")

            // 首次登录：同时产出 cookie.session_id, cookie.csrf_token, token.access
            harness.clockMillis.set(1_765_100_000_000L)
            harness.enqueueJsonResponse(200, """{"data":{"user":{"id":"u_777","display_name":"老用户"}}}""")
            val task1 = harness.coordinator.startLogin(method)
            assertTrue(
                harness.coordinator.submitManualInputs(
                    task1,
                    mapOf(
                        "cookie_header" to "sid=sid_v1; csrf=csrf_v1".toCharArray(),
                        "access_token" to "bearer_v1".toCharArray()
                    )
                )
            )
            harness.awaitVerificationSettled()
            val account = harness.coordinator.confirmSaveNewAccount(task1, "我的自定义账户名").getOrThrow()
            assertEquals(1, harness.accountContextChangedCount.get())

            // 额外通过高级管理写入一个与该登录方法无关的自定义字段 opaque.user_note
            val unrelatedField = NamedSecretField("opaque.user_note", NamedSecretType.Opaque)
            harness.sourceRepository.importNamedSecret(account.id, unrelatedField, "keep_me_forever", replaceConfirmed = false)

            // 用户显式为 betaCookieExt（依赖 cookie.session_id）和 bearerMusicExt（依赖 token.access）分别创建 Grant
            harness.grantAccountToExtension(betaCookieExt, "session", account.id)
            harness.grantAccountToExtension(bearerMusicExt, "api_token", account.id)
            val grantsBeforeUpdate = harness.grantStore.allGrants()
            assertEquals(2, grantsBeforeUpdate.size)

            // 第二次重新登录同一远程账户 u_777：仅提供新的 sid=sid_v2（不再提供可选的 csrf 与 token.access！）
            harness.clockMillis.set(1_765_200_000_000L)
            harness.enqueueJsonResponse(200, """{"data":{"user":{"id":"u_777","display_name":"老用户新昵称"}}}""")
            val task2 = harness.coordinator.startLogin(method)
            assertTrue(
                harness.coordinator.submitManualInputs(
                    task2,
                    mapOf(
                        "cookie_header" to "sid=sid_v2".toCharArray(),
                        "access_token" to CharArray(0)
                    )
                )
            )
            // 验证完成但尚未确认更新前，accountContextGeneration 不得提前递增
            val confirmState = harness.awaitVerificationSettled() as LoginExecutionState.AwaitingSaveConfirmation
            assertEquals(1, harness.accountContextChangedCount.get())
            val candidate = confirmState.matchedAccounts.single()
            assertEquals(account.id, candidate.source.id)
            val previewByExt = candidate.affectedAuthorizations.associateBy { it.extensionId }
            assertTrue(previewByExt.getValue(betaCookieExt.manifest.id).remainsReadyAfterUpdate)
            assertFalse(previewByExt.getValue(bearerMusicExt.manifest.id).remainsReadyAfterUpdate)

            // 确认更新已有账户
            val updated = harness.coordinator.confirmUpdateExistingAccount(task2, account.id).getOrThrow()
            assertEquals(2, harness.accountContextChangedCount.get())

            // 保留 id、realm、用户自定义 label，仅刷新 remoteIdentity
            assertEquals(account.id, updated.id)
            assertEquals("music.example.com", updated.realm)
            assertEquals("我的自定义账户名", updated.label)
            assertEquals("老用户新昵称", updated.remoteIdentity?.displayName)
            assertEquals(1_765_200_000_000L, updated.remoteIdentity?.verifiedAtEpochMillis)

            // 1. 新产出的 cookie.session_id 已更新为 sid_v2
            assertEquals(
                "sid_v2",
                harness.readPlaintext(account.id, NamedSecretField("cookie.session_id", NamedSecretType.Cookie))
            )
            // 2. 本次未产出的旧可选字段 cookie.csrf_token 与 token.access 已被安全清除，绝不残留失效旧令牌！
            assertEquals(
                CredentialSecretReadResult.NotConfigured,
                harness.sourceRepository.readNamedSecret(
                    account.id,
                    NamedSecretField("cookie.csrf_token", NamedSecretType.Cookie)
                )
            )
            assertEquals(
                CredentialSecretReadResult.NotConfigured,
                harness.sourceRepository.readNamedSecret(
                    account.id,
                    NamedSecretField("token.access", NamedSecretType.Token)
                )
            )
            // 3. 与该登录方法无关的具名字段 opaque.user_note 完整保留！
            assertEquals("keep_me_forever", harness.readPlaintext(account.id, unrelatedField))

            // 4. Grant 列表未被新增或扩大权限（完全相同的两条 Grant 记录）
            assertEquals(grantsBeforeUpdate, harness.grantStore.allGrants())

            // 5. 兼容的 betaCookieExt 授权继续可用并自动注入新凭据 sid_v2；
            //    缺少必需字段 token.access 的 bearerMusicExt 授权不再被视为可用并在解析时被拒绝！
            val summary = harness.grantRepository.evaluateForCredentialSource(account.id, harness.installer.scan())
            val stateByExt = summary.extensions.associate { it.extensionId to it.state }
            assertEquals(AccountExtensionAuthorizationState.Authorized, stateByExt[betaCookieExt.manifest.id])
            assertEquals(
                AccountExtensionAuthorizationState.CredentialUnavailable,
                stateByExt[bearerMusicExt.manifest.id]
            )

            val eligibleItems = buildLoginEligibleExtensionItems(
                savedAccount = updated,
                installedExtensions = harness.installer.scan(),
                sourceRepository = harness.sourceRepository,
                grantRepository = harness.grantRepository
            )
            assertEquals(listOf(betaCookieExt.manifest.id), eligibleItems.map { it.installed.manifest.id })
            assertTrue(eligibleItems.single().alreadyAuthorized)

            val resolver = CredentialRequestResolver(
                grants = harness.grantStore,
                sources = harness.sourceRepository,
                currentInstalled = { id -> harness.installer.scan().firstOrNull { it.manifest.id == id } }
            )
            val limiter = GlobalExtensionNetworkLimiter()
            limiter.tryAcquireInFlight()!!.use { admission ->
                admission.acquireActive()
                resolver.commit(
                    admission = admission,
                    extensionId = betaCookieExt.manifest.id,
                    installationInstanceId = requireNotNull(betaCookieExt.installationInstanceId),
                    requestId = "session",
                    targetUrl = "https://api.example.com/profile"
                ).use { headers ->
                    assertEquals("sid=sid_v2", headers.forTransport()["Cookie"])
                }
            }
            limiter.tryAcquireInFlight()!!.use { admission ->
                admission.acquireActive()
                try {
                    resolver.commit(
                        admission = admission,
                        extensionId = bearerMusicExt.manifest.id,
                        installationInstanceId = requireNotNull(bearerMusicExt.installationInstanceId),
                        requestId = "api_token",
                        targetUrl = "https://api.example.com/profile"
                    )
                    fail("Expected CREDENTIAL_MISSING after token.access was removed by re-login")
                } catch (e: CredentialResolutionException) {
                    assertEquals(CredentialResolutionError.CREDENTIAL_MISSING, e.code)
                }
            }
        }

    // 场景 18：已有账户更新中途加密失败或元数据写盘失败时，100% 保持原有凭据、身份元数据与授权一致且不刷新代际
    @Test
    fun updateFailureRollsBackCleanlyLeavingPreviousSecretsMetadataAndGrantsIntact() {
        val root = Files.createTempDirectory("flowtone-update-rollback").toFile()
        try {
            val switchableKeys = SwitchableFailureKeyProvider()
            val secretsDir = root.resolve("secrets")
            val sourcesDir = root.resolve("sources")
            val secretStore = CredentialSecretStore(secretsDir, switchableKeys)
            val sourceStore = CredentialSourceStore(sourcesDir)
            val grantStore = CredentialGrantStore(root.resolve("grants"))
            val sourceRepository = CredentialSourceRepository(sourceStore, secretStore, grantStore)
            val grantRepository = CredentialGrantRepository(grantStore, sourceRepository)
            val inspector = ExtensionPackageInspector(root.resolve("previews"))
            val installer = ExtensionPackageInstaller(root.resolve("extensions"))
            val contextChanges = AtomicInteger(0)
            val gateway = ExtensionNetworkGateway(
                transport = { _, authorizeUrl ->
                    authorizeUrl("https://api.example.com/v1/me")
                    ExtensionHttpResponse(
                        200,
                        emptyMap(),
                        """{"data":{"user":{"id":"u_atomic","display_name":"初始昵称"}}}""".toByteArray()
                    )
                },
                logger = { _, _ -> }
            )
            val coordinator = LoginExecutionCoordinator(
                sourceRepository = sourceRepository,
                installedExtensions = { installer.scan() },
                onAccountContextChanged = { contextChanges.incrementAndGet() },
                grantRepository = grantRepository,
                identityVerifier = StagedLoginIdentityVerifier(gateway),
                verificationDispatcher = Dispatchers.Unconfined
            )

            val demo = installDirectory(findRepoTestExtension("login-manual-demo"), inspector, installer)
            val beta = installDirectory(findRepoTestExtension("login-discovery-beta"), inspector, installer)
            val method = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_verified_session")

            val task1 = coordinator.startLogin(method)
            assertTrue(
                coordinator.submitManualInputs(
                    task1,
                    mapOf(
                        "cookie_header" to "sid=original_sid; csrf=original_csrf".toCharArray(),
                        "access_token" to "original_tok".toCharArray()
                    )
                )
            )
            awaitCoordinatorSettled(coordinator)
            val created = coordinator.confirmSaveNewAccount(task1, "一致性账户").getOrThrow()
            sourceRepository.importNamedSecret(
                created.id,
                NamedSecretField("opaque.extra", NamedSecretType.Opaque),
                "extra_v1",
                replaceConfirmed = false
            )
            val req = beta.descriptor.credentialRequests.single()
            grantRepository.createOrReplace(
                installed = beta,
                requestId = req.id,
                sourceId = created.id,
                confirmedContract = requireNotNull(CredentialRequestContractSnapshot.from(req)),
                confirmedInstallInstanceId = requireNotNull(beta.installationInstanceId),
                currentInstalled = { installer.scan().firstOrNull { it.manifest.id == beta.manifest.id } }
            )
            assertEquals(1, contextChanges.get())

            // 模拟更新第 2 个新字段时发生加密异常（第 1 个新字段已写入 stage 目录，验证绝不会污染在用目录！）
            val task2 = coordinator.startLogin(method)
            assertTrue(
                coordinator.submitManualInputs(
                    task2,
                    mapOf(
                        "cookie_header" to "sid=partial_new_sid; csrf=partial_new_csrf".toCharArray(),
                        "access_token" to CharArray(0)
                    )
                )
            )
            awaitCoordinatorSettled(coordinator)
            // 无关字段复制校验会调用 1 次 getExistingKey，第 1 个新字段写+校验调用 2 次，让第 4 次密钥调用失败：
            switchableKeys.failAfterCalls(3)
            val failedUpdate = coordinator.confirmUpdateExistingAccount(task2, created.id)
            assertTrue(failedUpdate.isFailure)
            switchableKeys.clearFailure()

            // 代际未递增，全部旧字段（含原本将被移除的 original_tok）与无关字段、Grant 均 100% 原样保留！
            assertEquals(1, contextChanges.get())
            assertEquals(
                "original_sid",
                (sourceRepository.readNamedSecret(
                    created.id,
                    NamedSecretField("cookie.session_id", NamedSecretType.Cookie)
                ) as CredentialSecretReadResult.Available).plaintext
            )
            assertEquals(
                "original_csrf",
                (sourceRepository.readNamedSecret(
                    created.id,
                    NamedSecretField("cookie.csrf_token", NamedSecretType.Cookie)
                ) as CredentialSecretReadResult.Available).plaintext
            )
            assertEquals(
                "original_tok",
                (sourceRepository.readNamedSecret(
                    created.id,
                    NamedSecretField("token.access", NamedSecretType.Token)
                ) as CredentialSecretReadResult.Available).plaintext
            )
            assertEquals(
                "extra_v1",
                (sourceRepository.readNamedSecret(
                    created.id,
                    NamedSecretField("opaque.extra", NamedSecretType.Opaque)
                ) as CredentialSecretReadResult.Available).plaintext
            )
            assertTrue(
                secretsDir.resolve(created.id).listFiles().orEmpty().none { it.name.startsWith("stage-") }
            )
        } finally {
            root.deleteRecursively()
        }
    }

    // 场景 19：高并发认证请求读取与多字段凭据更新同时进行时，绝不出现新旧混合凭据或瞬时缺失
    @Test
    fun concurrentCredentialUpdatesAndHttpCommitsNeverObserveMixedOldAndNewSecrets() = withHarness { harness ->
        val dualAuthManifest = """
            {
              "formatVersion": 2,
              "id": "test.concurrent.dual_auth",
              "name": "双字段并发校验扩展",
              "version": "1.0.0",
              "author": "Tester",
              "entry": "main.js",
              "capabilities": ["artist.avatar.lookup"],
              "credentialRequests": [{
                "id": "dual",
                "type": "generic_account",
                "realm": "music.example.com",
                "label": "会话与令牌同时注入",
                "description": "用于并发一致性验证",
                "origin": "https://api.example.com",
                "namedFields": [
                  {
                    "id": "cookie.session_id",
                    "type": "cookie",
                    "required": true,
                    "injection": "cookie",
                    "cookieName": "sid"
                  },
                  {
                    "id": "token.access",
                    "type": "token",
                    "required": true,
                    "injection": "bearer"
                  }
                ]
              }],
              "permissions": { "network": { "origins": ["https://api.example.com"] } }
            }
        """.trimIndent()
        val dualExt = harness.installCustomManifest("dual-auth", dualAuthManifest)
        val cookieField = NamedSecretField("cookie.session_id", NamedSecretType.Cookie)
        val tokenField = NamedSecretField("token.access", NamedSecretType.Token)
        val unrelatedField = NamedSecretField("opaque.keep", NamedSecretType.Opaque)
        val managedSet = setOf(cookieField, tokenField)

        val initialIdentity = VerifiedRemoteAccountIdentity(
            remoteAccountId = "u_concurrent",
            displayName = "并发用户",
            verifiedAtEpochMillis = 1_000L,
            verifiedByExtensionId = dualExt.manifest.id,
            verifiedByLoginMethodId = "m0"
        )
        val source = harness.sourceRepository.createAccountWithNamedSecrets(
            extensionId = dualExt.manifest.id,
            input = CredentialSourceInput("并发账户", "music.example.com"),
            secrets = mapOf(
                cookieField to "sid_gen_0".toCharArray(),
                tokenField to "tok_gen_0".toCharArray(),
                unrelatedField to "stable_note".toCharArray()
            ),
            remoteIdentity = initialIdentity
        )
        harness.grantAccountToExtension(dualExt, "dual", source.id)

        val resolver = CredentialRequestResolver(
            grants = harness.grantStore,
            sources = harness.sourceRepository,
            currentInstalled = { id -> if (id == dualExt.manifest.id) dualExt else null }
        )
        val limiter = GlobalExtensionNetworkLimiter()
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val stopReaders = AtomicBoolean(false)
        val observedCommits = AtomicInteger(0)
        val startGate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(5)

        try {
            val writerFuture = pool.submit(Callable {
                startGate.await()
                for (gen in 1..40) {
                    try {
                        harness.sourceRepository.updateAccountWithNamedSecrets(
                            extensionId = dualExt.manifest.id,
                            sourceId = source.id,
                            expectedRealm = "music.example.com",
                            managedOutputFields = managedSet,
                            secrets = mapOf(
                                cookieField to "sid_gen_$gen".toCharArray(),
                                tokenField to "tok_gen_$gen".toCharArray()
                            ),
                            verifiedIdentity = initialIdentity.copy(verifiedAtEpochMillis = 1_000L + gen)
                        )
                    } catch (t: Throwable) {
                        errors += t
                        break
                    }
                }
                stopReaders.set(true)
            })

            val readerFutures = (1..4).map {
                pool.submit(Callable {
                    startGate.await()
                    while (!stopReaders.get() && errors.isEmpty()) {
                        val admission = limiter.tryAcquireInFlight() ?: continue
                        try {
                            admission.acquireActive()
                            resolver.commit(
                                admission = admission,
                                extensionId = dualExt.manifest.id,
                                installationInstanceId = requireNotNull(dualExt.installationInstanceId),
                                requestId = "dual",
                                targetUrl = "https://api.example.com/check"
                            ).use { committed ->
                                val headers = committed.forTransport()
                                val cookieGen = headers["Cookie"]?.removePrefix("sid=sid_gen_")
                                val bearerGen = headers["Authorization"]?.removePrefix("Bearer tok_gen_")
                                if (cookieGen == null || cookieGen != bearerGen) {
                                    errors += AssertionError(
                                        "Observed mixed or incomplete generation: cookie=${headers["Cookie"]}, auth=${headers["Authorization"]}"
                                    )
                                } else {
                                    observedCommits.incrementAndGet()
                                }
                            }
                        } catch (t: Throwable) {
                            errors += t
                        } finally {
                            admission.close()
                        }
                    }
                })
            }

            startGate.countDown()
            writerFuture.get()
            readerFutures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }

        assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
        assertTrue("Expected concurrent reader commits to run", observedCommits.get() > 0)
        assertEquals("sid_gen_40", harness.readPlaintext(source.id, cookieField))
        assertEquals("tok_gen_40", harness.readPlaintext(source.id, tokenField))
        assertEquals("stable_note", harness.readPlaintext(source.id, unrelatedField))
    }

    // 场景 20 & 24 & 25：进程异常退出后的孤儿暂存清理与损坏指针安全降级、历史格式兼容及代际切换后的高级管理回归
    @Test
    fun crashRecoverySafeDegradationLegacyCompatibilityAndPostUpdateAdvancedManagementWork() = withHarness { harness ->
        // 24. 预写旧版 sources.json（含无 remoteIdentity 的 generic_account 及旧停用 webdav 记录）与旧 .oauth 限制标记
        val legacySourcesFile = harness.sourcesRoot.resolve("sources.json")
        legacySourcesFile.parentFile?.mkdirs()
        legacySourcesFile.writeText(
            """
                {
                  "format": 1,
                  "sources": [
                    {
                      "id": "cs_legacy-generic-01",
                      "type": "generic_account",
                      "label": "旧版通用账户",
                      "realm": "music.example.com",
                      "publicFields": {}
                    },
                    {
                      "id": "cs_retired-webdav-01",
                      "type": "webdav",
                      "label": "旧版 WebDAV",
                      "publicFields": { "endpoint": "https://dav.example.com" }
                    }
                  ]
                }
            """.trimIndent(),
            StandardCharsets.UTF_8
        )
        val cookieField = NamedSecretField("cookie.session_id", NamedSecretType.Cookie)
        harness.sourceRepository.putNamedSecret("cs_legacy-generic-01", cookieField, "v15_cookie_val")
        assertEquals(2, harness.sourceRepository.list().size)
        assertEquals("v15_cookie_val", harness.readPlaintext("cs_legacy-generic-01", cookieField))
        assertTrue(harness.sourceRepository.get("cs_retired-webdav-01")!!.isLegacyUnsupported)

        // 20a. 模拟更新中途进程异常崩溃，在账户目录下残留未提交的 stage-crashed 目录与指针 .tmp 文件
        val demo = harness.installRepoExtension("login-manual-demo")
        val beta = harness.installRepoExtension("login-discovery-beta")
        harness.enqueueJsonResponse(200, """{"data":{"user":{"id":"u_crash_test","display_name":"崩溃恢复号"}}}""")
        val t1 = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(demo.manifest.id, "manual_verified_session")
        )
        assertTrue(
            harness.coordinator.submitManualInputs(
                t1,
                mapOf("cookie_header" to "sid=stable_before_crash".toCharArray(), "access_token" to CharArray(0))
            )
        )
        harness.awaitVerificationSettled()
        val account = harness.coordinator.confirmSaveNewAccount(t1, "崩溃测试账户").getOrThrow()
        harness.grantAccountToExtension(beta, "session", account.id)

        val accountSecretDir = harness.secretsRoot.resolve(account.id)
        val orphanStageDir = accountSecretDir.resolve("stage-crashed-uuid").apply { mkdirs() }
        orphanStageDir.resolve("cookie.session_id~Cookie.secret").writeBytes(ByteArray(32) { 0x7F })
        accountSecretDir.resolve("active-v2.ptr.orphan.tmp").writeText("gen-missing", StandardCharsets.UTF_8)

        // 恢复前直接读取仍 100% 命中原 named-v1 密文；执行启动恢复后孤儿 stage-* 与 .tmp 被彻底清除
        assertEquals("stable_before_crash", harness.readPlaintext(account.id, cookieField))
        harness.sourceRepository.recoverAccountSecretStorage(account.id)
        assertFalse(orphanStageDir.exists())
        assertFalse(accountSecretDir.resolve("active-v2.ptr.orphan.tmp").exists())
        assertEquals("stable_before_crash", harness.readPlaintext(account.id, cookieField))

        // 25. 完成一次正常凭据更新（切换至 active-v2.ptr -> gen-*）后，原有高级凭据管理增删改与重命名全部正常
        harness.enqueueJsonResponse(200, """{"data":{"user":{"id":"u_crash_test","display_name":"崩溃恢复号"}}}""")
        val t2 = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(demo.manifest.id, "manual_verified_session")
        )
        assertTrue(
            harness.coordinator.submitManualInputs(
                t2,
                mapOf("cookie_header" to "sid=after_gen_switch".toCharArray(), "access_token" to CharArray(0))
            )
        )
        harness.awaitVerificationSettled()
        harness.coordinator.confirmUpdateExistingAccount(t2, account.id).getOrThrow()
        assertTrue(accountSecretDir.resolve("active-v2.ptr").isFile)

        val renamed = harness.sourceRepository.save(
            account.id,
            CredentialSourceInput("重命名后账户", "music.example.com")
        )
        assertEquals("重命名后账户", renamed.label)
        assertEquals("u_crash_test", renamed.remoteIdentity?.remoteAccountId)

        val extraToken = NamedSecretField("token.manual_added", NamedSecretType.Token)
        harness.sourceRepository.importNamedSecret(account.id, extraToken, "manual_tok_99", replaceConfirmed = false)
        assertEquals("manual_tok_99", harness.readPlaintext(account.id, extraToken))
        harness.sourceRepository.deleteNamedSecret(account.id, extraToken)
        assertEquals(
            CredentialSecretReadResult.NotConfigured,
            harness.sourceRepository.readNamedSecret(account.id, extraToken)
        )

        // 20b. 模拟极端文件系统损坏导致 active-v2.ptr 指向缺失代际：受影响账户安全降级为 Unavailable，不崩溃且可正常移除
        accountSecretDir.resolve("active-v2.ptr").writeText("gen-corrupted-missing", StandardCharsets.UTF_8)
        assertEquals(CredentialSecretState.Unavailable, harness.sourceRepository.namedSecretState(account.id, cookieField))
        assertTrue(
            harness.sourceRepository.readNamedSecret(account.id, cookieField) is CredentialSecretReadResult.Unavailable
        )
        val matchAfterCorruption = harness.sourceRepository.match(
            renamed,
            beta.descriptor.credentialRequests.single()
        )
        assertFalse(matchAfterCorruption.fullyReady)
        assertEquals(listOf("cookie.session_id"), matchAfterCorruption.unavailableRequiredFields)

        val grantSummary = harness.grantRepository.evaluateForCredentialSource(account.id, harness.installer.scan())
        assertEquals(
            AccountExtensionAuthorizationState.CredentialUnavailable,
            grantSummary.extensions.single().state
        )
        // 其他未受影响的账户（cs_legacy-generic-01）继续正常读取！
        assertEquals("v15_cookie_val", harness.readPlaintext("cs_legacy-generic-01", cookieField))
        // 用户仍可干净删除损坏账户及其关联授权
        assertTrue(harness.sourceRepository.delete(account.id))
        assertNull(harness.sourceRepository.get(account.id))
        assertTrue(harness.grantStore.grantsForCredentialSource(account.id).isEmpty())
    }

    // 补充：并发重复确认更新已有账户防重保护 + 元数据写盘失败时指针回滚补偿验证
    @Test
    fun duplicateUpdateConfirmAndMetadataWriteFailureRollbackCleanly() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val method = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_verified_session")
        val cookieField = NamedSecretField("cookie.session_id", NamedSecretType.Cookie)

        harness.enqueueJsonResponse(200, """{"data":{"user":{"id":"u_dup_update","display_name":"防重测试"}}}""")
        val t1 = harness.coordinator.startLogin(method)
        assertTrue(
            harness.coordinator.submitManualInputs(
                t1,
                mapOf("cookie_header" to "sid=v1_initial".toCharArray(), "access_token" to CharArray(0))
            )
        )
        harness.awaitVerificationSettled()
        val created = harness.coordinator.confirmSaveNewAccount(t1, "防重账户").getOrThrow()
        assertEquals(1, harness.accountContextChangedCount.get())

        // 1. 多线程并发点击“更新账户凭据”仅允许单次成功认领提交
        harness.enqueueJsonResponse(200, """{"data":{"user":{"id":"u_dup_update","display_name":"防重测试"}}}""")
        val t2 = harness.coordinator.startLogin(method)
        assertTrue(
            harness.coordinator.submitManualInputs(
                t2,
                mapOf("cookie_header" to "sid=v2_once_only".toCharArray(), "access_token" to CharArray(0))
            )
        )
        harness.awaitVerificationSettled()

        val pool = Executors.newFixedThreadPool(2)
        try {
            val startGate = CountDownLatch(1)
            val futures = (1..2).map {
                pool.submit(Callable {
                    startGate.await()
                    harness.coordinator.confirmUpdateExistingAccount(t2, created.id)
                })
            }
            startGate.countDown()
            val results = futures.map { it.get() }
            assertEquals(1, results.count { it.isSuccess })
            assertEquals(1, results.count { it.isFailure })
        } finally {
            pool.shutdownNow()
        }
        assertEquals(2, harness.accountContextChangedCount.get())
        assertEquals("v2_once_only", harness.readPlaintext(created.id, cookieField))

        // 2. 模拟密文指针切换成功后，sources.json.tmp 被同名目录阻塞导致元数据写盘抛出异常 -> 密文指针必须完整回滚至 v2_once_only！
        harness.enqueueJsonResponse(200, """{"data":{"user":{"id":"u_dup_update","display_name":"更新失败名"}}}""")
        val t3 = harness.coordinator.startLogin(method)
        assertTrue(
            harness.coordinator.submitManualInputs(
                t3,
                mapOf("cookie_header" to "sid=v3_should_rollback".toCharArray(), "access_token" to CharArray(0))
            )
        )
        harness.awaitVerificationSettled()

        val blockerDir = harness.sourcesRoot.resolve("sources.json.tmp").apply { mkdirs() }
        try {
            val blockedResult = harness.coordinator.confirmUpdateExistingAccount(t3, created.id)
            assertTrue(blockedResult.isFailure)
        } finally {
            blockerDir.deleteRecursively()
        }

        assertEquals(2, harness.accountContextChangedCount.get())
        assertEquals("v2_once_only", harness.readPlaintext(created.id, cookieField))
        assertEquals("防重测试", harness.sourceRepository.get(created.id)?.remoteIdentity?.displayName)
    }

    // 阶段 6B.1：通用 Authorization Scheme（如 OAuth）从录入、身份验证、加密保存、显式授权到重登更新与授权保留完整闭环
    @Test
    fun customAuthorizationSchemeLoginVerificationExplicitGrantReloginMatchAndUpdateRetainGrant() = withHarness { harness ->
        val invalidSchemeManifests = listOf(
            """{"fieldId":"token.access","injection":"authorization"}""",
            """{"fieldId":"token.access","injection":"authorization","scheme":""}""",
            """{"fieldId":"token.access","injection":"authorization","scheme":"OAuth\r\nX-Injected: 1"}""",
            """{"fieldId":"token.access","injection":"authorization","scheme":"OAuth Bearer"}""",
            """{"fieldId":"token.access","injection":"bearer","scheme":"Bearer"}""",
            """{"fieldId":"token.access","injection":"authorization","scheme":"OAuth"},{"fieldId":"token.alt","injection":"bearer"}"""
        )
        invalidSchemeManifests.forEachIndexed { idx, badInjections ->
            val badManifest = """
                {
                  "formatVersion": 2,
                  "id": "test.bad.scheme.$idx",
                  "name": "非法方案测试",
                  "version": "1.0.0",
                  "author": "Tester",
                  "entry": "main.js",
                  "capabilities": ["artist.avatar.lookup"],
                  "loginMethods": [{
                    "id": "m",
                    "realm": "audio.example.com",
                    "platformName": "Audio Example",
                    "label": "手动令牌登录",
                    "outputs": [
                      { "id": "token.access", "type": "token", "required": true },
                      { "id": "token.alt", "type": "token", "required": false }
                    ],
                    "identityVerification": {
                      "request": {
                        "url": "https://api-v2.audio.example.com/me",
                        "method": "GET",
                        "injections": [ $badInjections ]
                      },
                      "response": { "accountId": "${'$'}.id" }
                    },
                    "execution": {
                      "kind": "manual",
                      "inputs": [{
                        "id": "tok",
                        "label": "令牌",
                        "mapping": { "kind": "direct", "outputFieldId": "token.access" }
                      }]
                    }
                  }],
                  "permissions": { "network": { "origins": ["https://*.audio.example.com"] } }
                }
            """.trimIndent()
            assertTrue(
                "Expected bad identityVerification scheme manifest #$idx to fail",
                runCatching { harness.installCustomManifest("bad-scheme-$idx", badManifest) }.isFailure
            )
        }

        val oauthExtensionManifest = """
            {
              "formatVersion": 2,
              "id": "example.oauth.scheme",
              "name": "OAuth Scheme Audio",
              "version": "1.0.0",
              "author": "Tester",
              "entry": "main.js",
              "capabilities": ["artist.avatar.lookup"],
              "credentialRequests": [{
                "id": "account_session",
                "type": "generic_account",
                "realm": "audio.example.com",
                "requirement": "optional",
                "label": "账户会话",
                "description": "访问已授权账户数据",
                "origin": "https://api-v2.audio.example.com",
                "namedFields": [{
                  "id": "token.access",
                  "type": "token",
                  "required": true,
                  "injection": "authorization",
                  "scheme": "OAuth"
                }]
              }],
              "loginMethods": [{
                "id": "manual_oauth_token",
                "realm": "audio.example.com",
                "platformName": "Audio Example",
                "label": "手动 OAuth 令牌登录",
                "outputs": [{ "id": "token.access", "type": "token", "required": true }],
                "identityVerification": {
                  "request": {
                    "url": "https://api-v2.audio.example.com/me",
                    "method": "GET",
                    "headers": { "Accept": "application/json" },
                    "injections": [{
                      "fieldId": "token.access",
                      "injection": "authorization",
                      "scheme": "OAuth"
                    }]
                  },
                  "response": {
                    "accountId": "${'$'}.id",
                    "accountName": "${'$'}.username",
                    "avatar": "${'$'}.avatar_url"
                  }
                },
                "execution": {
                  "kind": "manual",
                  "inputs": [{
                    "id": "oauth_token",
                    "label": "OAuth 令牌",
                    "mapping": { "kind": "direct", "outputFieldId": "token.access" }
                  }]
                }
              }],
              "permissions": { "network": { "origins": ["https://*.audio.example.com"] } }
            }
        """.trimIndent()

        val installed = harness.installCustomManifest("oauth-scheme-ext", oauthExtensionManifest)
        val method = ExtensionLoginMethodIdentity(installed.manifest.id, "manual_oauth_token")
        val tokenField = NamedSecretField("token.access", NamedSecretType.Token)

        // 1. 误带 "OAuth " 前缀时在本地直接拒绝，不发起网络请求且不回显令牌明文
        val task1 = harness.coordinator.startLogin(method)
        assertFalse(
            harness.coordinator.submitManualInputs(
                task1,
                mapOf("oauth_token" to "OAuth 2-290000-888-first_secret".toCharArray())
            )
        )
        val invalidInputState = harness.coordinator.state.value as LoginExecutionState.Interacting
        assertFalse(invalidInputState.validationError.orEmpty().contains("first_secret"))

        // 2. 提交合法纯令牌值 -> 发起 Authorization: OAuth <token> 远程身份验证并提取数字 ID、用户名、头像
        var capturedFirstAuthHeader: String? = null
        harness.enqueueJsonResponse(
            statusCode = 200,
            json = """{"id":23667548,"kind":"user","username":"Sound User","avatar_url":"https://cdn.audio.example.com/avatar-large.jpg"}"""
        ) { req ->
            capturedFirstAuthHeader = req.headers["Authorization"]
        }
        assertTrue(
            harness.coordinator.submitManualInputs(
                task1,
                mapOf("oauth_token" to "2-290000-888-first_secret".toCharArray())
            )
        )
        val confirm1 = harness.awaitVerificationSettled() as LoginExecutionState.AwaitingSaveConfirmation
        assertEquals("OAuth 2-290000-888-first_secret", capturedFirstAuthHeader)
        assertEquals("23667548", confirm1.verifiedIdentity?.remoteAccountId)
        assertEquals("Sound User", confirm1.verifiedIdentity?.displayName)
        assertEquals("https://cdn.audio.example.com/avatar-large.jpg", confirm1.verifiedIdentity?.avatarUrl)
        assertTrue(confirm1.matchedAccounts.isEmpty())

        // 3. 确认加密保存 -> 不隐式创建 Grant；随后显式授权 -> 正式请求解析出相同的 Authorization: OAuth <token>
        val savedAccount = harness.coordinator.confirmSaveNewAccount(task1, "我的测试账户").getOrThrow()
        assertTrue(harness.grantStore.allGrants().isEmpty())

        harness.grantAccountToExtension(installed, "account_session", savedAccount.id)
        val resolver = CredentialRequestResolver(
            grants = harness.grantStore,
            sources = harness.sourceRepository,
            currentInstalled = { id -> if (id == installed.manifest.id) installed else null }
        )
        val limiter = GlobalExtensionNetworkLimiter()
        limiter.tryAcquireInFlight()!!.also { it.acquireActive() }.use { admission ->
            resolver.commit(
                admission = admission,
                extensionId = installed.manifest.id,
                installationInstanceId = requireNotNull(installed.installationInstanceId),
                requestId = "account_session",
                targetUrl = "https://api-v2.audio.example.com/me"
            ).use { committed ->
                assertEquals("OAuth 2-290000-888-first_secret", committed.forTransport()["Authorization"])
            }
        }

        // 4. 使用新的 JWT 格式令牌重新登录同一远程账户 ID -> 命中已有账户匹配，确认更新后保留原有显式授权且注入新令牌
        var capturedSecondAuthHeader: String? = null
        val refreshedJwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIyMzY2NzU0OCJ9.updated_sig-123"
        harness.enqueueJsonResponse(
            statusCode = 200,
            json = """{"id":23667548,"kind":"user","username":"Sound User Renamed","avatar_url":"https://cdn.audio.example.com/avatar-v2.jpg"}"""
        ) { req ->
            capturedSecondAuthHeader = req.headers["Authorization"]
        }
        val task2 = harness.coordinator.startLogin(method)
        assertTrue(
            harness.coordinator.submitManualInputs(
                task2,
                mapOf("oauth_token" to refreshedJwt.toCharArray())
            )
        )
        val confirm2 = harness.awaitVerificationSettled() as LoginExecutionState.AwaitingSaveConfirmation
        assertEquals("OAuth $refreshedJwt", capturedSecondAuthHeader)
        val matchedCandidate = confirm2.matchedAccounts.single()
        assertEquals(savedAccount.id, matchedCandidate.source.id)
        assertEquals(1, matchedCandidate.affectedAuthorizations.size)

        val updatedAccount = harness.coordinator.confirmUpdateExistingAccount(task2, savedAccount.id).getOrThrow()
        assertEquals(savedAccount.id, updatedAccount.id)
        assertEquals("我的测试账户", updatedAccount.label)
        assertEquals("Sound User Renamed", updatedAccount.remoteIdentity?.displayName)
        assertEquals(refreshedJwt, harness.readPlaintext(savedAccount.id, tokenField))

        val evalAfterUpdate = harness.grantRepository.evaluate(
            installed = installed,
            requestId = "account_session"
        )
        assertTrue(evalAfterUpdate.usable)

        limiter.tryAcquireInFlight()!!.also { it.acquireActive() }.use { admission ->
            resolver.commit(
                admission = admission,
                extensionId = installed.manifest.id,
                installationInstanceId = requireNotNull(installed.installationInstanceId),
                requestId = "account_session",
                targetUrl = "https://api-v2.audio.example.com/users/23667548/playlists"
            ).use { committed ->
                assertEquals("OAuth $refreshedJwt", committed.forTransport()["Authorization"])
            }
        }
    }

    private sealed interface ScriptedHttpAction {
        data class Immediate(
            val response: ExtensionHttpResponse,
            val inspectRequest: (ExtensionHttpRequest) -> Unit
        ) : ScriptedHttpAction

        data class Failing(val error: Exception) : ScriptedHttpAction

        data class Deferred(
            val deferred: CompletableDeferred<ExtensionHttpResponse>,
            val entered: CompletableDeferred<Unit>? = null
        ) : ScriptedHttpAction
    }

    private class TestHarness(
        val root: File,
        val sourcesRoot: File,
        val secretsRoot: File,
        val sourceRepository: CredentialSourceRepository,
        val grantStore: CredentialGrantStore,
        val grantRepository: CredentialGrantRepository,
        val inspector: ExtensionPackageInspector,
        val installer: ExtensionPackageInstaller,
        val coordinator: LoginExecutionCoordinator,
        val accountContextChangedCount: AtomicInteger,
        val clockMillis: AtomicLong,
        val extensionEnabled: AtomicBoolean,
        val capturedRequests: MutableList<ExtensionHttpRequest>,
        val gatewayLogs: MutableList<String>,
        private val scriptedActions: ArrayDeque<ScriptedHttpAction>
    ) {
        fun awaitVerificationSettled(): LoginExecutionState =
            awaitCoordinatorSettled(coordinator)

        fun enqueueJsonResponse(
            statusCode: Int,
            json: String,
            inspectRequest: (ExtensionHttpRequest) -> Unit = {}
        ) {
            scriptedActions.addLast(
                ScriptedHttpAction.Immediate(
                    response = ExtensionHttpResponse(
                        statusCode = statusCode,
                        headers = mapOf("Content-Type" to listOf("application/json")),
                        body = json.toByteArray(StandardCharsets.UTF_8)
                    ),
                    inspectRequest = inspectRequest
                )
            )
        }

        fun enqueueFailure(error: Exception) {
            scriptedActions.addLast(ScriptedHttpAction.Failing(error))
        }

        fun enqueueDeferred(
            deferred: CompletableDeferred<ExtensionHttpResponse>,
            entered: CompletableDeferred<Unit>? = null
        ) {
            scriptedActions.addLast(ScriptedHttpAction.Deferred(deferred, entered))
        }

        fun installRepoExtension(folderName: String): InstalledExtension =
            installDirectory(findRepoTestExtension(folderName), inspector, installer)

        fun installCustomManifest(name: String, manifestJson: String): InstalledExtension {
            val bytes = zipBytes(manifestJson, "globalThis.flowtoneExtension = {};")
            val preview = inspector.inspect("$name.flowtone", bytes, installer.scan().map { it.descriptor })
            return inspector.consumeSnapshot(requireNotNull(preview.snapshotHandle)) { pkgName, input ->
                installer.install(pkgName, input)
            }
        }

        fun grantAccountToExtension(installed: InstalledExtension, requestId: String, sourceId: String) {
            val req = installed.descriptor.credentialRequests.first { it.id == requestId }
            val snapshot = requireNotNull(CredentialRequestContractSnapshot.from(req))
            grantRepository.createOrReplace(
                installed = installed,
                requestId = requestId,
                sourceId = sourceId,
                confirmedContract = snapshot,
                confirmedInstallInstanceId = requireNotNull(installed.installationInstanceId),
                currentInstalled = { installer.scan().firstOrNull { it.manifest.id == installed.manifest.id } }
            )
        }

        fun readPlaintext(sourceId: String, field: NamedSecretField): String {
            val res = sourceRepository.readNamedSecret(sourceId, field)
            assertTrue("Expected Available for ${field.id} but got $res", res is CredentialSecretReadResult.Available)
            return (res as CredentialSecretReadResult.Available).plaintext
        }
    }

    private fun withHarness(block: (TestHarness) -> Unit) {
        val root = Files.createTempDirectory("flowtone-phase6b-test").toFile()
        try {
            val sourcesRoot = root.resolve("sources")
            val secretsRoot = root.resolve("secrets")
            val secretStore = CredentialSecretStore(secretsRoot, StaticAesKeyProvider())
            val sourceStore = CredentialSourceStore(sourcesRoot)
            val grantStore = CredentialGrantStore(root.resolve("grants"))
            val sourceRepository = CredentialSourceRepository(sourceStore, secretStore, grantStore)
            val grantRepository = CredentialGrantRepository(grantStore, sourceRepository)
            val inspector = ExtensionPackageInspector(root.resolve("previews"))
            val installer = ExtensionPackageInstaller(root.resolve("extensions"))
            val contextChanges = AtomicInteger(0)
            val clockMillis = AtomicLong(1_765_000_000_000L)
            val extensionEnabled = AtomicBoolean(true)
            val capturedRequests = Collections.synchronizedList(mutableListOf<ExtensionHttpRequest>())
            val gatewayLogs = Collections.synchronizedList(mutableListOf<String>())
            val scriptedActions = ArrayDeque<ScriptedHttpAction>()

            val transport = ExtensionHttpTransport { req, authorizeUrl ->
                authorizeUrl(req.url)
                val copiedReq = req.copy(headers = req.headers.toMap())
                capturedRequests += copiedReq
                val next = synchronized(scriptedActions) {
                    if (scriptedActions.isEmpty()) error("No scripted HTTP response queued for ${req.url}")
                    scriptedActions.removeFirst()
                }
                when (next) {
                    is ScriptedHttpAction.Immediate -> {
                        next.inspectRequest(copiedReq)
                        next.response
                    }
                    is ScriptedHttpAction.Failing -> throw next.error
                    is ScriptedHttpAction.Deferred -> {
                        next.entered?.complete(Unit)
                        next.deferred.await()
                    }
                }
            }
            val gateway = ExtensionNetworkGateway(
                transport = transport,
                logger = { event, details -> gatewayLogs += "$event $details" }
            )
            val verifier = StagedLoginIdentityVerifier(
                gateway = gateway,
                nowEpochMillis = clockMillis::get
            )
            val coordinator = LoginExecutionCoordinator(
                sourceRepository = sourceRepository,
                installedExtensions = { installer.scan() },
                onAccountContextChanged = { contextChanges.incrementAndGet() },
                grantRepository = grantRepository,
                identityVerifier = verifier,
                isExtensionEnabled = { !it.installationInstanceId.isNullOrBlank() && extensionEnabled.get() },
                verificationDispatcher = Dispatchers.Unconfined
            )
            try {
                block(
                    TestHarness(
                        root = root,
                        sourcesRoot = sourcesRoot,
                        secretsRoot = secretsRoot,
                        sourceRepository = sourceRepository,
                        grantStore = grantStore,
                        grantRepository = grantRepository,
                        inspector = inspector,
                        installer = installer,
                        coordinator = coordinator,
                        accountContextChangedCount = contextChanges,
                        clockMillis = clockMillis,
                        extensionEnabled = extensionEnabled,
                        capturedRequests = capturedRequests,
                        gatewayLogs = gatewayLogs,
                        scriptedActions = scriptedActions
                    )
                )
            } finally {
                coordinator.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    companion object {
        private fun awaitCoordinatorSettled(coordinator: LoginExecutionCoordinator): LoginExecutionState =
            runBlocking {
                withTimeout(5_000) {
                    coordinator.state.first { it !is LoginExecutionState.VerifyingIdentity }
                }
            }

        private fun assertManifestRejected(rawManifest: String) {
            try {
                ExtensionManifestParser.parseNormalized(rawManifest)
                fail("Expected IllegalArgumentException for invalid manifest:\n$rawManifest")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
        }

        private fun verifiedManualManifest(
            id: String = "test.verified.contract",
            realm: String = "music.example.com",
            verifyUrl: String = "https://api.example.com/me",
            headersJson: String = "{}",
            injectionsJson: String = """[{"fieldId":"cookie.session_id","injection":"cookie","cookieName":"sid"}]""",
            accountIdPath: String = "$.id",
            allowedOrigins: List<String> = listOf("https://api.example.com")
        ): String {
            val originsArray = allowedOrigins.joinToString(",") { "\"$it\"" }
            return """
                {
                  "formatVersion": 2,
                  "id": "$id",
                  "name": "验证契约测试扩展",
                  "version": "1.0.0",
                  "author": "Tester",
                  "entry": "main.js",
                  "capabilities": [],
                  "loginMethods": [{
                    "id": "verified_method",
                    "realm": "$realm",
                    "platformName": "测试音乐平台",
                    "label": "带验证登录",
                    "outputs": [
                      { "id": "cookie.session_id", "type": "cookie", "required": true },
                      { "id": "token.access", "type": "token", "required": false }
                    ],
                    "identityVerification": {
                      "request": {
                        "url": "$verifyUrl",
                        "method": "GET",
                        "headers": $headersJson,
                        "injections": $injectionsJson
                      },
                      "response": {
                        "accountId": "$accountIdPath",
                        "accountName": "$.username"
                      }
                    },
                    "execution": {
                      "kind": "manual",
                      "inputs": [
                        {
                          "id": "sid_in",
                          "label": "会话",
                          "mapping": { "kind": "direct", "outputFieldId": "cookie.session_id" }
                        },
                        {
                          "id": "tok_in",
                          "label": "令牌",
                          "mapping": { "kind": "direct", "outputFieldId": "token.access" }
                        }
                      ]
                    }
                  }],
                  "permissions": {
                    "network": {
                      "origins": [$originsArray]
                    }
                  }
                }
            """.trimIndent()
        }

        private fun musicExtensionRequiringBearerManifest(): String = """
            {
              "formatVersion": 2,
              "id": "test.music.bearer_only",
              "name": "令牌音乐扩展 C",
              "version": "1.0.0",
              "author": "开发者 E",
              "entry": "main.js",
              "capabilities": ["artist.avatar.lookup"],
              "credentialRequests": [{
                "id": "api_token",
                "type": "generic_account",
                "realm": "music.example.com",
                "label": "API 访问令牌",
                "description": "用于测试可选输出未提供时既有授权自动暂停可用",
                "origin": "https://api.example.com",
                "namedFields": [{
                  "id": "token.access",
                  "type": "token",
                  "required": true,
                  "injection": "bearer"
                }]
              }],
              "permissions": {
                "network": {
                  "origins": ["https://api.example.com"]
                }
              }
            }
        """.trimIndent()

        private fun findRepoTestExtension(folderName: String): File {
            val candidates = listOf(
                File("extensions/$folderName"),
                File("../extensions/$folderName")
            )
            return candidates.firstOrNull { it.resolve("manifest.json").isFile }
                ?: error("未找到测试扩展目录：$folderName")
        }

        private fun installDirectory(
            dir: File,
            inspector: ExtensionPackageInspector,
            installer: ExtensionPackageInstaller
        ): InstalledExtension {
            val bytes = zipBytes(
                dir.resolve("manifest.json").readText(),
                dir.resolve("main.js").readText()
            )
            val preview = inspector.inspect("${dir.name}.flowtone", bytes, installer.scan().map { it.descriptor })
            return inspector.consumeSnapshot(requireNotNull(preview.snapshotHandle)) { name, input ->
                installer.install(name, input)
            }
        }

        private fun zipBytes(manifest: String, mainJs: String): ByteArrayInputStream {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("main.js"))
                zip.write(mainJs.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            return ByteArrayInputStream(out.toByteArray())
        }
    }

    private class StaticAesKeyProvider : CredentialSecretKeyProvider {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun getExistingKey(): SecretKey = key
        override fun getOrCreateKey(): SecretKey = key
        override fun recreateKey(): SecretKey = key
    }

    private class SwitchableFailureKeyProvider : CredentialSecretKeyProvider {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        private val remainingBeforeFailure = AtomicInteger(-1)

        fun failAfterCalls(succeedCalls: Int) {
            remainingBeforeFailure.set(succeedCalls)
        }

        fun clearFailure() {
            remainingBeforeFailure.set(-1)
        }

        private fun nextKey(): SecretKey {
            val current = remainingBeforeFailure.get()
            if (current >= 0) {
                if (current == 0) {
                    throw IllegalStateException("Simulated keystore failure during update")
                }
                remainingBeforeFailure.decrementAndGet()
            }
            return key
        }

        override fun getExistingKey(): SecretKey = nextKey()
        override fun getOrCreateKey(): SecretKey = nextKey()
        override fun recreateKey(): SecretKey = nextKey()
    }
}
