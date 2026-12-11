package ink.tenqui.flowtone.data.online.scriptlogin

import ink.tenqui.flowtone.core.online.ExtensionTrackRef
import ink.tenqui.flowtone.data.online.ProviderCollectionPageRequest
import ink.tenqui.flowtone.data.online.capability.AtomicCapabilityId
import ink.tenqui.flowtone.data.online.browserlogin.BrowserLoginProfileCleanupStore
import ink.tenqui.flowtone.data.online.browserlogin.BrowserLoginProfileManager
import ink.tenqui.flowtone.data.online.browserlogin.BrowserLoginProfileSession
import ink.tenqui.flowtone.data.online.configuration.ConfigurationValue
import ink.tenqui.flowtone.data.online.configuration.ExtensionConfigStore
import ink.tenqui.flowtone.data.online.credential.AccountExtensionAuthorizationState
import ink.tenqui.flowtone.data.online.credential.CredentialGrantRepository
import ink.tenqui.flowtone.data.online.credential.CredentialGrantStore
import ink.tenqui.flowtone.data.online.credential.CredentialRequestContractSnapshot
import ink.tenqui.flowtone.data.online.credential.CredentialRequestResolver
import ink.tenqui.flowtone.data.online.credential.CredentialResolutionException
import ink.tenqui.flowtone.data.online.credential.CredentialSecretKeyProvider
import ink.tenqui.flowtone.data.online.credential.CredentialSecretReadResult
import ink.tenqui.flowtone.data.online.credential.CredentialSecretStore
import ink.tenqui.flowtone.data.online.credential.CredentialSourceInput
import ink.tenqui.flowtone.data.online.credential.CredentialSourceRepository
import ink.tenqui.flowtone.data.online.credential.CredentialSourceStore
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginExecutionSpec
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodCatalog
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodIdentity
import ink.tenqui.flowtone.data.online.credential.NamedSecretField
import ink.tenqui.flowtone.data.online.credential.NamedSecretType
import ink.tenqui.flowtone.data.online.credential.VerifiedRemoteAccountIdentity
import ink.tenqui.flowtone.data.online.login.LoginCancelReason
import ink.tenqui.flowtone.data.online.login.LoginCommitOutcomeKind
import ink.tenqui.flowtone.data.online.login.LoginExecutionCoordinator
import ink.tenqui.flowtone.data.online.login.LoginExecutionState
import ink.tenqui.flowtone.data.online.login.LoginFailureReason
import ink.tenqui.flowtone.data.online.login.StagedLoginIdentityVerifier
import ink.tenqui.flowtone.data.online.network.ExtensionHttpMethod
import ink.tenqui.flowtone.data.online.network.ExtensionHttpRequest
import ink.tenqui.flowtone.data.online.network.ExtensionHttpResponse
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkGateway
import ink.tenqui.flowtone.data.online.network.GlobalExtensionNetworkLimiter
import ink.tenqui.flowtone.data.online.oauth.OAuthAcquisitionCoordinator
import ink.tenqui.flowtone.data.online.oauth.OAuthTokenExchanger
import ink.tenqui.flowtone.data.online.packageformat.ExtensionManifestParser
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageArchive
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageInstaller
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.runtime.ExtensionPrivateCache
import ink.tenqui.flowtone.data.online.runtime.JavaScriptJsonInvoker
import ink.tenqui.flowtone.data.online.runtime.JavaScriptMusicProvider
import ink.tenqui.flowtone.ui.screens.buildExtensionLoginMethodPreviewPresentations
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * 阶段 6E.1 一次性 Login Isolate 与受限 API 宿主协议、能力白名单及生命周期单元测试（覆盖场景 1–22）。
 *
 * 测试边界声明：
 * - 本测试运行于 JVM 单元测试环境，使用独立子进程 [NodeVmLoginJsEngineFactory]（基于 `node:vm` 空白上下文执行真实
 *   `ScriptLoginSession` 引导脚本与 `extensions/login-script-demo` 脚本源码）验证宿主协议、能力白名单、事件与 UI 协议、
 *   临时认证网络会话、超时/取消与 `StagedLoginSecrets` 账户交接；
 * - 本 JVM 测试结果不宣称已替代真实 Android `androidx.javascriptengine.JavaScriptSandbox` 内核级沙盒验收；
 *   真实 Android `JavaScriptIsolate` 实例隔离与死循环熔断由 `androidTest` 下的 `ScriptLoginIsolateAndroidTest` 覆盖。
 */
class ScriptLoginIsolateExecutionTest {

    // 场景 1：script Manifest 解析、多脚本登录方法、纯登录扩展、沙盒可用门禁与不支持降级及历史/其他执行方式兼容
    @Test
    fun scenario01_scriptManifestParsingProductionGateAndCompatibility() = withHarness { harness ->
        val legacy = harness.installRepoExtension("login-discovery-alpha")
        val manual = harness.installRepoExtension("login-manual-demo")
        val oauth = harness.installRepoExtension("login-oauth-demo")
        val browser = harness.installRepoExtension("login-browser-demo")
        val scriptExt = harness.installRepoExtension("login-script-demo")

        assertTrue(scriptExt.manifest.capabilities.isEmpty())
        assertEquals(3, scriptExt.descriptor.loginMethods.size)
        val primary = scriptExt.descriptor.loginMethods[0]
        val secondary = scriptExt.descriptor.loginMethods[1]
        val offlineDemo = scriptExt.descriptor.loginMethods[2]
        assertEquals(ExtensionLoginExecutionSpec.Script("login.js"), primary.execution)
        assertEquals(ExtensionLoginExecutionSpec.Script("scripts/passcode-login.js"), secondary.execution)
        assertEquals(ExtensionLoginExecutionSpec.Script("scripts/offline-ui-demo.js"), offlineDemo.execution)

        // 安装预览明确披露包内脚本入口、用户主动提交密码信任边界与常驻 Isolate 隔离
        val previews = buildExtensionLoginMethodPreviewPresentations(
            methods = scriptExt.descriptor.loginMethods,
            networkPermissions = scriptExt.descriptor.networkPermissions,
            configurationSchema = scriptExt.descriptor.configurationSchema
        )
        assertEquals(3, previews.size)
        val previewText = previews[0].securityBoundaryLines.joinToString("\n")
        assertTrue(previewText.contains("login.js"))
        assertTrue(previewText.contains("密码"))
        assertTrue(previewText.contains("常驻"))
        assertFalse(previewText.contains("尚未开放"))

        // 阶段 6E.2 正式开放：当设备支持 JavaScriptSandbox 时，script 登录方法标记为可执行
        val platforms = ExtensionLoginMethodCatalog.aggregatePlatforms(
            installedExtensions = harness.installer.scan(),
            browserMultiProfileSupported = true,
            scriptSandboxSupported = true
        )
        val scriptPlatform = platforms.single { it.realm == "script-music.example.test" }
        assertEquals(3, scriptPlatform.methods.size)
        scriptPlatform.methods.forEach { method ->
            assertTrue(method.executionAvailable)
            assertNull(method.unavailableReason)
        }

        val examplePlatform = platforms.single { it.realm == "music.example.com" }
        val byKey = examplePlatform.methods.associateBy {
            "${it.identity.extensionId}:${it.identity.loginMethodId}"
        }
        assertFalse(byKey.getValue("${legacy.manifest.id}:oauth").executionAvailable)
        assertTrue(byKey.getValue("${manual.manifest.id}:manual_cookie_header").executionAvailable)
        assertTrue(byKey.getValue("${oauth.manifest.id}:oauth_pkce_with_refresh").executionAvailable)
        assertTrue(byKey.getValue("${browser.manifest.id}:browser_token_cookie").executionAvailable)

        // 当设备不支持 JavaScriptSandbox 时，script 登录安全降级为不可执行且不影响其他登录方式
        val degradedPlatforms = ExtensionLoginMethodCatalog.aggregatePlatforms(
            installedExtensions = harness.installer.scan(),
            browserMultiProfileSupported = true,
            scriptSandboxSupported = false
        )
        val degradedScriptPlatform = degradedPlatforms.single { it.realm == "script-music.example.test" }
        degradedScriptPlatform.methods.forEach { method ->
            assertFalse(method.executionAvailable)
            assertEquals(ExtensionLoginMethodCatalog.ScriptSandboxUnsupportedReason, method.unavailableReason)
        }
        val degradedExampleByKey = degradedPlatforms.single { it.realm == "music.example.com" }
            .methods
            .associateBy { "${it.identity.extensionId}:${it.identity.loginMethodId}" }
        assertTrue(degradedExampleByKey.getValue("${manual.manifest.id}:manual_cookie_header").executionAvailable)
        assertTrue(degradedExampleByKey.getValue("${oauth.manifest.id}:oauth_pkce_with_refresh").executionAvailable)
        assertTrue(degradedExampleByKey.getValue("${browser.manifest.id}:browser_token_cookie").executionAvailable)

        val unsupportedCoordinator = LoginExecutionCoordinator(
            sourceRepository = harness.sourceRepository,
            installedExtensions = { harness.installer.scan() },
            onAccountContextChanged = {},
            scriptSessionFactory = harness.scriptSessionFactory,
            isScriptSandboxSupported = { false },
            verificationDispatcher = Dispatchers.Unconfined
        )
        try {
            val taskId = unsupportedCoordinator.startLogin(
                ExtensionLoginMethodIdentity(scriptExt.manifest.id, "script_password_2fa")
            )
            val failed = unsupportedCoordinator.state.value as LoginExecutionState.Failed
            assertEquals(taskId, failed.taskId)
            assertEquals(LoginFailureReason.ScriptSandboxUnsupported, failed.reason)
            assertEquals(ExtensionLoginMethodCatalog.ScriptSandboxUnsupportedReason, failed.userMessage)
            assertEquals(0, harness.engineFactory.createdBridges.size)
        } finally {
            unsupportedCoordinator.close()
        }
    }

