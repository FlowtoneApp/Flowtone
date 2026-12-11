package ink.tenqui.flowtone.data.online.scriptlogin

import android.util.Log
import ink.tenqui.flowtone.data.online.configuration.ExtensionConfigStore
import ink.tenqui.flowtone.data.online.credential.CredentialHttpHeaderRules
import ink.tenqui.flowtone.data.online.credential.CredentialResolutionException
import ink.tenqui.flowtone.data.online.credential.LoginMethodOutputField
import ink.tenqui.flowtone.data.online.credential.NamedSecretField
import ink.tenqui.flowtone.data.online.credential.NamedSecretType
import ink.tenqui.flowtone.data.online.login.ManualLoginExecutor
import ink.tenqui.flowtone.data.online.login.SensitiveCharBuffer
import ink.tenqui.flowtone.data.online.login.StagedLoginSecrets
import ink.tenqui.flowtone.data.online.network.AdmissionAwareExtensionNetworkClient
import ink.tenqui.flowtone.data.online.network.ExtensionHttpMethod
import ink.tenqui.flowtone.data.online.network.ExtensionHttpRequest
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkGateway
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkResourceExhaustedException
import ink.tenqui.flowtone.data.online.network.GlobalExtensionNetworkLimiter
import ink.tenqui.flowtone.data.online.network.MaxExtensionRequestBytes
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageArchive
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermission
import ink.tenqui.flowtone.data.online.runtime.buildExtensionRuntimeConfigurationJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal data class ScriptLoginResourceLimits(
    val singleTurnTimeoutMillis: Long = DefaultSingleTurnTimeoutMillis,
    val httpRequestTimeoutMillis: Long = DefaultHttpRequestTimeoutMillis,
    val userIdleTimeoutMillis: Long = DefaultUserIdleTimeoutMillis,
    val maxSessionLifetimeMillis: Long = DefaultMaxSessionLifetimeMillis,
    val maxHttpRequestsPerTurn: Int = DefaultMaxHttpRequestsPerTurn,
    val maxHttpRequestsPerSession: Int = DefaultMaxHttpRequestsPerSession
) {
    init {
        require(singleTurnTimeoutMillis > 0L)
        require(httpRequestTimeoutMillis > 0L)
        require(userIdleTimeoutMillis > 0L)
        require(maxSessionLifetimeMillis > 0L)
        require(maxHttpRequestsPerTurn > 0)
        require(maxHttpRequestsPerSession >= maxHttpRequestsPerTurn)
    }

    companion object {
        const val DefaultSingleTurnTimeoutMillis = 15_000L
        const val DefaultHttpRequestTimeoutMillis = 10_000L
        const val DefaultUserIdleTimeoutMillis = 5 * 60_000L
        const val DefaultMaxSessionLifetimeMillis = 15 * 60_000L
        const val DefaultMaxHttpRequestsPerTurn = 6
        const val DefaultMaxHttpRequestsPerSession = 24
    }
}

internal enum class ScriptLoginFailureKind {
    EngineUnavailable,
    ScriptEntryInvalid,
    ScriptReported,
    ExecutionTimeout,
    IdleTimeout,
    LifetimeExceeded,
    RuntimeException,
    ProtocolViolation
}

internal sealed interface ScriptEventDispatchResult {
    data object Dispatched : ScriptEventDispatchResult
    data object RejectedBusy : ScriptEventDispatchResult
    data object RejectedStaleRevision : ScriptEventDispatchResult
    data class RejectedInvalidEvent(val reason: String) : ScriptEventDispatchResult
    data object RejectedSessionInactive : ScriptEventDispatchResult
}

internal interface ScriptLoginSessionCallbacks {
    fun onUiDocumentRendered(document: LoginUiDocument)
    fun onCredentialsCompleted(stagedSecrets: StagedLoginSecrets)
    fun onSessionFailed(kind: ScriptLoginFailureKind, userMessage: String)
}

internal interface ScriptLoginSessionFactory {
    suspend fun createSession(
        taskId: Long,
        installed: InstalledExtension,
        scriptEntry: String,
        outputs: List<LoginMethodOutputField>,
        networkPermissions: Set<NetworkOriginPermission>,
        isTaskAndContractLive: () -> Boolean,
        callbacks: ScriptLoginSessionCallbacks
    ): ScriptLoginSession?
}

