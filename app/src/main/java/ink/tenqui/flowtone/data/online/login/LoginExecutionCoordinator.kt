package ink.tenqui.flowtone.data.online.login

import ink.tenqui.flowtone.data.online.browserlogin.BrowserCookieCaptureOutcome
import ink.tenqui.flowtone.data.online.browserlogin.BrowserCookieCredentialExtractor
import ink.tenqui.flowtone.data.online.browserlogin.BrowserLoginProfileManager
import ink.tenqui.flowtone.data.online.browserlogin.BrowserLoginProfileSession
import ink.tenqui.flowtone.data.online.browserlogin.BrowserMultiProfileUnsupportedException
import ink.tenqui.flowtone.data.online.configuration.ExtensionConfigStore
import ink.tenqui.flowtone.data.online.credential.CredentialGrantRepository
import ink.tenqui.flowtone.data.online.credential.CredentialRealm
import ink.tenqui.flowtone.data.online.credential.CredentialSecretState
import ink.tenqui.flowtone.data.online.credential.CredentialSource
import ink.tenqui.flowtone.data.online.credential.CredentialSourceInput
import ink.tenqui.flowtone.data.online.credential.CredentialSourceRepository
import ink.tenqui.flowtone.data.online.credential.CredentialSourceValidator
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginExecutionSpec
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodCatalog
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodDeclaration
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodIdentity
import ink.tenqui.flowtone.data.online.credential.LoginIdentityVerificationSpec
import ink.tenqui.flowtone.data.online.credential.LoginMethodOutputField
import ink.tenqui.flowtone.data.online.credential.NamedSecretField
import ink.tenqui.flowtone.data.online.credential.OAuthCredentialBindingDraft
import ink.tenqui.flowtone.data.online.credential.OAuthRefreshContractSnapshot
import ink.tenqui.flowtone.data.online.credential.OAuthTokenOutputMapping
import ink.tenqui.flowtone.data.online.credential.VerifiedRemoteAccountIdentity
import ink.tenqui.flowtone.data.online.oauth.OAuthAcquisitionCoordinator
import ink.tenqui.flowtone.data.online.oauth.OAuthClientIdNotConfiguredException
import ink.tenqui.flowtone.data.online.oauth.OAuthCodeExchange
import ink.tenqui.flowtone.data.online.oauth.OAuthCodeExchangeOutcome
import ink.tenqui.flowtone.data.online.oauth.OAuthException
import ink.tenqui.flowtone.data.online.oauth.OAuthFailure
import ink.tenqui.flowtone.data.online.oauth.OAuthTokenExchangeFailureKind
import ink.tenqui.flowtone.data.online.oauth.OAuthTokenExchanger
import ink.tenqui.flowtone.data.online.oauth.resolveOAuthClientId
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermission
import ink.tenqui.flowtone.data.online.scriptlogin.LoginUiDocument
import ink.tenqui.flowtone.data.online.scriptlogin.ScriptEventDispatchResult
import ink.tenqui.flowtone.data.online.scriptlogin.ScriptLoginFailureKind
import ink.tenqui.flowtone.data.online.scriptlogin.ScriptLoginSession
import ink.tenqui.flowtone.data.online.scriptlogin.ScriptLoginSessionCallbacks
import ink.tenqui.flowtone.data.online.scriptlogin.ScriptLoginSessionFactory
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * 锁定于单次登录任务启动时刻的契约快照。
 * 不向普通用户界面直接渲染 realm / installationInstanceId / outputs 内部字段名。
 */
internal sealed interface BoundLoginContract {
    val identity: ExtensionLoginMethodIdentity
    val installationInstanceId: String
    val extensionVersion: String
    val realm: String
    val platformName: String
    val displayTitle: String
    val methodLabel: String
    val methodDescription: String?
    val extensionName: String
    val extensionAuthor: String
    val networkPermissions: Set<NetworkOriginPermission>
    val outputs: List<LoginMethodOutputField>
    val identityVerification: LoginIdentityVerificationSpec?
    val execution: ExtensionLoginExecutionSpec
}

internal data class BoundManualLoginContract(
    override val identity: ExtensionLoginMethodIdentity,
    override val installationInstanceId: String,
    override val extensionVersion: String,
    override val realm: String,
    override val platformName: String,
    override val displayTitle: String,
    override val methodLabel: String,
    override val methodDescription: String?,
    override val extensionName: String,
    override val extensionAuthor: String,
    override val networkPermissions: Set<NetworkOriginPermission>,
    override val outputs: List<LoginMethodOutputField>,
    override val identityVerification: LoginIdentityVerificationSpec?,
    override val execution: ExtensionLoginExecutionSpec.Manual
) : BoundLoginContract {
    override fun toString(): String =
        "BoundManualLoginContract(extensionId=${identity.extensionId}, methodId=${identity.loginMethodId})"
}

internal data class BoundOAuthLoginContract(
    override val identity: ExtensionLoginMethodIdentity,
    override val installationInstanceId: String,
    override val extensionVersion: String,
    override val realm: String,
    override val platformName: String,
    override val displayTitle: String,
    override val methodLabel: String,
    override val methodDescription: String?,
    override val extensionName: String,
    override val extensionAuthor: String,
    override val networkPermissions: Set<NetworkOriginPermission>,
    override val outputs: List<LoginMethodOutputField>,
    override val identityVerification: LoginIdentityVerificationSpec?,
    override val execution: ExtensionLoginExecutionSpec.OAuthPkce,
    val resolvedClientId: String
) : BoundLoginContract {
    override fun toString(): String =
        "BoundOAuthLoginContract(extensionId=${identity.extensionId}, methodId=${identity.loginMethodId})"
}

internal data class BoundBrowserLoginContract(
    override val identity: ExtensionLoginMethodIdentity,
    override val installationInstanceId: String,
    override val extensionVersion: String,
    override val realm: String,
    override val platformName: String,
    override val displayTitle: String,
    override val methodLabel: String,
    override val methodDescription: String?,
    override val extensionName: String,
    override val extensionAuthor: String,
    override val networkPermissions: Set<NetworkOriginPermission>,
    override val outputs: List<LoginMethodOutputField>,
    override val identityVerification: LoginIdentityVerificationSpec?,
    override val execution: ExtensionLoginExecutionSpec.Browser
) : BoundLoginContract {
    override fun toString(): String =
        "BoundBrowserLoginContract(extensionId=${identity.extensionId}, methodId=${identity.loginMethodId})"
}

internal data class BoundScriptLoginContract(
    override val identity: ExtensionLoginMethodIdentity,
    override val installationInstanceId: String,
    override val extensionVersion: String,
    override val realm: String,
    override val platformName: String,
    override val displayTitle: String,
    override val methodLabel: String,
    override val methodDescription: String?,
    override val extensionName: String,
    override val extensionAuthor: String,
    override val networkPermissions: Set<NetworkOriginPermission>,
    override val outputs: List<LoginMethodOutputField>,
    override val identityVerification: LoginIdentityVerificationSpec?,
    override val execution: ExtensionLoginExecutionSpec.Script
) : BoundLoginContract {
    override fun toString(): String =
        "BoundScriptLoginContract(extensionId=${identity.extensionId}, methodId=${identity.loginMethodId}, entry=${execution.entry})"
}

internal data class AffectedAccountAuthorizationPreview(
    val extensionId: String,
    val extensionName: String,
    val authorizationValid: Boolean,
    val remainsReadyAfterUpdate: Boolean
)

internal data class MatchedExistingAccountCandidate(
    val source: CredentialSource,
    val sameExtensionOrigin: Boolean,
    val previousVerifierExtensionName: String?,
    val affectedAuthorizations: List<AffectedAccountAuthorizationPreview>
) {
    override fun toString(): String =
        "MatchedExistingAccountCandidate(label=${source.label}, sameOrigin=$sameExtensionOrigin)"
}

internal enum class LoginCommitOutcomeKind {
    CreatedNewAccount,
    UpdatedExistingAccount
}

internal enum class LoginCancelReason {
    UserCancelled,
    ReplacedByNewTask,
    ExtensionUninstalledOrChanged
}

internal enum class LoginFailureReason {
    MethodUnavailable,
    BrowserProfileUnsupported,
    ScriptSandboxUnsupported,
    ConfigurationMissing,
    ExtensionChanged,
    StorageFailed
}

internal enum class BrowserSessionFailureKind {
    ProfileCreationFailed,
    RenderProcessGone,
    UnrecoverableLoadError
}

internal enum class OAuthStepFailureKind {
    BrowserUnavailable,
    AccessDenied,
    SessionExpired,
    AuthorizationError,
    InvalidCallback,
    TokenExchangeRejected,
    NetworkError,
    MalformedResponse
}

internal sealed interface LoginExecutionState {
    data object Idle : LoginExecutionState

    data class Preparing(
        val taskId: Long,
        val methodIdentity: ExtensionLoginMethodIdentity
    ) : LoginExecutionState

    data class Interacting(
        val taskId: Long,
        val contract: BoundManualLoginContract,
        val validationError: String? = null,
        val errorInputId: String? = null
    ) : LoginExecutionState

    data class OAuthReadyToAuthorize(
        val taskId: Long,
        val contract: BoundOAuthLoginContract
    ) : LoginExecutionState

    data class AwaitingBrowserCallback(
        val taskId: Long,
        val contract: BoundOAuthLoginContract
    ) : LoginExecutionState

    data class ExchangingToken(
        val taskId: Long,
        val contract: BoundOAuthLoginContract
    ) : LoginExecutionState

    data class OAuthExchangeFailed(
        val taskId: Long,
        val contract: BoundOAuthLoginContract,
        val failureKind: OAuthStepFailureKind,
        val userMessage: String
    ) : LoginExecutionState

    data class BrowserReady(
        val taskId: Long,
        val contract: BoundBrowserLoginContract,
        val isOpeningSession: Boolean = false
    ) : LoginExecutionState

    data class BrowserInteracting(
        val taskId: Long,
        val contract: BoundBrowserLoginContract,
        val profileName: String,
        val captureFeedbackMessage: String? = null
    ) : LoginExecutionState

    data class CapturingCredentials(
        val taskId: Long,
        val contract: BoundBrowserLoginContract,
        val profileName: String
    ) : LoginExecutionState

    data class BrowserSessionFailed(
        val taskId: Long,
        val contract: BoundBrowserLoginContract,
        val failureKind: BrowserSessionFailureKind,
        val userMessage: String
    ) : LoginExecutionState

    data class ScriptStarting(
        val taskId: Long,
        val contract: BoundScriptLoginContract
    ) : LoginExecutionState

    data class ScriptInteracting(
        val taskId: Long,
        val contract: BoundScriptLoginContract,
        val document: LoginUiDocument,
        val isSubmittingEvent: Boolean = false,
        val eventError: String? = null
    ) : LoginExecutionState {
        override fun toString(): String =
            "ScriptInteracting(taskId=$taskId, contract=$contract, revision=${document.revision}, isSubmitting=$isSubmittingEvent)"
    }

    data class ScriptSessionFailed(
        val taskId: Long,
        val contract: BoundScriptLoginContract,
        val failureKind: ScriptLoginFailureKind,
        val userMessage: String
    ) : LoginExecutionState

    data class VerifyingIdentity(
        val taskId: Long,
        val contract: BoundLoginContract
    ) : LoginExecutionState

    data class IdentityVerificationFailed(
        val taskId: Long,
        val contract: BoundLoginContract,
        val failureKind: IdentityVerificationFailureKind,
        val userMessage: String
    ) : LoginExecutionState

    data class AwaitingSaveConfirmation(
        val taskId: Long,
        val contract: BoundLoginContract,
        val stagedFieldCount: Int,
        val verifiedIdentity: VerifiedRemoteAccountIdentity? = null,
        val matchedAccounts: List<MatchedExistingAccountCandidate> = emptyList(),
        val validationError: String? = null
    ) : LoginExecutionState {
        override fun toString(): String =
            "AwaitingSaveConfirmation(taskId=$taskId, contract=$contract, stagedFieldCount=$stagedFieldCount, " +
                "verified=${verifiedIdentity != null}, matchedCount=${matchedAccounts.size})"
    }

