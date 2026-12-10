package ink.tenqui.flowtone.data.online.login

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
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodValidator
import ink.tenqui.flowtone.data.online.credential.LoginIdentityVerificationSpec
import ink.tenqui.flowtone.data.online.credential.LoginMethodOutputField
import ink.tenqui.flowtone.data.online.credential.NamedSecretField
import ink.tenqui.flowtone.data.online.credential.VerifiedRemoteAccountIdentity
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 锁定于单次登录任务启动时刻的契约快照。
 * 不向普通用户界面直接渲染 realm / installationInstanceId / outputs 内部字段名。
 */
internal data class BoundManualLoginContract(
    val identity: ExtensionLoginMethodIdentity,
    val installationInstanceId: String,
    val extensionVersion: String,
    val realm: String,
    val platformName: String,
    val displayTitle: String,
    val methodLabel: String,
    val methodDescription: String?,
    val extensionName: String,
    val extensionAuthor: String,
    val networkPermissions: Set<NetworkOriginPermission>,
    val outputs: List<LoginMethodOutputField>,
    val identityVerification: LoginIdentityVerificationSpec?,
    val execution: ExtensionLoginExecutionSpec.Manual
) {
    override fun toString(): String =
        "BoundManualLoginContract(extensionId=${identity.extensionId}, methodId=${identity.loginMethodId})"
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
    ExtensionChanged,
    StorageFailed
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

    data class VerifyingIdentity(
        val taskId: Long,
        val contract: BoundManualLoginContract
    ) : LoginExecutionState

    data class IdentityVerificationFailed(
        val taskId: Long,
        val contract: BoundManualLoginContract,
        val failureKind: IdentityVerificationFailureKind,
        val userMessage: String
    ) : LoginExecutionState

    data class AwaitingSaveConfirmation(
        val taskId: Long,
        val contract: BoundManualLoginContract,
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
        val contract: BoundManualLoginContract
    ) : LoginExecutionState

    data class Completed(
        val taskId: Long,
        val contract: BoundManualLoginContract,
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
 * - 暂存凭据仅存于私有非序列化槽位，从不暴露至 StateFlow UI 状态、日志或 JS 环境；
 * - 支持声明式 HTTP 远程账户身份核验、失败重试、同平台远程账户候选匹配与原子凭据更新；
 * - 扩展卸载、更新、禁用或安装实例变化时立即终止关联任务、取消在途验证请求并清零暂存数据。
 */
internal class LoginExecutionCoordinator(
    private val sourceRepository: CredentialSourceRepository,
    private val installedExtensions: () -> List<InstalledExtension>,
    private val onAccountContextChanged: () -> Unit,
    private val grantRepository: CredentialGrantRepository? = null,
    private val identityVerifier: StagedLoginIdentityVerifier = StagedLoginIdentityVerifier(),
    private val isExtensionEnabled: (InstalledExtension) -> Boolean = { !it.installationInstanceId.isNullOrBlank() },
    verificationDispatcher: CoroutineDispatcher = Dispatchers.IO
) : AutoCloseable {
    private val lock = Any()
    private val verificationScope = CoroutineScope(SupervisorJob() + verificationDispatcher)
    private var nextTaskId = 1L
    private var activeTaskId = 0L
    private var activeStagedSecrets: StagedLoginSecrets? = null
    private var activeVerificationJob: Job? = null
    private val _state = MutableStateFlow<LoginExecutionState>(LoginExecutionState.Idle)
    val state: StateFlow<LoginExecutionState> = _state.asStateFlow()

    val hasStagedSecretsInMemory: Boolean
        get() = synchronized(lock) { activeStagedSecrets?.isClosed == false }

    fun startLogin(
        methodIdentity: ExtensionLoginMethodIdentity,
        expectedInstanceId: String? = null
    ): Long {
        val currentInstalledList = installedExtensions()
        return synchronized(lock) {
            cancelVerificationJobLocked()
            clearStagedSecretsLocked()
            val taskId = nextTaskId++
            activeTaskId = taskId
            _state.value = LoginExecutionState.Preparing(taskId, methodIdentity)

            val resolved = resolveValidManualContract(
                methodIdentity = methodIdentity,
                expectedInstanceId = expectedInstanceId,
                installedList = currentInstalledList
            )
            if (resolved == null) {
                activeTaskId = 0L
                _state.value = LoginExecutionState.Failed(
                    taskId = taskId,
                    reason = LoginFailureReason.MethodUnavailable,
                    userMessage = "所选登录方式当前不可用，提供该能力的扩展可能已变更、禁用或卸载。"
                )
            } else {
                _state.value = LoginExecutionState.Interacting(
                    taskId = taskId,
                    contract = resolved
                )
            }
            taskId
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
                        cancelVerificationJobLocked()
                        clearStagedSecretsLocked()
                        activeStagedSecrets = extraction.secrets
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
        val contract: BoundManualLoginContract = synchronized(lock) {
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
            cancelVerificationJobLocked()
            _state.value = LoginExecutionState.VerifyingIdentity(
                taskId = taskId,
                contract = current.contract
            )
            launchIdentityVerificationLocked(taskId, current.contract, staged)
            true
        }
    }

    fun returnToInputEditing(taskId: Long): Boolean = synchronized(lock) {
        val contract = when (val current = _state.value) {
            is LoginExecutionState.AwaitingSaveConfirmation ->
                current.contract.takeIf { current.taskId == taskId }
            is LoginExecutionState.IdentityVerificationFailed ->
                current.contract.takeIf { current.taskId == taskId }
            else -> null
        } ?: return false
        if (activeTaskId != taskId) return false
        cancelVerificationJobLocked()
        clearStagedSecretsLocked()
        _state.value = LoginExecutionState.Interacting(
            taskId = taskId,
            contract = contract
        )
        true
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
            val contract: BoundManualLoginContract,
            val stagedSecrets: StagedLoginSecrets,
            val verifiedIdentity: VerifiedRemoteAccountIdentity?
        )

        val claimed: ClaimedNewSave = synchronized(lock) {
            val current = _state.value as? LoginExecutionState.AwaitingSaveConfirmation
                ?: return Result.failure(IllegalStateException("当前任务不处于待确认保存状态"))
            if (current.taskId != taskId || activeTaskId != taskId) {
                return Result.failure(IllegalStateException("登录任务已失效或已取消"))
            }
            // 若登录契约声明了身份验证，绝不允许在缺少 verifiedIdentity 的情况下保存成功。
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
                _state.value = LoginExecutionState.Failed(
                    taskId = taskId,
                    reason = LoginFailureReason.StorageFailed,
                    userMessage = "暂存凭据已失效，请重新输入。"
                )
                return Result.failure(IllegalStateException("暂存凭据已失效"))
            }
            activeStagedSecrets = null
            _state.value = LoginExecutionState.Saving(
                taskId = taskId,
                contract = current.contract
            )
            ClaimedNewSave(current.contract, staged, current.verifiedIdentity)
        }

        val (contract, stagedSecrets, verifiedIdentity) = claimed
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
            val contract: BoundManualLoginContract,
            val stagedSecrets: StagedLoginSecrets,
            val verifiedIdentity: VerifiedRemoteAccountIdentity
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
                _state.value = LoginExecutionState.Failed(
                    taskId = taskId,
                    reason = LoginFailureReason.StorageFailed,
                    userMessage = "暂存凭据已失效，请重新输入。"
                )
                return Result.failure(IllegalStateException("暂存凭据已失效"))
            }
            activeStagedSecrets = null
            _state.value = LoginExecutionState.Saving(
                taskId = taskId,
                contract = current.contract
            )
            ClaimedUpdate(current.contract, staged, verified)
        }

        val (contract, stagedSecrets, verifiedIdentity) = claimed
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

    fun cancel(taskId: Long? = null): Boolean = synchronized(lock) {
        if (activeTaskId == 0L) return false
        if (taskId != null && activeTaskId != taskId) return false
        val cancelledId = activeTaskId
        activeTaskId = 0L
        cancelVerificationJobLocked()
        clearStagedSecretsLocked()
        _state.value = LoginExecutionState.Cancelled(
            taskId = cancelledId,
            reason = LoginCancelReason.UserCancelled
        )
        true
    }

    fun resetToIdleIfTerminal(taskId: Long? = null) = synchronized(lock) {
        val current = _state.value
        val matchesTask = taskId == null || extractTaskId(current) == taskId
        val isTerminal = current is LoginExecutionState.Completed ||
            current is LoginExecutionState.Cancelled ||
            current is LoginExecutionState.Failed
        if (isTerminal && matchesTask && activeTaskId == 0L) {
            cancelVerificationJobLocked()
            clearStagedSecretsLocked()
            _state.value = LoginExecutionState.Idle
        }
    }

    /** 扩展安装、更新、禁用、卸载或运行时重载时同步核查活跃登录任务，失效任务立即终止并清零暂存数据。 */
    fun onInstalledExtensionsChanged(currentInstalled: List<InstalledExtension>) {
        val activeContract: Pair<Long, BoundManualLoginContract> = synchronized(lock) {
            val contract = activeContractLocked() ?: return
            activeTaskId to contract
        }
        if (!isContractStillLive(activeContract.second, currentInstalled)) {
            invalidateForExtensionChange(activeContract.first)
        }
    }

    fun onExtensionRemoved(extensionId: String) = synchronized(lock) {
        val contract = activeContractLocked() ?: return
        if (contract.identity.extensionId == extensionId) {
            val taskId = activeTaskId
            activeTaskId = 0L
            cancelVerificationJobLocked()
            clearStagedSecretsLocked()
            _state.value = LoginExecutionState.Cancelled(
                taskId = taskId,
                reason = LoginCancelReason.ExtensionUninstalledOrChanged
            )
        }
    }

    override fun close() {
        synchronized(lock) {
            activeTaskId = 0L
            cancelVerificationJobLocked()
            clearStagedSecretsLocked()
            _state.value = LoginExecutionState.Idle
        }
        verificationScope.cancel()
    }

    private fun launchIdentityVerificationLocked(
        taskId: Long,
        contract: BoundManualLoginContract,
        stagedSecrets: StagedLoginSecrets
    ) {
        activeVerificationJob = verificationScope.launch {
            runIdentityVerification(taskId, contract, stagedSecrets)
        }
    }

    private suspend fun runIdentityVerification(
        taskId: Long,
        contract: BoundManualLoginContract,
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
                activeVerificationJob = null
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
                    activeVerificationJob = null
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
        contract: BoundManualLoginContract,
        verifiedIdentity: VerifiedRemoteAccountIdentity,
        stagedFields: Set<NamedSecretField>,
        installedList: List<InstalledExtension>
    ): List<MatchedExistingAccountCandidate> {
        val installedById = installedList.associateBy { it.manifest.id }
        val managedOutputIds = contract.outputs.mapTo(hashSetOf()) { it.id }
        val stagedTypesById = stagedFields.associate { it.id to it.type }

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
                    stagedTypesById = stagedTypesById,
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

        val existingReadyUnrelatedTypes = runCatching {
            sourceRepository.namedSecretFields(source.id)
                .filter { status ->
                    status.field.id !in managedOutputIds &&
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

    private fun verifySavingTaskAndContractLive(taskId: Long, contract: BoundManualLoginContract) {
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
        contract: BoundManualLoginContract,
        isUpdate: Boolean
    ) {
        val extensionStillLive = runCatching {
            isContractStillLive(contract, installedExtensions())
        }.getOrDefault(false)
        synchronized(lock) {
            val wasCancelled = activeTaskId != taskId || _state.value is LoginExecutionState.Cancelled
            activeTaskId = 0L
            cancelVerificationJobLocked()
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

    private fun isTaskStillVerifying(taskId: Long, expectedSecrets: StagedLoginSecrets): Boolean =
        synchronized(lock) { isTaskStillVerifyingLocked(taskId, expectedSecrets) }

    private fun isTaskStillVerifyingLocked(taskId: Long, expectedSecrets: StagedLoginSecrets): Boolean {
        val verifying = _state.value as? LoginExecutionState.VerifyingIdentity ?: return false
        return activeTaskId == taskId &&
            verifying.taskId == taskId &&
            activeStagedSecrets === expectedSecrets &&
            !expectedSecrets.isClosed
    }

    private fun invalidateForExtensionChange(taskId: Long) = synchronized(lock) {
        if (activeTaskId != taskId) return
        activeTaskId = 0L
        cancelVerificationJobLocked()
        clearStagedSecretsLocked()
        _state.value = LoginExecutionState.Failed(
            taskId = taskId,
            reason = LoginFailureReason.ExtensionChanged,
            userMessage = "提供此登录方式的扩展已更新、禁用或卸载，登录已终止。"
        )
    }

    private fun activeContractLocked(): BoundManualLoginContract? = when (val current = _state.value) {
        is LoginExecutionState.Interacting -> current.contract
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
        is LoginExecutionState.VerifyingIdentity -> state.taskId
        is LoginExecutionState.IdentityVerificationFailed -> state.taskId
        is LoginExecutionState.AwaitingSaveConfirmation -> state.taskId
        is LoginExecutionState.Saving -> state.taskId
        is LoginExecutionState.Completed -> state.taskId
        is LoginExecutionState.Cancelled -> state.taskId
        is LoginExecutionState.Failed -> state.taskId
    }

    private fun cancelVerificationJobLocked() {
        activeVerificationJob?.cancel()
        activeVerificationJob = null
    }

    private fun clearStagedSecretsLocked() {
        activeStagedSecrets?.close()
        activeStagedSecrets = null
    }

    private fun resolveValidManualContract(
        methodIdentity: ExtensionLoginMethodIdentity,
        expectedInstanceId: String?,
        installedList: List<InstalledExtension>
    ): BoundManualLoginContract? {
        val installed = installedList.firstOrNull { it.manifest.id == methodIdentity.extensionId }
            ?: return null
        if (!isExtensionEnabled(installed)) return null
        val instanceId = installed.installationInstanceId?.takeIf(String::isNotBlank)
            ?: return null
        if (expectedInstanceId != null && expectedInstanceId != instanceId) {
            return null
        }
        val declaration = findValidManualDeclaration(installed, methodIdentity.loginMethodId)
            ?: return null
        val manualSpec = declaration.execution as? ExtensionLoginExecutionSpec.Manual
            ?: return null
        val normalizedRealm = CredentialRealm.normalize(declaration.realm)
        val aggregatedPlatform = ExtensionLoginMethodCatalog
            .aggregatePlatforms(installedList)
            .firstOrNull { it.realm == normalizedRealm }
        val aggregatedMethod = aggregatedPlatform?.methods?.firstOrNull {
            it.identity == methodIdentity
        }
        val extensionName = installed.manifest.name.trim()
        val extensionAuthor = installed.manifest.author.trim().ifEmpty { extensionName }
        return BoundManualLoginContract(
            identity = methodIdentity,
            installationInstanceId = instanceId,
            extensionVersion = installed.manifest.version,
            realm = normalizedRealm,
            platformName = aggregatedPlatform?.platformName ?: declaration.platformName.trim(),
            displayTitle = aggregatedMethod?.displayTitle ?: declaration.label.trim(),
            methodLabel = declaration.label.trim(),
            methodDescription = declaration.description?.trim()?.takeIf(String::isNotEmpty),
            extensionName = extensionName,
            extensionAuthor = extensionAuthor,
            networkPermissions = installed.descriptor.networkPermissions,
            outputs = declaration.outputs,
            identityVerification = declaration.identityVerification,
            execution = manualSpec
        )
    }

    private fun isContractStillLive(
        contract: BoundManualLoginContract,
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
        val currentDeclaration = findValidManualDeclaration(installed, contract.identity.loginMethodId)
            ?: return false
        return CredentialRealm.normalize(currentDeclaration.realm) == contract.realm &&
            currentDeclaration.outputs == contract.outputs &&
            currentDeclaration.identityVerification == contract.identityVerification &&
            currentDeclaration.execution == contract.execution
    }

    private fun findValidManualDeclaration(
        installed: InstalledExtension,
        loginMethodId: String
    ): ExtensionLoginMethodDeclaration? {
        val declaration = installed.descriptor.loginMethods.firstOrNull { it.id == loginMethodId }
            ?: return null
        if (!declaration.isExecutableInCurrentHost(installed.descriptor.networkPermissions)) {
            return null
        }
        return declaration
    }
}