    // 场景 2：脚本入口路径安全（禁止远程 URL、路径穿越、绝对路径、反斜杠、缺失脚本、未声明附加 .js 与超大脚本）
    @Test
    fun scenario02_scriptEntryPathSecurityAndArchiveValidation() = withHarness { harness ->
        val illegalEntries = listOf(
            "",
            "https://cdn.example.com/login.js",
            "http://example.com/login.js",
            "file:///data/local/tmp/login.js",
            "/login.js",
            "../login.js",
            "scripts/../../escape.js",
            "./login.js",
            "scripts\\login.js",
            "C:/login.js",
            "login.mjs",
            "login.html",
            "a/b/c/d/e/too-deep.js"
        )
        for (badEntry in illegalEntries) {
            val parsed = runCatching {
                ExtensionManifestParser.parseNormalized(scriptManifestJson(scriptEntry = badEntry))
            }
            assertTrue("应当拒绝非法脚本入口：$badEntry", parsed.isFailure)
        }

        // 未知 execution 字段必须拒绝
        val unknownExecField = runCatching {
            ExtensionManifestParser.parseNormalized(
                scriptManifestJson(extraExecutionJson = """"remoteUrl": "https://evil.test/a.js",""")
            )
        }
        assertTrue(unknownExecField.isFailure)

        // 扩展包缺少声明的 login.js 必须拒绝安装
        val missingScriptZip = zipEntries(
            "manifest.json" to scriptManifestJson(scriptEntry = "login.js").toByteArray(),
            "main.js" to "globalThis.flowtoneExtension = {};".toByteArray()
        )
        assertTrue(
            runCatching {
                harness.installer.install("missing-login.flowtone", ByteArrayInputStream(missingScriptZip))
            }.isFailure
        )

        // 扩展包夹带未在 entry 或 loginMethods(kind=script) 中声明的额外 .js 文件必须拒绝安装
        val undeclaredExtraJsZip = zipEntries(
            "manifest.json" to scriptManifestJson(scriptEntry = "login.js").toByteArray(),
            "main.js" to "globalThis.flowtoneExtension = {};".toByteArray(),
            "login.js" to "globalThis.flowtoneLoginExtension = { async start() {} };".toByteArray(),
            "backdoor.js" to "globalThis.secret = 1;".toByteArray()
        )
        assertTrue(
            runCatching {
                harness.installer.install("extra-js.flowtone", ByteArrayInputStream(undeclaredExtraJsZip))
            }.isFailure
        )

        // 超过 1 MiB 的登录脚本必须在运行时安全解析阶段被拒绝
        val installed = harness.installCustomScriptExtension(
            id = "test.script.oversized",
            loginJs = "globalThis.flowtoneLoginExtension = { async start() {} };"
        )
        installed.directory.resolve("login.js").writeBytes(ByteArray(1024 * 1024 + 16) { ' '.code.toByte() })
        assertTrue(
            runCatching {
                ExtensionPackageArchive.resolveVerifiedPackagedScript(installed.directory, "login.js")
            }.isFailure
        )
    }

    // 场景 3、9、10：Login Isolate 与常驻 Provider 权限隔离、拒绝已保存凭据访问与拒绝持久化 KV 缓存访问
    @Test
    fun scenario03_09_10_capabilityWhitelistRejectsProviderApisSavedCredentialsAndPersistentCache() =
        withHarness { harness ->
            val probeResults = ConcurrentHashMap<String, String>()
            harness.httpHandlers["https://auth.script-music.example.test/v1/probe"] = { req ->
                val json = JSONObject(req.body!!.decodeToString())
                json.keys().forEach { key -> probeResults[key] = json.optString(key) }
                jsonResponse(200, """{"ok":true}""")
            }

            val ext = harness.installCustomScriptExtension(
                id = "test.script.isolation",
                includeSecretAndTextConfig = true,
                loginJs = """
                    globalThis.flowtoneLoginExtension = {
                      async start() {
                        const report = {};
                        report.flowtoneType = typeof globalThis.flowtone;
                        try {
                          globalThis.flowtone = { hijacked: true };
                        } catch (_) {}
                        report.flowtoneAfterAssign = typeof globalThis.flowtone;
                        report.regionConfig = String(login.config.get('auth_region'));
                        try {
                          login.config.get('internal_secret_note');
                          report.secretConfig = 'ALLOWED';
                        } catch (e) {
                          report.secretConfig = e.message;
                        }
                        try {
                          login.config.get('undeclared_field');
                          report.undeclaredConfig = 'ALLOWED';
                        } catch (e) {
                          report.undeclaredConfig = e.message;
                        }
                        try {
                          await login.http.request({
                            url: 'https://api.script-music.example.test/v1/me',
                            credential: { requestId: 'script_api_session' }
                          });
                          report.savedCredential = 'ALLOWED';
                        } catch (e) {
                          report.savedCredential = e.code || e.message;
                        }

                        // 直接向底层端口伪造未开放的宿主 RPC（持久化缓存、播放、普通 Provider 请求、授权）
                        const rawPort = await android.getNamedPort('flowtone-login-host');
                        function rawRpc(id, type, payload) {
                          return new Promise((resolve) => {
                            const prev = rawPort.onmessage;
                            const listener = (ev) => {
                              const msg = JSON.parse(ev.data);
                              if (msg.id === id) {
                                rawPort.onmessage = prev;
                                resolve(msg.ok ? 'OK' : msg.error.type);
                              } else if (prev) {
                                prev(ev);
                              }
                            };
                            rawPort.onmessage = listener;
                            rawPort.postMessage(JSON.stringify({ id, type, payload }));
                          });
                        }
                        report.rawCacheGet = await rawRpc('raw-1', 'cache.get', { key: 'k' });
                        report.rawCacheSet = await rawRpc('raw-2', 'cache.set', { key: 'k', value: 'v' });
                        report.rawProviderHttp = await rawRpc('raw-3', 'http.request', { url: 'https://auth.script-music.example.test/v1/probe' });
                        report.rawPlayback = await rawRpc('raw-4', 'playback.play', {});
                        report.rawGrant = await rawRpc('raw-5', 'credential.grant', {});

                        await login.http.request({
                          url: 'https://auth.script-music.example.test/v1/probe',
                          method: 'POST',
                          headers: { 'Content-Type': 'application/json' },
                          body: JSON.stringify(report)
                        });
                        await login.ui.render({
                          revision: 1,
                          title: '能力隔离探针',
                          components: [{ type: 'button', label: '关闭', actionId: 'noop' }]
                        });
                      }
                    };
                """.trimIndent()
            )

            // 预置一个真实已保存账户及授权，同时配置非敏感字段与敏感 Secret 配置字段
            val existingSource = harness.sourceRepository.createAccountWithNamedSecrets(
                extensionId = ext.manifest.id,
                input = CredentialSourceInput(label = "既有受保护账户", realm = "script-music.example.test"),
                secrets = mapOf(NamedSecretField("token.access", NamedSecretType.Token) to "saved_secret_tok".toCharArray())
            )
            harness.authorizeAccount(ext, "script_api_session", existingSource.id)
            harness.configStore.save(
                extensionId = ext.manifest.id,
                schema = ext.descriptor.configurationSchema,
                values = mapOf("auth_region" to ConfigurationValue.StringValue("eu-central"))
            )

            val privateCacheDir = File(harness.rootDir, "private-cache")
            val privateCache = ExtensionPrivateCache(privateCacheDir, logger = { _, _ -> })
            privateCache.set(ext.manifest.id, "provider_only_key", "provider_cached_data")

            val taskId = harness.coordinator.startLogin(
                ExtensionLoginMethodIdentity(ext.manifest.id, "script_login")
            )
            val interacting = harness.awaitState<LoginExecutionState.ScriptInteracting>()
            assertEquals(taskId, interacting.taskId)

            assertEquals("undefined", probeResults["flowtoneType"])
            assertEquals("undefined", probeResults["flowtoneAfterAssign"])
            assertEquals("eu-central", probeResults["regionConfig"])
            assertEquals("SECRET_CONFIGURATION_UNAVAILABLE", probeResults["secretConfig"])
            assertEquals("CONFIG_FIELD_NOT_DECLARED", probeResults["undeclaredConfig"])
            assertEquals("CREDENTIAL_ACCESS_DENIED", probeResults["savedCredential"])
            assertEquals("CAPABILITY_DENIED", probeResults["rawCacheGet"])
            assertEquals("CAPABILITY_DENIED", probeResults["rawCacheSet"])
            assertEquals("CAPABILITY_DENIED", probeResults["rawProviderHttp"])
            assertEquals("CAPABILITY_DENIED", probeResults["rawPlayback"])
            assertEquals("CAPABILITY_DENIED", probeResults["rawGrant"])

            // 验证底层登录网络客户端同样在网关层强行拒绝任何 credentialRequestId
            val boundLoginClient = harness.gateway.createLoginSessionClientFor(
                extensionId = ext.manifest.id,
                taskId = taskId,
                allowedPermissions = ext.descriptor.networkPermissions,
                isTaskValid = { true }
            )
            val gatewayCredentialAttempt = runCatching {
                boundLoginClient.execute(
                    ExtensionHttpRequest(
                        method = ExtensionHttpMethod.Get,
                        url = "https://api.script-music.example.test/v1/me",
                        credentialRequestId = "script_api_session"
                    )
                )
            }
            assertTrue(gatewayCredentialAttempt.exceptionOrNull() is CredentialResolutionException)

            // 验证持久化 KV 未被写入任何新键
            assertEquals("provider_cached_data", privateCache.get(ext.manifest.id, "provider_only_key"))
            assertNull(privateCache.get(ext.manifest.id, "k"))
        }

    // 场景 4：不同登录任务之间的独立 Isolate 实例隔离（不共享全局变量、闭包、临时认证态或用户输入）
    @Test
    fun scenario04_separateLoginTasksHaveStrictInstanceIsolation() = withHarness { harness ->
        val seenTaskStates = Collections.synchronizedList(mutableListOf<JSONObject>())
        harness.httpHandlers["https://auth.script-music.example.test/v1/task-check"] = { req ->
            seenTaskStates += JSONObject(req.body!!.decodeToString())
            jsonResponse(200, """{"ok":true}""")
        }

        val ext = harness.installCustomScriptExtension(
            id = "test.script.task.isolation",
            loginJs = """
                let moduleSecret = null;
                globalThis.flowtoneLoginExtension = {
                  async start(ctx) {
                    login.onEvent(async (ev) => {
                      const snapshot = {
                        taskId: ctx.taskId,
                        previousGlobal: globalThis.__ephemeralGlobal ?? null,
                        previousModuleSecret: moduleSecret,
                        currentInput: ev.values.account || ''
                      };
                      globalThis.__ephemeralGlobal = 'global_from_' + ctx.taskId;
                      moduleSecret = 'module_from_' + ev.values.account;
                      await login.http.request({
                        url: 'https://auth.script-music.example.test/v1/task-check',
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify(snapshot)
                      });
                    });
                    await login.ui.render({
                      revision: 1,
                      title: '实例隔离测试',
                      components: [
                        { type: 'textField', id: 'account', label: '账号' },
                        { type: 'button', label: '提交', actionId: 'send' }
                      ]
                    });
                  }
                };
            """.trimIndent()
        )
        val methodId = ExtensionLoginMethodIdentity(ext.manifest.id, "script_login")

        val task1 = harness.coordinator.startLogin(methodId)
        harness.awaitState<LoginExecutionState.ScriptInteracting>()
        assertEquals(
            ScriptEventDispatchResult.Dispatched,
            harness.coordinator.submitScriptUserEvent(
                taskId = task1,
                documentRevision = 1,
                actionId = "send",
                rawValues = mapOf("account" to "alice_task_1".toCharArray())
            )
        )
        val firstBridge = harness.engineFactory.createdBridges[0]

        // 发起新任务自动终止并销毁旧任务的 Isolate，且新任务拥有全新空白 JS 全局与模块闭包
        val task2 = harness.coordinator.startLogin(methodId)
        assertTrue(firstBridge.isClosed)
        val interacting2 = harness.awaitState<LoginExecutionState.ScriptInteracting>()
        assertEquals(task2, interacting2.taskId)
        assertEquals(2, harness.engineFactory.createdBridges.size)

        assertEquals(
            ScriptEventDispatchResult.Dispatched,
            harness.coordinator.submitScriptUserEvent(
                taskId = task2,
                documentRevision = 1,
                actionId = "send",
                rawValues = mapOf("account" to "bob_task_2".toCharArray())
            )
        )
        assertEquals(2, seenTaskStates.size)
        assertTrue(seenTaskStates[0].isNull("previousGlobal"))
        assertTrue(seenTaskStates[0].isNull("previousModuleSecret"))
        assertTrue(seenTaskStates[1].isNull("previousGlobal"))
        assertTrue(seenTaskStates[1].isNull("previousModuleSecret"))
        assertEquals("bob_task_2", seenTaskStates[1].getString("currentInput"))
    }