    data class Saving(
        val taskId: Long,
        val contract: BoundLoginContract
    ) : LoginExecutionState

    data class Completed(
        val taskId: Long,
        val contract: BoundLoginContract,
        val savedAccount: CredentialSource,
        val outcomeKind: LoginCommitOutcomeKind = LoginCommitOutcomeKind.CreatedNewAccount
    ) : LoginExecutionState {
        override fun toString(): String =
            "Completed(taskId=$taskId, contract=$contract, label=${savedAccount.label}, outcome=$outcomeKind)"
    }

    data class Cancelled(
        val taskId: Long,
        val reason: LoginCancelReason = LoginCancelReason.UserCancelled
    ) : LoginExecutionState

    data class Failed(
        val taskId: Long,
        val reason: LoginFailureReason,
        val userMessage: String
    ) : LoginExecutionState
}

/**
 * 统一登录执行协调器：
 * - 全局单飞活跃登录任务；
 * - 暂存凭据、OAuth PKCE verifier 与 state 仅存于私有非序列化内存槽位，从不暴露至 StateFlow UI 状态、日志或 JS 环境；
 * - 支持手动凭据录入、标准 OAuth Authorization Code + PKCE 浏览器授权与回调交换、声明式远程身份验证、同平台远程账户匹配与原子凭据更新；
 * - 扩展卸载、更新、禁用或安装实例变化时立即终止关联任务、取消在途请求并清零暂存数据。
 */