internal class DefaultScriptLoginSessionFactory(
    private val engineFactory: LoginJsEngineFactory,
    private val gateway: ExtensionNetworkGateway,
    private val configStore: ExtensionConfigStore? = null,
    private val limits: ScriptLoginResourceLimits = ScriptLoginResourceLimits(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) : ScriptLoginSessionFactory {
    override suspend fun createSession(
        taskId: Long,
        installed: InstalledExtension,
        scriptEntry: String,
        outputs: List<LoginMethodOutputField>,
        networkPermissions: Set<NetworkOriginPermission>,
        isTaskAndContractLive: () -> Boolean,
        callbacks: ScriptLoginSessionCallbacks
    ): ScriptLoginSession? {
        val bridge = engineFactory.createBridge() ?: return null
        val configurationJson = buildExtensionRuntimeConfigurationJson(installed, configStore)
        val loginNetworkClient = gateway.createLoginSessionClientFor(
            extensionId = installed.manifest.id,
            taskId = taskId,
            allowedPermissions = networkPermissions,
            isTaskValid = isTaskAndContractLive
        )
        return ScriptLoginSession(
            taskId = taskId,
            installed = installed,
            scriptEntry = scriptEntry,
            outputs = outputs,
            configurationSnapshotJson = configurationJson,
            bridge = bridge,
            network = loginNetworkClient,
            limits = limits,
            isTaskAndContractLive = isTaskAndContractLive,
            callbacks = callbacks,
            dispatcher = dispatcher
        )
    }
}

/**
 * 绑定单次登录任务（taskId + extensionId + installationInstanceId + 契约与配置快照）的一次性 Login Isolate 会话：
 * - 从零构建最小能力白名单（`login.config.get`、`login.onEvent`、`login.ui.render`、`login.http.request`、`login.complete`、`login.fail`）；
 * - 彻底屏蔽 `globalThis.flowtone`、持久化 KV 缓存、已保存凭据读取、`CredentialGrant` 注入及 JS console 输出；
 * - 同一任务的用户事件严格串行执行，拒绝重复并发点击、旧 `documentRevision` 事件、重复 `complete` 及空闲期后台轮询；
 * - 完成、失败、超时、取消或扩展失效时立即销毁底层 Isolate 并清零敏感缓冲。
 */
internal class ScriptLoginSession(
    val taskId: Long,
    private val installed: InstalledExtension,
    private val scriptEntry: String,
    private val outputs: List<LoginMethodOutputField>,
    private val configurationSnapshotJson: String,
    private val bridge: LoginJsEngineBridge,
    private val network: AdmissionAwareExtensionNetworkClient,
    private val limits: ScriptLoginResourceLimits,
    private val isTaskAndContractLive: () -> Boolean,
    private val callbacks: ScriptLoginSessionCallbacks,
    dispatcher: CoroutineDispatcher = Dispatchers.IO
) : AutoCloseable {
    private val extensionId: String = installed.manifest.id
    private val stateLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val turnMutex = Mutex()
    private val closed = AtomicBoolean(false)

    private var started = false
    private var isTurnActive = false
    private var terminal = false
    private var lastAcceptedRevision = 0
    private var currentDocument: LoginUiDocument? = null
    private var turnHttpRequestCount = 0
    private var totalHttpRequestCount = 0
    private var lastProtocolErrorMessage: String? = null
    private var terminalOutcome: TerminalOutcome? = null
    private var idleTimeoutJob: Job? = null
    private var lifetimeTimeoutJob: Job? = null

    private sealed interface TerminalOutcome {
        data class Completed(val secrets: StagedLoginSecrets) : TerminalOutcome
        data class Failed(val kind: ScriptLoginFailureKind, val userMessage: String) : TerminalOutcome
    }

    val isClosed: Boolean
        get() = closed.get()

    fun latestDocument(): LoginUiDocument? = synchronized(stateLock) { currentDocument }

    suspend fun start(): Boolean {
        if (!turnMutex.tryLock()) return false
        try {
            if (closed.get() || !isTaskAndContractLive()) {
                close()
                return false
            }
            val scriptSource = try {
                val scriptFile = ExtensionPackageArchive.resolveVerifiedPackagedScript(
                    packageDirectory = installed.directory,
                    entryPath = scriptEntry
                )
                scriptFile.readText(StandardCharsets.UTF_8)
            } catch (_: Exception) {
                failAndClose(
                    kind = ScriptLoginFailureKind.ScriptEntryInvalid,
                    userMessage = "无法加载扩展包内的登录脚本，请检查扩展安装包完整性。"
                )
                return false
            }

            synchronized(stateLock) {
                if (closed.get() || started) return false
                started = true
                isTurnActive = true
                turnHttpRequestCount = 0
                lastProtocolErrorMessage = null
            }

            armMaxLifetimeTimer()
            bridge.bindMessagePort(LoginPortName, ::onMessageFromJs)

            val fullBootstrap = buildBootstrapAndStartWrapper(scriptSource)
            val evaluationOk = executeTurnEvaluation(fullBootstrap, stage = "start")
            if (!evaluationOk) return false

            return finishTurnAndCheckContinuation(requireRenderedDocument = true)
        } finally {
            synchronized(stateLock) {
                isTurnActive = false
            }
            turnMutex.unlock()
        }
    }

    /**
     * 向当前活跃 Login Isolate 串行派发一次由用户主动触发的表单动作事件。
     * 无论接受或拒绝，调用方传入的 [rawValues] 字符数组都会在返回前被清零。
     */
    suspend fun dispatchUserEvent(
        documentRevision: Int,
        actionId: String,
        rawValues: Map<String, CharArray>
    ): ScriptEventDispatchResult {
        var eventJsonToEvaluate: String? = null
        try {
            if (closed.get() || !isTaskAndContractLive()) {
                close()
                return ScriptEventDispatchResult.RejectedSessionInactive
            }
            // 正在处理上一轮交互时拒绝并发重复点击，防止触发重复登录请求。
            if (!turnMutex.tryLock()) {
                return ScriptEventDispatchResult.RejectedBusy
            }
            try {
                val preCheck = synchronized(stateLock) {
                    if (closed.get() || terminal || !started) {
                        return@synchronized ScriptEventDispatchResult.RejectedSessionInactive to null
                    }
                    val activeDoc = currentDocument
                        ?: return@synchronized ScriptEventDispatchResult.RejectedSessionInactive to null
                    if (documentRevision != activeDoc.revision) {
                        return@synchronized ScriptEventDispatchResult.RejectedStaleRevision to null
                    }
                    val allowedFieldIds = activeDoc.allowedFieldIdsForAction(actionId)
                        ?: return@synchronized ScriptEventDispatchResult.RejectedInvalidEvent(
                            "未知的登录表单操作：$actionId"
                        ) to null
                    if (rawValues.size > LoginUiProtocolLimits.MaxEventFields) {
                        return@synchronized ScriptEventDispatchResult.RejectedInvalidEvent(
                            "提交的输入字段数量超过安全限制"
                        ) to null
                    }
                    val undeclaredKey = rawValues.keys.firstOrNull { it !in activeDoc.inputFieldIds }
                    if (undeclaredKey != null) {
                        return@synchronized ScriptEventDispatchResult.RejectedInvalidEvent(
                            "提交了当前登录界面未声明的字段"
                        ) to null
                    }
                    null to (activeDoc to allowedFieldIds)
                }

                val rejection = preCheck.first
                if (rejection != null) return rejection
                val (activeDoc, allowedFieldIds) = requireNotNull(preCheck.second)

                eventJsonToEvaluate = try {
                    buildSanitizedEventJson(
                        taskId = taskId,
                        activeDocument = activeDoc,
                        documentRevision = documentRevision,
                        actionId = actionId,
                        allowedFieldIds = allowedFieldIds,
                        rawValues = rawValues
                    )
                } catch (invalid: IllegalArgumentException) {
                    return ScriptEventDispatchResult.RejectedInvalidEvent(
                        invalid.message ?: "输入内容超过限制或包含非法控制字符"
                    )
                } finally {
                    // JSON 构造完成后立即清零原始输入字符数组，缩短敏感数据驻留窗口。
                    rawValues.values.forEach { it.fill('\u0000') }
                }

                cancelIdleTimer()
                synchronized(stateLock) {
                    if (closed.get() || terminal) {
                        return ScriptEventDispatchResult.RejectedSessionInactive
                    }
                    isTurnActive = true
                    turnHttpRequestCount = 0
                    lastProtocolErrorMessage = null
                }

                val evaluationOk = executeTurnEvaluation(
                    script = "(async () => { return await globalThis.__flowtoneDispatchLoginEvent(${JSONObject.quote(eventJsonToEvaluate)}); })()",
                    stage = "event"
                )
                eventJsonToEvaluate = null
                if (!evaluationOk) {
                    return ScriptEventDispatchResult.Dispatched
                }
                finishTurnAndCheckContinuation(requireRenderedDocument = false)
                return ScriptEventDispatchResult.Dispatched
            } finally {
                synchronized(stateLock) {
                    isTurnActive = false
                }
                turnMutex.unlock()
            }
        } finally {
            rawValues.values.forEach { it.fill('\u0000') }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        var unclaimedSecrets: StagedLoginSecrets? = null
        synchronized(stateLock) {
            isTurnActive = false
            terminal = true
            val completed = terminalOutcome as? TerminalOutcome.Completed
            if (completed != null) {
                unclaimedSecrets = completed.secrets
                terminalOutcome = null
            }
        }
        unclaimedSecrets?.close()
        idleTimeoutJob?.cancel()
        lifetimeTimeoutJob?.cancel()
        scope.cancel()
        bridge.close()
    }

    private suspend fun executeTurnEvaluation(script: String, stage: String): Boolean {
        return try {
            withTimeout(limits.singleTurnTimeoutMillis) {
                bridge.evaluateJavaScript(script, limits.singleTurnTimeoutMillis)
            }
            true
        } catch (_: TimeoutCancellationException) {
            failAndClose(
                kind = ScriptLoginFailureKind.ExecutionTimeout,
                userMessage = "登录脚本单步执行超时，已安全终止本次登录任务。"
            )
            false
        } catch (_: TimeoutException) {
            failAndClose(
                kind = ScriptLoginFailureKind.ExecutionTimeout,
                userMessage = "登录脚本单步执行超时，已安全终止本次登录任务。"
            )
            false
        } catch (cancelled: CancellationException) {
            close()
            throw cancelled
        } catch (error: Throwable) {
            // 严禁输出 error.message，避免脚本异常文本夹带用户刚输入的密码或临时令牌进入日志。
            runCatching {
                Log.w(
                    LogTag,
                    "extension.login.isolate.failed extension=$extensionId taskId=$taskId " +
                        "stage=$stage type=${error.javaClass.simpleName}"
                )
            }
            val alreadyTerminal = synchronized(stateLock) { terminalOutcome != null }
            if (alreadyTerminal) {
                finishTurnAndCheckContinuation(requireRenderedDocument = false)
            } else {
                val protocolReason = synchronized(stateLock) { lastProtocolErrorMessage }
                if (protocolReason != null) {
                    failAndClose(
                        kind = ScriptLoginFailureKind.ProtocolViolation,
                        userMessage = protocolReason
                    )
                } else {
                    failAndClose(
                        kind = ScriptLoginFailureKind.RuntimeException,
                        userMessage = "登录脚本执行异常终止，未保存任何凭据。"
                    )
                }
            }
            false
        }
    }

    private fun finishTurnAndCheckContinuation(requireRenderedDocument: Boolean): Boolean {
        if (!isTaskAndContractLive()) {
            close()
            return false
        }
        var completedSecretsToDeliver: StagedLoginSecrets? = null
        var failedToDeliver: TerminalOutcome.Failed? = null
        var missingDocOrProtocolError: String? = null

        synchronized(stateLock) {
            if (closed.get()) return false
            when (val outcome = terminalOutcome) {
                is TerminalOutcome.Completed -> {
                    completedSecretsToDeliver = outcome.secrets
                    // 转移所有权至外部协调器，避免随后 close() 误清空刚交付的暂存凭据。
                    terminalOutcome = null
                }
                is TerminalOutcome.Failed -> {
                    failedToDeliver = outcome
                    terminalOutcome = null
                }
                null -> {
                    if (lastProtocolErrorMessage != null && currentDocument == null) {
                        missingDocOrProtocolError = lastProtocolErrorMessage
                    } else if (requireRenderedDocument && currentDocument == null) {
                        missingDocOrProtocolError = "登录脚本启动后未提交有效的初始登录界面描述。"
                    }
                }
            }
        }

        when {
            completedSecretsToDeliver != null -> {
                val secrets = completedSecretsToDeliver!!
                // 先销毁一次性 Login Isolate，再向协调器移交暂存凭据进入远程身份验证。
                close()
                if (isTaskAndContractLive()) {
                    callbacks.onCredentialsCompleted(secrets)
                } else {
                    secrets.close()
                }
                return true
            }
            failedToDeliver != null -> {
                val failure = failedToDeliver!!
                close()
                if (isTaskAndContractLive()) {
                    callbacks.onSessionFailed(failure.kind, failure.userMessage)
                }
                return false
            }
            missingDocOrProtocolError != null -> {
                failAndClose(
                    kind = ScriptLoginFailureKind.ProtocolViolation,
                    userMessage = missingDocOrProtocolError!!
                )
                return false
            }
            else -> {
                armUserIdleTimer()
                return true
            }
        }
    }

    private fun onMessageFromJs(rawMessage: String) {
        if (closed.get()) return
        val rawBytes = rawMessage.toByteArray(StandardCharsets.UTF_8)
        val incoming = runCatching { JSONObject(rawMessage) }.getOrNull() ?: return
        val requestId = incoming.optString("id")
        if (requestId.isEmpty()) return

        if (rawBytes.size > LoginUiProtocolLimits.MaxCompletePayloadBytes) {
            replyFailure(requestId, "PAYLOAD_TOO_LARGE", "RPC 消息体积超过安全限制")
            return
        }

        val guardError = synchronized(stateLock) {
            when {
                closed.get() || terminal -> "SESSION_TERMINATED"
                !isTurnActive -> "TURN_INACTIVE"
                else -> null
            }
        }
        if (guardError != null || !isTaskAndContractLive()) {
            replyFailure(requestId, guardError ?: "SESSION_TERMINATED", "当前登录任务或交互轮次不可用")
            return
        }

        val type = incoming.optString("type")
        if (type == "login.http.request") {
            val quotaAllowed = synchronized(stateLock) {
                if (closed.get() || terminal || !isTurnActive) {
                    false
                } else if (turnHttpRequestCount >= limits.maxHttpRequestsPerTurn ||
                    totalHttpRequestCount >= limits.maxHttpRequestsPerSession
                ) {
                    false
                } else {
                    turnHttpRequestCount += 1
                    totalHttpRequestCount += 1
                    true
                }
            }
            if (!quotaAllowed) {
                replyFailure(requestId, "HTTP_QUOTA_EXCEEDED", "单步或单次登录网络请求次数超出安全上限")
                return
            }
            val payload = incoming.optJSONObject("payload")
            if (payload?.has("credential") == true) {
                replyFailure(requestId, "CREDENTIAL_ACCESS_DENIED", "登录沙盒禁止请求或使用已保存账户凭据")
                return
            }
            val admission = network.tryAcquireAdmission()
            if (admission == null) {
                replyFailure(requestId, "RESOURCE_EXHAUSTED", "Flowtone Host 网络资源已满")
                return
            }
            scope.launch {
                val responseMessage = handleLoginHttpRequest(requestId, payload, admission)
                bridge.postMessageToJs(responseMessage.toString())
            }
            return
        }

        val syncReply = when (type) {
            "login.ui.render" -> handleUiRender(requestId, incoming.optJSONObject("payload"))
            "login.complete" -> handleComplete(requestId, incoming.optJSONObject("payload"))
            "login.fail" -> handleFail(requestId, incoming.optJSONObject("payload"))
            else -> failureJson(requestId, "CAPABILITY_DENIED", "登录沙盒未开放此宿主接口")
        }
        bridge.postMessageToJs(syncReply.toString())
    }

    private fun handleUiRender(requestId: String, payload: JSONObject?): JSONObject {
        val parsedDoc = try {
            LoginUiDocumentParser.parse(payload)
        } catch (invalid: IllegalArgumentException) {
            synchronized(stateLock) {
                lastProtocolErrorMessage = "登录脚本提交的界面描述不符合安全协议。"
            }
            return failureJson(requestId, "INVALID_UI_DOCUMENT", invalid.message ?: "界面描述格式非法")
        }

        if (!isTaskAndContractLive()) {
            return failureJson(requestId, "SESSION_TERMINATED", "登录会话已结束")
        }
        val accepted = synchronized(stateLock) {
            if (closed.get() || terminal || !isTurnActive) {
                return failureJson(requestId, "SESSION_TERMINATED", "登录会话已结束")
            }
            if (parsedDoc.revision <= lastAcceptedRevision) {
                return failureJson(requestId, "STALE_UI_REVISION", "UI 文档 revision 必须严格递增")
            }
            lastAcceptedRevision = parsedDoc.revision
            currentDocument = parsedDoc
            true
        }
        if (accepted && isTaskAndContractLive()) {
            callbacks.onUiDocumentRendered(parsedDoc)
        }
        return successJson(requestId, JSONObject().put("revision", parsedDoc.revision))
    }

    private suspend fun handleLoginHttpRequest(
        requestId: String,
        payload: JSONObject?,
        admission: GlobalExtensionNetworkLimiter.Admission
    ): JSONObject {
        var delegated = false
        return try {
            val request = try {
                parseLoginIsolateHttpRequest(payload)
            } catch (_: IllegalArgumentException) {
                return failureJson(requestId, "INVALID_REQUEST", "HTTP 请求参数非法")
            }
            val response = withTimeout(limits.httpRequestTimeoutMillis) {
                delegated = true
                network.executeAdmitted(request, admission)
            }
            val stillValid = synchronized(stateLock) {
                !closed.get() && !terminal && isTurnActive
            } && isTaskAndContractLive()
            if (!stillValid) {
                response.body.fill(0)
                return failureJson(requestId, "SESSION_TERMINATED", "登录会话已终止")
            }
            val bodyText = response.body.decodeToString()
            response.body.fill(0)
            val headersJson = JSONObject()
            val setCookiesArray = JSONArray()
            response.headers.forEach { (headerName, values) ->
                if (headerName.equals("Set-Cookie", ignoreCase = true)) {
                    values.forEach(setCookiesArray::put)
                } else {
                    headersJson.put(headerName, values.joinToString(","))
                }
            }
            successJson(
                requestId,
                JSONObject()
                    .put("status", response.statusCode)
                    .put("headers", headersJson)
                    .put("setCookies", setCookiesArray)
                    .put("body", bodyText)
            )
        } catch (_: TimeoutCancellationException) {
            failureJson(requestId, "TIMEOUT", "TIMEOUT")
        } catch (error: Exception) {
            val type = when (error) {
                is CredentialResolutionException -> "CREDENTIAL_ACCESS_DENIED"
                is SecurityException -> "ORIGIN_DENIED"
                is IllegalArgumentException -> "INVALID_REQUEST"
                is ExtensionNetworkResourceExhaustedException -> "RESOURCE_EXHAUSTED"
                is SocketTimeoutException, is TimeoutException -> "TIMEOUT"
                is CancellationException -> "CANCELLED"
                else -> "NETWORK_ERROR"
            }
            failureJson(requestId, type, type)
        } finally {
            if (!delegated) {
                admission.close()
            }
        }
    }

    private fun handleComplete(requestId: String, payload: JSONObject?): JSONObject {
        val extracted = try {
            extractValidatedScriptLoginOutputs(outputs, payload)
        } catch (invalid: IllegalArgumentException) {
            synchronized(stateLock) {
                lastProtocolErrorMessage = invalid.message ?: "登录脚本提交的凭据结果不符合输出契约。"
            }
            return failureJson(requestId, "INVALID_OUTPUT_CONTRACT", "登录结果不符合声明的 outputs 契约")
        }

        val taskLive = isTaskAndContractLive()
        val accepted = synchronized(stateLock) {
            if (!taskLive || closed.get() || terminal || !isTurnActive) {
                false
            } else {
                terminal = true
                terminalOutcome = TerminalOutcome.Completed(extracted)
                true
            }
        }
        if (!accepted) {
            extracted.close()
            return failureJson(requestId, "ALREADY_TERMINATED", "登录会话已结束，禁止重复提交结果")
        }
        return successJson(requestId, JSONObject.NULL)
    }

    private fun handleFail(requestId: String, payload: JSONObject?): JSONObject {
        val rawMsg = (payload?.opt("message") as? String)?.trim().orEmpty()
        val sanitizedMessage = rawMsg
            .replace('\r', ' ')
            .replace('\n', ' ')
            .filterNot(Char::isISOControl)
            .take(LoginUiProtocolLimits.MaxFailureMessageLength)
            .ifBlank { "登录未通过平台校验，请检查输入后重试。" }

        val accepted = synchronized(stateLock) {
            if (closed.get() || terminal || !isTurnActive) {
                false
            } else {
                terminal = true
                terminalOutcome = TerminalOutcome.Failed(
                    kind = ScriptLoginFailureKind.ScriptReported,
                    userMessage = sanitizedMessage
                )
                true
            }
        }
        return if (accepted) {
            successJson(requestId, JSONObject.NULL)
        } else {
            failureJson(requestId, "ALREADY_TERMINATED", "登录会话已结束")
        }
    }

    private fun armUserIdleTimer() {
        idleTimeoutJob?.cancel()
        if (closed.get()) return
        idleTimeoutJob = scope.launch {
            delay(limits.userIdleTimeoutMillis)
            val shouldExpire = synchronized(stateLock) {
                !closed.get() && !terminal && !isTurnActive
            }
            if (shouldExpire) {
                failAndClose(
                    kind = ScriptLoginFailureKind.IdleTimeout,
                    userMessage = "等待用户输入已超时，一次性登录沙盒已自动关闭。"
                )
            }
        }
    }

    private fun cancelIdleTimer() {
        idleTimeoutJob?.cancel()
        idleTimeoutJob = null
    }

    private fun armMaxLifetimeTimer() {
        lifetimeTimeoutJob?.cancel()
        lifetimeTimeoutJob = scope.launch {
            delay(limits.maxSessionLifetimeMillis)
            if (!closed.get()) {
                failAndClose(
                    kind = ScriptLoginFailureKind.LifetimeExceeded,
                    userMessage = "本次登录会话已达到最大存活时间上限，请重新发起登录。"
                )
            }
        }
    }

    private fun failAndClose(kind: ScriptLoginFailureKind, userMessage: String) {
        val wasOpen = !closed.get()
        close()
        if (wasOpen && isTaskAndContractLive()) {
            callbacks.onSessionFailed(kind, userMessage)
        }
    }

    private fun replyFailure(id: String, type: String, message: String) {
        bridge.postMessageToJs(failureJson(id, type, message).toString())
    }

    private fun successJson(id: String, result: Any?): JSONObject =
        JSONObject().put("id", id).put("ok", true).put("result", result)

    private fun failureJson(id: String, type: String, message: String): JSONObject =
        JSONObject()
            .put("id", id)
            .put("ok", false)
            .put("error", JSONObject().put("type", type).put("message", message))

    private fun buildBootstrapAndStartWrapper(scriptSource: String): String = """
        (async () => {
          const __port = await android.getNamedPort('$LoginPortName');
          const __pending = new Map();
          let __sequence = 0;
          __port.onmessage = (event) => {
            let message;
            try { message = JSON.parse(event.data); } catch (_) { return; }
            const pending = __pending.get(message.id);
            if (!pending) return;
            __pending.delete(message.id);
            if (message.ok) {
              pending.resolve(message.result);
            } else {
              const err = new Error(message.error?.type || 'HOST_ERROR');
              err.code = message.error?.type || 'HOST_ERROR';
              pending.reject(err);
            }
          };
          function __rpc(type, payload) {
            const id = 'lreq-' + (++__sequence);
            return new Promise((resolve, reject) => {
              __pending.set(id, { resolve, reject });
              __port.postMessage(JSON.stringify({ id, type, payload }));
            });
          }
          const __noop = () => {};
          globalThis.console = Object.freeze({
            log: __noop,
            info: __noop,
            warn: __noop,
            error: __noop,
            debug: __noop,
            trace: __noop
          });
          Object.defineProperty(globalThis, 'flowtone', {
            value: undefined,
            writable: false,
            configurable: false,
            enumerable: false
          });
          const __configSnapshot = Object.freeze($configurationSnapshotJson);
          const __configFields = Object.freeze(__configSnapshot.fields || {});
          const __configValues = Object.freeze(__configSnapshot.values || {});
          const __loginConfigGet = (...args) => {
            if (args.length !== 1 || typeof args[0] !== 'string') throw new Error('INVALID_CONFIG_REQUEST');
            if (__configSnapshot.schemaValid !== true) throw new Error('CONFIG_SCHEMA_INVALID');
            const fieldType = __configFields[args[0]];
            if (fieldType === undefined) throw new Error('CONFIG_FIELD_NOT_DECLARED');
            if (fieldType === 'Secret') throw new Error('SECRET_CONFIGURATION_UNAVAILABLE');
            return Object.prototype.hasOwnProperty.call(__configValues, args[0])
              ? __configValues[args[0]]
              : null;
          };
          let __eventHandler = null;
          const __onEvent = (handler) => {
            if (typeof handler !== 'function') throw new Error('INVALID_EVENT_HANDLER');
            __eventHandler = handler;
          };
          Object.defineProperty(globalThis, '__flowtoneDispatchLoginEvent', {
            value: async (rawEventJson) => {
              if (typeof __eventHandler !== 'function') {
                throw new Error('EVENT_HANDLER_NOT_REGISTERED');
              }
              const parsed = JSON.parse(rawEventJson);
              if (parsed.values && typeof parsed.values === 'object') {
                Object.freeze(parsed.values);
              }
              await __eventHandler(Object.freeze(parsed));
              return 'ok';
            },
            writable: false,
            configurable: false,
            enumerable: false
          });
          const __loginApi = Object.freeze({
            config: Object.freeze({ get: __loginConfigGet }),
            onEvent: __onEvent,
            ui: Object.freeze({
              render: (document) => __rpc('login.ui.render', document)
            }),
            http: Object.freeze({
              request: (request) => __rpc('login.http.request', request)
            }),
            complete: (result) => __rpc('login.complete', result),
            fail: (error) => __rpc(
              'login.fail',
              typeof error === 'string' ? { message: error } : (error || {})
            )
          });
          Object.defineProperty(globalThis, 'login', {
            value: __loginApi,
            writable: false,
            configurable: false,
            enumerable: true
          });
          Object.defineProperty(globalThis, 'flowtoneLogin', {
            value: __loginApi,
            writable: false,
            configurable: false,
            enumerable: true
          });

          $scriptSource

          const __startFn = (typeof globalThis.flowtoneLoginExtension?.start === 'function')
            ? globalThis.flowtoneLoginExtension.start.bind(globalThis.flowtoneLoginExtension)
            : (typeof globalThis.start === 'function' ? globalThis.start : null);
          if (!__startFn) {
            throw new Error('START_ENTRYPOINT_MISSING');
          }
          await __startFn(Object.freeze({ taskId: $taskId }));
          return 'started';
        })()
    """.trimIndent()

    companion object {
        const val LoginPortName = "flowtone-login-host"
        private const val LogTag = "FlowtoneExtension"
    }
}

private fun buildSanitizedEventJson(
    taskId: Long,
    activeDocument: LoginUiDocument,
    documentRevision: Int,
    actionId: String,
    allowedFieldIds: Set<String>,
    rawValues: Map<String, CharArray>
): String {
    val valuesJson = JSONObject()
    allowedFieldIds.forEach { fieldId ->
        val component = activeDocument.inputComponentFor(fieldId)
            ?: throw IllegalArgumentException("提交字段未在当前文档定义：$fieldId")
        val chars = rawValues[fieldId] ?: return@forEach
        require(chars.size <= LoginUiProtocolLimits.MaxEventFieldValueChars) {
            "输入内容长度超过安全上限"
        }
        val boundaryError = LoginUiFieldValueValidator.validateForSessionBoundary(component, chars)
        require(boundaryError == null) { boundaryError!! }
        when (component) {
            is LoginUiComponent.Checkbox -> valuesJson.put(fieldId, String(chars) == "true")
            else -> valuesJson.put(fieldId, String(chars))
        }
    }
    val eventString = JSONObject()
        .put("taskId", taskId)
        .put("documentRevision", documentRevision)
        .put("actionId", actionId)
        .put("values", valuesJson)
        .toString()
    require(eventString.toByteArray(StandardCharsets.UTF_8).size <= LoginUiProtocolLimits.MaxEventPayloadBytes) {
        "交互事件体积超过 32 KiB 限制"
    }
    return eventString
}

internal fun parseLoginIsolateHttpRequest(payload: JSONObject?): ExtensionHttpRequest {
    require(payload != null) { "HTTP 请求必须是对象" }
    require(!payload.has("credential")) { "登录沙盒禁止声明 credential" }
    val allowedKeys = setOf("url", "method", "headers", "body")
    require(payload.keys().asSequence().all { it in allowedKeys }) { "HTTP 请求包含未知字段" }

    val methodValue = if (payload.has("method")) payload.opt("method") as? String else "GET"
    val method = ExtensionHttpMethod.entries.firstOrNull {
        it.name.uppercase(Locale.ROOT) == methodValue
    } ?: throw IllegalArgumentException("不支持的 HTTP 方法")

    val url = payload.opt("url") as? String
    require(!url.isNullOrBlank()) { "HTTP url 不能为空" }
    val uri = runCatching { URI(url) }.getOrNull()
    require(
        uri != null &&
            uri.isAbsolute &&
            uri.scheme.equals("https", ignoreCase = true) &&
            !uri.host.isNullOrBlank() &&
            uri.rawUserInfo == null &&
            uri.rawFragment == null
    ) {
        "登录沙盒仅允许合法的 HTTPS URL"
    }

    val headers = if (payload.has("headers") && !payload.isNull("headers")) {
        val json = payload.opt("headers") as? JSONObject
            ?: throw IllegalArgumentException("headers 必须是对象")
        require(json.length() <= 24) { "HTTP 请求头数量超出限制" }
        json.keys().asSequence().associateWith { key ->
            require(
                key.isNotEmpty() &&
                    key.length <= 64 &&
                    key.all { it.code in 33..126 && it !in "()<>@,;:/[]?={}\\\"" }
            ) {
                "HTTP 请求头名称非法"
            }
            val value = json.opt(key) as? String
                ?: throw IllegalArgumentException("HTTP 请求头值必须是字符串")
            require(value.length <= 8192 && value.all { it == '\t' || it.code in 32..126 }) {
                "HTTP 请求头值非法"
            }
            value
        }
    } else {
        emptyMap()
    }

    val body = if (payload.has("body") && !payload.isNull("body")) {
        val bodyText = payload.opt("body") as? String
            ?: throw IllegalArgumentException("body 必须是字符串")
        bodyText.toByteArray(StandardCharsets.UTF_8).also {
            require(it.size <= MaxExtensionRequestBytes) { "请求体超过 256 KiB" }
        }
    } else {
        null
    }
    require(method != ExtensionHttpMethod.Get || body == null) { "GET 请求不能包含 body" }

    return ExtensionHttpRequest(
        method = method,
        url = url,
        headers = headers,
        body = body,
        credentialRequestId = null,
        allowRedirects = false
    )
}

internal fun extractValidatedScriptLoginOutputs(
    declaredOutputs: List<LoginMethodOutputField>,
    payload: JSONObject?
): StagedLoginSecrets {
    require(declaredOutputs.isNotEmpty()) { "登录输出契约为空" }
    require(payload != null) { "login.complete 结果必须是对象" }

    val outputsById = declaredOutputs.associateBy { it.id }
    val providedKeys = payload.keys().asSequence().toSet()
    val undeclaredKey = providedKeys.firstOrNull { it !in outputsById }
    require(undeclaredKey == null) {
        "登录结果包含未在 outputs 契约中声明的字段"
    }

    val stagedBuffers = LinkedHashMap<NamedSecretField, SensitiveCharBuffer>()
    var transferred = false
    return try {
        for (output in declaredOutputs) {
            val hasField = payload.has(output.id) && !payload.isNull(output.id)
            if (!hasField) {
                if (output.required) {
                    throw IllegalArgumentException("登录结果缺少必填输出字段")
                }
                continue
            }
            val rawString = payload.opt(output.id) as? String
                ?: throw IllegalArgumentException("输出字段值必须是字符串")
            val chars = rawString.toCharArray()
            try {
                if (chars.isEmpty()) {
                    if (output.required) {
                        throw IllegalArgumentException("必填输出字段不能为空")
                    }
                    continue
                }
                require(chars.size <= ManualLoginExecutor.MaxExtractedSecretChars) {
                    "输出凭据长度超过安全上限"
                }
                val formatValid = when (output.type) {
                    NamedSecretType.Cookie ->
                        CredentialHttpHeaderRules.isValidCookieValue(chars, 0, chars.size)
                    NamedSecretType.Token ->
                        CredentialHttpHeaderRules.isValidAuthTokenSlice(chars, 0, chars.size)
                    NamedSecretType.Opaque ->
                        chars.none(Char::isISOControl)
                }
                require(formatValid) {
                    "输出字段值格式不符合目标凭据类型安全规则"
                }
                stagedBuffers[output.field] = SensitiveCharBuffer.copyOf(chars)
            } finally {
                chars.fill('\u0000')
            }
        }
        require(stagedBuffers.isNotEmpty() && declaredOutputs.all { !it.required || it.field in stagedBuffers }) {
            "登录结果未包含全部必填输出凭据"
        }
        val secrets = StagedLoginSecrets.fromOwnedBuffers(stagedBuffers)
        transferred = true
        secrets
    } finally {
        if (!transferred) {
            stagedBuffers.values.forEach(SensitiveCharBuffer::close)
            stagedBuffers.clear()
        }
    }
}