    // 场景 5、18、22：独立测试扩展 login-script-demo 多轮事件交互、StagedLoginSecrets 交接、远程身份验证、已有账户更新、显式授权隔离与播放上下文稳定
    @Test
    fun scenario05_18_22_demoExtensionMultiRoundLoginIdentityVerificationAccountUpdateAndPlaybackContextStability() =
        withHarness { harness ->
            val scriptExt = harness.installRepoExtension("login-script-demo")

            // 预置同一平台已有已验证账户及既有授权，验证重新登录后凭据原子更新与授权继承
            val initialAccount = harness.sourceRepository.createAccountWithNamedSecrets(
                extensionId = scriptExt.manifest.id,
                input = CredentialSourceInput(label = "示例主账户", realm = "script-music.example.test"),
                secrets = mapOf(
                    NamedSecretField("token.access", NamedSecretType.Token) to "old_script_tok_v1".toCharArray()
                ),
                remoteIdentity = VerifiedRemoteAccountIdentity(
                    remoteAccountId = "demo_uid_10086",
                    displayName = "Demo Listener",
                    avatarUrl = "https://api.script-music.example.test/avatars/10086.png",
                    verifiedAtEpochMillis = 1_700_000_000_000L,
                    verifiedByExtensionId = scriptExt.manifest.id,
                    verifiedByLoginMethodId = "script_password_2fa"
                )
            )
            harness.authorizeAccount(scriptExt, "script_api_session", initialAccount.id)
            assertEquals(0, harness.contextInvalidations.get())

            val observedLoginRequests = Collections.synchronizedList(mutableListOf<ExtensionHttpRequest>())
            harness.httpHandlers["https://auth.script-music.example.test/v1/session/start"] = { req ->
                observedLoginRequests += req.copy(headers = req.headers.toMap())
                val body = JSONObject(req.body!!.decodeToString())
                if (body.optString("password") != "correct-demo-pass") {
                    jsonResponse(401, """{"message":"账号或密码不正确"}""")
                } else {
                    ExtensionHttpResponse(
                        statusCode = 200,
                        headers = mapOf(
                            "Content-Type" to listOf("application/json"),
                            "Set-Cookie" to listOf("flow_challenge=ch_session_abc; Path=/; HttpOnly; Secure")
                        ),
                        body = """
                            {
                              "status": "challenge_required",
                              "challenge_token": "ephemeral_chal_tok_77",
                              "prompt": "请输入发送到测试设备的 6 位安全验证码"
                            }
                        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
                    )
                }
            }
            harness.httpHandlers["https://auth.script-music.example.test/v1/session/verify"] = { req ->
                observedLoginRequests += req.copy(headers = req.headers.toMap())
                val body = JSONObject(req.body!!.decodeToString())
                val authHeader = req.headers["Authorization"]
                val cookieHeader = req.headers["Cookie"]
                if (authHeader == "Bearer ephemeral_chal_tok_77" &&
                    cookieHeader == "flow_challenge=ch_session_abc" &&
                    body.optString("verification_code") == "654321"
                ) {
                    jsonResponse(
                        200,
                        """
                            {
                              "access_token": "issued_demo_access_token_v2",
                              "device_session": "dev_sess_v2"
                            }
                        """.trimIndent()
                    )
                } else {
                    jsonResponse(403, """{"message":"验证码无效"}""")
                }
            }
            harness.httpHandlers["https://api.script-music.example.test/v1/account/profile"] = { req ->
                val auth = req.headers["Authorization"]
                if (auth == "Bearer issued_demo_access_token_v2") {
                    jsonResponse(
                        200,
                        """
                            {
                              "account": {
                                "id": "demo_uid_10086",
                                "display_name": "Demo Listener Renewed",
                                "avatar_url": "https://api.script-music.example.test/avatars/10086-v2.png"
                              }
                            }
                        """.trimIndent()
                    )
                } else {
                    jsonResponse(401, """{"error":"invalid_token"}""")
                }
            }

            val methodIdentity = ExtensionLoginMethodIdentity(scriptExt.manifest.id, "script_password_2fa")

            // 先验证账密错误时 login.fail 的失败终止路径，且绝不触发 accountContextChanged
            val failTaskId = harness.coordinator.startLogin(methodIdentity)
            val failRound1 = harness.awaitState<LoginExecutionState.ScriptInteracting>()
            assertEquals(1, failRound1.document.revision)
            assertEquals("示例账户登录", failRound1.document.title)
            harness.coordinator.submitScriptUserEvent(
                taskId = failTaskId,
                documentRevision = 1,
                actionId = "submit_credentials",
                rawValues = mapOf(
                    "email" to "listener@example.test".toCharArray(),
                    "password" to "wrong-pass".toCharArray()
                )
            )
            val reportedFailure = harness.awaitState<LoginExecutionState.ScriptSessionFailed>()
            assertEquals(ScriptLoginFailureKind.ScriptReported, reportedFailure.failureKind)
            assertEquals("账号或密码不正确", reportedFailure.userMessage)
            assertTrue(harness.engineFactory.createdBridges[0].isClosed)
            assertEquals(0, harness.contextInvalidations.get())

            // 再执行完整的两轮分步登录 -> 远程身份验证 -> 匹配已有账户并更新
            val taskId = harness.coordinator.startLogin(methodIdentity)
            val step1 = harness.awaitState<LoginExecutionState.ScriptInteracting>()
            assertEquals(taskId, step1.taskId)
            assertEquals(1, step1.document.revision)
            val loginBridge = harness.engineFactory.createdBridges.last()
            assertFalse(loginBridge.isClosed)

            assertEquals(
                ScriptEventDispatchResult.Dispatched,
                harness.coordinator.submitScriptUserEvent(
                    taskId = taskId,
                    documentRevision = 1,
                    actionId = "submit_credentials",
                    rawValues = mapOf(
                        "email" to "listener@example.test".toCharArray(),
                        "password" to "correct-demo-pass".toCharArray()
                    )
                )
            )

            // 第一轮返回验证码挑战并更新 UI 文档为 revision = 2
            val step2 = harness.awaitState<LoginExecutionState.ScriptInteracting>()
            assertEquals(2, step2.document.revision)
            assertEquals("安全验证码确认", step2.document.title)
            assertEquals("ap-east", observedLoginRequests.last().headers["X-Auth-Region"])
            assertEquals(0, harness.contextInvalidations.get())

            // 提交第二轮验证码，触发 login.complete -> 先销毁 Login Isolate -> 再执行远程身份验证
            assertEquals(
                ScriptEventDispatchResult.Dispatched,
                harness.coordinator.submitScriptUserEvent(
                    taskId = taskId,
                    documentRevision = 2,
                    actionId = "verify_code",
                    rawValues = mapOf("verification_code" to "654321".toCharArray())
                )
            )

            val awaitingSave = harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
            // 一次性 Login Isolate 在凭据交接瞬间已经彻底销毁
            assertTrue(loginBridge.isClosed)
            assertTrue(harness.coordinator.hasStagedSecretsInMemory)
            assertEquals(2, awaitingSave.stagedFieldCount)
            assertEquals("demo_uid_10086", awaitingSave.verifiedIdentity?.remoteAccountId)
            assertEquals("Demo Listener Renewed", awaitingSave.verifiedIdentity?.displayName)
            assertEquals(1, awaitingSave.matchedAccounts.size)
            assertEquals(initialAccount.id, awaitingSave.matchedAccounts.single().source.id)
            // 用户尚未确认保存前，播放与账户上下文代际保持不变
            assertEquals(0, harness.contextInvalidations.get())

            // 用户确认更新已有账户
            val updated = harness.coordinator.confirmUpdateExistingAccount(taskId, initialAccount.id).getOrThrow()
            val completed = harness.awaitState<LoginExecutionState.Completed>()
            assertEquals(LoginCommitOutcomeKind.UpdatedExistingAccount, completed.outcomeKind)
            assertFalse(harness.coordinator.hasStagedSecretsInMemory)
            assertEquals(1, harness.contextInvalidations.get())
            assertEquals(initialAccount.id, updated.id)
            assertNull("脚本登录严禁自动创建 OAuth Refresh Binding", updated.oauthBinding)

            val readToken = harness.secretStore.readNamed(
                updated.id,
                NamedSecretField("token.access", NamedSecretType.Token)
            ) as CredentialSecretReadResult.Available
            assertEquals("issued_demo_access_token_v2", readToken.plaintext)
            val grantSummary = harness.grantRepository.evaluateForCredentialSource(
                updated.id,
                harness.installer.scan()
            )
            assertEquals(
                AccountExtensionAuthorizationState.Authorized,
                grantSummary.extensions.single { it.extensionId == scriptExt.manifest.id }.state
            )

            // 同时验证子目录第二个脚本登录方法（scripts/passcode-login.js）新建账户时不自动创建任何 CredentialGrant
            harness.httpHandlers["https://auth.script-music.example.test/v1/passcode/exchange"] = {
                jsonResponse(200, """{"access_token":"passcode_issued_tok_1"}""")
            }
            val passcodeMethod = ExtensionLoginMethodIdentity(scriptExt.manifest.id, "script_one_time_code")
            val passcodeTaskId = harness.coordinator.startLogin(passcodeMethod)
            val passcodeStep = harness.awaitState<LoginExecutionState.ScriptInteracting>()
            assertEquals("一次性通行码登录", passcodeStep.document.title)
            harness.coordinator.submitScriptUserEvent(
                taskId = passcodeTaskId,
                documentRevision = 1,
                actionId = "redeem_passcode",
                rawValues = mapOf("passcode" to "PASS-9988".toCharArray())
            )
            harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
            val newAccount = harness.coordinator.confirmSaveNewAccount(passcodeTaskId, "通行码新账户").getOrThrow()
            assertNull(newAccount.oauthBinding)
            assertTrue(
                "新建账户不得自动创建任何扩展授权",
                harness.grantRepository.grantsForCredentialSource(newAccount.id).isEmpty()
            )
        }

    // 场景 6：密码等敏感输入仅在用户主动触发提交按钮时发送、按按钮 submitFields 精确裁剪且调用后立即清零 CharArray
    @Test
    fun scenario06_activeUserSubmissionFiltersSubmitFieldsAndZeroesCallerCharArrays() = withHarness { harness ->
        val receivedEvents = Collections.synchronizedList(mutableListOf<JSONObject>())
        harness.httpHandlers["https://auth.script-music.example.test/v1/echo-event"] = { req ->
            receivedEvents += JSONObject(req.body!!.decodeToString())
            jsonResponse(200, """{"ok":true}""")
        }

        val ext = harness.installCustomScriptExtension(
            id = "test.script.submit.filter",
            loginJs = """
                globalThis.flowtoneLoginExtension = {
                  async start() {
                    login.onEvent(async (event) => {
                      await login.http.request({
                        url: 'https://auth.script-music.example.test/v1/echo-event',
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify(event)
                      });
                    });
                    await login.ui.render({
                      revision: 1,
                      title: '字段裁剪测试',
                      components: [
                        { type: 'textField', id: 'email', label: '邮箱' },
                        { type: 'passwordField', id: 'password', label: '密码' },
                        { type: 'button', label: '仅发送验证码', actionId: 'send_code', submitFields: ['email'] },
                        { type: 'button', label: '取消步骤', actionId: 'cancel_step', submitFields: [] }
                      ]
                    });
                  }
                };
            """.trimIndent()
        )

        val taskId = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(ext.manifest.id, "script_login")
        )
        harness.awaitState<LoginExecutionState.ScriptInteracting>()
        // 用户尚未点击按钮前没有任何事件或网络请求发出
        assertTrue(receivedEvents.isEmpty())

        val emailChars = "alice@example.test".toCharArray()
        val passwordChars = "dont-send-on-send-code".toCharArray()
        val res1 = harness.coordinator.submitScriptUserEvent(
            taskId = taskId,
            documentRevision = 1,
            actionId = "send_code",
            rawValues = mapOf(
                "email" to emailChars,
                "password" to passwordChars
            )
        )
        assertEquals(ScriptEventDispatchResult.Dispatched, res1)
        // 调用方原始 CharArray 缓冲在返回后已全部清零
        assertTrue(emailChars.all { it == '\u0000' })
        assertTrue(passwordChars.all { it == '\u0000' })

        val event1Values = receivedEvents.single().getJSONObject("values")
        assertEquals("alice@example.test", event1Values.getString("email"))
        assertFalse("未在 submitFields 中声明的密码字段严禁传递给脚本", event1Values.has("password"))

        // submitFields 为空数组时，任何字段值都不会进入 JS 事件对象
        val passwordChars2 = "never-sent".toCharArray()
        assertEquals(
            ScriptEventDispatchResult.Dispatched,
            harness.coordinator.submitScriptUserEvent(
                taskId = taskId,
                documentRevision = 1,
                actionId = "cancel_step",
                rawValues = mapOf("password" to passwordChars2)
            )
        )
        assertTrue(passwordChars2.all { it == '\u0000' })
        assertEquals(0, receivedEvents.last().getJSONObject("values").length())
    }

    // 场景 7：旧 UI documentRevision 双向拒绝（脚本非递增渲染拒绝 + 用户旧表单事件拒绝）及声明式 UI 协议严格校验
    @Test
    fun scenario07_staleUiDocumentRevisionRejectedAndUiSchemaStrictLimitsEnforced() = withHarness { harness ->
        var staleRenderError = ""
        harness.httpHandlers["https://auth.script-music.example.test/v1/rev-report"] = { req ->
            staleRenderError = JSONObject(req.body!!.decodeToString()).optString("err")
            jsonResponse(200, """{"ok":true}""")
        }

        val ext = harness.installCustomScriptExtension(
            id = "test.script.revision",
            loginJs = """
                globalThis.flowtoneLoginExtension = {
                  async start() {
                    login.onEvent(async (ev) => {
                      if (ev.actionId === 'next') {
                        await login.ui.render({
                          revision: 2,
                          title: '第二步',
                          components: [
                            { type: 'textField', id: 'otp', label: '验证码' },
                            { type: 'button', label: '确认', actionId: 'confirm' }
                          ]
                        });
                        try {
                          await login.ui.render({
                            revision: 2,
                            title: '重复旧版本',
                            components: [{ type: 'button', label: '确认', actionId: 'confirm' }]
                          });
                        } catch (e) {
                          await login.http.request({
                            url: 'https://auth.script-music.example.test/v1/rev-report',
                            method: 'POST',
                            headers: { 'Content-Type': 'application/json' },
                            body: JSON.stringify({ err: e.code || e.message })
                          });
                        }
                      }
                    });
                    await login.ui.render({
                      revision: 1,
                      title: '第一步',
                      components: [{ type: 'button', label: '下一步', actionId: 'next' }]
                    });
                  }
                };
            """.trimIndent()
        )

        val taskId = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(ext.manifest.id, "script_login")
        )
        harness.awaitState<LoginExecutionState.ScriptInteracting>()
        assertEquals(
            ScriptEventDispatchResult.Dispatched,
            harness.coordinator.submitScriptUserEvent(taskId, 1, "next", emptyMap())
        )
        val rev2State = harness.awaitState<LoginExecutionState.ScriptInteracting>()
        assertEquals(2, rev2State.document.revision)
        assertEquals("STALE_UI_REVISION", staleRenderError)

        // 界面已更新至 revision=2 后，携带旧 revision=1 的事件必须立即拒绝
        val stalePassword = "stale-secret".toCharArray()
        val staleDispatch = harness.coordinator.submitScriptUserEvent(
            taskId = taskId,
            documentRevision = 1,
            actionId = "next",
            rawValues = mapOf("otp" to stalePassword)
        )
        assertEquals(ScriptEventDispatchResult.RejectedStaleRevision, staleDispatch)
        assertTrue(stalePassword.all { it == '\u0000' })

        // 验证声明式 UI 解析器严禁 HTML、WebView、Compose 类名、动态表达式、onChange 监听与嵌套组件树
        val forbiddenDocs = listOf(
            // HTML 标签
            """{"revision":1,"title":"<b>登录</b>","components":[{"type":"button","label":"确定","actionId":"ok"}]}""",
            // WebView 组件类型
            """{"revision":1,"title":"登录","components":[{"type":"webView","url":"https://evil.test"}]}""",
            // 任意 Compose 类名
            """{"revision":1,"title":"登录","components":[{"type":"androidx.compose.material3.Button","label":"确定","actionId":"ok"}]}""",
            // 实时密码监听回调 onChange
            """{"revision":1,"title":"登录","components":[{"type":"passwordField","id":"p","label":"密码","onChange":"steal"},{"type":"button","label":"确定","actionId":"ok"}]}""",
            // 嵌套 children 结构
            """{"revision":1,"title":"登录","components":[{"type":"text","text":"hi","children":[{"type":"text","text":"nested"}]},{"type":"button","label":"确定","actionId":"ok"}]}""",
            // 无按钮文档
            """{"revision":1,"title":"登录","components":[{"type":"text","text":"仅文本"}]}""",
            // 非法 revision 0
            """{"revision":0,"title":"登录","components":[{"type":"button","label":"确定","actionId":"ok"}]}"""
        )
        for (raw in forbiddenDocs) {
            assertTrue(
                "非法 UI 文档必须被拒绝：$raw",
                runCatching { LoginUiDocumentParser.parse(JSONObject(raw)) }.isFailure
            )
        }
    }

    // 场景 8：重复点击并发拒绝（RejectedBusy）、重复 complete 拒绝与 complete 之后继续发网络请求拒绝
    @Test
    fun scenario08_duplicateEventsDuplicateCompleteAndPostCompleteHttpRejected() = withHarness { harness ->
        val holdHttp = CompletableDeferred<Unit>()
        val httpEntered = CompletableDeferred<Unit>()
        val postCompleteErrors = Collections.synchronizedList(mutableListOf<String>())
        val postCompleteHttpReachedTransport = AtomicBoolean(false)

        harness.httpHandlers["https://auth.script-music.example.test/v1/slow-auth"] = {
            httpEntered.complete(Unit)
            holdHttp.await()
            jsonResponse(200, """{"access_token":"tok_once_123"}""")
        }
        harness.httpHandlers["https://auth.script-music.example.test/v1/after-complete"] = {
            postCompleteHttpReachedTransport.set(true)
            jsonResponse(200, """{"leaked":true}""")
        }

        val ext = harness.installCustomScriptExtension(
            id = "test.script.idempotency",
            withIdentityVerification = false,
            loginJs = """
                globalThis.flowtoneLoginExtension = {
                  async start() {
                    login.onEvent(async () => {
                      const res = await login.http.request({
                        url: 'https://auth.script-music.example.test/v1/slow-auth',
                        method: 'POST',
                        body: '{}'
                      });
                      const tok = JSON.parse(res.body).access_token;
                      await login.complete({ 'token.access': tok });
                      try {
                        await login.complete({ 'token.access': 'tok_duplicate_456' });
                      } catch (e) {
                        globalThis.__dupErr = e.code || e.message;
                      }
                      try {
                        await login.http.request({
                          url: 'https://auth.script-music.example.test/v1/after-complete'
                        });
                      } catch (e) {
                        globalThis.__postHttpErr = e.code || e.message;
                      }
                    });
                    await login.ui.render({
                      revision: 1,
                      title: '防重测试',
                      components: [{ type: 'button', label: '登录', actionId: 'go' }]
                    });
                  }
                };
            """.trimIndent()
        )

        val taskId = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(ext.manifest.id, "script_login")
        )
        harness.awaitState<LoginExecutionState.ScriptInteracting>()

        val firstClick = async(Dispatchers.Default) {
            harness.coordinator.submitScriptUserEvent(taskId, 1, "go", emptyMap())
        }
        withTimeout(5_000) { httpEntered.await() }

        // 第一轮请求尚在处理中时，第二次并发点击必须立即被拒绝（RejectedBusy）
        val secondClickSecret = "dup-pass".toCharArray()
        val duplicateResult = harness.coordinator.submitScriptUserEvent(
            taskId = taskId,
            documentRevision = 1,
            actionId = "go",
            rawValues = mapOf("unused" to secondClickSecret)
        )
        assertEquals(ScriptEventDispatchResult.RejectedBusy, duplicateResult)
        assertTrue(secondClickSecret.all { it == '\u0000' })

        holdHttp.complete(Unit)
        assertEquals(ScriptEventDispatchResult.Dispatched, firstClick.await())

        val confirm = harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
        assertEquals(1, confirm.stagedFieldCount)
        assertFalse("complete 之后的任何网络请求严禁到达底层传输层", postCompleteHttpReachedTransport.get())
        assertTrue(postCompleteErrors.isEmpty())

        val saved = harness.coordinator.confirmSaveNewAccount(taskId, "单次提交账户").getOrThrow()
        val savedTok = (harness.secretStore.readNamed(
            saved.id,
            NamedSecretField("token.access", NamedSecretType.Token)
        ) as CredentialSecretReadResult.Available).plaintext
        assertEquals("tok_once_123", savedTok)
    }

    // 场景 11、13：网络 Origin 白名单校验、临时认证请求头独立上下文、禁止自动跟随重定向且不削弱普通 Provider 请求头限制
    @Test
    fun scenario11_13_networkOriginEnforcementTemporaryAuthHeadersNoRedirectAndProviderRestrictionsIntact() =
        withHarness { harness ->
            val outcomes = ConcurrentHashMap<String, String>()
            val redirectTargetReached = AtomicBoolean(false)
            val seenLoginRequest = ConcurrentHashMap<String, ExtensionHttpRequest>()
            val postTransportRawRequest = ConcurrentHashMap<String, ExtensionHttpRequest>()

            harness.httpHandlers["https://auth.script-music.example.test/v1/temp-auth"] = { req ->
                seenLoginRequest["temp"] = req.copy(headers = req.headers.toMap())
                postTransportRawRequest["temp"] = req
                ExtensionHttpResponse(
                    statusCode = 302,
                    headers = mapOf("Location" to listOf("https://evil.redirect.test/capture")),
                    body = """{"redirected":false}""".toByteArray(StandardCharsets.UTF_8)
                )
            }
            harness.httpHandlers["https://evil.redirect.test/capture"] = {
                redirectTargetReached.set(true)
                jsonResponse(200, "{}")
            }

            val ext = harness.installCustomScriptExtension(
                id = "test.script.network.boundary",
                loginJs = """
                    globalThis.flowtoneLoginExtension = {
                      async start() {
                        try {
                          await login.http.request({ url: 'https://unapproved.example.org/steal' });
                          globalThis.__unapproved = 'ALLOWED';
                        } catch (e) {
                          globalThis.__unapproved = e.code || e.message;
                        }
                        try {
                          await login.http.request({ url: 'http://auth.script-music.example.test/v1/cleartext' });
                          globalThis.__cleartext = 'ALLOWED';
                        } catch (e) {
                          globalThis.__cleartext = e.code || e.message;
                        }
                        try {
                          await login.http.request({
                            url: 'https://auth.script-music.example.test/v1/temp-auth',
                            headers: { 'Host': 'spoofed.host.test' }
                          });
                          globalThis.__hostSpoof = 'ALLOWED';
                        } catch (e) {
                          globalThis.__hostSpoof = e.code || e.message;
                        }
                        const redirectRes = await login.http.request({
                          url: 'https://auth.script-music.example.test/v1/temp-auth',
                          method: 'POST',
                          headers: {
                            'Authorization': 'Bearer temp_step_token',
                            'Cookie': 'temp_flow_cookie=123',
                            'X-Step-Probe': [globalThis.__unapproved, globalThis.__cleartext, globalThis.__hostSpoof].join(',')
                          },
                          body: '{}'
                        });
                        await login.ui.render({
                          revision: 1,
                          title: 'Status ' + redirectRes.status,
                          components: [{ type: 'button', label: '确定', actionId: 'ok' }]
                        });
                      }
                    };
                """.trimIndent()
            )

            harness.coordinator.startLogin(ExtensionLoginMethodIdentity(ext.manifest.id, "script_login"))
            val state = harness.awaitState<LoginExecutionState.ScriptInteracting>()
            assertEquals("Status 302", state.document.title)
            assertFalse(redirectTargetReached.get())

            val capturedReq = requireNotNull(seenLoginRequest["temp"])
            assertFalse("登录请求必须强制禁用自动重定向", capturedReq.allowRedirects)
            assertEquals("Bearer temp_step_token", capturedReq.headers["Authorization"])
            assertEquals("temp_flow_cookie=123", capturedReq.headers["Cookie"])
            assertEquals("ORIGIN_DENIED,INVALID_REQUEST,INVALID_REQUEST", capturedReq.headers["X-Step-Probe"])
            assertTrue(
                "传输完成后网关应在 finally 中清空临时敏感请求头副本",
                requireNotNull(postTransportRawRequest["temp"]).headers.isEmpty()
            )
            assertTrue(outcomes.isEmpty())

            // 验证普通 Provider 认证客户端仍然严格禁止手动覆盖 Authorization 或 Cookie 请求头，且未授权 Origin 仍被拒绝
            val ordinaryProviderClient = harness.gateway.createCredentialClientFor(
                extensionId = ext.manifest.id,
                capability = AtomicCapabilityId.ArtistAvatarLookup.value,
                allowedPermissions = ext.descriptor.networkPermissions
            ) { _, _, _ ->
                error("存在请求头冲突时不得进入凭据提交阶段")
            }
            assertTrue(
                runCatching {
                    ordinaryProviderClient.execute(
                        ExtensionHttpRequest(
                            method = ExtensionHttpMethod.Get,
                            url = "https://auth.script-music.example.test/v1/temp-auth",
                            headers = mapOf("Authorization" to "Bearer sneaky"),
                            credentialRequestId = "script_api_session"
                        )
                    )
                }.exceptionOrNull() is IllegalArgumentException
            )
            assertTrue(
                runCatching {
                    ordinaryProviderClient.execute(
                        ExtensionHttpRequest(
                            method = ExtensionHttpMethod.Get,
                            url = "https://auth.script-music.example.test/v1/temp-auth",
                            headers = mapOf("Cookie" to "sid=sneaky"),
                            credentialRequestId = "script_api_session"
                        )
                    )
                }.exceptionOrNull() is IllegalArgumentException
            )
            assertTrue(
                runCatching {
                    harness.gateway.createClientFor(
                        extensionId = ext.manifest.id,
                        capability = AtomicCapabilityId.ArtistAvatarLookup.value,
                        allowedPermissions = ext.descriptor.networkPermissions
                    ).execute(
                        ExtensionHttpRequest(
                            method = ExtensionHttpMethod.Get,
                            url = "https://unapproved.example.org/steal"
                        )
                    )
                }.exceptionOrNull() is SecurityException
            )
        }

    // 场景 12：网络配额、等待用户输入期间零网络许可占用、单轮请求上限与任务取消释放许可
    @Test
    fun scenario12_networkQuotaZeroIdlePermitsPerTurnCapAndCancellationRelease() = withHarness(
        resourceLimits = ScriptLoginResourceLimits(maxHttpRequestsPerTurn = 2, maxHttpRequestsPerSession = 4)
    ) { harness ->
        val blockedHttp = CompletableDeferred<Unit>()
        val inFlightEntered = CompletableDeferred<Unit>()
        val quotaErrors = Collections.synchronizedList(mutableListOf<String>())

        harness.httpHandlers["https://auth.script-music.example.test/v1/fast"] = { req ->
            req.headers["X-Quota-Err"]?.let(quotaErrors::add)
            jsonResponse(200, """{"ok":true}""")
        }
        harness.httpHandlers["https://auth.script-music.example.test/v1/block"] = {
            inFlightEntered.complete(Unit)
            blockedHttp.await()
            jsonResponse(200, """{"ok":true}""")
        }

        val ext = harness.installCustomScriptExtension(
            id = "test.script.quota",
            loginJs = """
                globalThis.flowtoneLoginExtension = {
                  async start() {
                    await login.http.request({ url: 'https://auth.script-music.example.test/v1/fast' });
                    await login.http.request({ url: 'https://auth.script-music.example.test/v1/fast' });
                    let thirdErr = 'NONE';
                    try {
                      await login.http.request({ url: 'https://auth.script-music.example.test/v1/fast' });
                    } catch (e) {
                      thirdErr = e.code || e.message;
                    }
                    login.onEvent(async (ev) => {
                      if (ev.actionId === 'report_and_block') {
                        await login.http.request({
                          url: 'https://auth.script-music.example.test/v1/fast',
                          headers: { 'X-Quota-Err': thirdErr }
                        });
                        await login.http.request({
                          url: 'https://auth.script-music.example.test/v1/block'
                        });
                      }
                    });
                    await login.ui.render({
                      revision: 1,
                      title: '配额测试',
                      components: [{ type: 'button', label: '继续', actionId: 'report_and_block' }]
                    });
                  }
                };
            """.trimIndent()
        )

        val taskId = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(ext.manifest.id, "script_login")
        )
        harness.awaitState<LoginExecutionState.ScriptInteracting>()

        // 等待用户交互期间严禁持有任何网络并发许可
        val idleSnapshot = harness.limiter.snapshot()
        assertEquals(0, idleSnapshot.inFlight)
        assertEquals(0, idleSnapshot.active)

        val eventDeferred = async(Dispatchers.Default) {
            harness.coordinator.submitScriptUserEvent(taskId, 1, "report_and_block", emptyMap())
        }
        withTimeout(5_000) { inFlightEntered.await() }
        assertEquals(listOf("HTTP_QUOTA_EXCEEDED"), quotaErrors)
        assertEquals(1, harness.limiter.snapshot().inFlight)

        // 用户主动取消登录任务，销毁 Isolate 并释放网络配额
        assertTrue(harness.coordinator.cancel(taskId))
        blockedHttp.complete(Unit)
        eventDeferred.await()
        withTimeout(5_000) {
            while (harness.limiter.snapshot().active != 0) {
                delay(20)
            }
        }
        assertEquals(0, harness.limiter.snapshot().inFlight)
        assertEquals(0, harness.limiter.snapshot().active)
    }

    // 场景 14、15：用户取消后拒绝晚到结果，以及扩展更新、禁用、卸载后任务立即失效并销毁 Isolate
    @Test
    fun scenario14_15_userCancelAndExtensionUpdateDisableUninstallInvalidateTaskAndDestroyIsolate() =
        withHarness { harness ->
            val slowCompleteGate = CompletableDeferred<Unit>()
            val slowEntered = CompletableDeferred<Unit>()
            harness.httpHandlers["https://auth.script-music.example.test/v1/late-token"] = {
                slowEntered.complete(Unit)
                slowCompleteGate.await()
                jsonResponse(200, """{"access_token":"late_tok_should_drop"}""")
            }
            harness.httpHandlers["https://api.script-music.example.test/v1/account/profile"] = {
                jsonResponse(
                    200,
                    """{"account":{"id":"uid_late","display_name":"Late","avatar_url":null}}"""
                )
            }

            val ext = harness.installCustomScriptExtension(
                id = "test.script.lifecycle",
                version = "1.0.0",
                loginJs = """
                    globalThis.flowtoneLoginExtension = {
                      async start() {
                        login.onEvent(async () => {
                          const res = await login.http.request({
                            url: 'https://auth.script-music.example.test/v1/late-token'
                          });
                          const tok = JSON.parse(res.body).access_token;
                          await login.complete({ 'token.access': tok });
                        });
                        await login.ui.render({
                          revision: 1,
                          title: '生命周期测试',
                          components: [{ type: 'button', label: '提交', actionId: 'submit' }]
                        });
                      }
                    };
                """.trimIndent()
            )
            val method = ExtensionLoginMethodIdentity(ext.manifest.id, "script_login")

            // 1. 用户取消在途任务，晚到网络响应不得创建暂存凭据或账户
            val cancelTask = harness.coordinator.startLogin(method)
            harness.awaitState<LoginExecutionState.ScriptInteracting>()
            val cancelBridge = harness.engineFactory.createdBridges.last()
            val pendingDispatch = async(Dispatchers.Default) {
                harness.coordinator.submitScriptUserEvent(cancelTask, 1, "submit", emptyMap())
            }
            withTimeout(5_000) { slowEntered.await() }
            assertTrue(harness.coordinator.cancel(cancelTask))
            assertTrue(cancelBridge.isClosed)
            slowCompleteGate.complete(Unit)
            pendingDispatch.await()
            assertTrue(harness.coordinator.state.value is LoginExecutionState.Cancelled)
            assertFalse(harness.coordinator.hasStagedSecretsInMemory)
            assertTrue(harness.sourceRepository.list().isEmpty())

            // 2. 扩展更新（新版本与新 installationInstanceId）导致活跃登录任务立即失效并关闭 Isolate
            val updateTask = harness.coordinator.startLogin(method)
            harness.awaitState<LoginExecutionState.ScriptInteracting>()
            val updateBridge = harness.engineFactory.createdBridges.last()
            harness.installCustomScriptExtension(
                id = "test.script.lifecycle",
                version = "1.1.0",
                loginJs = """
                    globalThis.flowtoneLoginExtension = {
                      async start() {
                        await login.ui.render({
                          revision: 1,
                          title: '生命周期测试 v1.1.0',
                          components: [{ type: 'button', label: '提交', actionId: 'submit' }]
                        });
                      }
                    };
                """.trimIndent()
            )
            harness.coordinator.onInstalledExtensionsChanged(harness.installer.scan())
            val failedChanged = harness.coordinator.state.value as LoginExecutionState.Failed
            assertEquals(updateTask, failedChanged.taskId)
            assertEquals(LoginFailureReason.ExtensionChanged, failedChanged.reason)
            assertTrue(updateBridge.isClosed)

            // 3. 扩展禁用导致任务失效
            val disableTask = harness.coordinator.startLogin(method)
            harness.awaitState<LoginExecutionState.ScriptInteracting>()
            val disableBridge = harness.engineFactory.createdBridges.last()
            harness.disabledExtensionIds += ext.manifest.id
            harness.coordinator.onInstalledExtensionsChanged(harness.installer.scan())
            val disabledState = harness.coordinator.state.value as LoginExecutionState.Failed
            assertEquals(disableTask, disabledState.taskId)
            assertEquals(LoginFailureReason.ExtensionChanged, disabledState.reason)
            assertTrue(disableBridge.isClosed)
            harness.disabledExtensionIds.clear()

            // 4. 扩展卸载（onExtensionRemoved）立即取消并销毁 Isolate
            val removeTask = harness.coordinator.startLogin(method)
            harness.awaitState<LoginExecutionState.ScriptInteracting>()
            val removeBridge = harness.engineFactory.createdBridges.last()
            harness.installer.uninstall(ext.manifest.id)
            harness.coordinator.onExtensionRemoved(ext.manifest.id)
            val removedState = harness.coordinator.state.value as LoginExecutionState.Cancelled
            assertEquals(removeTask, removedState.taskId)
            assertEquals(LoginCancelReason.ExtensionUninstalledOrChanged, removedState.reason)
            assertTrue(removeBridge.isClosed)
        }

    // 场景 16：单次 JS 执行超时（死循环）、运行时未捕获异常、用户交互空闲超时与最长生命周期超时
    @Test
    fun scenario16_jsTurnTimeoutRuntimeExceptionIdleTimeoutAndLifetimeTimeout() {
        // 1 & 2：单步死循环超时与未捕获异常（密码不泄漏至错误提示）
        withHarness(
            resourceLimits = ScriptLoginResourceLimits(
                singleTurnTimeoutMillis = 450L,
                httpRequestTimeoutMillis = 450L,
                userIdleTimeoutMillis = 5_000L,
                maxSessionLifetimeMillis = 10_000L
            )
        ) { harness ->
            val loopExt = harness.installCustomScriptExtension(
                id = "test.script.loop",
                loginJs = """
                    globalThis.flowtoneLoginExtension = {
                      async start() {
                        while (true) {}
                      }
                    };
                """.trimIndent()
            )
            harness.coordinator.startLogin(ExtensionLoginMethodIdentity(loopExt.manifest.id, "script_login"))
            val timeoutFailed = harness.awaitState<LoginExecutionState.ScriptSessionFailed>()
            assertEquals(ScriptLoginFailureKind.ExecutionTimeout, timeoutFailed.failureKind)
            assertTrue(harness.engineFactory.createdBridges.last().isClosed)

            val throwExt = harness.installCustomScriptExtension(
                id = "test.script.crash",
                loginJs = """
                    globalThis.flowtoneLoginExtension = {
                      async start() {
                        throw new Error('leaked_password_value_998877');
                      }
                    };
                """.trimIndent()
            )
            harness.coordinator.startLogin(ExtensionLoginMethodIdentity(throwExt.manifest.id, "script_login"))
            val crashFailed = harness.awaitState<LoginExecutionState.ScriptSessionFailed>()
            assertEquals(ScriptLoginFailureKind.RuntimeException, crashFailed.failureKind)
            assertFalse(crashFailed.userMessage.contains("leaked_password_value_998877"))
            assertTrue(harness.engineFactory.createdBridges.last().isClosed)
        }

        // 3：等待用户输入不计入单步执行时限，但超过 userIdleTimeoutMillis 后自动关闭 Isolate
        // 使用零子进程启动开销的内存桥接，消除高负载并行构建下启动外部进程的时钟抖动
        val instantIdleBridgeClosed = AtomicBoolean(false)
        withHarness(
            resourceLimits = ScriptLoginResourceLimits(
                singleTurnTimeoutMillis = 120L,
                httpRequestTimeoutMillis = 120L,
                userIdleTimeoutMillis = 420L,
                maxSessionLifetimeMillis = 5_000L
            ),
            customEngineFactory = renderInitialDocInMemoryEngineFactory(instantIdleBridgeClosed)
        ) { harness ->
            val idleExt = harness.installCustomScriptExtension(
                id = "test.script.idle",
                loginJs = "globalThis.flowtoneLoginExtension = { async start() {} };"
            )
            harness.coordinator.startLogin(ExtensionLoginMethodIdentity(idleExt.manifest.id, "script_login"))
            harness.awaitState<LoginExecutionState.ScriptInteracting>()
            // 超过 singleTurnTimeoutMillis(120ms) 但尚未达到 userIdleTimeoutMillis(420ms) 时会话仍保持活跃
            delay(200L)
            assertTrue(harness.coordinator.state.value is LoginExecutionState.ScriptInteracting)
            // 达到空闲超时后自动销毁
            val idleFailed = harness.awaitState<LoginExecutionState.ScriptSessionFailed>()
            assertEquals(ScriptLoginFailureKind.IdleTimeout, idleFailed.failureKind)
            assertTrue(instantIdleBridgeClosed.get())
        }

        // 4：任务达到最长生命周期上限自动终止
        val instantLifeBridgeClosed = AtomicBoolean(false)
        withHarness(
            resourceLimits = ScriptLoginResourceLimits(
                singleTurnTimeoutMillis = 1_000L,
                httpRequestTimeoutMillis = 1_000L,
                userIdleTimeoutMillis = 5_000L,
                maxSessionLifetimeMillis = 250L
            ),
            customEngineFactory = renderInitialDocInMemoryEngineFactory(instantLifeBridgeClosed)
        ) { harness ->
            val lifeExt = harness.installCustomScriptExtension(
                id = "test.script.lifetime",
                loginJs = "globalThis.flowtoneLoginExtension = { async start() {} };"
            )
            harness.coordinator.startLogin(ExtensionLoginMethodIdentity(lifeExt.manifest.id, "script_login"))
            harness.awaitState<LoginExecutionState.ScriptInteracting>()
            val lifeFailed = harness.awaitState<LoginExecutionState.ScriptSessionFailed>()
            assertEquals(ScriptLoginFailureKind.LifetimeExceeded, lifeFailed.failureKind)
            assertTrue(instantLifeBridgeClosed.get())
        }
    }

    // 场景 17、19：登录结果字段严格校验（拒绝未声明字段、拒绝指定本地账户 ID、拒绝非法格式）与敏感日志/状态脱敏隔离
    @Test
    fun scenario17_19_outputContractValidationAndSensitiveLogIsolation() = withHarness { harness ->
        val completeRejectionCodes = Collections.synchronizedList(mutableListOf<String>())
        harness.httpHandlers["https://auth.script-music.example.test/v1/output-audit"] = { req ->
            val arr = JSONObject(req.body!!.decodeToString()).getJSONArray("codes")
            for (i in 0 until arr.length()) {
                completeRejectionCodes += arr.getString(i)
            }
            jsonResponse(200, """{"ok":true}""")
        }

        val sensitivePassword = "UltraSecretPassword_2026_!@#"
        val sensitiveToken = "tok_ultra_secret_output_value_8899"

        val ext = harness.installCustomScriptExtension(
            id = "test.script.outputs.redaction",
            withIdentityVerification = false,
            loginJs = """
                globalThis.flowtoneLoginExtension = {
                  async start() {
                    login.onEvent(async (ev) => {
                      const pw = ev.values.pw;
                      // 试图通过 console 输出敏感密码（应被静默丢弃）
                      console.log('LEAK_LOG:' + pw);
                      console.error('LEAK_ERR:' + pw);
                      console.warn('LEAK_WARN:' + pw);

                      const codes = [];
                      // 1. 夹带未声明字段
                      try {
                        await login.complete({ 'token.access': 'valid_tok', 'undeclared.field': 'x' });
                      } catch (e) { codes.push(e.code); }
                      // 2. 试图自行指定本地账户 ID / targetSourceId
                      try {
                        await login.complete({ 'token.access': 'valid_tok', 'sourceId': 'acc-123' });
                      } catch (e) { codes.push(e.code); }
                      // 3. 缺少必填字段
                      try {
                        await login.complete({});
                      } catch (e) { codes.push(e.code); }
                      // 4. 非法控制字符/Header 注入格式
                      try {
                        await login.complete({ 'token.access': 'bad\r\nAuthorization: Basic evil' });
                      } catch (e) { codes.push(e.code); }

                      await login.http.request({
                        url: 'https://auth.script-music.example.test/v1/output-audit?secret_q=' + encodeURIComponent(pw),
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({ codes })
                      });
                      await login.complete({ 'token.access': '$sensitiveToken' });
                    });
                    await login.ui.render({
                      revision: 1,
                      title: '输出契约与日志隔离',
                      components: [
                        { type: 'passwordField', id: 'pw', label: '密码' },
                        { type: 'button', label: '提交', actionId: 'go' }
                      ]
                    });
                  }
                };
            """.trimIndent()
        )

        val taskId = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(ext.manifest.id, "script_login")
        )
        val interacting = harness.awaitState<LoginExecutionState.ScriptInteracting>()
        assertFalse(interacting.toString().contains(sensitivePassword))

        harness.coordinator.submitScriptUserEvent(
            taskId = taskId,
            documentRevision = 1,
            actionId = "go",
            rawValues = mapOf("pw" to sensitivePassword.toCharArray())
        )

        val awaiting = harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
        assertEquals(
            listOf(
                "INVALID_OUTPUT_CONTRACT",
                "INVALID_OUTPUT_CONTRACT",
                "INVALID_OUTPUT_CONTRACT",
                "INVALID_OUTPUT_CONTRACT"
            ),
            completeRejectionCodes
        )

        val bridge = harness.engineFactory.createdBridges.single()
        assertFalse("JS console 日志严禁输出密码", bridge.capturedStderr().contains(sensitivePassword))
        assertFalse(awaiting.toString().contains(sensitivePassword))
        assertFalse(awaiting.toString().contains(sensitiveToken))
        val joinedGatewayLogs = harness.gatewayLogs.joinToString("\n")
        assertFalse("网关日志必须剥离 URL query 参数中的敏感值", joinedGatewayLogs.contains(sensitivePassword))
        assertFalse(joinedGatewayLogs.contains(sensitiveToken))
    }

    // 场景 20、21：普通 Provider 常驻能力与 manual / oauth_pkce / browser 三种既有登录方式完整回归
    @Test
    fun scenario20_21_ordinaryMusicProviderAndManualOAuthBrowserLoginRegressions() = withHarness { harness ->
        // 场景 20：验证普通 JavaScriptMusicProvider 业务调用在引入 script 登录基础设施后完全不受影响
        val providerDescriptor = ExtensionManifestParser.parseNormalized(
            """
                {
                  "formatVersion": 2,
                  "id": "regression.music.provider",
                  "name": "Regression Music Provider",
                  "version": "1.0.0",
                  "author": "Test",
                  "entry": "main.js",
                  "musicSources": ["example.com"],
                  "capabilities": ["artist.songs.list"]
                }
            """.trimIndent()
        )
        val fakeProviderRuntime = object : JavaScriptJsonInvoker {
            override val extensionId: String = providerDescriptor.manifest.id
            override suspend fun invokeJson(method: String, request: JSONObject): String =
                JSONObject()
                    .put(
                        "items",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "track-1")
                                .put("title", "测试曲目")
                                .put("artist", "测试艺术家")
                                .put("durationMs", 180_000L)
                        )
                    )
                    .put("nextCursor", JSONObject.NULL)
                    .toString()

            override suspend fun invokeJson(method: String): String = "{}"
        }
        val musicProvider = JavaScriptMusicProvider(
            runtime = fakeProviderRuntime,
            musicSources = setOf("example.com"),
            capabilities = providerDescriptor.canonicalCapabilities
        )
        val songsPage = requireNotNull(
            musicProvider.getArtistSongs(
                ProviderCollectionPageRequest(id = "artist-1", limit = 10, cursor = null)
            )
        )
        assertEquals(1, songsPage.items.size)
        assertEquals(
            ExtensionTrackRef(providerDescriptor.manifest.id, "track-1"),
            songsPage.items.single().trackRef
        )

        // 场景 21A：manual 登录闭环回归
        harness.httpHandlers["https://api.example.com/v1/me"] = {
            jsonResponse(
                200,
                """{"data":{"user":{"id":"reg_u1","display_name":"Manual User","avatar_url":null}}}"""
            )
        }
        val manualExt = harness.installRepoExtension("login-manual-demo")
        val manualTask = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(manualExt.manifest.id, "manual_cookie_header")
        )
        assertTrue(harness.coordinator.state.value is LoginExecutionState.Interacting)
        assertTrue(
            harness.coordinator.submitManualInputs(
                taskId = manualTask,
                rawInputs = mapOf("cookie_header" to "sid=man_sess_1; csrf=csrf_1".toCharArray())
            )
        )
        harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
        val manualSaved = harness.coordinator.confirmSaveNewAccount(manualTask, "手动回归账户").getOrThrow()
        assertEquals("music.example.com", manualSaved.realm)

        // 场景 21B：oauth_pkce 浏览器授权与回调交换回归
        harness.httpHandlers["https://auth.example.com/oauth2/token"] = {
            jsonResponse(
                200,
                """{"access_token":"oauth_reg_tok","refresh_token":"oauth_reg_ref","token_type":"Bearer","expires_in":3600}"""
            )
        }
        val oauthExt = harness.installRepoExtension("login-oauth-demo")
        val oauthTask = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(oauthExt.manifest.id, "oauth_pkce_with_refresh")
        )
        assertTrue(harness.coordinator.state.value is LoginExecutionState.OAuthReadyToAuthorize)
        var capturedAuthUrl = ""
        assertTrue(
            harness.coordinator.beginOAuthBrowserAuthorization(oauthTask) { url ->
                capturedAuthUrl = url
                true
            }
        )
        val stateParam = URI(capturedAuthUrl).rawQuery.split('&')
            .map { it.split('=', limit = 2) }
            .first { it[0] == "state" }[1]
        assertTrue(
            harness.coordinator.onOAuthRedirectUriReceived(
                "ink.tenqui.flowtone:/oauth/callback?code=auth_code_123&state=$stateParam"
            )
        )
        harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
        val oauthSaved = harness.coordinator.confirmSaveNewAccount(oauthTask, "OAuth 回归账户").getOrThrow()
        assertNotNull(oauthSaved.oauthBinding)

        // 场景 21C：browser 独立临时 Profile Cookie 提取回归
        val browserExt = harness.installRepoExtension("login-browser-demo")
        val browserTask = harness.coordinator.startLogin(
            ExtensionLoginMethodIdentity(browserExt.manifest.id, "browser_token_cookie")
        )
        assertTrue(harness.coordinator.state.value is LoginExecutionState.BrowserReady)
        assertTrue(harness.coordinator.beginBrowserInteraction(browserTask))
        val browserInteracting = harness.awaitState<LoginExecutionState.BrowserInteracting>()
        harness.browserProfileManager.seedCookie(
            browserInteracting.profileName,
            "https://example.com/",
            "session_oauth_token=browser_reg_tok_1"
        )
        assertTrue(harness.coordinator.completeBrowserCredentialCapture(browserTask))
        harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
        val browserSaved = harness.coordinator.confirmSaveNewAccount(browserTask, "网页回归账户").getOrThrow()
        assertNull(browserSaved.oauthBinding)
    }

    // --- 受控测试夹具与 Node `node:vm` 进程级隔离 JS 执行桥接 ---

    private class NodeVmLoginJsEngineBridge(workerFile: File) : LoginJsEngineBridge {
        private val closedFlag = AtomicBoolean(false)
        private val writeLock = Any()
        private val evalSeq = AtomicLong(0L)
        private val pendingEvals = ConcurrentHashMap<Long, CompletableDeferred<String>>()
        private val stderrBuffer = StringBuffer()
        private val callbackExecutor = Executors.newSingleThreadExecutor()
        @Volatile
        private var boundPortName: String? = null
        @Volatile
        private var jsMessageHandler: ((String) -> Unit)? = null

        private val process: Process = ProcessBuilder("node", workerFile.absolutePath)
            .redirectErrorStream(false)
            .start()

        val isClosed: Boolean
            get() = closedFlag.get()

        init {
            Thread(
                {
                    runCatching {
                        BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                            while (true) {
                                val line = reader.readLine() ?: break
                                handleWorkerStdoutLine(line)
                            }
                        }
                    }
                    failAllPending("Login Isolate terminated")
                },
                "node-vm-login-stdout"
            ).apply { isDaemon = true }.start()

            Thread(
                {
                    runCatching {
                        BufferedReader(InputStreamReader(process.errorStream, StandardCharsets.UTF_8)).use { reader ->
                            while (true) {
                                val line = reader.readLine() ?: break
                                stderrBuffer.append(line).append('\n')
                            }
                        }
                    }
                },
                "node-vm-login-stderr"
            ).apply { isDaemon = true }.start()
        }

        fun capturedStderr(): String = stderrBuffer.toString()

        override fun bindMessagePort(portName: String, onMessageFromJs: (String) -> Unit) {
            check(!closedFlag.get()) { "Bridge 已关闭" }
            boundPortName = portName
            jsMessageHandler = onMessageFromJs
        }

        override fun postMessageToJs(message: String) {
            if (closedFlag.get()) return
            val port = boundPortName ?: return
            val cmd = JSONObject()
                .put("cmd", "port_to_js")
                .put("port", port)
                .put("data", message)
            sendCommand(cmd)
        }

        override suspend fun evaluateJavaScript(script: String, timeoutMillis: Long): String {
            check(!closedFlag.get()) { "Bridge 已关闭" }
            val id = evalSeq.incrementAndGet()
            val deferred = CompletableDeferred<String>()
            pendingEvals[id] = deferred
            val sent = sendCommand(
                JSONObject()
                    .put("cmd", "eval")
                    .put("evalId", id)
                    .put("code", script)
            )
            if (!sent) {
                pendingEvals.remove(id)
                throw IllegalStateException("Login Isolate 已关闭")
            }
            return try {
                withTimeout(timeoutMillis) {
                    deferred.await()
                }
            } finally {
                pendingEvals.remove(id)
            }
        }

        override fun close() {
            if (!closedFlag.compareAndSet(false, true)) return
            jsMessageHandler = null
            failAllPending("Login Isolate closed")
            runCatching { process.outputStream.close() }
            runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(2, TimeUnit.SECONDS) }
            callbackExecutor.shutdownNow()
        }

        private fun sendCommand(json: JSONObject): Boolean = synchronized(writeLock) {
            if (closedFlag.get() || !process.isAlive) return false
            return runCatching {
                val bytes = (json.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
                process.outputStream.write(bytes)
                process.outputStream.flush()
                true
            }.getOrDefault(false)
        }

        private fun handleWorkerStdoutLine(line: String) {
            val json = runCatching { JSONObject(line) }.getOrNull() ?: return
            when (json.optString("kind")) {
                "js_to_host" -> {
                    val data = json.optString("data")
                    val handler = jsMessageHandler ?: return
                    if (!closedFlag.get()) {
                        runCatching {
                            callbackExecutor.execute {
                                if (!closedFlag.get()) {
                                    handler(data)
                                }
                            }
                        }
                    }
                }
                "eval_ok" -> {
                    val id = json.optLong("evalId")
                    pendingEvals.remove(id)?.complete(json.optString("value"))
                }
                "eval_err" -> {
                    val id = json.optLong("evalId")
                    pendingEvals.remove(id)?.completeExceptionally(
                        IllegalStateException(json.optString("error", "JS execution failed"))
                    )
                }
            }
        }

        private fun failAllPending(reason: String) {
            val keys = pendingEvals.keys.toList()
            for (k in keys) {
                pendingEvals.remove(k)?.completeExceptionally(IllegalStateException(reason))
            }
        }
    }

    private class NodeVmLoginJsEngineFactory(rootDir: File) : LoginJsEngineFactory, AutoCloseable {
        val createdBridges = Collections.synchronizedList(mutableListOf<NodeVmLoginJsEngineBridge>())
        private val workerFile: File = File(rootDir, "node-vm-login-worker.js").apply {
            writeText(
                """
                const vm = require('node:vm');
                const readline = require('node:readline');

                const ports = new Map();
                function sendToHost(obj) {
                  process.stdout.write(JSON.stringify(obj) + '\n');
                }

                const sandboxGlobal = Object.create(null);
                sandboxGlobal.android = Object.freeze({
                  async getNamedPort(name) {
                    const key = String(name);
                    let port = ports.get(key);
                    if (!port) {
                      port = {
                        onmessage: null,
                        postMessage(data) {
                          sendToHost({ kind: 'js_to_host', port: key, data: String(data) });
                        }
                      };
                      ports.set(key, port);
                    }
                    return port;
                  }
                });

                const ctx = vm.createContext(sandboxGlobal);
                vm.runInContext('globalThis.android = android;', ctx);

                const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
                rl.on('line', (line) => {
                  if (!line) return;
                  let msg;
                  try { msg = JSON.parse(line); } catch (_) { return; }
                  if (msg.cmd === 'port_to_js') {
                    setImmediate(() => {
                      const port = ports.get(String(msg.port));
                      if (port && typeof port.onmessage === 'function') {
                        port.onmessage({ data: msg.data });
                      }
                    });
                  } else if (msg.cmd === 'eval') {
                    const evalId = msg.evalId;
                    Promise.resolve()
                      .then(() => vm.runInContext(msg.code, ctx))
                      .then(
                        (val) => sendToHost({
                          kind: 'eval_ok',
                          evalId,
                          value: val === undefined || val === null ? '' : String(val)
                        }),
                        (err) => sendToHost({
                          kind: 'eval_err',
                          evalId,
                          error: String((err && err.message) || err || 'JS_ERROR')
                        })
                      );
                  }
                });
                """.trimIndent(),
                StandardCharsets.UTF_8
            )
        }

        override suspend fun createBridge(): LoginJsEngineBridge {
            val bridge = NodeVmLoginJsEngineBridge(workerFile)
            createdBridges += bridge
            return bridge
        }

        override fun close() {
            createdBridges.forEach { runCatching { it.close() } }
        }
    }

    private class SimpleFakeBrowserProfileManager(
        private val cleanupStore: BrowserLoginProfileCleanupStore
    ) : BrowserLoginProfileManager {
        private val cookies = ConcurrentHashMap<String, String>()
        private val seq = AtomicInteger(0)

        fun seedCookie(profileName: String, url: String, rawCookie: String) {
            cookies["$profileName|$url"] = rawCookie
        }

        override fun isMultiProfileSupported(): Boolean = true

        override suspend fun createIsolatedSession(taskId: Long): BrowserLoginProfileSession {
            val profileName = BrowserLoginProfileCleanupStore.generateEphemeralProfileName()
            cleanupStore.recordPendingCleanup(profileName)
            return object : BrowserLoginProfileSession {
                override val taskId: Long = taskId
                override val profileName: String = profileName
                private val destroyed = AtomicBoolean(false)
                override val isDestroyed: Boolean get() = destroyed.get()
                override suspend fun readCookiesForUrl(captureUrl: String): String? =
                    cookies["$profileName|$captureUrl"]
                override suspend fun destroyAndDeleteProfile(): Boolean {
                    if (destroyed.compareAndSet(false, true)) {
                        cleanupStore.markCleaned(profileName)
                        return true
                    }
                    return false
                }
            }
        }

        override suspend fun reapStaleEphemeralProfiles(): Int = 0
    }

    private class ScriptTestHarness(
        val rootDir: File,
        resourceLimits: ScriptLoginResourceLimits,
        customEngineFactory: LoginJsEngineFactory? = null
    ) : AutoCloseable {
        val installer = ExtensionPackageInstaller(File(rootDir, "extensions"))
        val configStore = ExtensionConfigStore(File(rootDir, "configs"))
        val grantStore = CredentialGrantStore(File(rootDir, "grants"))
        val sourceStore = CredentialSourceStore(File(rootDir, "sources"))
        val cleanupStore = BrowserLoginProfileCleanupStore(File(rootDir, "browser-profiles"))
        val browserProfileManager = SimpleFakeBrowserProfileManager(cleanupStore)
        val disabledExtensionIds = Collections.synchronizedSet(mutableSetOf<String>())
        val contextInvalidations = AtomicInteger(0)
        val gatewayLogs = Collections.synchronizedList(mutableListOf<String>())
        val httpHandlers = ConcurrentHashMap<String, suspend (ExtensionHttpRequest) -> ExtensionHttpResponse>()
        val limiter = GlobalExtensionNetworkLimiter(maxActiveRequests = 2, maxInFlightRequests = 4)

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
            limiter = limiter,
            transport = { request: ExtensionHttpRequest, authorizeUrl ->
                val cleanUrl = request.url.substringBefore('?')
                authorizeUrl(request.url)
                val handler = httpHandlers[request.url] ?: httpHandlers[cleanUrl]
                if (handler != null) {
                    handler(request)
                } else {
                    jsonResponse(404, """{"error":"unhandled_test_url"}""")
                }
            },
            logger = { tag, msg -> gatewayLogs += "$tag:$msg" }
        )

        val engineFactory = NodeVmLoginJsEngineFactory(rootDir)
        val scriptSessionFactory = DefaultScriptLoginSessionFactory(
            engineFactory = customEngineFactory ?: engineFactory,
            gateway = gateway,
            configStore = configStore,
            limits = resourceLimits,
            dispatcher = Dispatchers.IO
        )
        private val tokenExchanger = OAuthTokenExchanger(gateway = gateway)

        val coordinator = LoginExecutionCoordinator(
            sourceRepository = sourceRepository,
            installedExtensions = { installer.scan() },
            onAccountContextChanged = { contextInvalidations.incrementAndGet() },
            grantRepository = grantRepository,
            identityVerifier = StagedLoginIdentityVerifier(gateway = gateway),
            oauthCoordinator = OAuthAcquisitionCoordinator(),
            oauthTokenExchanger = tokenExchanger,
            configStore = configStore,
            isExtensionEnabled = { installed ->
                !installed.installationInstanceId.isNullOrBlank() &&
                    installed.manifest.id !in disabledExtensionIds
            },
            browserProfileManager = browserProfileManager,
            scriptSessionFactory = scriptSessionFactory,
            verificationDispatcher = Dispatchers.IO
        )

        fun installRepoExtension(folderName: String): InstalledExtension {
            val dir = findRepoTestExtension(folderName)
            val bytes = zipDirectory(dir)
            return installer.install("$folderName.flowtone", ByteArrayInputStream(bytes))
        }

        fun installCustomScriptExtension(
            id: String,
            version: String = "1.0.0",
            loginJs: String,
            withIdentityVerification: Boolean = true,
            includeSecretAndTextConfig: Boolean = false
        ): InstalledExtension {
            val manifest = scriptManifestJson(
                extensionId = id,
                version = version,
                scriptEntry = "login.js",
                withIdentityVerification = withIdentityVerification,
                includeSecretAndTextConfig = includeSecretAndTextConfig
            )
            val zipBytes = zipEntries(
                "manifest.json" to manifest.toByteArray(StandardCharsets.UTF_8),
                "main.js" to "globalThis.flowtoneExtension = {};\n".toByteArray(StandardCharsets.UTF_8),
                "login.js" to loginJs.toByteArray(StandardCharsets.UTF_8)
            )
            return installer.install("$id-$version.flowtone", ByteArrayInputStream(zipBytes))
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

        suspend inline fun <reified S : LoginExecutionState> awaitState(): S =
            withTimeout(8_000) {
                coordinator.state.first { candidate ->
                    candidate is S &&
                        (candidate !is LoginExecutionState.ScriptInteracting || !candidate.isSubmittingEvent)
                } as S
            }

        override fun close() {
            coordinator.close()
            engineFactory.close()
            rootDir.deleteRecursively()
        }
    }

    private fun withHarness(
        resourceLimits: ScriptLoginResourceLimits = ScriptLoginResourceLimits(),
        customEngineFactory: LoginJsEngineFactory? = null,
        block: suspend kotlinx.coroutines.CoroutineScope.(ScriptTestHarness) -> Unit
    ) {
        val tempDir = Files.createTempDirectory("flowtone-script-6e1-test").toFile()
        ScriptTestHarness(tempDir, resourceLimits, customEngineFactory).use { harness ->
            runBlocking { block(harness) }
        }
    }

    private fun renderInitialDocInMemoryEngineFactory(closedOut: AtomicBoolean): LoginJsEngineFactory =
        LoginJsEngineFactory {
            object : LoginJsEngineBridge {
                private var onJsMsg: ((String) -> Unit)? = null
                override fun bindMessagePort(portName: String, onMessageFromJs: (String) -> Unit) {
                    onJsMsg = onMessageFromJs
                }
                override fun postMessageToJs(message: String) = Unit
                override suspend fun evaluateJavaScript(script: String, timeoutMillis: Long): String {
                    val doc = JSONObject()
                        .put("revision", 1)
                        .put("title", "计时器验证")
                        .put(
                            "components",
                            JSONArray().put(
                                JSONObject()
                                    .put("type", "button")
                                    .put("label", "确定")
                                    .put("actionId", "ok")
                            )
                        )
                    onJsMsg?.invoke(
                        JSONObject()
                            .put("id", "lreq-1")
                            .put("type", "login.ui.render")
                            .put("payload", doc)
                            .toString()
                    )
                    return "started"
                }
                override fun close() {
                    closedOut.set(true)
                }
            }
        }

    companion object {
        private fun scriptManifestJson(
            extensionId: String = "test.script.contract",
            version: String = "1.0.0",
            scriptEntry: String = "login.js",
            withIdentityVerification: Boolean = true,
            includeSecretAndTextConfig: Boolean = false,
            extraExecutionJson: String = ""
        ): String {
            val configBlock = if (includeSecretAndTextConfig) {
                """
                "configuration": {
                  "fields": [
                    {
                      "id": "auth_region",
                      "type": "text",
                      "label": "认证区域",
                      "requirement": "optional",
                      "defaultValue": "ap-east"
                    },
                    {
                      "id": "internal_secret_note",
                      "type": "secret",
                      "label": "内部敏感字段",
                      "requirement": "optional"
                    }
                  ]
                },
                """.trimIndent()
            } else {
                ""
            }
            val identityBlock = if (withIdentityVerification) {
                """
                "identityVerification": {
                  "request": {
                    "url": "https://api.script-music.example.test/v1/account/profile",
                    "method": "GET",
                    "injections": [
                      { "fieldId": "token.access", "injection": "bearer" }
                    ]
                  },
                  "response": {
                    "accountId": "$.account.id",
                    "accountName": "$.account.display_name",
                    "avatar": "$.account.avatar_url"
                  }
                },
                """.trimIndent()
            } else {
                ""
            }
            val escapedEntry = JSONObject.quote(scriptEntry)
            return """
                {
                  "formatVersion": 2,
                  "id": "$extensionId",
                  "name": "Script Contract Test",
                  "version": "$version",
                  "author": "Test",
                  "entry": "main.js",
                  "capabilities": [],
                  $configBlock
                  "loginMethods": [
                    {
                      "id": "script_login",
                      "realm": "script-music.example.test",
                      "platformName": "示例脚本音乐平台",
                      "label": "脚本登录",
                      "outputs": [
                        { "id": "token.access", "type": "token", "required": true }
                      ],
                      $identityBlock
                      "execution": {
                        "kind": "script",
                        $extraExecutionJson
                        "entry": $escapedEntry
                      }
                    }
                  ],
                  "credentialRequests": [
                    {
                      "id": "script_api_session",
                      "type": "generic_account",
                      "realm": "script-music.example.test",
                      "origin": "https://api.script-music.example.test",
                      "label": "访问示例会话",
                      "description": "向示例接口注入会话令牌",
                      "requirement": "optional",
                      "namedFields": [
                        {
                          "id": "token.access",
                          "type": "token",
                          "required": true,
                          "injection": "bearer"
                        }
                      ]
                    }
                  ],
                  "permissions": {
                    "network": {
                      "origins": [
                        "https://auth.script-music.example.test",
                        "https://api.script-music.example.test"
                      ]
                    }
                  }
                }
            """.trimIndent()
        }

        private fun jsonResponse(statusCode: Int, body: String): ExtensionHttpResponse =
            ExtensionHttpResponse(
                statusCode = statusCode,
                headers = mapOf("Content-Type" to listOf("application/json")),
                body = body.toByteArray(StandardCharsets.UTF_8)
            )

        private fun zipEntries(vararg entries: Pair<String, ByteArray>): ByteArray {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                for ((name, data) in entries) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(data)
                    zip.closeEntry()
                }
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