internal class LoginExecutionCoordinator(
    private val sourceRepository: CredentialSourceRepository,
    private val installedExtensions: () -> List<InstalledExtension>,
    private val onAccountContextChanged: () -> Unit,
    private val grantRepository: CredentialGrantRepository? = null,
    private val identityVerifier: StagedLoginIdentityVerifier = StagedLoginIdentityVerifier(),
    private val oauthCoordinator: OAuthAcquisitionCoordinator = OAuthAcquisitionCoordinator(),
    private val oauthTokenExchanger: OAuthTokenExchanger = OAuthTokenExchanger(),
    private val configStore: ExtensionConfigStore? = null,
    private val isExtensionEnabled: (InstalledExtension) -> Boolean = { !it.installationInstanceId.isNullOrBlank() },
    private val browserProfileManager: BrowserLoginProfileManager? = null,
    private val scriptSessionFactory: ScriptLoginSessionFactory? = null,
    private val isScriptSandboxSupported: () -> Boolean = { scriptSessionFactory != null },
    verificationDispatcher: CoroutineDispatcher = Dispatchers.IO
) : AutoCloseable {
    private val lock = Any()
    private val verificationScope = CoroutineScope(SupervisorJob() + verificationDispatcher)
    private var nextTaskId = 1L
    private var activeTaskId = 0L
    private var activeStagedSecrets: StagedLoginSecrets? = null
    private var activeOAuthBindingDraft: OAuthCredentialBindingDraft? = null
    private var activeOAuthSessionId: String? = null
    private var activeBrowserProfileSession: BrowserLoginProfileSession? = null
    private var activeScriptSession: ScriptLoginSession? = null
    private var activeAsyncJob: Job? = null
    private val _state = MutableStateFlow<LoginExecutionState>(LoginExecutionState.Idle)
    val state: StateFlow<LoginExecutionState> = _state.asStateFlow()

    val hasStagedSecretsInMemory: Boolean
        get() = synchronized(lock) { activeStagedSecrets?.isClosed == false }

    internal fun activeBrowserSessionForTask(taskId: Long): BrowserLoginProfileSession? =
        synchronized(lock) {
            activeBrowserProfileSession?.takeIf { session ->
                activeTaskId == taskId && session.taskId == taskId && !session.isDestroyed
            }
        }

    /**
     * 附着到当前仍在进行的同一登录方法任务（例如屏幕旋转或普通页面重组后恢复），
     * 若当前不存在匹配该登录方法的会话，则创建新的登录任务。
     */
    fun attachOrStartLogin(
        methodIdentity: ExtensionLoginMethodIdentity,
        expectedInstanceId: String? = null
    ): Long {
        val attachedTaskId = synchronized(lock) {
            if (activeTaskId != 0L) {
                val contract = activeContractLocked()
                if (contract != null &&
                    contract.identity == methodIdentity &&
                    (expectedInstanceId == null || contract.installationInstanceId == expectedInstanceId)
                ) {
                    activeTaskId
                } else {
                    null
                }
            } else {
                val completed = _state.value as? LoginExecutionState.Completed
                if (completed != null &&
                    completed.contract.identity == methodIdentity &&
                    (expectedInstanceId == null || completed.contract.installationInstanceId == expectedInstanceId)
                ) {
                    completed.taskId
                } else {
                    null
                }
            }
        }
        if (attachedTaskId != null) {
            return attachedTaskId
        }
        return startLogin(methodIdentity, expectedInstanceId)
    }

    fun startLogin(
        methodIdentity: ExtensionLoginMethodIdentity,
        expectedInstanceId: String? = null
    ): Long {
        val currentInstalledList = installedExtensions()
        var previousBrowserSession: BrowserLoginProfileSession? = null
        var previousScriptSession: ScriptLoginSession? = null
        val createdTaskId = synchronized(lock) {
            cancelAsyncJobLocked()
            cancelOAuthSessionLocked()
            previousBrowserSession = detachBrowserSessionLocked()
            previousScriptSession = detachScriptSessionLocked()
            clearStagedSecretsLocked()
            val taskId = nextTaskId++
            activeTaskId = taskId
            _state.value = LoginExecutionState.Preparing(taskId, methodIdentity)

            when (
                val resolution = resolveValidContract(
                    methodIdentity = methodIdentity,
                    expectedInstanceId = expectedInstanceId,
                    installedList = currentInstalledList
                )
            ) {
                ContractResolution.Unavailable -> {
                    activeTaskId = 0L
                    _state.value = LoginExecutionState.Failed(
                        taskId = taskId,
                        reason = LoginFailureReason.MethodUnavailable,
                        userMessage = "所选登录方式当前不可用，提供该能力的扩展可能已变更、禁用或卸载。"
                    )
                }
                ContractResolution.BrowserMultiProfileUnsupported -> {
                    activeTaskId = 0L
                    _state.value = LoginExecutionState.Failed(
                        taskId = taskId,
                        reason = LoginFailureReason.BrowserProfileUnsupported,
                        userMessage = ExtensionLoginMethodCatalog.BrowserMultiProfileUnsupportedReason
                    )
                }
                ContractResolution.ScriptSandboxUnsupported -> {
                    activeTaskId = 0L
                    _state.value = LoginExecutionState.Failed(
                        taskId = taskId,
                        reason = LoginFailureReason.ScriptSandboxUnsupported,
                        userMessage = ExtensionLoginMethodCatalog.ScriptSandboxUnsupportedReason
                    )
                }
                is ContractResolution.MissingConfiguration -> {
                    activeTaskId = 0L
                    _state.value = LoginExecutionState.Failed(
                        taskId = taskId,
                        reason = LoginFailureReason.ConfigurationMissing,
                        userMessage = resolution.userMessage
                    )
                }
                is ContractResolution.Resolved -> {
                    when (val contract = resolution.contract) {
                        is BoundManualLoginContract -> {
                            _state.value = LoginExecutionState.Interacting(
                                taskId = taskId,
                                contract = contract
                            )
                        }
                        is BoundOAuthLoginContract -> {
                            _state.value = LoginExecutionState.OAuthReadyToAuthorize(
                                taskId = taskId,
                                contract = contract
                            )
                        }
                        is BoundBrowserLoginContract -> {
                            _state.value = LoginExecutionState.BrowserReady(
                                taskId = taskId,
                                contract = contract
                            )
                        }
                        is BoundScriptLoginContract -> {
                            val installed = currentInstalledList.first {
                                it.manifest.id == contract.identity.extensionId
                            }
                            _state.value = LoginExecutionState.ScriptStarting(
                                taskId = taskId,
                                contract = contract
                            )
                            launchScriptSessionLocked(
                                taskId = taskId,
                                installed = installed,
                                contract = contract
                            )
                        }
                    }
                }
            }
            taskId
        }
        previousScriptSession?.close()
        scheduleBrowserSessionTeardown(previousBrowserSession)
        return createdTaskId
    }

    /**
     * 向当前活跃的一次性 Login Isolate 串行派发用户主动触发的表单动作事件。
     * 无论接受或拒绝，调用方传入的 [rawValues] 字符数组都会在返回前被清零。
     */
    suspend fun submitScriptUserEvent(
        taskId: Long,
        documentRevision: Int,
        actionId: String,
        rawValues: Map<String, CharArray>
    ): ScriptEventDispatchResult {
        try {
            val (contract, session) = synchronized(lock) {
                val current = _state.value as? LoginExecutionState.ScriptInteracting
                    ?: return ScriptEventDispatchResult.RejectedSessionInactive
                val boundSession = activeScriptSession
                if (current.taskId != taskId ||
                    activeTaskId != taskId ||
                    boundSession == null ||
                    boundSession.taskId != taskId ||
                    boundSession.isClosed
                ) {
                    return ScriptEventDispatchResult.RejectedSessionInactive
                }
                if (current.isSubmittingEvent) {
                    return ScriptEventDispatchResult.RejectedBusy
                }
                current.contract to boundSession
            }

            if (!isContractStillLive(contract, installedExtensions())) {
                invalidateForExtensionChange(taskId)
                return ScriptEventDispatchResult.RejectedSessionInactive
            }

            val markedBusy = synchronized(lock) {
                val current = _state.value as? LoginExecutionState.ScriptInteracting
                if (current == null ||
                    current.taskId != taskId ||
                    activeTaskId != taskId ||
                    activeScriptSession !== session ||
                    session.isClosed
                ) {
                    false
                } else if (current.isSubmittingEvent) {
                    return ScriptEventDispatchResult.RejectedBusy
                } else {
                    _state.value = current.copy(isSubmittingEvent = true, eventError = null)
                    true
                }
            }
            if (!markedBusy) {
                return ScriptEventDispatchResult.RejectedSessionInactive
            }

            val result = try {
                session.dispatchUserEvent(
                    documentRevision = documentRevision,
                    actionId = actionId,
                    rawValues = rawValues
                )
            } finally {
                synchronized(lock) {
                    val after = _state.value as? LoginExecutionState.ScriptInteracting
                    if (after != null && after.taskId == taskId && after.isSubmittingEvent) {
                        _state.value = after.copy(isSubmittingEvent = false)
                    }
                }
            }

            when (result) {
                is ScriptEventDispatchResult.RejectedInvalidEvent -> synchronized(lock) {
                    val current = _state.value as? LoginExecutionState.ScriptInteracting
                    if (current != null && current.taskId == taskId && activeTaskId == taskId) {
                        _state.value = current.copy(eventError = result.reason)
                    }
                }
                ScriptEventDispatchResult.RejectedStaleRevision -> synchronized(lock) {
                    val current = _state.value as? LoginExecutionState.ScriptInteracting
                    if (current != null && current.taskId == taskId && activeTaskId == taskId) {
                        _state.value = current.copy(eventError = "登录表单已更新，请基于最新界面重新操作。")
                    }
                }
                else -> Unit
            }
            return result
        } finally {
            rawValues.values.forEach { it.fill('\u0000') }
        }
    }

    /**
     * 为网页登录任务分配全新的独立临时 WebView Profile，并进入 [LoginExecutionState.BrowserInteracting]。
     */
    fun beginBrowserInteraction(taskId: Long): Boolean {
        val contract: BoundBrowserLoginContract = synchronized(lock) {
            val browserContract = when (val current = _state.value) {
                is LoginExecutionState.BrowserReady ->
                    current.contract.takeIf { current.taskId == taskId && !current.isOpeningSession }
                is LoginExecutionState.BrowserSessionFailed ->
                    current.contract.takeIf { current.taskId == taskId }
                is LoginExecutionState.IdentityVerificationFailed ->
                    (current.contract as? BoundBrowserLoginContract)?.takeIf { current.taskId == taskId }
                else -> null
            } ?: return false
            if (activeTaskId != taskId) return false
            browserContract
        }

        if (!isContractStillLive(contract, installedExtensions())) {
            invalidateForExtensionChange(taskId)
            return false
        }

        val manager = browserProfileManager
        if (manager == null || !manager.isMultiProfileSupported()) {
            var oldSession: BrowserLoginProfileSession? = null
            synchronized(lock) {
                if (activeTaskId == taskId) {
                    activeTaskId = 0L
                    cancelAsyncJobLocked()
                    oldSession = detachBrowserSessionLocked()
                    clearStagedSecretsLocked()
                    _state.value = LoginExecutionState.Failed(
                        taskId = taskId,
                        reason = LoginFailureReason.BrowserProfileUnsupported,
                        userMessage = ExtensionLoginMethodCatalog.BrowserMultiProfileUnsupportedReason
                    )
                }
            }
            scheduleBrowserSessionTeardown(oldSession)
            return false
        }

        return synchronized(lock) {
            if (activeTaskId != taskId) return@synchronized false
            val validSourceState = when (val current = _state.value) {
                is LoginExecutionState.BrowserReady -> current.taskId == taskId && !current.isOpeningSession
                is LoginExecutionState.BrowserSessionFailed -> current.taskId == taskId
                is LoginExecutionState.IdentityVerificationFailed ->
                    current.taskId == taskId && current.contract is BoundBrowserLoginContract
                else -> false
            }
            if (!validSourceState) return@synchronized false

            cancelAsyncJobLocked()
            cancelOAuthSessionLocked()
            val previousSession = detachBrowserSessionLocked()
            clearStagedSecretsLocked()
            _state.value = LoginExecutionState.BrowserReady(
                taskId = taskId,
                contract = contract,
                isOpeningSession = true
            )
            activeAsyncJob = verificationScope.launch {
                runOpenBrowserSession(
                    taskId = taskId,
                    contract = contract,
                    manager = manager,
                    previousSession = previousSession
                )
            }
            true
        }
    }

    /**
     * 用户在网页登录容器中主动点击“完成登录”后，仅从当前任务独立临时 Profile 读取契约 `captureUrl` 对应的 Cookie：
     * - 必填凭据尚未产生或 Cookie 存在歧义时保留当前网页会话并返回反馈文案；
     * - 成功提取为 [StagedLoginSecrets] 后立即销毁 WebView 并删除临时 Profile，随后复用身份验证与账户保存链路。
     */
    fun completeBrowserCredentialCapture(taskId: Long): Boolean = synchronized(lock) {
        val current = _state.value as? LoginExecutionState.BrowserInteracting
            ?: return false
        val boundSession = activeBrowserProfileSession ?: return false
        if (current.taskId != taskId ||
            activeTaskId != taskId ||
            boundSession.taskId != taskId ||
            boundSession.profileName != current.profileName ||
            boundSession.isDestroyed
        ) {
            return false
        }
        cancelAsyncJobLocked()
        _state.value = LoginExecutionState.CapturingCredentials(
            taskId = taskId,
            contract = current.contract,
            profileName = boundSession.profileName
        )
        activeAsyncJob = verificationScope.launch {
            runBrowserCredentialCapture(
                taskId = taskId,
                contract = current.contract,
                session = boundSession
            )
        }
        true
    }

    fun clearBrowserCaptureFeedback(taskId: Long) = synchronized(lock) {
        val current = _state.value as? LoginExecutionState.BrowserInteracting ?: return
        if (current.taskId == taskId && activeTaskId == taskId && current.captureFeedbackMessage != null) {
            _state.value = current.copy(captureFeedbackMessage = null)
        }
    }

    fun onBrowserRenderProcessGone(taskId: Long): Boolean =
        onBrowserFatalSessionError(
            taskId = taskId,
            failureKind = BrowserSessionFailureKind.RenderProcessGone,
            userMessage = "网页渲染进程意外退出，临时登录会话已安全清理。你可以重新开启新的独立网页登录会话，或取消本次登录。"
        )

    fun onBrowserFatalSessionError(
        taskId: Long,
        failureKind: BrowserSessionFailureKind,
        userMessage: String
    ): Boolean {
        var sessionToCleanup: BrowserLoginProfileSession? = null
        val transitioned = synchronized(lock) {
            if (activeTaskId != taskId) return@synchronized false
            val contract = when (val current = _state.value) {
                is LoginExecutionState.BrowserInteracting ->
                    current.contract.takeIf { current.taskId == taskId }
                is LoginExecutionState.CapturingCredentials ->
                    current.contract.takeIf { current.taskId == taskId }
                else -> null
            } ?: return@synchronized false
            cancelAsyncJobLocked()
            sessionToCleanup = detachBrowserSessionLocked()
            clearStagedSecretsLocked()
            _state.value = LoginExecutionState.BrowserSessionFailed(
                taskId = taskId,
                contract = contract,
                failureKind = failureKind,
                userMessage = userMessage
            )
            true
        }
        scheduleBrowserSessionTeardown(sessionToCleanup)
        return transitioned
    }

    /**
     * 生成新的 PKCE S256 与 state 会话并通过外部浏览器（优先 Chrome Custom Tabs，回退系统浏览器）发起 OAuth 授权。
     * 在首次授权、从浏览器提前返回后点击“重新打开浏览器”、以及交换失败后重新授权时均可安全调用。
     */
    fun beginOAuthBrowserAuthorization(
        taskId: Long,
        launchBrowser: (String) -> Boolean
    ): Boolean {
        val contract: BoundOAuthLoginContract = synchronized(lock) {
            val oauthContract = when (val current = _state.value) {
                is LoginExecutionState.OAuthReadyToAuthorize ->
                    current.contract.takeIf { current.taskId == taskId }
                is LoginExecutionState.AwaitingBrowserCallback ->
                    current.contract.takeIf { current.taskId == taskId }
                is LoginExecutionState.OAuthExchangeFailed ->
                    current.contract.takeIf { current.taskId == taskId }
                is LoginExecutionState.IdentityVerificationFailed ->
                    (current.contract as? BoundOAuthLoginContract)?.takeIf { current.taskId == taskId }
                else -> null
            } ?: return false
            if (activeTaskId != taskId) return false
            oauthContract
        }

        if (!isContractStillLive(contract, installedExtensions())) {
            invalidateForExtensionChange(taskId)
            return false
        }

        val sessionAndUrl: Pair<String, String> = synchronized(lock) {
            if (activeTaskId != taskId) return false
            cancelAsyncJobLocked()
            cancelOAuthSessionLocked()
            clearStagedSecretsLocked()
            val session = try {
                oauthCoordinator.begin(contract.execution.redirectUri)
            } catch (_: OAuthException) {
                _state.value = LoginExecutionState.OAuthExchangeFailed(
                    taskId = taskId,
                    contract = contract,
                    failureKind = OAuthStepFailureKind.InvalidCallback,
                    userMessage = "无法初始化安全的 OAuth PKCE 授权会话，请重试。"
                )
                return false
            }
            val authorizationUrl = try {
                oauthTokenExchanger.buildAuthorizationUrl(
                    execution = contract.execution,
                    resolvedClientId = contract.resolvedClientId,
                    session = session
                )
            } catch (_: Exception) {
                oauthCoordinator.cancel(session.sessionId)
                _state.value = LoginExecutionState.OAuthExchangeFailed(
                    taskId = taskId,
                    contract = contract,
                    failureKind = OAuthStepFailureKind.MalformedResponse,
                    userMessage = "OAuth 授权地址构造失败，请检查扩展登录声明。"
                )
                return false
            }
            activeOAuthSessionId = session.sessionId
            _state.value = LoginExecutionState.AwaitingBrowserCallback(
                taskId = taskId,
                contract = contract
            )
            session.sessionId to authorizationUrl
        }

        val launched = runCatching {
            launchBrowser(sessionAndUrl.second)
        }.getOrDefault(false)

        if (!launched) {
            synchronized(lock) {
                if (activeTaskId == taskId && activeOAuthSessionId == sessionAndUrl.first) {
                    cancelOAuthSessionLocked()
                    _state.value = LoginExecutionState.OAuthExchangeFailed(
                        taskId = taskId,
                        contract = contract,
                        failureKind = OAuthStepFailureKind.BrowserUnavailable,
                        userMessage = "未找到可用的浏览器应用，请安装或启用系统浏览器后重试。"
                    )
                }
            }
            return false
        }
        return true
    }

    /**
     * 处理来自 OAuthCallbackActivity 的外部不可信回调 URI：
     * - 无活跃等待会话、URI 伪造或 state 不匹配时安全拒绝（且不让无 state 伪造请求打断真实在途授权会话）；
     * - 校验扩展与契约仍然有效后单次消费授权码并切入后台 Token 交换。
     */
    fun onOAuthRedirectUriReceived(rawUri: String?): Boolean {
        if (rawUri.isNullOrBlank()) return false
        data class ActiveCallbackContext(
            val taskId: Long,
            val sessionId: String,
            val contract: BoundOAuthLoginContract
        )

        val activeContext: ActiveCallbackContext = synchronized(lock) {
            val awaiting = _state.value as? LoginExecutionState.AwaitingBrowserCallback
                ?: return false
            val sessionId = activeOAuthSessionId ?: return false
            if (activeTaskId != awaiting.taskId || awaiting.taskId == 0L) return false
            ActiveCallbackContext(
                taskId = awaiting.taskId,
                sessionId = sessionId,
                contract = awaiting.contract
            )
        }

        if (!isContractStillLive(activeContext.contract, installedExtensions())) {
            invalidateForExtensionChange(activeContext.taskId)
            return false
        }

        return synchronized(lock) {
            val current = _state.value as? LoginExecutionState.AwaitingBrowserCallback
                ?: return@synchronized false
            if (current.taskId != activeContext.taskId ||
                activeTaskId != activeContext.taskId ||
                activeOAuthSessionId != activeContext.sessionId
            ) {
                return@synchronized false
            }

            val exchange: OAuthCodeExchange = try {
                oauthCoordinator.accept(activeContext.sessionId, rawUri)
            } catch (oauthError: OAuthException) {
                when (oauthError.code) {
                    OAuthFailure.CALLBACK_INVALID -> {
                        if (oauthCoordinator.hasSession(activeContext.sessionId)) {
                            // 外部回调 URI 的 scheme/path/参数或 state 不匹配当前会话：拒绝伪造回调，保留真实浏览器会话继续等待。
                            return@synchronized false
                        }
                        activeOAuthSessionId = null
                        _state.value = LoginExecutionState.OAuthExchangeFailed(
                            taskId = activeContext.taskId,
                            contract = activeContext.contract,
                            failureKind = OAuthStepFailureKind.InvalidCallback,
                            userMessage = "授权回调缺少有效的授权码参数，请重新发起浏览器授权。"
                        )
                        return@synchronized true
                    }
                    OAuthFailure.EXPIRED -> {
                        activeOAuthSessionId = null
                        _state.value = LoginExecutionState.OAuthExchangeFailed(
                            taskId = activeContext.taskId,
                            contract = activeContext.contract,
                            failureKind = OAuthStepFailureKind.SessionExpired,
                            userMessage = "浏览器授权等待已超时，请重新打开浏览器完成授权。"
                        )
                        return@synchronized true
                    }
                    OAuthFailure.CANCELLED -> {
                        activeOAuthSessionId = null
                        _state.value = LoginExecutionState.OAuthExchangeFailed(
                            taskId = activeContext.taskId,
                            contract = activeContext.contract,
                            failureKind = OAuthStepFailureKind.AccessDenied,
                            userMessage = "已在浏览器中取消或拒绝授权，可重新打开浏览器或取消本次登录。"
                        )
                        return@synchronized true
                    }
                    OAuthFailure.AUTHORIZATION_FAILED -> {
                        activeOAuthSessionId = null
                        _state.value = LoginExecutionState.OAuthExchangeFailed(
                            taskId = activeContext.taskId,
                            contract = activeContext.contract,
                            failureKind = OAuthStepFailureKind.AuthorizationError,
                            userMessage = "平台未授予访问权限，请检查账户状态或稍后重试。"
                        )
                        return@synchronized true
                    }
                    OAuthFailure.SESSION_INVALID -> {
                        activeOAuthSessionId = null
                        return@synchronized false
                    }
                }
            }

            activeOAuthSessionId = null
            cancelAsyncJobLocked()
            clearStagedSecretsLocked()
            _state.value = LoginExecutionState.ExchangingToken(
                taskId = activeContext.taskId,
                contract = activeContext.contract
            )
            launchOAuthTokenExchangeLocked(
                taskId = activeContext.taskId,
                contract = activeContext.contract,
                exchange = exchange
            )
            true
        }
    }

    /**
     * 提交手动凭据输入并在 Host 本地完成契约解析；若登录方法声明了 identityVerification，
     * 立即切入 [LoginExecutionState.VerifyingIdentity] 并在受控任务作用域中发起网关验证。
     * 无论成功或失败，调用方传入的 [rawInputs] 字符数组都会在返回前被清零。
     */
    fun submitManualInputs(
        taskId: Long,
        rawInputs: Map<String, CharArray>
    ): Boolean {
        try {
            val contract = synchronized(lock) {
                val current = _state.value as? LoginExecutionState.Interacting
                if (current == null || current.taskId != taskId || activeTaskId != taskId) {
                    return false
                }
                current.contract
            }

            if (!isContractStillLive(contract, installedExtensions())) {
                invalidateForExtensionChange(taskId)
                return false
            }

            val extraction = ManualLoginExecutor.execute(
                outputs = contract.outputs,
                execution = contract.execution,
                rawInputs = rawInputs
            )
            return synchronized(lock) {
                val current = _state.value as? LoginExecutionState.Interacting
                if (current == null || current.taskId != taskId || activeTaskId != taskId) {
                    if (extraction is ManualLoginExecutionResult.Success) {
                        extraction.secrets.close()
                    }
                    return@synchronized false
                }
                when (extraction) {
                    is ManualLoginExecutionResult.InvalidInput -> {
                        _state.value = current.copy(
                            validationError = extraction.userMessage,
                            errorInputId = extraction.inputId
                        )
                        false
                    }
                    is ManualLoginExecutionResult.Success -> {
                        cancelAsyncJobLocked()
                        cancelOAuthSessionLocked()
                        clearStagedSecretsLocked()
                        activeStagedSecrets = extraction.secrets
                        activeOAuthBindingDraft = null
                        if (contract.identityVerification == null) {
                            _state.value = LoginExecutionState.AwaitingSaveConfirmation(
                                taskId = taskId,
                                contract = contract,
                                stagedFieldCount = extraction.secrets.fieldCount
                            )
                        } else {
                            _state.value = LoginExecutionState.VerifyingIdentity(
                                taskId = taskId,
                                contract = contract
                            )
                            launchIdentityVerificationLocked(taskId, contract, extraction.secrets)
                        }
                        true
                    }
                }
            }
        } finally {
            rawInputs.values.forEach { it.fill('\u0000') }
        }
    }

    /** 在身份验证失败后使用当前暂存凭据重新发起验证（例如临时网络恢复后重试）。 */
    fun retryIdentityVerification(taskId: Long): Boolean {
        val contract: BoundLoginContract = synchronized(lock) {
            val current = _state.value as? LoginExecutionState.IdentityVerificationFailed
                ?: return false
            if (current.taskId != taskId || activeTaskId != taskId) return false
            current.contract
        }
        if (!isContractStillLive(contract, installedExtensions())) {
            invalidateForExtensionChange(taskId)
            return false
        }
        return synchronized(lock) {
            val current = _state.value as? LoginExecutionState.IdentityVerificationFailed
                ?: return@synchronized false
            val staged = activeStagedSecrets
            if (current.taskId != taskId || activeTaskId != taskId || staged == null || staged.isClosed) {
                return@synchronized false
            }
            cancelAsyncJobLocked()
            _state.value = LoginExecutionState.VerifyingIdentity(
                taskId = taskId,
                contract = current.contract
            )
            launchIdentityVerificationLocked(taskId, current.contract, staged)
            true
        }
    }

    fun returnToInputEditing(taskId: Long): Boolean {
        val currentInstalledList = installedExtensions()
        var sessionToCleanup: BrowserLoginProfileSession? = null
        var scriptSessionToCleanup: ScriptLoginSession? = null
        var invalidatedContract = false
        val returned = synchronized(lock) {
            val contract: BoundLoginContract = when (val current = _state.value) {
                is LoginExecutionState.AwaitingSaveConfirmation ->
                    current.contract.takeIf { current.taskId == taskId }
                is LoginExecutionState.IdentityVerificationFailed ->
                    current.contract.takeIf { current.taskId == taskId }
                is LoginExecutionState.OAuthExchangeFailed ->
                    current.contract.takeIf { current.taskId == taskId }
                is LoginExecutionState.BrowserSessionFailed ->
                    current.contract.takeIf { current.taskId == taskId }
                is LoginExecutionState.ScriptSessionFailed ->
                    current.contract.takeIf { current.taskId == taskId }
                else -> null
            } ?: return@synchronized false
            if (activeTaskId != taskId) return@synchronized false
            if (!isContractStillLive(contract, currentInstalledList)) {
                invalidatedContract = true
                return@synchronized false
            }
            cancelAsyncJobLocked()
            cancelOAuthSessionLocked()
            sessionToCleanup = detachBrowserSessionLocked()
            scriptSessionToCleanup = detachScriptSessionLocked()
            clearStagedSecretsLocked()
            when (contract) {
                is BoundManualLoginContract -> {
                    _state.value = LoginExecutionState.Interacting(
                        taskId = taskId,
                        contract = contract
                    )
                }
                is BoundOAuthLoginContract -> {
                    _state.value = LoginExecutionState.OAuthReadyToAuthorize(
                        taskId = taskId,
                        contract = contract
                    )
                }
                is BoundBrowserLoginContract -> {
                    _state.value = LoginExecutionState.BrowserReady(
                        taskId = taskId,
                        contract = contract
                    )
                }
                is BoundScriptLoginContract -> {
                    val installed = currentInstalledList.first {
                        it.manifest.id == contract.identity.extensionId
                    }
                    _state.value = LoginExecutionState.ScriptStarting(
                        taskId = taskId,
                        contract = contract
                    )
                    launchScriptSessionLocked(
                        taskId = taskId,
                        installed = installed,
                        contract = contract
                    )
                }
            }
            true
        }
        scriptSessionToCleanup?.close()
        scheduleBrowserSessionTeardown(sessionToCleanup)
        if (invalidatedContract) {
            invalidateForExtensionChange(taskId)
        }
        return returned
    }

    /**
     * 确认账户名称并保存为全新账户（当存在匹配已有账户但用户明确选择“另存为新账户”时同样走此入口）。
     * 不自动创建任何 CredentialGrant。
     */
    fun confirmSaveNewAccount(
        taskId: Long,
        accountLabel: String
    ): Result<CredentialSource> {
        val trimmedLabel = accountLabel.trim()
        data class ClaimedNewSave(
            val contract: BoundLoginContract,
            val stagedSecrets: StagedLoginSecrets,
            val verifiedIdentity: VerifiedRemoteAccountIdentity?,
            val oauthBindingDraft: OAuthCredentialBindingDraft?
        )

        val claimed: ClaimedNewSave = synchronized(lock) {
            val current = _state.value as? LoginExecutionState.AwaitingSaveConfirmation
                ?: return Result.failure(IllegalStateException("当前任务不处于待确认保存状态"))
            if (current.taskId != taskId || activeTaskId != taskId) {
                return Result.failure(IllegalStateException("登录任务已失效或已取消"))
            }
            if (current.contract.identityVerification != null && current.verifiedIdentity == null) {
                return Result.failure(IllegalStateException("尚未完成远程账户身份验证"))
            }
            val draftInput = CredentialSourceInput(
                label = trimmedLabel,
                realm = current.contract.realm
            )
            val violations = CredentialSourceValidator.validateInput(draftInput)
            if (violations.isNotEmpty()) {
                val message = violations.first().reason
                _state.value = current.copy(validationError = message)
                return Result.failure(IllegalArgumentException(message))
            }
            val staged = activeStagedSecrets
            if (staged == null || staged.isClosed) {
                activeTaskId = 0L
                activeOAuthBindingDraft = null
                _state.value = LoginExecutionState.Failed(
                    taskId = taskId,
                    reason = LoginFailureReason.StorageFailed,
                    userMessage = "暂存凭据已失效，请重新登录。"
                )
                return Result.failure(IllegalStateException("暂存凭据已失效"))
            }
            val bindingDraft = activeOAuthBindingDraft
            activeStagedSecrets = null
            activeOAuthBindingDraft = null
            _state.value = LoginExecutionState.Saving(
                taskId = taskId,
                contract = current.contract
            )
            ClaimedNewSave(current.contract, staged, current.verifiedIdentity, bindingDraft)
        }

        val (contract, stagedSecrets, verifiedIdentity, oauthBindingDraft) = claimed
        return try {
            val createdSource = stagedSecrets.consumeForPersistence { secretCharsByField ->
                sourceRepository.createAccountWithNamedSecrets(
                    extensionId = contract.identity.extensionId,
                    input = CredentialSourceInput(
                        label = trimmedLabel,
                        realm = contract.realm
                    ),
                    secrets = secretCharsByField,
                    remoteIdentity = verifiedIdentity,
                    oauthBindingDraft = oauthBindingDraft,
                    verifyBeforeCommit = { verifySavingTaskAndContractLive(taskId, contract) }
                )
            }
            synchronized(lock) {
                activeTaskId = 0L
                _state.value = LoginExecutionState.Completed(
                    taskId = taskId,
                    contract = contract,
                    savedAccount = createdSource,
                    outcomeKind = LoginCommitOutcomeKind.CreatedNewAccount
                )
            }
            onAccountContextChanged()
            Result.success(createdSource)
        } catch (_: Throwable) {
            transitionCommitFailure(taskId, contract, isUpdate = false)
            Result.failure(IllegalStateException("登录凭据保存未完成"))
        } finally {
            stagedSecrets.close()
        }
    }

    /**
     * 经用户明确确认后，更新具有相同规范化 realm 与可靠远程账户 ID 的已有账户凭据。
     * 保留目标账户 ID、realm、用户自定义账户名与兼容的既有 CredentialGrant，不新增或扩大任何授权。
     */
    fun confirmUpdateExistingAccount(
        taskId: Long,
        targetSourceId: String
    ): Result<CredentialSource> {
        data class ClaimedUpdate(
            val contract: BoundLoginContract,
            val stagedSecrets: StagedLoginSecrets,
            val verifiedIdentity: VerifiedRemoteAccountIdentity,
            val oauthBindingDraft: OAuthCredentialBindingDraft?
        )

        val claimed: ClaimedUpdate = synchronized(lock) {
            val current = _state.value as? LoginExecutionState.AwaitingSaveConfirmation
                ?: return Result.failure(IllegalStateException("当前任务不处于待确认保存状态"))
            if (current.taskId != taskId || activeTaskId != taskId) {
                return Result.failure(IllegalStateException("登录任务已失效或已取消"))
            }
            val verified = current.verifiedIdentity
                ?: return Result.failure(IllegalStateException("缺少已核验的远程账户身份，不能覆盖已有账户"))
            if (current.matchedAccounts.none { it.source.id == targetSourceId }) {
                val message = "所选账户与当前已核验远程账户不匹配，已拒绝覆盖。"
                _state.value = current.copy(validationError = message)
                return Result.failure(IllegalArgumentException(message))
            }
            val staged = activeStagedSecrets
            if (staged == null || staged.isClosed) {
                activeTaskId = 0L
                activeOAuthBindingDraft = null
                _state.value = LoginExecutionState.Failed(
                    taskId = taskId,
                    reason = LoginFailureReason.StorageFailed,
                    userMessage = "暂存凭据已失效，请重新登录。"
                )
                return Result.failure(IllegalStateException("暂存凭据已失效"))
            }
            val bindingDraft = activeOAuthBindingDraft
            activeStagedSecrets = null
            activeOAuthBindingDraft = null
            _state.value = LoginExecutionState.Saving(
                taskId = taskId,
                contract = current.contract
            )
            ClaimedUpdate(current.contract, staged, verified, bindingDraft)
        }

        val (contract, stagedSecrets, verifiedIdentity, oauthBindingDraft) = claimed
        val managedFields = contract.outputs.mapTo(linkedSetOf()) { it.field }
        return try {
            val updatedSource = stagedSecrets.consumeForPersistence { secretCharsByField ->
                sourceRepository.updateAccountWithNamedSecrets(
                    extensionId = contract.identity.extensionId,
                    sourceId = targetSourceId,
                    expectedRealm = contract.realm,
                    managedOutputFields = managedFields,
                    secrets = secretCharsByField,
                    verifiedIdentity = verifiedIdentity,
                    oauthBindingDraft = oauthBindingDraft,
                    verifyBeforeCommit = { verifySavingTaskAndContractLive(taskId, contract) }
                )
            }
            synchronized(lock) {
                activeTaskId = 0L
                _state.value = LoginExecutionState.Completed(
                    taskId = taskId,
                    contract = contract,
                    savedAccount = updatedSource,
                    outcomeKind = LoginCommitOutcomeKind.UpdatedExistingAccount
                )
            }
            onAccountContextChanged()
            Result.success(updatedSource)
        } catch (_: Throwable) {
            transitionCommitFailure(taskId, contract, isUpdate = true)
            Result.failure(IllegalStateException("已有账户凭据更新未完成"))
        } finally {
            stagedSecrets.close()
        }
    }

    fun cancel(taskId: Long? = null): Boolean {
        var sessionToCleanup: BrowserLoginProfileSession? = null
        var scriptSessionToCleanup: ScriptLoginSession? = null
        val cancelled = synchronized(lock) {
            if (activeTaskId == 0L) return@synchronized false
            if (taskId != null && activeTaskId != taskId) return@synchronized false
            val cancelledId = activeTaskId
            activeTaskId = 0L
            cancelAsyncJobLocked()
            cancelOAuthSessionLocked()
            sessionToCleanup = detachBrowserSessionLocked()
            scriptSessionToCleanup = detachScriptSessionLocked()
            clearStagedSecretsLocked()
            _state.value = LoginExecutionState.Cancelled(
                taskId = cancelledId,
                reason = LoginCancelReason.UserCancelled
            )
            true
        }
        scriptSessionToCleanup?.close()
        scheduleBrowserSessionTeardown(sessionToCleanup)
        return cancelled
    }

    fun resetToIdleIfTerminal(taskId: Long? = null) {
        var sessionToCleanup: BrowserLoginProfileSession? = null
        var scriptSessionToCleanup: ScriptLoginSession? = null
        synchronized(lock) {
            val current = _state.value
            val matchesTask = taskId == null || extractTaskId(current) == taskId
            val isTerminal = current is LoginExecutionState.Completed ||
                current is LoginExecutionState.Cancelled ||
                current is LoginExecutionState.Failed
            if (isTerminal && matchesTask && activeTaskId == 0L) {
                cancelAsyncJobLocked()
                cancelOAuthSessionLocked()
                sessionToCleanup = detachBrowserSessionLocked()
                scriptSessionToCleanup = detachScriptSessionLocked()
                clearStagedSecretsLocked()
                _state.value = LoginExecutionState.Idle
            }
        }
        scriptSessionToCleanup?.close()
        scheduleBrowserSessionTeardown(sessionToCleanup)
    }

    /** 扩展安装、更新、禁用、卸载、配置变更或运行时重载时同步核查活跃登录任务，失效任务立即终止并清零暂存数据。 */
    fun onInstalledExtensionsChanged(currentInstalled: List<InstalledExtension>) {
        val activeContract: Pair<Long, BoundLoginContract> = synchronized(lock) {
            val contract = activeContractLocked() ?: return
            activeTaskId to contract
        }
        if (!isContractStillLive(activeContract.second, currentInstalled)) {
            invalidateForExtensionChange(activeContract.first)
        }
    }

    fun onExtensionRemoved(extensionId: String) {
        var sessionToCleanup: BrowserLoginProfileSession? = null
        var scriptSessionToCleanup: ScriptLoginSession? = null
        synchronized(lock) {
            val contract = activeContractLocked() ?: return
            if (contract.identity.extensionId == extensionId) {
                val taskId = activeTaskId
                activeTaskId = 0L
                cancelAsyncJobLocked()
                cancelOAuthSessionLocked()
                sessionToCleanup = detachBrowserSessionLocked()
                scriptSessionToCleanup = detachScriptSessionLocked()
                clearStagedSecretsLocked()
                _state.value = LoginExecutionState.Cancelled(
                    taskId = taskId,
                    reason = LoginCancelReason.ExtensionUninstalledOrChanged
                )
            }
        }
        scriptSessionToCleanup?.close()
        scheduleBrowserSessionTeardown(sessionToCleanup)
    }

    override fun close() {
        var orphanSession: BrowserLoginProfileSession? = null
        var orphanScriptSession: ScriptLoginSession? = null
        synchronized(lock) {
            activeTaskId = 0L
            cancelAsyncJobLocked()
            cancelOAuthSessionLocked()
            orphanSession = detachBrowserSessionLocked()
            orphanScriptSession = detachScriptSessionLocked()
            clearStagedSecretsLocked()
            _state.value = LoginExecutionState.Idle
        }
        orphanScriptSession?.close()
        if (orphanSession != null && !orphanSession!!.isDestroyed) {
            val session = orphanSession!!
            verificationScope.launch {
                try {
                    withContext(NonCancellable) {
                        runCatching { session.destroyAndDeleteProfile() }
                    }
                } finally {
                    verificationScope.cancel()
                }
            }
        } else {
            verificationScope.cancel()
        }
    }

    private fun launchScriptSessionLocked(
        taskId: Long,
        installed: InstalledExtension,
        contract: BoundScriptLoginContract
    ) {
        activeAsyncJob = verificationScope.launch {
            runStartScriptSession(
                taskId = taskId,
                installed = installed,
                contract = contract
            )
        }
    }

    private suspend fun runStartScriptSession(
        taskId: Long,
        installed: InstalledExtension,
        contract: BoundScriptLoginContract
    ) {
        val currentJob = coroutineContext[Job]
        if (!isContractStillLive(contract, installedExtensions())) {
            invalidateForExtensionChange(taskId)
            return
        }
        val stillStarting = synchronized(lock) {
            val current = _state.value as? LoginExecutionState.ScriptStarting
            activeTaskId == taskId && current != null && current.taskId == taskId
        }
        if (!stillStarting) return

        val factory = scriptSessionFactory?.takeIf { isScriptSandboxSupported() }
        if (factory == null) {
            synchronized(lock) {
                val current = _state.value as? LoginExecutionState.ScriptStarting
                if (activeTaskId == taskId && current != null && current.taskId == taskId) {
                    if (activeAsyncJob === currentJob) {
                        activeAsyncJob = null
                    }
                    _state.value = LoginExecutionState.ScriptSessionFailed(
                        taskId = taskId,
                        contract = contract,
                        failureKind = ScriptLoginFailureKind.EngineUnavailable,
                        userMessage = ExtensionLoginMethodCatalog.ScriptSandboxUnsupportedReason
                    )
                }
            }
            return
        }

        val callbacks = object : ScriptLoginSessionCallbacks {
            override fun onUiDocumentRendered(document: LoginUiDocument) {
                if (!isContractStillLive(contract, installedExtensions())) {
                    invalidateForExtensionChange(taskId)
                    return
                }
                synchronized(lock) {
                    if (activeTaskId != taskId) return@synchronized
                    val keepSubmittingFlag = when (val current = _state.value) {
                        is LoginExecutionState.ScriptStarting -> {
                            if (current.taskId != taskId) return@synchronized
                            // start() 初始轮次尚未退出 turnMutex 前保持忙碌标记，防止新界面刚曝光即与收尾竞争。
                            true
                        }
                        is LoginExecutionState.ScriptInteracting -> {
                            if (current.taskId != taskId) return@synchronized
                            current.isSubmittingEvent
                        }
                        else -> return@synchronized
                    }
                    _state.value = LoginExecutionState.ScriptInteracting(
                        taskId = taskId,
                        contract = contract,
                        document = document,
                        isSubmittingEvent = keepSubmittingFlag
                    )
                }
            }

            override fun onCredentialsCompleted(stagedSecrets: StagedLoginSecrets) {
                val contractLive = isContractStillLive(contract, installedExtensions())
                var finishedSession: ScriptLoginSession? = null
                var shouldInvalidate = false
                synchronized(lock) {
                    val activeForScript = activeTaskId == taskId &&
                        ((_state.value as? LoginExecutionState.ScriptStarting)?.taskId == taskId ||
                            (_state.value as? LoginExecutionState.ScriptInteracting)?.taskId == taskId)
                    if (!activeForScript) {
                        stagedSecrets.close()
                        return@synchronized
                    }
                    if (!contractLive) {
                        stagedSecrets.close()
                        shouldInvalidate = true
                        return@synchronized
                    }
                    finishedSession = detachScriptSessionLocked()
                    clearStagedSecretsLocked()
                    activeStagedSecrets = stagedSecrets
                    // 脚本登录产出的凭据严禁自动获得 OAuth Refresh Binding。
                    activeOAuthBindingDraft = null
                    if (contract.identityVerification == null) {
                        if (activeAsyncJob === currentJob) {
                            activeAsyncJob = null
                        }
                        _state.value = LoginExecutionState.AwaitingSaveConfirmation(
                            taskId = taskId,
                            contract = contract,
                            stagedFieldCount = stagedSecrets.fieldCount
                        )
                    } else {
                        _state.value = LoginExecutionState.VerifyingIdentity(
                            taskId = taskId,
                            contract = contract
                        )
                        launchIdentityVerificationLocked(taskId, contract, stagedSecrets)
                    }
                }
                finishedSession?.close()
                if (shouldInvalidate) {
                    invalidateForExtensionChange(taskId)
                }
            }

            override fun onSessionFailed(kind: ScriptLoginFailureKind, userMessage: String) {
                val contractLive = isContractStillLive(contract, installedExtensions())
                if (!contractLive) {
                    invalidateForExtensionChange(taskId)
                    return
                }
                var failedSession: ScriptLoginSession? = null
                synchronized(lock) {
                    val activeForScript = activeTaskId == taskId &&
                        ((_state.value as? LoginExecutionState.ScriptStarting)?.taskId == taskId ||
                            (_state.value as? LoginExecutionState.ScriptInteracting)?.taskId == taskId)
                    if (!activeForScript) return@synchronized
                    failedSession = detachScriptSessionLocked()
                    if (activeAsyncJob === currentJob) {
                        activeAsyncJob = null
                    }
                    _state.value = LoginExecutionState.ScriptSessionFailed(
                        taskId = taskId,
                        contract = contract,
                        failureKind = kind,
                        userMessage = userMessage
                    )
                }
                failedSession?.close()
            }
        }

        val createdSession = try {
            factory.createSession(
                taskId = taskId,
                installed = installed,
                scriptEntry = contract.execution.entry,
                outputs = contract.outputs,
                networkPermissions = contract.networkPermissions,
                isTaskAndContractLive = { checkScriptTaskAndContractLive(taskId, contract) },
                callbacks = callbacks
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }

        if (createdSession == null) {
            synchronized(lock) {
                val current = _state.value as? LoginExecutionState.ScriptStarting
                if (activeTaskId == taskId && current != null && current.taskId == taskId) {
                    if (activeAsyncJob === currentJob) {
                        activeAsyncJob = null
                    }
                    _state.value = LoginExecutionState.ScriptSessionFailed(
                        taskId = taskId,
                        contract = contract,
                        failureKind = ScriptLoginFailureKind.EngineUnavailable,
                        userMessage = "无法初始化一次性登录沙盒，请检查系统 WebView / JavaScriptEngine 支持。"
                    )
                }
            }
            return
        }

        val contractLive = isContractStillLive(contract, installedExtensions())
        val attached = synchronized(lock) {
            val current = _state.value as? LoginExecutionState.ScriptStarting
            if (!contractLive || activeTaskId != taskId || current == null || current.taskId != taskId) {
                false
            } else {
                activeScriptSession = createdSession
                true
            }
        }
        if (!attached) {
            createdSession.close()
            if (!contractLive && synchronized(lock) { activeTaskId == taskId }) {
                invalidateForExtensionChange(taskId)
            }
            return
        }

        try {
            createdSession.start()
        } finally {
            synchronized(lock) {
                if (activeAsyncJob === currentJob) {
                    activeAsyncJob = null
                }
                val afterStart = _state.value as? LoginExecutionState.ScriptInteracting
                if (afterStart != null && afterStart.taskId == taskId && afterStart.isSubmittingEvent) {
                    _state.value = afterStart.copy(isSubmittingEvent = false)
                }
            }
        }
    }

    private fun checkScriptTaskAndContractLive(
        taskId: Long,
        contract: BoundScriptLoginContract
    ): Boolean {
        val taskActive = synchronized(lock) {
            activeTaskId == taskId &&
                ((_state.value as? LoginExecutionState.ScriptStarting)?.taskId == taskId ||
                    (_state.value as? LoginExecutionState.ScriptInteracting)?.taskId == taskId)
        }
        if (!taskActive) return false
        if (!isContractStillLive(contract, installedExtensions())) {
            invalidateForExtensionChange(taskId)
            return false
        }
        return true
    }

    private suspend fun runOpenBrowserSession(
        taskId: Long,
        contract: BoundBrowserLoginContract,
        manager: BrowserLoginProfileManager,
        previousSession: BrowserLoginProfileSession?
    ) {
        if (previousSession != null && !previousSession.isDestroyed) {
            withContext(NonCancellable) {
                runCatching { previousSession.destroyAndDeleteProfile() }
            }
        }
        val stillOpening = synchronized(lock) {
            val current = _state.value as? LoginExecutionState.BrowserReady
            activeTaskId == taskId && current != null && current.taskId == taskId && current.isOpeningSession
        }
        if (!stillOpening) return
        if (!isContractStillLive(contract, installedExtensions())) {
            invalidateForExtensionChange(taskId)
            return
        }

        val createdResult = withContext(NonCancellable) {
            runCatching { manager.createIsolatedSession(taskId) }
        }
        createdResult.fold(
            onFailure = { error ->
                synchronized(lock) {
                    val current = _state.value as? LoginExecutionState.BrowserReady
                    if (activeTaskId != taskId || current == null || current.taskId != taskId) {
                        return@synchronized
                    }
                    activeAsyncJob = null
                    if (error is BrowserMultiProfileUnsupportedException) {
                        activeTaskId = 0L
                        _state.value = LoginExecutionState.Failed(
                            taskId = taskId,
                            reason = LoginFailureReason.BrowserProfileUnsupported,
                            userMessage = ExtensionLoginMethodCatalog.BrowserMultiProfileUnsupportedReason
                        )
                    } else {
                        _state.value = LoginExecutionState.BrowserSessionFailed(
                            taskId = taskId,
                            contract = contract,
                            failureKind = BrowserSessionFailureKind.ProfileCreationFailed,
                            userMessage = "无法创建独立的临时网页登录会话，请重试或改用其他登录方式。"
                        )
                    }
                }
            },
            onSuccess = { createdSession ->
                val contractLive = isContractStillLive(contract, installedExtensions())
                val attached = synchronized(lock) {
                    val current = _state.value as? LoginExecutionState.BrowserReady
                    if (!contractLive ||
                        activeTaskId != taskId ||
                        current == null ||
                        current.taskId != taskId ||
                        !current.isOpeningSession
                    ) {
                        false
                    } else {
                        activeAsyncJob = null
                        activeBrowserProfileSession = createdSession
                        _state.value = LoginExecutionState.BrowserInteracting(
                            taskId = taskId,
                            contract = contract,
                            profileName = createdSession.profileName
                        )
                        true
                    }
                }
                if (!attached) {
                    withContext(NonCancellable) {
                        runCatching { createdSession.destroyAndDeleteProfile() }
                    }
                    if (!contractLive && synchronized(lock) { activeTaskId == taskId }) {
                        invalidateForExtensionChange(taskId)
                    }
                }
            }
        )
    }

    private suspend fun runBrowserCredentialCapture(
        taskId: Long,
        contract: BoundBrowserLoginContract,
        session: BrowserLoginProfileSession
    ) {
        if (!isContractStillLive(contract, installedExtensions())) {
            invalidateForExtensionChange(taskId)
            return
        }
        val stillCapturing = synchronized(lock) {
            val current = _state.value as? LoginExecutionState.CapturingCredentials
            activeTaskId == taskId &&
                current != null &&
                current.taskId == taskId &&
                activeBrowserProfileSession === session &&
                !session.isDestroyed
        }
        if (!stillCapturing) return

        val cookieReadResult = try {
            Result.success(session.readCookiesForUrl(contract.execution.captureUrl))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Result.failure(error)
        }

        if (!isContractStillLive(contract, installedExtensions())) {
            invalidateForExtensionChange(taskId)
            return
        }

        if (cookieReadResult.isFailure) {
            synchronized(lock) {
                val current = _state.value as? LoginExecutionState.CapturingCredentials
                if (activeTaskId == taskId &&
                    current != null &&
                    current.taskId == taskId &&
                    activeBrowserProfileSession === session &&
                    !session.isDestroyed
                ) {
                    activeAsyncJob = null
                    _state.value = LoginExecutionState.BrowserInteracting(
                        taskId = taskId,
                        contract = contract,
                        profileName = session.profileName,
                        captureFeedbackMessage = "读取当前网页登录会话失败，请刷新网页后重试。"
                    )
                }
            }
            return
        }

        val outcome = BrowserCookieCredentialExtractor.extract(
            outputs = contract.outputs,
            execution = contract.execution,
            actualCaptureUrl = contract.execution.captureUrl,
            rawCookieHeader = cookieReadResult.getOrNull()
        )

        when (outcome) {
            is BrowserCookieCaptureOutcome.MissingRequiredCookies -> {
                returnToBrowserInteractingWithFeedback(taskId, contract, session, outcome.userMessage)
            }
            is BrowserCookieCaptureOutcome.InvalidCapturedCookie -> {
                returnToBrowserInteractingWithFeedback(taskId, contract, session, outcome.userMessage)
            }
            is BrowserCookieCaptureOutcome.Captured -> {
                val accepted = synchronized(lock) {
                    val current = _state.value as? LoginExecutionState.CapturingCredentials
                    if (activeTaskId != taskId ||
                        current == null ||
                        current.taskId != taskId ||
                        activeBrowserProfileSession !== session
                    ) {
                        outcome.stagedSecrets.close()
                        false
                    } else {
                        activeBrowserProfileSession = null
                        activeAsyncJob = null
                        clearStagedSecretsLocked()
                        activeStagedSecrets = outcome.stagedSecrets
                        activeOAuthBindingDraft = null
                        if (contract.identityVerification == null) {
                            _state.value = LoginExecutionState.AwaitingSaveConfirmation(
                                taskId = taskId,
                                contract = contract,
                                stagedFieldCount = outcome.stagedSecrets.fieldCount
                            )
                        } else {
                            _state.value = LoginExecutionState.VerifyingIdentity(
                                taskId = taskId,
                                contract = contract
                            )
                            launchIdentityVerificationLocked(taskId, contract, outcome.stagedSecrets)
                        }
                        true
                    }
                }
                if (accepted) {
                    withContext(NonCancellable) {
                        runCatching { session.destroyAndDeleteProfile() }
                    }
                }
            }
        }
    }

    private fun returnToBrowserInteractingWithFeedback(
        taskId: Long,
        contract: BoundBrowserLoginContract,
        session: BrowserLoginProfileSession,
        feedbackMessage: String
    ) = synchronized(lock) {
        val current = _state.value as? LoginExecutionState.CapturingCredentials ?: return
        if (activeTaskId == taskId &&
            current.taskId == taskId &&
            activeBrowserProfileSession === session &&
            !session.isDestroyed
        ) {
            activeAsyncJob = null
            _state.value = LoginExecutionState.BrowserInteracting(
                taskId = taskId,
                contract = contract,
                profileName = session.profileName,
                captureFeedbackMessage = feedbackMessage
            )
        }
    }

    private fun launchOAuthTokenExchangeLocked(
        taskId: Long,
        contract: BoundOAuthLoginContract,
        exchange: OAuthCodeExchange
    ) {
        activeAsyncJob = verificationScope.launch {
            runOAuthTokenExchange(taskId, contract, exchange)
        }
    }

    private suspend fun runOAuthTokenExchange(
        taskId: Long,
        contract: BoundOAuthLoginContract,
        exchange: OAuthCodeExchange
    ) {
        val outcome = try {
            oauthTokenExchanger.exchangeAuthorizationCode(
                extensionId = contract.identity.extensionId,
                allowedPermissions = contract.networkPermissions,
                outputs = contract.outputs,
                execution = contract.execution,
                resolvedClientId = contract.resolvedClientId,
                exchange = exchange,
                isTaskAndContractValid = {
                    isTaskStillExchangingToken(taskId) &&
                        isContractStillLive(contract, installedExtensions())
                }
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            OAuthCodeExchangeOutcome.Failed(
                kind = OAuthTokenExchangeFailureKind.NetworkError,
                userMessage = "Token 交换过程中出现异常，请重新发起授权。"
            )
        }

        when (outcome) {
            OAuthCodeExchangeOutcome.Invalidated -> {
                val stillActive = synchronized(lock) { activeTaskId == taskId }
                if (stillActive) {
                    invalidateForExtensionChange(taskId)
                }
            }

            is OAuthCodeExchangeOutcome.Failed -> synchronized(lock) {
                if (!isTaskStillExchangingTokenLocked(taskId)) return@synchronized
                activeAsyncJob = null
                _state.value = LoginExecutionState.OAuthExchangeFailed(
                    taskId = taskId,
                    contract = contract,
                    failureKind = when (outcome.kind) {
                        OAuthTokenExchangeFailureKind.AuthorizationRejected ->
                            OAuthStepFailureKind.TokenExchangeRejected
                        OAuthTokenExchangeFailureKind.NetworkError ->
                            OAuthStepFailureKind.NetworkError
                        OAuthTokenExchangeFailureKind.MalformedResponse ->
                            OAuthStepFailureKind.MalformedResponse
                    },
                    userMessage = outcome.userMessage
                )
            }

            is OAuthCodeExchangeOutcome.Exchanged -> {
                val bindingDraft = buildOAuthBindingDraft(
                    contract = contract,
                    refreshable = outcome.refreshable,
                    issuedAtEpochMillis = outcome.issuedAtEpochMillis,
                    accessTokenExpiresAtEpochMillis = outcome.accessTokenExpiresAtEpochMillis
                )
                synchronized(lock) {
                    if (!isTaskStillExchangingTokenLocked(taskId)) {
                        outcome.stagedSecrets.close()
                        return@synchronized
                    }
                    activeAsyncJob = null
                    clearStagedSecretsLocked()
                    activeStagedSecrets = outcome.stagedSecrets
                    activeOAuthBindingDraft = bindingDraft
                    if (contract.identityVerification == null) {
                        _state.value = LoginExecutionState.AwaitingSaveConfirmation(
                            taskId = taskId,
                            contract = contract,
                            stagedFieldCount = outcome.stagedSecrets.fieldCount
                        )
                    } else {
                        _state.value = LoginExecutionState.VerifyingIdentity(
                            taskId = taskId,
                            contract = contract
                        )
                        launchIdentityVerificationLocked(taskId, contract, outcome.stagedSecrets)
                    }
                }
            }
        }
    }

    private fun buildOAuthBindingDraft(
        contract: BoundOAuthLoginContract,
        refreshable: Boolean,
        issuedAtEpochMillis: Long,
        accessTokenExpiresAtEpochMillis: Long?
    ): OAuthCredentialBindingDraft {
        val outputsById = contract.outputs.associateBy { it.id }
        val mapping = contract.execution.tokenMapping
        val accessField = requireNotNull(outputsById[mapping.accessTokenFieldId]?.field)
        val refreshField = if (contract.execution.supportsRefreshToken) {
            mapping.refreshTokenFieldId?.let { outputsById[it]?.field }
        } else {
            null
        }
        val snapshot = OAuthRefreshContractSnapshot(
            providerExtensionId = contract.identity.extensionId,
            providerInstallationInstanceId = contract.installationInstanceId,
            loginMethodId = contract.identity.loginMethodId,
            realm = contract.realm,
            tokenEndpoint = contract.execution.tokenEndpoint,
            clientId = contract.resolvedClientId,
            accessTokenField = accessField,
            refreshTokenField = refreshField,
            accessTokenPath = mapping.accessTokenPath,
            refreshTokenPath = if (refreshField != null) {
                mapping.refreshTokenPath ?: OAuthTokenOutputMapping.DefaultRefreshTokenPath
            } else {
                null
            },
            expiresInPath = mapping.expiresInPath,
            tokenTypePath = mapping.tokenTypePath,
            acceptedTokenTypes = mapping.acceptedTokenTypes,
            extraTokenParams = contract.execution.extraTokenParams
        )
        return OAuthCredentialBindingDraft(
            contract = snapshot,
            refreshable = refreshable && refreshField != null,
            issuedAtEpochMillis = issuedAtEpochMillis,
            accessTokenExpiresAtEpochMillis = accessTokenExpiresAtEpochMillis
        )
    }

    private fun launchIdentityVerificationLocked(
        taskId: Long,
        contract: BoundLoginContract,
        stagedSecrets: StagedLoginSecrets
    ) {
        activeAsyncJob = verificationScope.launch {
            runIdentityVerification(taskId, contract, stagedSecrets)
        }
    }

    private suspend fun runIdentityVerification(
        taskId: Long,
        contract: BoundLoginContract,
        stagedSecrets: StagedLoginSecrets
    ) {
        val outcome = try {
            identityVerifier.verify(
                contract = contract,
                stagedSecrets = stagedSecrets,
                isTaskAndContractValid = {
                    isTaskStillVerifying(taskId, stagedSecrets) &&
                        isContractStillLive(contract, installedExtensions())
                }
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            IdentityVerificationOutcome.Failed(
                kind = IdentityVerificationFailureKind.NetworkError,
                userMessage = "身份验证过程中出现异常，请稍后重试。"
            )
        }

        when (outcome) {
            IdentityVerificationOutcome.Invalidated -> {
                val stillActiveTask = synchronized(lock) { activeTaskId == taskId }
                if (stillActiveTask) {
                    invalidateForExtensionChange(taskId)
                }
            }

            is IdentityVerificationOutcome.Failed -> synchronized(lock) {
                if (!isTaskStillVerifyingLocked(taskId, stagedSecrets)) return@synchronized
                activeAsyncJob = null
                _state.value = LoginExecutionState.IdentityVerificationFailed(
                    taskId = taskId,
                    contract = contract,
                    failureKind = outcome.kind,
                    userMessage = outcome.userMessage
                )
            }

            is IdentityVerificationOutcome.Verified -> {
                val currentInstalledList = installedExtensions()
                if (!isContractStillLive(contract, currentInstalledList)) {
                    invalidateForExtensionChange(taskId)
                    return
                }
                val stagedFields = stagedSecrets.declaredFields()
                val matchedCandidates = findMatchedAccountCandidates(
                    contract = contract,
                    verifiedIdentity = outcome.identity,
                    stagedFields = stagedFields,
                    installedList = currentInstalledList
                )
                synchronized(lock) {
                    if (!isTaskStillVerifyingLocked(taskId, stagedSecrets)) return@synchronized
                    activeAsyncJob = null
                    _state.value = LoginExecutionState.AwaitingSaveConfirmation(
                        taskId = taskId,
                        contract = contract,
                        stagedFieldCount = stagedSecrets.fieldCount,
                        verifiedIdentity = outcome.identity,
                        matchedAccounts = matchedCandidates
                    )
                }
            }
        }
    }

    private fun findMatchedAccountCandidates(
        contract: BoundLoginContract,
        verifiedIdentity: VerifiedRemoteAccountIdentity,
        stagedFields: Set<NamedSecretField>,
        installedList: List<InstalledExtension>
    ): List<MatchedExistingAccountCandidate> {
        val installedById = installedList.associateBy { it.manifest.id }
        val managedOutputIds = contract.outputs.mapTo(hashSetOf()) { it.id }
        val stagedTypesById = stagedFields.associate { it.id to it.type }
        val excludedRefreshFieldId = (contract as? BoundOAuthLoginContract)
            ?.execution
            ?.takeIf { it.supportsRefreshToken }
            ?.tokenMapping
            ?.refreshTokenFieldId

        return sourceRepository.list()
            .filter { candidate ->
                !candidate.isLegacyUnsupported &&
                    candidate.realm == contract.realm &&
                    candidate.remoteIdentity != null &&
                    candidate.remoteIdentity.remoteAccountId == verifiedIdentity.remoteAccountId
            }
            .map { candidate ->
                val prevExtId = candidate.remoteIdentity?.verifiedByExtensionId
                val sameExtensionOrigin = prevExtId == contract.identity.extensionId
                val prevExtName = prevExtId?.let { installedById[it]?.manifest?.name?.trim() }
                val affected = previewAffectedAuthorizations(
                    source = candidate,
                    managedOutputIds = managedOutputIds,
                    stagedTypesById = stagedTypesById.filterKeys { it != excludedRefreshFieldId },
                    installedById = installedById
                )
                MatchedExistingAccountCandidate(
                    source = candidate,
                    sameExtensionOrigin = sameExtensionOrigin,
                    previousVerifierExtensionName = prevExtName,
                    affectedAuthorizations = affected
                )
            }
            .sortedWith(
                compareByDescending<MatchedExistingAccountCandidate> { it.sameExtensionOrigin }
                    .thenBy { it.source.label.lowercase(Locale.ROOT) }
                    .thenBy { it.source.id }
            )
    }

    private fun previewAffectedAuthorizations(
        source: CredentialSource,
        managedOutputIds: Set<String>,
        stagedTypesById: Map<String, ink.tenqui.flowtone.data.online.credential.NamedSecretType>,
        installedById: Map<String, InstalledExtension>
    ): List<AffectedAccountAuthorizationPreview> {
        val grants = grantRepository?.grantsForCredentialSource(source.id).orEmpty()
        if (grants.isEmpty()) return emptyList()

        val previousOAuthRefreshId = source.oauthBinding?.contract?.refreshTokenField?.id
        val previousOAuthAccessId = source.oauthBinding?.contract?.accessTokenField?.id
        val effectiveManagedIds = buildSet {
            addAll(managedOutputIds)
            previousOAuthAccessId?.let(::add)
            previousOAuthRefreshId?.let(::add)
        }

        val existingReadyUnrelatedTypes = runCatching {
            sourceRepository.namedSecretFields(source.id)
                .filter { status ->
                    status.field.id !in effectiveManagedIds &&
                        status.state == CredentialSecretState.Configured &&
                        !status.oauthRestricted
                }
                .associate { it.field.id to it.field.type }
        }.getOrDefault(emptyMap())

        val projectedReadyTypes = HashMap<String, ink.tenqui.flowtone.data.online.credential.NamedSecretType>(
            existingReadyUnrelatedTypes.size + stagedTypesById.size
        ).apply {
            putAll(existingReadyUnrelatedTypes)
            putAll(stagedTypesById)
        }

        return grants
            .groupBy { it.extensionId }
            .map { (extensionId, extensionGrants) ->
                val installed = installedById[extensionId]
                val evaluations = extensionGrants.map { grant ->
                    grantRepository!!.evaluate(installed, grant.credentialRequestId)
                }
                val authorizationValid = evaluations.all { it.authorizationValid }
                val remainsReady = authorizationValid && installed != null && extensionGrants.all { grant ->
                    val req = installed.descriptor.credentialRequests
                        .firstOrNull { it.id == grant.credentialRequestId }
                        ?: return@all false
                    req.named.fields.all { field ->
                        !field.required || projectedReadyTypes[field.id] == field.type
                    }
                }
                AffectedAccountAuthorizationPreview(
                    extensionId = extensionId,
                    extensionName = installed?.manifest?.name?.trim() ?: extensionId,
                    authorizationValid = authorizationValid,
                    remainsReadyAfterUpdate = remainsReady
                )
            }
            .sortedWith(
                compareBy<AffectedAccountAuthorizationPreview> { it.extensionName.lowercase(Locale.ROOT) }
                    .thenBy { it.extensionId }
            )
    }

    private fun verifySavingTaskAndContractLive(taskId: Long, contract: BoundLoginContract) {
        synchronized(lock) {
            check(activeTaskId == taskId && _state.value is LoginExecutionState.Saving) {
                "登录任务已取消"
            }
        }
        check(isContractStillLive(contract, installedExtensions())) {
            "扩展状态已变化"
        }
    }

    private fun transitionCommitFailure(
        taskId: Long,
        contract: BoundLoginContract,
        isUpdate: Boolean
    ) {
        val extensionStillLive = runCatching {
            isContractStillLive(contract, installedExtensions())
        }.getOrDefault(false)
        synchronized(lock) {
            val wasCancelled = activeTaskId != taskId || _state.value is LoginExecutionState.Cancelled
            activeTaskId = 0L
            cancelAsyncJobLocked()
            cancelOAuthSessionLocked()
            if (!wasCancelled) {
                _state.value = if (!extensionStillLive) {
                    LoginExecutionState.Failed(
                        taskId = taskId,
                        reason = LoginFailureReason.ExtensionChanged,
                        userMessage = "提供此登录方式的扩展已更新、禁用或卸载，未写入任何凭据变更。"
                    )
                } else {
                    LoginExecutionState.Failed(
                        taskId = taskId,
                        reason = LoginFailureReason.StorageFailed,
                        userMessage = if (isUpdate) {
                            "凭据更新失败，原有账户凭据与扩展授权已完整保留，请稍后重试。"
                        } else {
                            "凭据保存失败，未创建半成品账户，请稍后重试。"
                        }
                    )
                }
            }
        }
    }

    private fun isTaskStillExchangingToken(taskId: Long): Boolean =
        synchronized(lock) { isTaskStillExchangingTokenLocked(taskId) }

    private fun isTaskStillExchangingTokenLocked(taskId: Long): Boolean {
        val exchanging = _state.value as? LoginExecutionState.ExchangingToken ?: return false
        return activeTaskId == taskId && exchanging.taskId == taskId
    }

    private fun isTaskStillVerifying(taskId: Long, expectedSecrets: StagedLoginSecrets): Boolean =
        synchronized(lock) { isTaskStillVerifyingLocked(taskId, expectedSecrets) }

    private fun isTaskStillVerifyingLocked(taskId: Long, expectedSecrets: StagedLoginSecrets): Boolean {
        val verifying = _state.value as? LoginExecutionState.VerifyingIdentity ?: return false
        return activeTaskId == taskId &&
            verifying.taskId == taskId &&
            activeStagedSecrets === expectedSecrets &&
            !expectedSecrets.isClosed
    }

    private fun invalidateForExtensionChange(taskId: Long) {
        var sessionToCleanup: BrowserLoginProfileSession? = null
        var scriptSessionToCleanup: ScriptLoginSession? = null
        synchronized(lock) {
            if (activeTaskId != taskId) return@synchronized
            activeTaskId = 0L
            cancelAsyncJobLocked()
            cancelOAuthSessionLocked()
            sessionToCleanup = detachBrowserSessionLocked()
            scriptSessionToCleanup = detachScriptSessionLocked()
            clearStagedSecretsLocked()
            _state.value = LoginExecutionState.Failed(
                taskId = taskId,
                reason = LoginFailureReason.ExtensionChanged,
                userMessage = "提供此登录方式的扩展已更新、禁用或卸载，登录已终止。"
            )
        }
        scriptSessionToCleanup?.close()
        scheduleBrowserSessionTeardown(sessionToCleanup)
    }

    private fun activeContractLocked(): BoundLoginContract? = when (val current = _state.value) {
        is LoginExecutionState.Interacting -> current.contract
        is LoginExecutionState.OAuthReadyToAuthorize -> current.contract
        is LoginExecutionState.AwaitingBrowserCallback -> current.contract
        is LoginExecutionState.ExchangingToken -> current.contract
        is LoginExecutionState.OAuthExchangeFailed -> current.contract
        is LoginExecutionState.BrowserReady -> current.contract
        is LoginExecutionState.BrowserInteracting -> current.contract
        is LoginExecutionState.CapturingCredentials -> current.contract
        is LoginExecutionState.BrowserSessionFailed -> current.contract
        is LoginExecutionState.ScriptStarting -> current.contract
        is LoginExecutionState.ScriptInteracting -> current.contract
        is LoginExecutionState.ScriptSessionFailed -> current.contract
        is LoginExecutionState.VerifyingIdentity -> current.contract
        is LoginExecutionState.IdentityVerificationFailed -> current.contract
        is LoginExecutionState.AwaitingSaveConfirmation -> current.contract
        is LoginExecutionState.Saving -> current.contract
        else -> null
    }

    private fun extractTaskId(state: LoginExecutionState): Long? = when (state) {
        LoginExecutionState.Idle -> null
        is LoginExecutionState.Preparing -> state.taskId
        is LoginExecutionState.Interacting -> state.taskId
        is LoginExecutionState.OAuthReadyToAuthorize -> state.taskId
        is LoginExecutionState.AwaitingBrowserCallback -> state.taskId
        is LoginExecutionState.ExchangingToken -> state.taskId
        is LoginExecutionState.OAuthExchangeFailed -> state.taskId
        is LoginExecutionState.BrowserReady -> state.taskId
        is LoginExecutionState.BrowserInteracting -> state.taskId
        is LoginExecutionState.CapturingCredentials -> state.taskId
        is LoginExecutionState.BrowserSessionFailed -> state.taskId
        is LoginExecutionState.ScriptStarting -> state.taskId
        is LoginExecutionState.ScriptInteracting -> state.taskId
        is LoginExecutionState.ScriptSessionFailed -> state.taskId
        is LoginExecutionState.VerifyingIdentity -> state.taskId
        is LoginExecutionState.IdentityVerificationFailed -> state.taskId
        is LoginExecutionState.AwaitingSaveConfirmation -> state.taskId
        is LoginExecutionState.Saving -> state.taskId
        is LoginExecutionState.Completed -> state.taskId
        is LoginExecutionState.Cancelled -> state.taskId
        is LoginExecutionState.Failed -> state.taskId
    }

    private fun cancelAsyncJobLocked() {
        activeAsyncJob?.cancel()
        activeAsyncJob = null
    }

    private fun cancelOAuthSessionLocked() {
        val sessionId = activeOAuthSessionId
        activeOAuthSessionId = null
        if (sessionId != null) {
            oauthCoordinator.cancel(sessionId)
        }
    }

    private fun detachBrowserSessionLocked(): BrowserLoginProfileSession? {
        val session = activeBrowserProfileSession
        activeBrowserProfileSession = null
        return session
    }

    private fun detachScriptSessionLocked(): ScriptLoginSession? {
        val session = activeScriptSession
        activeScriptSession = null
        return session
    }

    private fun scheduleBrowserSessionTeardown(session: BrowserLoginProfileSession?) {
        if (session == null || session.isDestroyed) return
        verificationScope.launch {
            withContext(NonCancellable) {
                runCatching { session.destroyAndDeleteProfile() }
            }
        }
    }

    private fun clearStagedSecretsLocked() {
        activeStagedSecrets?.close()
        activeStagedSecrets = null
        activeOAuthBindingDraft = null
    }

    private sealed interface ContractResolution {
        data class Resolved(val contract: BoundLoginContract) : ContractResolution
        data class MissingConfiguration(val userMessage: String) : ContractResolution
        data object BrowserMultiProfileUnsupported : ContractResolution
        data object ScriptSandboxUnsupported : ContractResolution
        data object Unavailable : ContractResolution
    }

    private fun resolveValidContract(
        methodIdentity: ExtensionLoginMethodIdentity,
        expectedInstanceId: String?,
        installedList: List<InstalledExtension>
    ): ContractResolution {
        val installed = installedList.firstOrNull { it.manifest.id == methodIdentity.extensionId }
            ?: return ContractResolution.Unavailable
        if (!isExtensionEnabled(installed)) return ContractResolution.Unavailable
        val instanceId = installed.installationInstanceId?.takeIf(String::isNotBlank)
            ?: return ContractResolution.Unavailable
        if (expectedInstanceId != null && expectedInstanceId != instanceId) {
            return ContractResolution.Unavailable
        }
        val declaration = findValidExecutableDeclaration(installed, methodIdentity.loginMethodId)
            ?: return ContractResolution.Unavailable
        val execution = declaration.execution ?: return ContractResolution.Unavailable
        if (execution is ExtensionLoginExecutionSpec.Browser &&
            browserProfileManager?.isMultiProfileSupported() != true
        ) {
            return ContractResolution.BrowserMultiProfileUnsupported
        }
        if (execution is ExtensionLoginExecutionSpec.Script &&
            (scriptSessionFactory == null || !isScriptSandboxSupported())
        ) {
            return ContractResolution.ScriptSandboxUnsupported
        }

        val normalizedRealm = CredentialRealm.normalize(declaration.realm)
        val multiProfileSupported = browserProfileManager?.isMultiProfileSupported() == true
        val scriptSupported = scriptSessionFactory != null && isScriptSandboxSupported()
        val aggregatedPlatform = ExtensionLoginMethodCatalog
            .aggregatePlatforms(
                installedExtensions = installedList,
                browserMultiProfileSupported = multiProfileSupported,
                scriptSandboxSupported = scriptSupported
            )
            .firstOrNull { it.realm == normalizedRealm }
        val aggregatedMethod = aggregatedPlatform?.methods?.firstOrNull {
            it.identity == methodIdentity
        }
        val extensionName = installed.manifest.name.trim()
        val extensionAuthor = installed.manifest.author.trim().ifEmpty { extensionName }
        val platformName = aggregatedPlatform?.platformName ?: declaration.platformName.trim()
        val displayTitle = aggregatedMethod?.displayTitle ?: declaration.label.trim()
        val methodLabel = declaration.label.trim()
        val methodDescription = declaration.description?.trim()?.takeIf(String::isNotEmpty)

        return when (execution) {
            is ExtensionLoginExecutionSpec.Manual -> ContractResolution.Resolved(
                BoundManualLoginContract(
                    identity = methodIdentity,
                    installationInstanceId = instanceId,
                    extensionVersion = installed.manifest.version,
                    realm = normalizedRealm,
                    platformName = platformName,
                    displayTitle = displayTitle,
                    methodLabel = methodLabel,
                    methodDescription = methodDescription,
                    extensionName = extensionName,
                    extensionAuthor = extensionAuthor,
                    networkPermissions = installed.descriptor.networkPermissions,
                    outputs = declaration.outputs,
                    identityVerification = declaration.identityVerification,
                    execution = execution
                )
            )
            is ExtensionLoginExecutionSpec.OAuthPkce -> {
                val resolvedClientIdResult = resolveOAuthClientId(
                    installed = installed,
                    source = execution.clientId,
                    configStore = configStore
                )
                val error = resolvedClientIdResult.exceptionOrNull()
                if (error is OAuthClientIdNotConfiguredException) {
                    ContractResolution.MissingConfiguration(
                        userMessage = "请先在「$extensionName」扩展设置中填写「${error.fieldLabel}」，再使用此 OAuth 登录方式。"
                    )
                } else {
                    val resolvedClientId = resolvedClientIdResult.getOrNull()
                        ?: return ContractResolution.Unavailable
                    ContractResolution.Resolved(
                        BoundOAuthLoginContract(
                            identity = methodIdentity,
                            installationInstanceId = instanceId,
                            extensionVersion = installed.manifest.version,
                            realm = normalizedRealm,
                            platformName = platformName,
                            displayTitle = displayTitle,
                            methodLabel = methodLabel,
                            methodDescription = methodDescription,
                            extensionName = extensionName,
                            extensionAuthor = extensionAuthor,
                            networkPermissions = installed.descriptor.networkPermissions,
                            outputs = declaration.outputs,
                            identityVerification = declaration.identityVerification,
                            execution = execution,
                            resolvedClientId = resolvedClientId
                        )
                    )
                }
            }
            is ExtensionLoginExecutionSpec.Browser -> ContractResolution.Resolved(
                BoundBrowserLoginContract(
                    identity = methodIdentity,
                    installationInstanceId = instanceId,
                    extensionVersion = installed.manifest.version,
                    realm = normalizedRealm,
                    platformName = platformName,
                    displayTitle = displayTitle,
                    methodLabel = methodLabel,
                    methodDescription = methodDescription,
                    extensionName = extensionName,
                    extensionAuthor = extensionAuthor,
                    networkPermissions = installed.descriptor.networkPermissions,
                    outputs = declaration.outputs,
                    identityVerification = declaration.identityVerification,
                    execution = execution
                )
            )
            is ExtensionLoginExecutionSpec.Script -> ContractResolution.Resolved(
                BoundScriptLoginContract(
                    identity = methodIdentity,
                    installationInstanceId = instanceId,
                    extensionVersion = installed.manifest.version,
                    realm = normalizedRealm,
                    platformName = platformName,
                    displayTitle = displayTitle,
                    methodLabel = methodLabel,
                    methodDescription = methodDescription,
                    extensionName = extensionName,
                    extensionAuthor = extensionAuthor,
                    networkPermissions = installed.descriptor.networkPermissions,
                    outputs = declaration.outputs,
                    identityVerification = declaration.identityVerification,
                    execution = execution
                )
            )
        }
    }

    private fun isContractStillLive(
        contract: BoundLoginContract,
        installedList: List<InstalledExtension>
    ): Boolean {
        val installed = installedList.firstOrNull { it.manifest.id == contract.identity.extensionId }
            ?: return false
        if (!isExtensionEnabled(installed)) return false
        if (installed.installationInstanceId != contract.installationInstanceId ||
            installed.manifest.version != contract.extensionVersion ||
            installed.descriptor.networkPermissions != contract.networkPermissions
        ) {
            return false
        }
        val currentDeclaration = findValidExecutableDeclaration(installed, contract.identity.loginMethodId)
            ?: return false
        val baseMatches = CredentialRealm.normalize(currentDeclaration.realm) == contract.realm &&
            currentDeclaration.outputs == contract.outputs &&
            currentDeclaration.identityVerification == contract.identityVerification &&
            currentDeclaration.execution == contract.execution
        if (!baseMatches) return false

        return when (contract) {
            is BoundManualLoginContract -> true
            is BoundOAuthLoginContract -> {
                val liveClientId = resolveOAuthClientId(
                    installed = installed,
                    source = contract.execution.clientId,
                    configStore = configStore
                ).getOrNull()
                liveClientId == contract.resolvedClientId
            }
            is BoundBrowserLoginContract ->
                browserProfileManager?.isMultiProfileSupported() == true
            is BoundScriptLoginContract ->
                scriptSessionFactory != null && isScriptSandboxSupported()
        }
    }

    private fun findValidExecutableDeclaration(
        installed: InstalledExtension,
        loginMethodId: String
    ): ExtensionLoginMethodDeclaration? {
        val declaration = installed.descriptor.loginMethods.firstOrNull { it.id == loginMethodId }
            ?: return null
        if (!declaration.isExecutableInCurrentHost(
                networkPermissions = installed.descriptor.networkPermissions,
                configurationSchema = installed.descriptor.configurationSchema,
                browserMultiProfileSupported = true,
                scriptSandboxSupported = true
            )
        ) {
            return null
        }
        return declaration
    }
}
