package ink.tenqui.flowtone.data.online.login

import ink.tenqui.flowtone.app.SecondaryDestination
import ink.tenqui.flowtone.app.popCompletedCredentialLoginFlow
import ink.tenqui.flowtone.app.SecondaryNavigationState
import ink.tenqui.flowtone.data.online.capability.ExtensionRuntimeCapabilityPolicy
import ink.tenqui.flowtone.data.online.credential.CredentialGrantRepository
import ink.tenqui.flowtone.data.online.credential.CredentialGrantStore
import ink.tenqui.flowtone.data.online.credential.CredentialRequestContractSnapshot
import ink.tenqui.flowtone.data.online.credential.CredentialRequestResolver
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
import ink.tenqui.flowtone.data.online.network.ExtensionHttpMethod
import ink.tenqui.flowtone.data.online.network.ExtensionHttpRequest
import ink.tenqui.flowtone.data.online.network.ExtensionHttpResponse
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkGateway
import ink.tenqui.flowtone.data.online.packageformat.ExtensionManifestParser
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageInspector
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageInstaller
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.ui.screens.buildManualLoginCompletionPresentation
import ink.tenqui.flowtone.ui.screens.buildManualLoginHeaderPresentation
import ink.tenqui.flowtone.ui.screens.buildManualLoginInputPresentations
import ink.tenqui.flowtone.ui.screens.eligibleExtensionsForSavedAccount
import kotlinx.coroutines.runBlocking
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
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class ManualLoginExecutionTest {

    // 1. 历史 loginMethods 正常解析，保持不可执行状态
    @Test
    fun legacyLoginMethodsParseNormallyAndRemainNonExecutable() {
        val alphaManifest = findRepoTestExtension("login-discovery-alpha").resolve("manifest.json").readText()
        val betaManifest = findRepoTestExtension("login-discovery-beta").resolve("manifest.json").readText()

        val alpha = installedFromManifest(alphaManifest)
        val beta = installedFromManifest(betaManifest)

        assertTrue(alpha.descriptor.loginMethods.all { !it.isExecutableInCurrentHost })
        assertTrue(beta.descriptor.loginMethods.all { !it.isExecutableInCurrentHost })

        val aggregated = ExtensionLoginMethodCatalog.aggregatePlatforms(listOf(alpha, beta))
        assertEquals(1, aggregated.size)
        assertEquals(3, aggregated.single().methods.size)
        assertTrue(aggregated.single().methods.all { !it.executionAvailable })
    }

    // 2. manual 执行契约正常解析，具备安装实例时标记可执行
    @Test
    fun manualExecutionContractParsesAndMarksExecutionAvailable() {
        val demoManifest = findRepoTestExtension("login-manual-demo").resolve("manifest.json").readText()
        val installed = installedFromManifest(demoManifest)

        assertEquals(3, installed.descriptor.loginMethods.size)
        assertTrue(
            installed.descriptor.loginMethods.all {
                it.isExecutableInCurrentHost(installed.descriptor.networkPermissions)
            }
        )

        val platforms = ExtensionLoginMethodCatalog.aggregatePlatforms(listOf(installed))
        assertEquals(1, platforms.size)
        val methods = platforms.single().methods
        assertEquals(3, methods.size)
        assertTrue(methods.all { it.executionAvailable })
        assertNotNull(methods[0].description)

        // 若缺少有效 installationInstanceId，则即使声明了 manual 也不允许标记为可执行
        val unverifiedInstall = installed.copy(installationInstanceId = null)
        val unverifiedPlatforms = ExtensionLoginMethodCatalog.aggregatePlatforms(listOf(unverifiedInstall))
        assertTrue(unverifiedPlatforms.single().methods.all { !it.executionAvailable })
    }

    // 3. 非法字段映射、未知执行类型及非法声明被严格拒绝
    @Test
    fun invalidFieldMappingsAndUnknownExecutionKindsAreRejected() {
        // 3a. 未知 execution.kind（包括尚未开放的 oauth_pkce / browser / script）必须拒绝
        for (unsupportedKind in listOf("oauth_pkce", "browser", "script", "form", "unknown")) {
            assertManifestRejected(
                manualLoginManifestJson(
                    outputsJson = """[{"id":"token.access","type":"token","required":true}]""",
                    executionJson = """{"kind":"$unsupportedKind","inputs":[]}"""
                )
            )
        }

        // 3b. 输出映射引用不存在的 outputFieldId
        assertManifestRejected(
            manualLoginManifestJson(
                outputsJson = """[{"id":"cookie.sid","type":"cookie","required":true}]""",
                executionJson = """
                    {
                      "kind": "manual",
                      "inputs": [{
                        "id": "sid",
                        "label": "会话",
                        "mapping": { "kind": "direct", "outputFieldId": "cookie.missing" }
                      }]
                    }
                """.trimIndent()
            )
        )

        // 3c. cookie_header 映射到非 Cookie 类型输出字段（类型不匹配）
        assertManifestRejected(
            manualLoginManifestJson(
                outputsJson = """[{"id":"token.access","type":"token","required":true}]""",
                executionJson = """
                    {
                      "kind": "manual",
                      "inputs": [{
                        "id": "cookie_str",
                        "label": "Cookie",
                        "mapping": {
                          "kind": "cookie_header",
                          "cookieMappings": [{ "cookieName": "sid", "outputFieldId": "token.access" }]
                        }
                      }]
                    }
                """.trimIndent()
            )
        )

        // 3d. 多个输入重复写入同一个 outputFieldId（映射歧义）
        assertManifestRejected(
            manualLoginManifestJson(
                outputsJson = """[{"id":"cookie.sid","type":"cookie","required":true}]""",
                executionJson = """
                    {
                      "kind": "manual",
                      "inputs": [
                        {
                          "id": "in_1",
                          "label": "输入一",
                          "mapping": { "kind": "direct", "outputFieldId": "cookie.sid" }
                        },
                        {
                          "id": "in_2",
                          "label": "输入二",
                          "mapping": { "kind": "direct", "outputFieldId": "cookie.sid" }
                        }
                      ]
                    }
                """.trimIndent()
            )
        )

        // 3e. 重复的输入 ID、重复的输出 ID、重复的 cookieName、非法 cookieName
        assertManifestRejected(
            manualLoginManifestJson(
                outputsJson = """
                    [
                      {"id":"cookie.sid","type":"cookie","required":true},
                      {"id":"cookie.sid","type":"cookie","required":false}
                    ]
                """.trimIndent(),
                executionJson = """
                    {
                      "kind": "manual",
                      "inputs": [{
                        "id": "in_1",
                        "label": "输入",
                        "mapping": { "kind": "direct", "outputFieldId": "cookie.sid" }
                      }]
                    }
                """.trimIndent()
            )
        )

        assertManifestRejected(
            manualLoginManifestJson(
                outputsJson = """
                    [
                      {"id":"cookie.a","type":"cookie","required":true},
                      {"id":"cookie.b","type":"cookie","required":false}
                    ]
                """.trimIndent(),
                executionJson = """
                    {
                      "kind": "manual",
                      "inputs": [{
                        "id": "in_1",
                        "label": "Cookie",
                        "mapping": {
                          "kind": "cookie_header",
                          "cookieMappings": [
                            { "cookieName": "sid", "outputFieldId": "cookie.a" },
                            { "cookieName": "sid", "outputFieldId": "cookie.b" }
                          ]
                        }
                      }]
                    }
                """.trimIndent()
            )
        )

        assertManifestRejected(
            manualLoginManifestJson(
                outputsJson = """[{"id":"cookie.a","type":"cookie","required":true}]""",
                executionJson = """
                    {
                      "kind": "manual",
                      "inputs": [{
                        "id": "in_1",
                        "label": "Cookie",
                        "mapping": {
                          "kind": "cookie_header",
                          "cookieMappings": [
                            { "cookieName": "bad;name", "outputFieldId": "cookie.a" }
                          ]
                        }
                      }]
                    }
                """.trimIndent()
            )
        )

        // 3f. 单独声明 outputs 而无 execution，或声明 execution 而无 outputs
        assertManifestRejected(
            """
                {
                  "formatVersion": 2,
                  "id": "test.invalid.outputs_only",
                  "name": "Invalid",
                  "version": "1.0.0",
                  "author": "Tester",
                  "entry": "main.js",
                  "capabilities": [],
                  "loginMethods": [{
                    "id": "m1",
                    "realm": "example.com",
                    "platformName": "Example",
                    "label": "Test",
                    "outputs": [{"id":"cookie.sid","type":"cookie","required":true}]
                  }]
                }
            """.trimIndent()
        )
    }

    // 4. 缺失必填字段拒绝（Manifest 静态不可达拒绝 + 运行时缺失拒绝）
    @Test
    fun missingRequiredFieldsRejectedInManifestAndAtRuntime() = withHarness { harness ->
        // 4a. Manifest 声明了必填 output，但没有任何 input 映射到该字段
        assertManifestRejected(
            manualLoginManifestJson(
                outputsJson = """
                    [
                      {"id":"cookie.sid","type":"cookie","required":true},
                      {"id":"token.req","type":"token","required":true}
                    ]
                """.trimIndent(),
                executionJson = """
                    {
                      "kind": "manual",
                      "inputs": [{
                        "id": "sid",
                        "label": "会话",
                        "mapping": { "kind": "direct", "outputFieldId": "cookie.sid" }
                      }]
                    }
                """.trimIndent()
            )
        )

        // 4b. 运行时必填直接输入为空，或 Cookie 字符串缺少必填 Cookie 项
        val demo = harness.installRepoExtension("login-manual-demo")
        val directIdentity = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_direct_fields")
        val directTask = harness.coordinator.startLogin(directIdentity)
        assertFalse(
            harness.coordinator.submitManualInputs(
                directTask,
                mapOf(
                    "session_id" to "   ".toCharArray(),
                    "access_token" to CharArray(0)
                )
            )
        )
        val interactingAfterEmpty = harness.coordinator.state.value as LoginExecutionState.Interacting
        assertEquals("session_id", interactingAfterEmpty.errorInputId)
        assertNotNull(interactingAfterEmpty.validationError)
        assertFalse(harness.coordinator.hasStagedSecretsInMemory)

        val cookieIdentity = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_cookie_header")
        val cookieTask = harness.coordinator.startLogin(cookieIdentity)
        assertFalse(
            harness.coordinator.submitManualInputs(
                cookieTask,
                mapOf("cookie_header" to "csrf=only_optional; theme=dark".toCharArray())
            )
        )
        val cookieInteracting = harness.coordinator.state.value as LoginExecutionState.Interacting
        assertEquals("cookie_header", cookieInteracting.errorInputId)
        assertTrue(cookieInteracting.validationError!!.contains("必填"))
        assertTrue(harness.sourceRepository.list().isEmpty())
    }

    // 5. 直接输入字段映射（单字段、多字段、可选字段省略与填写、多类型支持）
    @Test
    fun directInputSingleAndMultiFieldMapping() = withHarness { harness ->
        val multiTypeManifest = manualLoginManifestJson(
            id = "test.manual.multitype",
            methodId = "multi_direct",
            outputsJson = """
                [
                  {"id":"cookie.sid","type":"cookie","required":true},
                  {"id":"token.access","type":"token","required":false},
                  {"id":"opaque.device_seed","type":"opaque","required":true}
                ]
            """.trimIndent(),
            executionJson = """
                {
                  "kind": "manual",
                  "inputs": [
                    {
                      "id": "in_sid",
                      "label": "会话值",
                      "secret": true,
                      "mapping": { "kind": "direct", "outputFieldId": "cookie.sid" }
                    },
                    {
                      "id": "in_token",
                      "label": "访问令牌",
                      "secret": true,
                      "mapping": { "kind": "direct", "outputFieldId": "token.access" }
                    },
                    {
                      "id": "in_seed",
                      "label": "设备种子",
                      "secret": false,
                      "mapping": { "kind": "direct", "outputFieldId": "opaque.device_seed" }
                    }
                  ]
                }
            """.trimIndent()
        )
        val installed = harness.installCustomManifest("multi-direct", multiTypeManifest)
        val identity = ExtensionLoginMethodIdentity(installed.manifest.id, "multi_direct")

        // 第一次：省略可选的 in_token
        val task1 = harness.coordinator.startLogin(identity)
        val rawSid = "  sid_value_alpha_1  ".toCharArray()
        assertTrue(
            harness.coordinator.submitManualInputs(
                task1,
                mapOf(
                    "in_sid" to rawSid,
                    "in_token" to CharArray(0),
                    "in_seed" to "opaque-seed-中文-01".toCharArray()
                )
            )
        )
        // 调用方传入的 CharArray 必须在 submitManualInputs 返回前被清零
        assertTrue(rawSid.all { it == '\u0000' })
        val awaiting1 = harness.coordinator.state.value as LoginExecutionState.AwaitingSaveConfirmation
        assertEquals(2, awaiting1.stagedFieldCount)

        val saved1 = harness.coordinator.confirmSaveNewAccount(task1, "多字段账户一").getOrThrow()
        assertEquals(
            "sid_value_alpha_1",
            harness.readPlaintext(saved1.id, NamedSecretField("cookie.sid", NamedSecretType.Cookie))
        )
        assertEquals(
            CredentialSecretReadResult.NotConfigured,
            harness.sourceRepository.readNamedSecret(
                saved1.id,
                NamedSecretField("token.access", NamedSecretType.Token)
            )
        )
        assertEquals(
            "opaque-seed-中文-01",
            harness.readPlaintext(saved1.id, NamedSecretField("opaque.device_seed", NamedSecretType.Opaque))
        )
    }

    // 6. 完整 Cookie 字符串提取（含 Cookie: 前缀、引号包裹值与重复目标 Cookie 歧义拒绝）
    @Test
    fun cookieHeaderExtractsDeclaredCookiesAndRejectsDuplicateTargetAmbiguity() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val identity = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_cookie_header")

        // 6a. 同名目标 Cookie 在字符串中重复出现不同值时必须拒绝，防止解析歧义
        val taskAmbiguous = harness.coordinator.startLogin(identity)
        assertFalse(
            harness.coordinator.submitManualInputs(
                taskAmbiguous,
                mapOf("cookie_header" to "sid=first_session; other=1; sid=second_session".toCharArray())
            )
        )
        val ambiguousState = harness.coordinator.state.value as LoginExecutionState.Interacting
        assertNotNull(ambiguousState.validationError)
        assertFalse(ambiguousState.validationError!!.contains("first_session"))
        assertFalse(ambiguousState.validationError!!.contains("second_session"))

        // 6b. 携带 "Cookie:" 前缀与双引号包裹值可正确提取
        val taskValid = harness.coordinator.startLogin(identity)
        assertTrue(
            harness.coordinator.submitManualInputs(
                taskValid,
                mapOf("cookie_header" to "Cookie: theme=dark; sid=\"quoted_sid_987\"; csrf=csrf_token_654".toCharArray())
            )
        )
        val saved = harness.coordinator.confirmSaveNewAccount(taskValid, "Cookie 提取账户").getOrThrow()
        assertEquals(
            "quoted_sid_987",
            harness.readPlaintext(saved.id, NamedSecretField("cookie.session_id", NamedSecretType.Cookie))
        )
        assertEquals(
            "csrf_token_654",
            harness.readPlaintext(saved.id, NamedSecretField("cookie.csrf_token", NamedSecretType.Cookie))
        )
    }

    // 7. 未声明 Cookie 不被保存
    @Test
    fun undeclaredCookiesAreDiscardedAndNeverPersisted() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val identity = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_cookie_header")
        val taskId = harness.coordinator.startLogin(identity)

        assertTrue(
            harness.coordinator.submitManualInputs(
                taskId,
                mapOf(
                    "cookie_header" to (
                        "_ga=GA1.2.999; tracking_token=super_secret_unused; " +
                            "sid=declared_sid_only; extra_cookie=must_not_persist"
                        ).toCharArray()
                )
            )
        )
        val saved = harness.coordinator.confirmSaveNewAccount(taskId, "最小字段账户").getOrThrow()

        val savedFields = harness.sourceRepository.namedSecretFields(saved.id)
        assertEquals(1, savedFields.size)
        assertEquals("cookie.session_id", savedFields.single().field.id)
        assertEquals(CredentialSecretState.Configured, savedFields.single().state)

        // 检查底层密文目录中仅存在 1 个 .secret 文件，未声明的 Cookie 完全不存在
        val secretFiles = harness.secretsRoot
            .resolve(saved.id)
            .resolve("named-v1")
            .listFiles()
            .orEmpty()
        assertEquals(1, secretFiles.size)
    }

    // 8. 取消登录无磁盘副作用且立即释放暂存缓冲
    @Test
    fun cancelLoginZeroesBuffersAndLeavesZeroDiskSideEffects() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val identity = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_cookie_header")

        // 8a. 输入阶段取消
        val task1 = harness.coordinator.startLogin(identity)
        assertTrue(harness.coordinator.cancel(task1))
        assertTrue(harness.coordinator.state.value is LoginExecutionState.Cancelled)
        assertFalse(harness.coordinator.hasStagedSecretsInMemory)

        // 8b. 已提取暂存凭据、处于待确认保存阶段取消
        val task2 = harness.coordinator.startLogin(identity)
        assertTrue(
            harness.coordinator.submitManualInputs(
                task2,
                mapOf("cookie_header" to "sid=staged_but_cancelled".toCharArray())
            )
        )
        assertTrue(harness.coordinator.hasStagedSecretsInMemory)
        assertTrue(harness.coordinator.cancel(task2))
        assertFalse(harness.coordinator.hasStagedSecretsInMemory)

        // 取消后尝试继续调用 confirmSaveNewAccount 必须失败且无磁盘写入
        assertTrue(harness.coordinator.confirmSaveNewAccount(task2, "不应存在").isFailure)
        assertTrue(harness.sourceRepository.list().isEmpty())
        assertEquals(0, harness.accountContextChangedCount.get())
        assertTrue(harness.secretsRoot.listFiles().isNullOrEmpty())
    }

    // 9. 扩展卸载后无法提交登录结果
    @Test
    fun extensionUninstalledBeforeSubmitOrCommitBlocksPersist() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val identity = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_cookie_header")

        val taskId = harness.coordinator.startLogin(identity)
        assertTrue(
            harness.coordinator.submitManualInputs(
                taskId,
                mapOf("cookie_header" to "sid=before_uninstall".toCharArray())
            )
        )
        assertTrue(harness.coordinator.hasStagedSecretsInMemory)

        // 模拟用户或后台卸载该扩展
        assertTrue(harness.installer.uninstall(demo.manifest.id))
        harness.coordinator.onExtensionRemoved(demo.manifest.id)

        assertFalse(harness.coordinator.hasStagedSecretsInMemory)
        val cancelled = harness.coordinator.state.value as LoginExecutionState.Cancelled
        assertEquals(LoginCancelReason.ExtensionUninstalledOrChanged, cancelled.reason)

        val saveAttempt = harness.coordinator.confirmSaveNewAccount(taskId, "卸载后账户")
        assertTrue(saveAttempt.isFailure)
        assertTrue(harness.sourceRepository.list().isEmpty())
        assertEquals(0, harness.accountContextChangedCount.get())
    }

    // 10. 扩展更新后旧登录任务立即失效
    @Test
    fun extensionUpdatedInvalidatesOldLoginTask() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val identity = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_cookie_header")

        val taskId = harness.coordinator.startLogin(identity)
        assertTrue(
            harness.coordinator.submitManualInputs(
                taskId,
                mapOf("cookie_header" to "sid=before_update_123".toCharArray())
            )
        )

        // 覆盖安装新版本（保留 installationInstanceId，但扩展版本变更为 0.3.0）
        val updatedManifest = findRepoTestExtension("login-manual-demo")
            .resolve("manifest.json")
            .readText()
            .replace("\"0.2.0\"", "\"0.3.0\"")
        val updated = harness.installCustomManifest("login-manual-demo-v2", updatedManifest)
        assertEquals(demo.installationInstanceId, updated.installationInstanceId)
        assertNotEquals(demo.manifest.version, updated.manifest.version)

        // 即使尚未收到通知，提交前的实时核查也必须拦截；通知到达时同样立即置为 Failed(ExtensionChanged)
        harness.coordinator.onInstalledExtensionsChanged(harness.installer.scan())
        assertFalse(harness.coordinator.hasStagedSecretsInMemory)
        val failedState = harness.coordinator.state.value as LoginExecutionState.Failed
        assertEquals(LoginFailureReason.ExtensionChanged, failedState.reason)

        assertTrue(harness.coordinator.confirmSaveNewAccount(taskId, "旧任务账户").isFailure)
        assertTrue(harness.sourceRepository.list().isEmpty())
    }

    // 11. 保存中途加密/落盘失败时不留下任何可见或可授权的半成品账户
    @Test
    fun storageFailureDuringSaveRollsBackAndLeavesZeroAuthorizableHalfBakedAccount() {
        val root = Files.createTempDirectory("flowtone-manual-login-fail").toFile()
        try {
            val failOnSecondWriteKeys = FailingAfterNKeyRequestsProvider(succeedRequests = 2)
            // 第 1 个字段写盘调用 getOrCreateKey (1) + readNamedSecret 校验调用 getExistingKey (2)；
            // 第 2 个字段写盘调用 getOrCreateKey (3) 时抛出异常，精确模拟多字段写入中途失败！
            val secretStore = CredentialSecretStore(root.resolve("secrets"), failOnSecondWriteKeys)
            val sourceStore = CredentialSourceStore(root.resolve("sources"))
            val grantStore = CredentialGrantStore(root.resolve("grants"))
            val sourceRepository = CredentialSourceRepository(sourceStore, secretStore, grantStore)
            val inspector = ExtensionPackageInspector(root.resolve("previews"))
            val installer = ExtensionPackageInstaller(root.resolve("extensions"))
            val contextChanges = AtomicInteger(0)
            val coordinator = LoginExecutionCoordinator(
                sourceRepository = sourceRepository,
                installedExtensions = { installer.scan() },
                onAccountContextChanged = { contextChanges.incrementAndGet() }
            )

            val demo = installDirectory(findRepoTestExtension("login-manual-demo"), inspector, installer)
            val beta = installDirectory(findRepoTestExtension("login-discovery-beta"), inspector, installer)
            val taskId = coordinator.startLogin(
                ExtensionLoginMethodIdentity(demo.manifest.id, "manual_cookie_header")
            )
            assertTrue(
                coordinator.submitManualInputs(
                    taskId,
                    mapOf("cookie_header" to "sid=first_ok; csrf=second_will_fail".toCharArray())
                )
            )

            val saveResult = coordinator.confirmSaveNewAccount(taskId, "半成品测试")
            assertTrue(saveResult.isFailure)
            assertFalse(coordinator.hasStagedSecretsInMemory)

            val failed = coordinator.state.value as LoginExecutionState.Failed
            assertEquals(LoginFailureReason.StorageFailed, failed.reason)

            // 核心断言：sources.json 无任何账户，secrets 目录中第 1 个已写字段也已被回滚补偿清理！
            assertTrue(sourceRepository.list().isEmpty())
            assertEquals(0, contextChanges.get())
            val remainingSecretDirs = root.resolve("secrets").listFiles().orEmpty()
            assertTrue(remainingSecretDirs.isEmpty())

            // beta 扩展找不到任何可授权账户
            val request = beta.descriptor.credentialRequests.single()
            assertTrue(sourceRepository.list().none { sourceRepository.match(it, request).fullyReady })
        } finally {
            root.deleteRecursively()
        }
    }

    // 12. 重复提交保护与全局单活跃任务隔离
    @Test
    fun duplicateSubmitAndSingleActiveTaskProtection() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val identity = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_cookie_header")

        // 12a. 启动新任务自动替代并失效旧任务
        val oldTask = harness.coordinator.startLogin(identity)
        assertTrue(
            harness.coordinator.submitManualInputs(
                oldTask,
                mapOf("cookie_header" to "sid=old_task_secret".toCharArray())
            )
        )
        val newTask = harness.coordinator.startLogin(identity)
        assertNotEquals(oldTask, newTask)
        assertTrue(harness.coordinator.confirmSaveNewAccount(oldTask, "过期任务").isFailure)
        assertTrue(harness.sourceRepository.list().isEmpty())

        // 12b. 同一任务多线程并发点击“保存凭据”仅能成功创建 1 个账户
        assertTrue(
            harness.coordinator.submitManualInputs(
                newTask,
                mapOf("cookie_header" to "sid=concurrent_once_only".toCharArray())
            )
        )
        val pool = Executors.newFixedThreadPool(2)
        try {
            val startGate = CountDownLatch(1)
            val tasks = (1..2).map { index ->
                Callable {
                    startGate.await()
                    harness.coordinator.confirmSaveNewAccount(newTask, "并发账户-$index")
                }
            }
            val futures = tasks.map(pool::submit)
            startGate.countDown()
            val results = futures.map { it.get() }
            assertEquals(1, results.count { it.isSuccess })
            assertEquals(1, results.count { it.isFailure })
        } finally {
            pool.shutdownNow()
        }

        assertEquals(1, harness.sourceRepository.list().size)
        assertEquals(1, harness.accountContextChangedCount.get())
    }

    // 13 & 14 & 15. 账户与具名字段正确落盘、accountContextGeneration 仅在保存成功后递增、绝不自动创建 Grant
    @Test
    fun accountPersistsAccuratelyUpdatesContextGenerationAndNeverAutoCreatesGrants() = withHarness { harness ->
        // 同时安装一个既提供 manual 登录又声明同 realm credentialRequests 的扩展 + 独立音乐扩展 beta
        val combinedManifest = """
            {
              "formatVersion": 2,
              "id": "test.combined.music_and_login",
              "name": "综合音乐扩展",
              "version": "1.0.0",
              "author": "开发者 D",
              "entry": "main.js",
              "capabilities": ["artist.avatar.lookup"],
              "credentialRequests": [{
                "id": "session",
                "type": "generic_account",
                "realm": "music.example.com",
                "label": "会话凭据",
                "description": "用于验证同扩展登录不隐式自动授予凭据访问权",
                "origin": "https://api.example.com",
                "namedFields": [{
                  "id": "cookie.session_id",
                  "type": "cookie",
                  "required": true,
                  "injection": "cookie",
                  "cookieName": "sid"
                }]
              }],
              "loginMethods": [{
                "id": "manual_sid",
                "realm": "music.example.com",
                "platformName": "示例音乐平台 A",
                "label": "手动会话登录",
                "outputs": [
                  { "id": "cookie.session_id", "type": "cookie", "required": true }
                ],
                "execution": {
                  "kind": "manual",
                  "inputs": [{
                    "id": "sid_in",
                    "label": "会话标识",
                    "mapping": { "kind": "direct", "outputFieldId": "cookie.session_id" }
                  }]
                }
              }],
              "permissions": { "network": { "origins": ["https://api.example.com"] } }
            }
        """.trimIndent()
        val combined = harness.installCustomManifest("combined", combinedManifest)
        harness.installRepoExtension("login-discovery-beta")

        assertEquals(0, harness.accountContextChangedCount.get())
        val taskId = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(combined.manifest.id, "manual_sid")
        )
        assertEquals(0, harness.accountContextChangedCount.get())

        assertTrue(
            harness.coordinator.submitManualInputs(
                taskId,
                mapOf("sid_in" to "persisted_sid_2026".toCharArray())
            )
        )
        assertEquals(0, harness.accountContextChangedCount.get())

        // 账户名校验失败不递增代际
        assertTrue(harness.coordinator.confirmSaveNewAccount(taskId, "   ").isFailure)
        assertEquals(0, harness.accountContextChangedCount.get())

        val saved = harness.coordinator.confirmSaveNewAccount(taskId, "我的示例主号").getOrThrow()
        assertEquals(1, harness.accountContextChangedCount.get())
        assertTrue(saved.id.startsWith("cs_"))
        assertEquals("我的示例主号", saved.label)
        assertEquals("music.example.com", saved.realm)
        assertEquals(
            "persisted_sid_2026",
            harness.readPlaintext(saved.id, NamedSecretField("cookie.session_id", NamedSecretType.Cookie))
        )

        // 严格验证：无论是提供登录方法的扩展自身，还是同 realm 的其他扩展，均未自动获得任何 CredentialGrant！
        assertTrue(harness.grantStore.allGrants().isEmpty())
    }

    // 16. 多账户保存与隔离（不覆盖已有账户，不同账户密文 AAD 严格隔离）
    @Test
    fun multipleAccountsSavedRemainIsolatedWithoutOverwritingExistingAccount() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val identity = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_direct_fields")

        val task1 = harness.coordinator.startLogin(identity)
        assertTrue(
            harness.coordinator.submitManualInputs(
                task1,
                mapOf(
                    "session_id" to "account_one_sid".toCharArray(),
                    "access_token" to "token_one_abc".toCharArray()
                )
            )
        )
        val account1 = harness.coordinator.confirmSaveNewAccount(task1, "主账户").getOrThrow()

        val task2 = harness.coordinator.startLogin(identity)
        assertTrue(
            harness.coordinator.submitManualInputs(
                task2,
                mapOf(
                    "session_id" to "account_two_sid".toCharArray(),
                    "access_token" to CharArray(0)
                )
            )
        )
        val account2 = harness.coordinator.confirmSaveNewAccount(task2, "小号账户").getOrThrow()

        assertNotEquals(account1.id, account2.id)
        assertEquals(2, harness.sourceRepository.list().size)
        assertEquals(
            "account_one_sid",
            harness.readPlaintext(account1.id, NamedSecretField("cookie.session_id", NamedSecretType.Cookie))
        )
        assertEquals(
            "token_one_abc",
            harness.readPlaintext(account1.id, NamedSecretField("token.access", NamedSecretType.Token))
        )
        assertEquals(
            "account_two_sid",
            harness.readPlaintext(account2.id, NamedSecretField("cookie.session_id", NamedSecretType.Cookie))
        )
        assertEquals(
            CredentialSecretReadResult.NotConfigured,
            harness.sourceRepository.readNamedSecret(
                account2.id,
                NamedSecretField("token.access", NamedSecretType.Token)
            )
        )
    }

    // 17. 纯登录扩展（capabilities: []，无常驻 JS Runtime）可完整执行 manual 登录
    @Test
    fun pureLoginExtensionExecutesManualLoginEndToEndWithoutJsRuntime() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        assertTrue(demo.manifest.capabilities.isEmpty())
        assertFalse(
            ExtensionRuntimeCapabilityPolicy
                .registrationRequirements(demo.descriptor.canonicalCapabilities)
                .requiresRuntime
        )
        assertFalse(demo.runtimeAvailable)

        val taskId = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(demo.manifest.id, "manual_direct_fields")
        )
        assertTrue(harness.coordinator.state.value is LoginExecutionState.Interacting)
        assertTrue(
            harness.coordinator.submitManualInputs(
                taskId,
                mapOf(
                    "session_id" to "pure_login_ext_sid".toCharArray(),
                    "access_token" to "pure_login_ext_token".toCharArray()
                )
            )
        )
        val saved = harness.coordinator.confirmSaveNewAccount(taskId, "纯登录扩展产出账户").getOrThrow()
        assertEquals(
            "pure_login_ext_sid",
            harness.readPlaintext(saved.id, NamedSecretField("cookie.session_id", NamedSecretType.Cookie))
        )
        assertEquals(
            "pure_login_ext_token",
            harness.readPlaintext(saved.id, NamedSecretField("token.access", NamedSecretType.Token))
        )
    }

    // 18. 原有高级凭据管理（手动建号、手动补充/替换/删除具名字段、删除账户）不受影响
    @Test
    fun existingAdvancedCredentialManagementRemainsIntact() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val taskId = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(demo.manifest.id, "manual_cookie_header")
        )
        assertTrue(
            harness.coordinator.submitManualInputs(
                taskId,
                mapOf("cookie_header" to "sid=initial_sid".toCharArray())
            )
        )
        val loginCreated = harness.coordinator.confirmSaveNewAccount(taskId, "登录创建账户").getOrThrow()

        // 原有高级管理：为登录创建的账户新增字段、显式确认替换已有字段、删除单个字段
        val extraField = NamedSecretField("token.manual_extra", NamedSecretType.Token)
        harness.sourceRepository.importNamedSecret(loginCreated.id, extraField, "extra_tok_1", replaceConfirmed = false)
        assertEquals("extra_tok_1", harness.readPlaintext(loginCreated.id, extraField))

        val cookieField = NamedSecretField("cookie.session_id", NamedSecretType.Cookie)
        harness.sourceRepository.importNamedSecret(loginCreated.id, cookieField, "replaced_sid", replaceConfirmed = true)
        assertEquals("replaced_sid", harness.readPlaintext(loginCreated.id, cookieField))

        harness.sourceRepository.deleteNamedSecret(loginCreated.id, extraField)
        assertEquals(
            CredentialSecretReadResult.NotConfigured,
            harness.sourceRepository.readNamedSecret(loginCreated.id, extraField)
        )

        // 原有高级管理手动创建测试账户与删除账户仍然正常
        val manualCreated = harness.sourceRepository.save(
            id = null,
            input = CredentialSourceInput(label = "调试手动账户", realm = "debug.example.com")
        )
        assertEquals(2, harness.sourceRepository.list().size)
        assertTrue(harness.sourceRepository.delete(manualCreated.id))
        assertEquals(listOf(loginCreated.id), harness.sourceRepository.list().map { it.id })
    }

    // 19. 原有扩展授权（Grant v2）与 HTTP 网关凭据注入可无缝消费 manual 登录产出的账户
    @Test
    fun existingExtensionAuthorizationAndHttpCredentialInjectionWorkWithManualLoginAccount() = withHarness { harness ->
        val demo = harness.installRepoExtension("login-manual-demo")
        val beta = harness.installRepoExtension("login-discovery-beta")

        val taskId = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(demo.manifest.id, "manual_cookie_header")
        )
        assertTrue(
            harness.coordinator.submitManualInputs(
                taskId,
                mapOf("cookie_header" to "sid=live_injected_sid_42; ignored=1".toCharArray())
            )
        )
        val savedAccount = harness.coordinator.confirmSaveNewAccount(taskId, "授权联调账户").getOrThrow()

        // 完成页兼容扩展引导能够准确匹配出 beta（而不包含无 credentialRequests 的纯登录扩展 demo）
        val eligible = eligibleExtensionsForSavedAccount(
            savedAccount = savedAccount,
            installedExtensions = harness.installer.scan(),
            sourceRepository = harness.sourceRepository
        )
        assertEquals(listOf(beta.manifest.id), eligible.map { it.manifest.id })

        // 登录刚完成时无 Grant，直接发起认证请求必须报 CREDENTIAL_NOT_AUTHORIZED
        val grantRepository = CredentialGrantRepository(harness.grantStore, harness.sourceRepository)
        val resolver = CredentialRequestResolver(
            grants = harness.grantStore,
            sources = harness.sourceRepository,
            currentInstalled = { extId -> harness.installer.scan().firstOrNull { it.manifest.id == extId } }
        )
        val capturedHeaders = mutableListOf<Map<String, String>>()
        val capturedLogs = mutableListOf<String>()
        val gateway = ExtensionNetworkGateway(
            transport = { req, authorizeUrl ->
                authorizeUrl(req.url)
                capturedHeaders += req.headers.toMap()
                ExtensionHttpResponse(200, emptyMap(), "{}".toByteArray())
            },
            logger = { event, details -> capturedLogs += "$event $details" }
        )
        val client = gateway.createCredentialClientFor(
            extensionId = beta.manifest.id,
            capability = "artist.avatar.lookup",
            allowedPermissions = beta.descriptor.networkPermissions
        ) { admission, reqId, url ->
            resolver.commit(
                admission = admission,
                extensionId = beta.manifest.id,
                installationInstanceId = requireNotNull(beta.installationInstanceId),
                requestId = reqId,
                targetUrl = url
            )
        }

        // 模拟用户通过既有授权页显式确认授权（Grant v2）
        val betaRequest = beta.descriptor.credentialRequests.single()
        val contractSnapshot = requireNotNull(CredentialRequestContractSnapshot.from(betaRequest))
        grantRepository.createOrReplace(
            installed = beta,
            requestId = betaRequest.id,
            sourceId = savedAccount.id,
            confirmedContract = contractSnapshot,
            confirmedInstallInstanceId = requireNotNull(beta.installationInstanceId),
            currentInstalled = { harness.installer.scan().firstOrNull { it.manifest.id == beta.manifest.id } }
        )

        runBlocking {
            val response = client.execute(
                ExtensionHttpRequest(
                    method = ExtensionHttpMethod.Get,
                    url = "https://api.example.com/v1/me",
                    credentialRequestId = "session"
                )
            )
            assertEquals(200, response.statusCode)
        }

        assertEquals(1, capturedHeaders.size)
        assertEquals("sid=live_injected_sid_42", capturedHeaders.single()["Cookie"])
        assertTrue(capturedLogs.none { it.contains("live_injected_sid_42") })
    }

    // 20. 敏感信息不进入 toString / 异常 / UI 状态，且普通用户界面隐藏内部标识并使用准确保存文案
    @Test
    fun sensitiveValuesNeverLeakToToStringExceptionsLogsOrUiPresentations() = withHarness { harness ->
        val topSecretValue = "TOP_SECRET_SESSION_VALUE_998877"
        val badSecretWithIllegalSpace = "SECRET_WITH SPACE_112233"

        val sensitiveBuffer = SensitiveCharBuffer.copyOf(topSecretValue.toCharArray())
        assertFalse(sensitiveBuffer.toString().contains(topSecretValue))
        sensitiveBuffer.close()

        val demo = harness.installRepoExtension("login-manual-demo")
        val identity = ExtensionLoginMethodIdentity(demo.manifest.id, "manual_direct_fields")
        val taskId = harness.coordinator.startLogin(identity)

        val interacting = harness.coordinator.state.value as LoginExecutionState.Interacting
        assertFalse(interacting.toString().contains("music.example.com"))

        // 输入含非法字符的敏感值触发校验错误，错误消息不得回显原始敏感内容
        assertFalse(
            harness.coordinator.submitManualInputs(
                taskId,
                mapOf(
                    "session_id" to badSecretWithIllegalSpace.toCharArray(),
                    "access_token" to CharArray(0)
                )
            )
        )
        val invalidState = harness.coordinator.state.value as LoginExecutionState.Interacting
        assertFalse(invalidState.toString().contains("SECRET_WITH"))
        assertFalse(invalidState.validationError.orEmpty().contains("SECRET_WITH"))

        // 输入合法敏感值进入暂存态，StateFlow 状态文本与 UI 展示模型均不得包含敏感值或底层技术 ID
        assertTrue(
            harness.coordinator.submitManualInputs(
                taskId,
                mapOf(
                    "session_id" to topSecretValue.toCharArray(),
                    "access_token" to CharArray(0)
                )
            )
        )
        val awaiting = harness.coordinator.state.value as LoginExecutionState.AwaitingSaveConfirmation
        assertFalse(awaiting.toString().contains(topSecretValue))

        val headerView = buildManualLoginHeaderPresentation(awaiting.contract)
        val inputViews = buildManualLoginInputPresentations(awaiting.contract)
        assertEquals("示例音乐平台 A", headerView.platformName)
        assertEquals("分项手动录入凭据", headerView.methodTitle)
        assertTrue(headerView.providerLine.contains("示例手动登录扩展"))
        assertFalse(headerView.toString().contains("music.example.com"))
        assertEquals(listOf("会话标识", "访问令牌"), inputViews.map { it.label })
        assertTrue(inputViews.none { it.label.contains("cookie.") || it.label.contains("token.") })

        val saved = harness.coordinator.confirmSaveNewAccount(taskId, "安全展示测试号").getOrThrow()
        val completed = harness.coordinator.state.value as LoginExecutionState.Completed
        assertFalse(completed.toString().contains(topSecretValue))

        val completionView = buildManualLoginCompletionPresentation(completed.contract, saved)
        assertEquals("凭据已保存", completionView.title)
        assertFalse(completionView.summaryText.contains(saved.id))
        assertFalse(completionView.summaryText.contains("music.example.com"))
        assertFalse(completionView.summaryText.contains(topSecretValue))
        assertTrue(completionView.summaryText.contains("未向远程平台验证账户身份"))
        assertTrue(completionView.summaryText.contains("未自动向任何扩展授予访问权限"))

        // 验证导航完成后退栈能干净弹出登录执行页与登录方式选择页，回到凭据与登录主页
        val nav = SecondaryNavigationState()
            .push(SecondaryDestination.CredentialSources)
            .push(SecondaryDestination.CredentialPlatformLogin("music.example.com", "示例音乐平台 A"))
            .push(SecondaryDestination.CredentialLoginExecution(identity, "分项手动录入凭据"))
        val poppedNav = popCompletedCredentialLoginFlow(nav)
        assertEquals(SecondaryDestination.CredentialSources, poppedNav.current)
    }

    private class TestHarness(
        val root: File,
        val secretsRoot: File,
        val sourceRepository: CredentialSourceRepository,
        val grantStore: CredentialGrantStore,
        val inspector: ExtensionPackageInspector,
        val installer: ExtensionPackageInstaller,
        val coordinator: LoginExecutionCoordinator,
        val accountContextChangedCount: AtomicInteger
    ) {
        fun installRepoExtension(folderName: String): InstalledExtension =
            installDirectory(findRepoTestExtension(folderName), inspector, installer)

        fun installCustomManifest(name: String, manifestJson: String): InstalledExtension {
            val bytes = zipBytes(manifestJson, "globalThis.flowtoneExtension = {};")
            val preview = inspector.inspect("$name.flowtone", bytes, installer.scan().map { it.descriptor })
            return inspector.consumeSnapshot(requireNotNull(preview.snapshotHandle)) { pkgName, input ->
                installer.install(pkgName, input)
            }
        }

        fun readPlaintext(sourceId: String, field: NamedSecretField): String {
            val res = sourceRepository.readNamedSecret(sourceId, field)
            assertTrue("Expected Available but got $res", res is CredentialSecretReadResult.Available)
            return (res as CredentialSecretReadResult.Available).plaintext
        }
    }

    private fun withHarness(block: (TestHarness) -> Unit) {
        val root = Files.createTempDirectory("flowtone-manual-login-test").toFile()
        try {
            val secretsRoot = root.resolve("secrets")
            val secretStore = CredentialSecretStore(secretsRoot, StaticAesKeyProvider())
            val sourceStore = CredentialSourceStore(root.resolve("sources"))
            val grantStore = CredentialGrantStore(root.resolve("grants"))
            val sourceRepository = CredentialSourceRepository(sourceStore, secretStore, grantStore)
            val inspector = ExtensionPackageInspector(root.resolve("previews"))
            val installer = ExtensionPackageInstaller(root.resolve("extensions"))
            val contextChanges = AtomicInteger(0)
            val coordinator = LoginExecutionCoordinator(
                sourceRepository = sourceRepository,
                installedExtensions = { installer.scan() },
                onAccountContextChanged = { contextChanges.incrementAndGet() }
            )
            block(
                TestHarness(
                    root = root,
                    secretsRoot = secretsRoot,
                    sourceRepository = sourceRepository,
                    grantStore = grantStore,
                    inspector = inspector,
                    installer = installer,
                    coordinator = coordinator,
                    accountContextChangedCount = contextChanges
                )
            )
        } finally {
            root.deleteRecursively()
        }
    }

    companion object {
        private fun assertManifestRejected(rawManifest: String) {
            try {
                ExtensionManifestParser.parseNormalized(rawManifest)
                fail("Expected IllegalArgumentException for invalid manifest:\n$rawManifest")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
        }

        private fun manualLoginManifestJson(
            id: String = "test.manual.contract",
            methodId: String = "manual_test",
            outputsJson: String,
            executionJson: String
        ): String = """
            {
              "formatVersion": 2,
              "id": "$id",
              "name": "测试登录扩展",
              "version": "1.0.0",
              "author": "Tester",
              "entry": "main.js",
              "capabilities": [],
              "loginMethods": [
                {
                  "id": "$methodId",
                  "realm": "music.example.com",
                  "platformName": "示例音乐平台 A",
                  "label": "测试手动登录",
                  "outputs": $outputsJson,
                  "execution": $executionJson
                }
              ]
            }
        """.trimIndent()

        private fun installedFromManifest(rawManifest: String): InstalledExtension {
            val descriptor = ExtensionManifestParser.parseNormalized(rawManifest)
            return InstalledExtension(
                descriptor = descriptor,
                directory = File("unused/${descriptor.manifest.id}"),
                runtimeAvailable = false,
                installationInstanceId = UUID.randomUUID().toString()
            )
        }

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

    private class FailingAfterNKeyRequestsProvider(
        private val succeedRequests: Int
    ) : CredentialSecretKeyProvider {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        private val calls = AtomicInteger(0)

        private fun nextKey(): SecretKey {
            if (calls.incrementAndGet() > succeedRequests) {
                throw IllegalStateException("Simulated keystore encryption failure")
            }
            return key
        }

        override fun getExistingKey(): SecretKey = nextKey()
        override fun getOrCreateKey(): SecretKey = nextKey()
        override fun recreateKey(): SecretKey = nextKey()
    }
}
