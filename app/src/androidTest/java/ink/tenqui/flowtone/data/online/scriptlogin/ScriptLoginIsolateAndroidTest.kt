package ink.tenqui.flowtone.data.online.scriptlogin

import android.content.Context
import androidx.javascriptengine.JavaScriptSandbox
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import ink.tenqui.flowtone.data.online.credential.NamedSecretField
import ink.tenqui.flowtone.data.online.credential.NamedSecretType
import ink.tenqui.flowtone.data.online.login.StagedLoginSecrets
import ink.tenqui.flowtone.data.online.network.ExtensionHttpRequest
import ink.tenqui.flowtone.data.online.network.ExtensionHttpResponse
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkClient
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkGateway
import ink.tenqui.flowtone.data.online.packageformat.ExtensionManifestParser
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.runtime.ExtensionPrivateCache
import ink.tenqui.flowtone.data.online.runtime.JavaScriptExtensionRuntime
import ink.tenqui.flowtone.data.online.runtime.JavaScriptSandboxHost
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference

/**
 * 真实 Android `androidx.javascriptengine` 沙盒环境下的一次性 Login Isolate 仪器测试：
 * - 验证常驻 [JavaScriptExtensionRuntime] 与一次性 [ScriptLoginSession] 的独立 `JavaScriptIsolate` 实例与全局变量/Bridge 隔离；
 * - 验证真实沙盒多轮事件交互、输出契约交接与完成后销毁；
 * - 验证单个 Login Isolate 死循环超时被 `isolate.close()` 强制销毁后，同 `JavaScriptSandboxHost` 下的常驻 Provider Isolate 仍可正常调用。
 */
