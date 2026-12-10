package ink.tenqui.flowtone.data.online.login

import ink.tenqui.flowtone.data.online.credential.CredentialRealm
import ink.tenqui.flowtone.data.online.credential.CredentialSource
import ink.tenqui.flowtone.data.online.credential.CredentialSourceInput
import ink.tenqui.flowtone.data.online.credential.CredentialSourceRepository
import ink.tenqui.flowtone.data.online.credential.CredentialSourceValidator
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginExecutionSpec
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodCatalog
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodDeclaration
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodIdentity
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodValidator
import ink.tenqui.flowtone.data.online.credential.LoginMethodOutputField
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
    val outputs: List<LoginMethodOutputField>,
    val execution: ExtensionLoginExecutionSpec.Manual
) {
    override fun toString(): String =
        "BoundManualLoginContract(extensionId=${identity.extensionId}, methodId=${identity.loginMethodId})"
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

    data class AwaitingSaveConfirmation(
        val taskId: Long,
        val contract: BoundManualLoginContract,
        val stagedFieldCount: Int,
        val validationError: String? = null
    ) : LoginExecutionState

    data class Saving(
        val taskId: Long,
        val contract: BoundManualLoginContract
    ) : LoginExecutionState

    data class Completed(
        val taskId: Long,
        val contract: BoundManualLoginContract,
        val savedAccount: CredentialSource
    ) : LoginExecutionState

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
 * - 扩展卸载、更新或安装实例变化时立即终止关联任务并清零暂存数据；
 * - 提交保存时通过锁与单次票据阻止重复提交、取消后提交或扩展重装竞态。
 */
internal class LoginExecutionCoordinator(
    private val sourceRepository: CredentialSourceRepository,
    private val installedExtensions: () -> List<InstalledExtension>,
    private val onAccountContextChanged: () -> Unit
) : AutoCloseable {
    private val lock = Any()
    private var nextTaskId = 1L
    private var activeTaskId = 0L
    private var activeStagedSecrets: StagedLoginSecrets? = null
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
                    userMessage = "所选登录方式当前不可用，提供该能力的扩展可能已变更或卸载。"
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
     * 提交手动凭据输入并在 Host 本地完成契约解析。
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
                        clearStagedSecretsLocked()
                        activeStagedSecrets = extraction.secrets
                        _state.value = LoginExecutionState.AwaitingSaveConfirmation(
                            taskId = taskId,
                            contract = contract,
                            stagedFieldCount = extraction.secrets.fieldCount
                        )
                        true
                    }
                }
            }
        } finally {
            rawInputs.values.forEach { it.fill('\u0000') }
        }
    }

    fun returnToInputEditing(taskId: Long): Boolean = synchronized(lock) {
        val current = _state.value as? LoginExecutionState.AwaitingSaveConfirmation
        if (current == null || current.taskId != taskId || activeTaskId != taskId) {
            return false
        }
        clearStagedSecretsLocked()
        _state.value = LoginExecutionState.Interacting(
            taskId = taskId,
            contract = current.contract
        )
        true
    }

    /**
     * 确认账户名称并保存为全新账户（本阶段不覆盖已有账户，不自动创建任何 CredentialGrant）。
     */
    fun confirmSaveNewAccount(
        taskId: Long,
        accountLabel: String
    ): Result<CredentialSource> {
        val trimmedLabel = accountLabel.trim()
        val claimed: Pair<BoundManualLoginContract, StagedLoginSecrets> = synchronized(lock) {
            val current = _state.value as? LoginExecutionState.AwaitingSaveConfirmation
                ?: return Result.failure(IllegalStateException("当前任务不处于待确认保存状态"))
            if (current.taskId != taskId || activeTaskId != taskId) {
                return Result.failure(IllegalStateException("登录任务已失效或已取消"))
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
            // 单次认领并切入 Saving，阻止并发重复提交创建多个账户。
            activeStagedSecrets = null
            _state.value = LoginExecutionState.Saving(
                taskId = taskId,
                contract = current.contract
            )
            current.contract to staged
        }

        val (contract, stagedSecrets) = claimed
        return try {
            val createdSource = stagedSecrets.consumeForPersistence { secretCharsByField ->
                sourceRepository.createAccountWithNamedSecrets(
                    extensionId = contract.identity.extensionId,
                    input = CredentialSourceInput(
                        label = trimmedLabel,
                        realm = contract.realm
                    ),
                    secrets = secretCharsByField,
                    verifyBeforeCommit = {
                        synchronized(lock) {
                            check(activeTaskId == taskId && _state.value is LoginExecutionState.Saving) {
                                "登录任务已取消"
                            }
                        }
                        check(isContractStillLive(contract, installedExtensions())) {
                            "扩展状态已变化"
                        }
                    }
                )
            }
            synchronized(lock) {
                activeTaskId = 0L
                _state.value = LoginExecutionState.Completed(
                    taskId = taskId,
                    contract = contract,
                    savedAccount = createdSource
                )
            }
            onAccountContextChanged()
            Result.success(createdSource)
        } catch (error: Throwable) {
            val extensionStillLive = runCatching {
                isContractStillLive(contract, installedExtensions())
            }.getOrDefault(false)
            synchronized(lock) {
                val wasCancelled = activeTaskId != taskId || _state.value is LoginExecutionState.Cancelled
                activeTaskId = 0L
                if (!wasCancelled) {
                    _state.value = if (!extensionStillLive) {
                        LoginExecutionState.Failed(
                            taskId = taskId,
                            reason = LoginFailureReason.ExtensionChanged,
                            userMessage = "提供此登录方式的扩展已更新或卸载，未保存任何凭据。"
                        )
                    } else {
                        LoginExecutionState.Failed(
                            taskId = taskId,
                            reason = LoginFailureReason.StorageFailed,
                            userMessage = "凭据保存失败，未创建半成品账户，请稍后重试。"
                        )
                    }
                }
            }
            Result.failure(IllegalStateException("登录凭据保存未完成"))
        } finally {
            stagedSecrets.close()
        }
    }

    fun cancel(taskId: Long? = null): Boolean = synchronized(lock) {
        if (activeTaskId == 0L) return false
        if (taskId != null && activeTaskId != taskId) return false
        val cancelledId = activeTaskId
        activeTaskId = 0L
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
            clearStagedSecretsLocked()
            _state.value = LoginExecutionState.Idle
        }
    }

    /** 扩展安装、更新、卸载或运行时重载时同步核查活跃登录任务，失效任务立即终止并清零暂存数据。 */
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
            clearStagedSecretsLocked()
            _state.value = LoginExecutionState.Cancelled(
                taskId = taskId,
                reason = LoginCancelReason.ExtensionUninstalledOrChanged
            )
        }
    }

    override fun close() = synchronized(lock) {
        activeTaskId = 0L
        clearStagedSecretsLocked()
        _state.value = LoginExecutionState.Idle
    }

    private fun invalidateForExtensionChange(taskId: Long) = synchronized(lock) {
        if (activeTaskId != taskId) return
        activeTaskId = 0L
        clearStagedSecretsLocked()
        _state.value = LoginExecutionState.Failed(
            taskId = taskId,
            reason = LoginFailureReason.ExtensionChanged,
            userMessage = "提供此登录方式的扩展已更新、卸载或不可用，登录已终止。"
        )
    }

    private fun activeContractLocked(): BoundManualLoginContract? = when (val current = _state.value) {
        is LoginExecutionState.Interacting -> current.contract
        is LoginExecutionState.AwaitingSaveConfirmation -> current.contract
        is LoginExecutionState.Saving -> current.contract
        else -> null
    }

    private fun extractTaskId(state: LoginExecutionState): Long? = when (state) {
        LoginExecutionState.Idle -> null
        is LoginExecutionState.Preparing -> state.taskId
        is LoginExecutionState.Interacting -> state.taskId
        is LoginExecutionState.AwaitingSaveConfirmation -> state.taskId
        is LoginExecutionState.Saving -> state.taskId
        is LoginExecutionState.Completed -> state.taskId
        is LoginExecutionState.Cancelled -> state.taskId
        is LoginExecutionState.Failed -> state.taskId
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
            outputs = declaration.outputs,
            execution = manualSpec
        )
    }

    private fun isContractStillLive(
        contract: BoundManualLoginContract,
        installedList: List<InstalledExtension>
    ): Boolean {
        val installed = installedList.firstOrNull { it.manifest.id == contract.identity.extensionId }
            ?: return false
        if (installed.installationInstanceId != contract.installationInstanceId ||
            installed.manifest.version != contract.extensionVersion
        ) {
            return false
        }
        val currentDeclaration = findValidManualDeclaration(installed, contract.identity.loginMethodId)
            ?: return false
        return CredentialRealm.normalize(currentDeclaration.realm) == contract.realm &&
            currentDeclaration.outputs == contract.outputs &&
            currentDeclaration.execution == contract.execution
    }

    private fun findValidManualDeclaration(
        installed: InstalledExtension,
        loginMethodId: String
    ): ExtensionLoginMethodDeclaration? {
        val declaration = installed.descriptor.loginMethods.firstOrNull { it.id == loginMethodId }
            ?: return null
        if (ExtensionLoginMethodValidator.validate(listOf(declaration)).isNotEmpty()) {
            return null
        }
        return declaration.takeIf { it.isExecutableInCurrentHost }
    }
}