@RunWith(AndroidJUnit4::class)
class ScriptLoginIsolateAndroidTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var sandboxHost: JavaScriptSandboxHost
    private lateinit var rootDir: File
    private var providerRuntime: JavaScriptExtensionRuntime? = null

    @Before
    fun setUp() {
        assumeTrue(JavaScriptSandbox.isSupported())
        sandboxHost = JavaScriptSandboxHost(context)
        rootDir = Files.createTempDirectory(context.cacheDir.toPath(), "login-isolate-instrumented").toFile()
    }

    @After
    fun tearDown() {
        providerRuntime?.close()
        if (::sandboxHost.isInitialized) {
            sandboxHost.close()
        }
        if (::rootDir.isInitialized) {
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun realAndroidIsolateEnforcesCapabilityIsolationAndMultiRoundCompletion() = runBlocking {
        val extDir = rootDir.resolve("ext-multi").apply { mkdirs() }
        extDir.resolve("main.js").writeText(
            """
            globalThis.__providerMarker = 'resident-provider';
            globalThis.flowtoneExtension = {
              async probe() {
                return {
                  marker: globalThis.__providerMarker,
                  hasFlowtoneHttp: typeof flowtone?.http?.request === 'function',
                  leakedLoginSecret: globalThis.__loginEphemeralSecret ?? null
                };
              }
            };
            """.trimIndent()
        )
        extDir.resolve("login.js").writeText(
            """
            globalThis.flowtoneLoginExtension = {
              async start() {
                globalThis.__loginEphemeralSecret = 'ephemeral-only';
                const flowtoneType = typeof globalThis.flowtone;
                const providerMarkerType = typeof globalThis.__providerMarker;
                login.onEvent(async (event) => {
                  if (event.actionId === 'submit') {
                    const res = await login.http.request({
                      url: 'https://auth.example.com/login',
                      method: 'POST',
                      headers: { 'Content-Type': 'application/json' },
                      body: JSON.stringify({
                        user: event.values.user,
                        pass: event.values.pass,
                        flowtoneType,
                        providerMarkerType
                      })
                    });
                    const body = JSON.parse(res.body);
                    await login.complete({ 'token.access': body.token });
                  }
                });
                await login.ui.render({
                  revision: 1,
                  title: 'Android Isolate Login',
                  components: [
                    { type: 'textField', id: 'user', label: '账号' },
                    { type: 'passwordField', id: 'pass', label: '密码' },
                    { type: 'button', label: '登录', actionId: 'submit' }
                  ]
                });
              }
            };
            """.trimIndent()
        )

        val descriptor = ExtensionManifestParser.parseNormalized(
            """
            {
              "formatVersion": 2,
              "id": "instrumented.login.demo",
              "name": "Instrumented Login Demo",
              "version": "1.0.0",
              "author": "Test",
              "entry": "main.js",
              "capabilities": ["artist.avatar.lookup"],
              "loginMethods": [
                {
                  "id": "script_login",
                  "realm": "example.com",
                  "platformName": "Example",
                  "label": "脚本登录",
                  "outputs": [
                    { "id": "token.access", "type": "token", "required": true }
                  ],
                  "execution": { "kind": "script", "entry": "login.js" }
                }
              ],
              "permissions": {
                "network": { "origins": ["https://auth.example.com"] }
              }
            }
            """.trimIndent()
        )
        val installed = InstalledExtension(descriptor, extDir, true, "inst-android-1")

        val providerIsolate = requireNotNull(sandboxHost.createIsolate())
        val resident = JavaScriptExtensionRuntime(
            installed = installed,
            isolate = providerIsolate,
            network = object : ExtensionNetworkClient {
                override suspend fun execute(request: ExtensionHttpRequest): ExtensionHttpResponse =
                    ExtensionHttpResponse(200, emptyMap(), "{}".toByteArray(StandardCharsets.UTF_8))
            },
            privateCache = ExtensionPrivateCache(rootDir.resolve("cache"))
        )
        providerRuntime = resident
        resident.start()

        val observedBodies = mutableListOf<JSONObject>()
        val gateway = ExtensionNetworkGateway(
            transport = { request, authorizeUrl ->
                authorizeUrl(request.url)
                observedBodies += JSONObject(request.body!!.decodeToString())
                ExtensionHttpResponse(
                    statusCode = 200,
                    headers = mapOf("Content-Type" to listOf("application/json")),
                    body = """{"token":"tok_android_isolated_ok"}""".toByteArray(StandardCharsets.UTF_8)
                )
            }
        )
        val factory = DefaultScriptLoginSessionFactory(
            engineFactory = AndroidXLoginJsEngineFactory(sandboxHost),
            gateway = gateway
        )

        val renderedDoc = AtomicReference<LoginUiDocument?>()
        val completedSecrets = AtomicReference<StagedLoginSecrets?>()
        val method = descriptor.loginMethods.single()
        val session = requireNotNull(
            factory.createSession(
                taskId = 101L,
                installed = installed,
                scriptEntry = "login.js",
                outputs = method.outputs,
                networkPermissions = descriptor.networkPermissions,
                isTaskAndContractLive = { true },
                callbacks = object : ScriptLoginSessionCallbacks {
                    override fun onUiDocumentRendered(document: LoginUiDocument) {
                        renderedDoc.set(document)
                    }

                    override fun onCredentialsCompleted(stagedSecrets: StagedLoginSecrets) {
                        completedSecrets.set(stagedSecrets)
                    }

                    override fun onSessionFailed(kind: ScriptLoginFailureKind, userMessage: String) = Unit
                }
            )
        )

        assertTrue(session.start())
        assertEquals(1, renderedDoc.get()?.revision)

        val dispatchResult = session.dispatchUserEvent(
            documentRevision = 1,
            actionId = "submit",
            rawValues = mapOf(
                "user" to "alice".toCharArray(),
                "pass" to "test-pass-1".toCharArray()
            )
        )
        assertEquals(ScriptEventDispatchResult.Dispatched, dispatchResult)
        assertTrue(session.isClosed)

        val sentPayload = observedBodies.single()
        assertEquals("undefined", sentPayload.getString("flowtoneType"))
        assertEquals("undefined", sentPayload.getString("providerMarkerType"))

        val secrets = requireNotNull(completedSecrets.get())
        try {
            val tokenField = NamedSecretField("token.access", NamedSecretType.Token)
            val extracted = secrets.consumeForPersistence { charsByField ->
                String(charsByField.getValue(tokenField))
            }
            assertEquals("tok_android_isolated_ok", extracted)
        } finally {
            secrets.close()
        }

        val probeAfter = resident.invokeObject("probe", JSONObject())
        assertEquals("resident-provider", probeAfter.getString("marker"))
        assertTrue(probeAfter.getBoolean("hasFlowtoneHttp"))
        assertTrue(probeAfter.isNull("leakedLoginSecret"))
    }

    @Test
    fun infiniteLoopInLoginIsolateTimesOutWithoutDisruptingResidentProvider() = runBlocking {
        val extDir = rootDir.resolve("ext-timeout").apply { mkdirs() }
        extDir.resolve("main.js").writeText(
            """
            globalThis.flowtoneExtension = {
              async ping() {
                return { status: 'alive' };
              }
            };
            """.trimIndent()
        )
        extDir.resolve("hang.js").writeText(
            """
            globalThis.flowtoneLoginExtension = {
              async start() {
                while (true) {}
              }
            };
            """.trimIndent()
        )

        val descriptor = ExtensionManifestParser.parseNormalized(
            """
            {
              "formatVersion": 2,
              "id": "instrumented.login.timeout",
              "name": "Instrumented Timeout Demo",
              "version": "1.0.0",
              "author": "Test",
              "entry": "main.js",
              "capabilities": ["artist.avatar.lookup"],
              "loginMethods": [
                {
                  "id": "hang_login",
                  "realm": "example.com",
                  "platformName": "Example",
                  "label": "死循环测试",
                  "outputs": [
                    { "id": "token.access", "type": "token", "required": true }
                  ],
                  "execution": { "kind": "script", "entry": "hang.js" }
                }
              ]
            }
            """.trimIndent()
        )
        val installed = InstalledExtension(descriptor, extDir, true, "inst-android-2")

        val resident = JavaScriptExtensionRuntime(
            installed = installed,
            isolate = requireNotNull(sandboxHost.createIsolate()),
            network = object : ExtensionNetworkClient {
                override suspend fun execute(request: ExtensionHttpRequest): ExtensionHttpResponse =
                    ExtensionHttpResponse(200, emptyMap(), "{}".toByteArray(StandardCharsets.UTF_8))
            },
            privateCache = ExtensionPrivateCache(rootDir.resolve("cache-2"))
        )
        providerRuntime = resident
        resident.start()

        val factory = DefaultScriptLoginSessionFactory(
            engineFactory = AndroidXLoginJsEngineFactory(sandboxHost),
            gateway = ExtensionNetworkGateway(),
            limits = ScriptLoginResourceLimits(singleTurnTimeoutMillis = 400L)
        )
        val failureRef = AtomicReference<ScriptLoginFailureKind?>()
        val session = requireNotNull(
            factory.createSession(
                taskId = 202L,
                installed = installed,
                scriptEntry = "hang.js",
                outputs = descriptor.loginMethods.single().outputs,
                networkPermissions = descriptor.networkPermissions,
                isTaskAndContractLive = { true },
                callbacks = object : ScriptLoginSessionCallbacks {
                    override fun onUiDocumentRendered(document: LoginUiDocument) = Unit
                    override fun onCredentialsCompleted(stagedSecrets: StagedLoginSecrets) {
                        stagedSecrets.close()
                    }
                    override fun onSessionFailed(kind: ScriptLoginFailureKind, userMessage: String) {
                        failureRef.set(kind)
                    }
                }
            )
        )

        val started = session.start()
        assertEquals(false, started)
        assertTrue(session.isClosed)
        assertEquals(ScriptLoginFailureKind.ExecutionTimeout, failureRef.get())

        val providerReply = resident.invokeObject("ping", JSONObject())
        assertEquals("alive", providerReply.getString("status"))
        assertNotNull(providerReply)
    }
}
