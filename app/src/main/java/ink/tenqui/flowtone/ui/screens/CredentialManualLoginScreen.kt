package ink.tenqui.flowtone.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import ink.tenqui.flowtone.app.ExtensionDiscardChangesConfirmation
import ink.tenqui.flowtone.data.online.ExtensionManager
import ink.tenqui.flowtone.data.online.credential.CredentialGrantRepository
import ink.tenqui.flowtone.data.online.credential.CredentialSourceRepository
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodIdentity
import ink.tenqui.flowtone.data.online.credential.ManualLoginInputMapping
import ink.tenqui.flowtone.data.online.login.BoundBrowserLoginContract
import ink.tenqui.flowtone.data.online.login.BoundLoginContract
import ink.tenqui.flowtone.data.online.login.BoundManualLoginContract
import ink.tenqui.flowtone.data.online.login.BoundOAuthLoginContract
import ink.tenqui.flowtone.data.online.login.BoundScriptLoginContract
import ink.tenqui.flowtone.data.online.login.BrowserSessionFailureKind
import ink.tenqui.flowtone.data.online.login.LoginCancelReason
import ink.tenqui.flowtone.data.online.login.LoginExecutionState
import ink.tenqui.flowtone.data.online.oauth.AndroidOAuthBrowserLauncher
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.ui.components.OptionGroup
import ink.tenqui.flowtone.ui.components.PageTransitionScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ManualLoginInputPresentation(
    val inputKey: String,
    val label: String,
    val requirementLabel: String,
    val description: String?,
    val placeholder: String?,
    val secret: Boolean
)

internal fun buildManualLoginInputPresentations(
    contract: BoundLoginContract
): List<ManualLoginInputPresentation> {
    if (contract !is BoundManualLoginContract) return emptyList()
    val outputsById = contract.outputs.associateBy { it.id }
    return contract.execution.inputs.map { input ->
        val isRequired = when (val mapping = input.mapping) {
            is ManualLoginInputMapping.Direct ->
                outputsById[mapping.outputFieldId]?.required == true
            is ManualLoginInputMapping.CookieHeader ->
                mapping.cookieMappings.any { outputsById[it.outputFieldId]?.required == true }
        }
        ManualLoginInputPresentation(
            inputKey = input.id,
            label = input.label,
            requirementLabel = if (isRequired) "必填" else "选填",
            description = input.description,
            placeholder = input.placeholder,
            secret = input.secret
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CredentialManualLoginScreen(
    methodIdentity: ExtensionLoginMethodIdentity,
    fallbackMethodTitle: String,
    pageScope: PageTransitionScope,
    onBack: () -> Unit,
    onFinish: () -> Unit,
    onOpenAccountDetail: (String) -> Unit,
    onOpenExtensionCredentialGrants: (InstalledExtension) -> Unit,
    onBackActionChange: ((() -> Unit)?) -> Unit,
    onDiscardChangesConfirmationChange: (ExtensionDiscardChangesConfirmation?) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val extensionManager = remember(context) { ExtensionManager.get(context) }
    val coordinator = remember(extensionManager) { extensionManager.loginExecutionCoordinator }
    val sourceRepository = remember(context) { CredentialSourceRepository.from(context) }
    val grantRepository = remember(context) { CredentialGrantRepository.from(context) }
    val runtimeState by extensionManager.runtimeState.collectAsState()
    val executionState by coordinator.state.collectAsState()

    val hostActivity = remember(context) { context.findManualLoginActivity() }
    val windowFlag = remember(hostActivity) { CredentialSecretWindowFlag() }

    var currentTaskId by remember(methodIdentity) { mutableLongStateOf(0L) }
    var submittingInputs by remember(methodIdentity) { mutableStateOf(false) }
    var dispatchingScriptAction by remember(methodIdentity) { mutableStateOf(false) }
    var savingAccount by remember(methodIdentity) { mutableStateOf(false) }
    var exitingByUserCancel by remember(methodIdentity) { mutableStateOf(false) }
    var retainedHeader by remember(methodIdentity) { mutableStateOf<ManualLoginHeaderPresentation?>(null) }
    var retainedSaveForm by remember(methodIdentity) {
        mutableStateOf<LoginExecutionState.AwaitingSaveConfirmation?>(null)
    }
    var eligibleItems by remember(methodIdentity) { mutableStateOf<List<LoginEligibleExtensionItem>>(emptyList()) }

    // 敏感输入缓冲仅驻留于当前 Composable 内存周期，禁止使用 rememberSaveable / Bundle / SavedStateHandle。
    val inputStates = remember(currentTaskId) { mutableMapOf<String, TextFieldState>() }
    val secretVisibility = remember(currentTaskId) { mutableStateMapOf<String, Boolean>() }
    var accountNameDraft by remember(currentTaskId) { mutableStateOf("") }
    var saveModeSelection by remember(currentTaskId) {
        mutableStateOf<LoginSaveModeSelection>(LoginSaveModeSelection.SaveAsNew)
    }
    var initializedConfirmationForTask by remember(currentTaskId) { mutableStateOf(false) }

    fun fieldStateFor(inputKey: String): TextFieldState =
        inputStates.getOrPut(inputKey) { TextFieldState() }

    fun scrubDraftInputs() {
        inputStates.values.forEach { state ->
            state.edit { replace(0, length, "") }
        }
        secretVisibility.clear()
        accountNameDraft = ""
        initializedConfirmationForTask = false
    }

    LaunchedEffect(methodIdentity) {
        exitingByUserCancel = false
        currentTaskId = coordinator.attachOrStartLogin(methodIdentity)
    }

    val stateForCurrentTask = executionState.takeIf { extractStateTaskId(it) == currentTaskId }
    val activeScriptInteracting = stateForCurrentTask as? LoginExecutionState.ScriptInteracting
    val scriptFormDraft = remember(
        activeScriptInteracting?.taskId ?: 0L,
        activeScriptInteracting?.document?.revision ?: 0
    ) {
        activeScriptInteracting?.let { interacting ->
            ScriptLoginFormDraftState(
                taskId = interacting.taskId,
                document = interacting.document
            )
        }
    }
    DisposableEffect(scriptFormDraft) {
        onDispose {
            // 文档 revision 更新、任务切换或离开脚本交互状态时立即擦除上一版本密码与验证码缓冲。
            scriptFormDraft?.scrubAllInputs()
        }
    }

    val activeContract = when (val state = stateForCurrentTask) {
        is LoginExecutionState.Interacting -> state.contract
        is LoginExecutionState.OAuthReadyToAuthorize -> state.contract
        is LoginExecutionState.AwaitingBrowserCallback -> state.contract
        is LoginExecutionState.ExchangingToken -> state.contract
        is LoginExecutionState.OAuthExchangeFailed -> state.contract
        is LoginExecutionState.BrowserReady -> state.contract
        is LoginExecutionState.BrowserInteracting -> state.contract
        is LoginExecutionState.CapturingCredentials -> state.contract
        is LoginExecutionState.BrowserSessionFailed -> state.contract
        is LoginExecutionState.ScriptStarting -> state.contract
        is LoginExecutionState.ScriptInteracting -> state.contract
        is LoginExecutionState.ScriptSessionFailed -> state.contract
        is LoginExecutionState.VerifyingIdentity -> state.contract
        is LoginExecutionState.IdentityVerificationFailed -> state.contract
        is LoginExecutionState.AwaitingSaveConfirmation -> state.contract
        is LoginExecutionState.Saving -> state.contract
        is LoginExecutionState.Completed -> state.contract
        else -> null
    }
    LaunchedEffect(activeContract) {
        if (activeContract != null) {
            retainedHeader = buildManualLoginHeaderPresentation(activeContract)
        }
    }

    val awaitingConfirmation = stateForCurrentTask as? LoginExecutionState.AwaitingSaveConfirmation
    LaunchedEffect(awaitingConfirmation) {
        if (awaitingConfirmation != null) {
            retainedSaveForm = awaitingConfirmation
            if (!initializedConfirmationForTask) {
                saveModeSelection = defaultLoginSaveModeSelection(awaitingConfirmation.matchedAccounts)
                if (accountNameDraft.isBlank()) {
                    accountNameDraft = awaitingConfirmation.verifiedIdentity?.displayName.orEmpty()
                }
                initializedConfirmationForTask = true
            }
        }
    }

    val completedAccount = (stateForCurrentTask as? LoginExecutionState.Completed)?.savedAccount
    LaunchedEffect(completedAccount?.id, runtimeState.generation, runtimeState.accountContextGeneration) {
        val saved = completedAccount
        eligibleItems = if (saved == null) {
            emptyList()
        } else {
            withContext(Dispatchers.IO) {
                buildLoginEligibleExtensionItems(
                    savedAccount = saved,
                    installedExtensions = extensionManager.installedExtensions(),
                    sourceRepository = sourceRepository,
                    grantRepository = grantRepository
                )
            }
        }
    }

    val latestTaskId by rememberUpdatedState(currentTaskId)
    val latestScriptDraft by rememberUpdatedState(scriptFormDraft)
    DisposableEffect(lifecycleOwner, hostActivity?.window, windowFlag, methodIdentity) {
        hostActivity?.window?.let(windowFlag::show)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                windowFlag.retainUntilForeground(lifecycleOwner.lifecycle)
                secretVisibility.clear()
                latestScriptDraft?.hideAllRevealedSecrets()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            val changingConfigurations = hostActivity?.isChangingConfigurations == true
            scrubDraftInputs()
            latestScriptDraft?.scrubAllInputs()
            val taskId = latestTaskId
            if (taskId != 0L && !changingConfigurations) {
                coordinator.cancel(taskId)
                coordinator.resetToIdleIfTerminal(taskId)
            }
            windowFlag.hide()
        }
    }

    fun cancelNowAndNavigateBack() {
        exitingByUserCancel = true
        scrubDraftInputs()
        scriptFormDraft?.scrubAllInputs()
        if (currentTaskId != 0L) {
            coordinator.cancel(currentTaskId)
        }
        onDiscardChangesConfirmationChange(null)
        onBack()
    }

    val hasAnyTypedInput = inputStates.values.any { it.text.isNotEmpty() } ||
        accountNameDraft.isNotBlank() ||
        scriptFormDraft?.hasAnyUserModifiedInput() == true

    fun requestBack() {
        if (savingAccount || submittingInputs || stateForCurrentTask is LoginExecutionState.Saving) {
            return
        }
        when (stateForCurrentTask) {
            is LoginExecutionState.Completed -> {
                onDiscardChangesConfirmationChange(null)
                onFinish()
            }
            is LoginExecutionState.OAuthReadyToAuthorize,
            is LoginExecutionState.OAuthExchangeFailed,
            is LoginExecutionState.ExchangingToken,
            is LoginExecutionState.BrowserReady,
            is LoginExecutionState.BrowserSessionFailed,
            is LoginExecutionState.ScriptStarting,
            is LoginExecutionState.ScriptSessionFailed,
            is LoginExecutionState.VerifyingIdentity -> {
                cancelNowAndNavigateBack()
            }
            is LoginExecutionState.ScriptInteracting -> {
                val activeScript = stateForCurrentTask
                val requiresConfirm = hasAnyTypedInput ||
                    activeScript.isSubmittingEvent ||
                    dispatchingScriptAction ||
                    activeScript.document.revision > 1
                if (!requiresConfirm) {
                    cancelNowAndNavigateBack()
                } else {
                    onDiscardChangesConfirmationChange(
                        ExtensionDiscardChangesConfirmation(
                            title = "取消脚本登录？",
                            message = "退出后将立即销毁当前一次性登录沙盒并清除已填写的输入，不会创建或修改任何账户。",
                            keepLabel = "继续登录",
                            discardLabel = "取消登录",
                            onKeepEditing = { onDiscardChangesConfirmationChange(null) },
                            onDiscard = ::cancelNowAndNavigateBack
                        )
                    )
                }
            }
            is LoginExecutionState.BrowserInteracting,
            is LoginExecutionState.CapturingCredentials -> {
                onDiscardChangesConfirmationChange(
                    ExtensionDiscardChangesConfirmation(
                        title = "取消网页登录？",
                        message = "退出后将立即销毁当前独立临时网页会话并清理浏览数据，不会保存任何账户凭据。",
                        keepLabel = "继续登录",
                        discardLabel = "取消登录",
                        onKeepEditing = { onDiscardChangesConfirmationChange(null) },
                        onDiscard = ::cancelNowAndNavigateBack
                    )
                )
            }
            is LoginExecutionState.AwaitingBrowserCallback -> {
                onDiscardChangesConfirmationChange(
                    ExtensionDiscardChangesConfirmation(
                        title = "取消等待授权？",
                        message = "当前浏览器授权会话将立即失效，后续回调将被拒绝且不会保存任何账户。",
                        keepLabel = "继续等待",
                        discardLabel = "取消登录",
                        onKeepEditing = { onDiscardChangesConfirmationChange(null) },
                        onDiscard = ::cancelNowAndNavigateBack
                    )
                )
            }
            is LoginExecutionState.IdentityVerificationFailed,
            is LoginExecutionState.AwaitingSaveConfirmation -> {
                onDiscardChangesConfirmationChange(
                    ExtensionDiscardChangesConfirmation(
                        title = "取消登录？",
                        message = "当前尚未保存的凭据将被清除，不会创建或修改任何账户。",
                        onKeepEditing = { onDiscardChangesConfirmationChange(null) },
                        onDiscard = ::cancelNowAndNavigateBack
                    )
                )
            }
            is LoginExecutionState.Interacting -> {
                if (!hasAnyTypedInput) {
                    cancelNowAndNavigateBack()
                } else {
                    onDiscardChangesConfirmationChange(
                        ExtensionDiscardChangesConfirmation(
                            title = "放弃未保存的输入？",
                            message = "已填写的凭据内容将被立即清除，不会写入任何账户。",
                            onKeepEditing = { onDiscardChangesConfirmationChange(null) },
                            onDiscard = ::cancelNowAndNavigateBack
                        )
                    )
                }
            }
            else -> {
                scrubDraftInputs()
                if (currentTaskId != 0L) {
                    coordinator.resetToIdleIfTerminal(currentTaskId)
                }
                onDiscardChangesConfirmationChange(null)
                onBack()
            }
        }
    }

    val currentBackActionChange by rememberUpdatedState(onBackActionChange)
    val currentConfirmationChange by rememberUpdatedState(onDiscardChangesConfirmationChange)
    DisposableEffect(stateForCurrentTask, hasAnyTypedInput, savingAccount, submittingInputs) {
        currentBackActionChange(::requestBack)
        onDispose {
            currentBackActionChange(null)
            currentConfirmationChange(null)
        }
    }
    BackHandler(onBack = ::requestBack)

    fun submitInputs(contract: BoundManualLoginContract) {
        if (submittingInputs || currentTaskId == 0L) return
        val taskId = currentTaskId
        val charMap = LinkedHashMap<String, CharArray>(contract.execution.inputs.size)
        for (input in contract.execution.inputs) {
            val textSeq = fieldStateFor(input.id).text
            charMap[input.id] = CharArray(textSeq.length) { index -> textSeq[index] }
        }
        secretVisibility.clear()
        submittingInputs = true
        scope.launch {
            val accepted = try {
                withContext(Dispatchers.Default) {
                    coordinator.submitManualInputs(taskId, charMap)
                }
            } finally {
                charMap.values.forEach { it.fill('\u0000') }
                submittingInputs = false
            }
            if (accepted) {
                initializedConfirmationForTask = false
                inputStates.values.forEach { state ->
                    state.edit { replace(0, length, "") }
                }
            }
        }
    }

    fun launchOAuthBrowser() {
        if (currentTaskId == 0L) return
        initializedConfirmationForTask = false
        coordinator.beginOAuthBrowserAuthorization(currentTaskId) { authorizationUrl ->
            AndroidOAuthBrowserLauncher.launchAuthorizationUrl(hostActivity ?: context, authorizationUrl)
        }
    }

    fun openBrowserLoginSession() {
        if (currentTaskId == 0L) return
        initializedConfirmationForTask = false
        coordinator.beginBrowserInteraction(currentTaskId)
    }

    fun restartScriptLoginSession() {
        if (currentTaskId == 0L) return
        initializedConfirmationForTask = false
        scriptFormDraft?.scrubAllInputs()
        coordinator.returnToInputEditing(currentTaskId)
    }

    fun submitScriptAction(actionId: String) {
        val activeInteracting = stateForCurrentTask as? LoginExecutionState.ScriptInteracting ?: return
        val draft = scriptFormDraft ?: return
        if (dispatchingScriptAction || activeInteracting.isSubmittingEvent || currentTaskId == 0L) return
        when (
            val prep = draft.prepareActionSubmission(
                expectedTaskId = activeInteracting.taskId,
                expectedRevision = activeInteracting.document.revision,
                actionId = actionId
            )
        ) {
            ScriptFormActionPreparation.RejectedStaleContext,
            is ScriptFormActionPreparation.BlockedByLocalValidation -> return
            is ScriptFormActionPreparation.ReadyToSubmit -> {
                val taskId = activeInteracting.taskId
                dispatchingScriptAction = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            coordinator.submitScriptUserEvent(
                                taskId = taskId,
                                documentRevision = prep.documentRevision,
                                actionId = prep.actionId,
                                rawValues = prep.rawValues
                            )
                        }
                    } finally {
                        prep.rawValues.values.forEach { it.fill('\u0000') }
                        dispatchingScriptAction = false
                    }
                }
            }
        }
    }

    fun confirmCommitAction() {
        if (savingAccount || currentTaskId == 0L) return
        val taskId = currentTaskId
        val mode = saveModeSelection
        val draftName = accountNameDraft
        savingAccount = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    when (mode) {
                        is LoginSaveModeSelection.UpdateExisting ->
                            coordinator.confirmUpdateExistingAccount(taskId, mode.sourceId)
                        LoginSaveModeSelection.SaveAsNew ->
                            coordinator.confirmSaveNewAccount(taskId, draftName)
                    }
                }
            } finally {
                savingAccount = false
            }
        }
    }

    Column(modifier = modifier.fillMaxSize().imePadding()) {
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(start = 20.dp, top = 16.dp, end = 20.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            when (val current = stateForCurrentTask) {
                null,
                is LoginExecutionState.Preparing -> {
                    item(key = "preparing") {
                        OptionGroup(
                            title = fallbackMethodTitle,
                            modifier = pageScope.elementModifier(0, 1)
                        ) {
                            Text(
                                "正在准备登录方式…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 8.dp)
                            )
                        }
                    }
                }

                is LoginExecutionState.Interacting -> {
                    val header = buildManualLoginHeaderPresentation(current.contract)
                    val inputs = buildManualLoginInputPresentations(current.contract)
                    item(key = "header") {
                        CredentialLoginHeaderCard(
                            header = header,
                            modifier = pageScope.elementModifier(0, 2)
                        )
                    }
                    item(key = "inputs") {
                        ManualLoginInputFormGroup(
                            inputs = inputs,
                            fieldStateFor = ::fieldStateFor,
                            secretVisibility = secretVisibility,
                            errorInputId = current.errorInputId,
                            validationError = current.validationError,
                            submittingInputs = submittingInputs,
                            modifier = pageScope.elementModifier(1, 2)
                        )
                    }
                }

                is LoginExecutionState.OAuthReadyToAuthorize -> {
                    val header = buildManualLoginHeaderPresentation(current.contract)
                    val preAuth = buildOAuthPreAuthorizePresentation(current.contract)
                    item(key = "header") {
                        CredentialLoginHeaderCard(
                            header = header,
                            modifier = pageScope.elementModifier(0, 2)
                        )
                    }
                    item(key = "oauth-pre-auth") {
                        CredentialOAuthPreAuthorizeCard(
                            presentation = preAuth,
                            modifier = pageScope.elementModifier(1, 2)
                        )
                    }
                }

                is LoginExecutionState.AwaitingBrowserCallback -> {
                    val header = buildManualLoginHeaderPresentation(current.contract)
                    item(key = "header") {
                        CredentialLoginHeaderCard(
                            header = header,
                            modifier = pageScope.elementModifier(0, 2)
                        )
                    }
                    item(key = "oauth-awaiting") {
                        CredentialOAuthAwaitingCallbackCard(
                            platformName = header.platformName,
                            onReopenBrowser = ::launchOAuthBrowser,
                            modifier = pageScope.elementModifier(1, 2)
                        )
                    }
                }

                is LoginExecutionState.ExchangingToken -> {
                    val header = buildManualLoginHeaderPresentation(current.contract)
                    item(key = "header") {
                        CredentialLoginHeaderCard(
                            header = header,
                            modifier = pageScope.elementModifier(0, 2)
                        )
                    }
                    item(key = "oauth-exchanging") {
                        CredentialOAuthExchangingTokenCard(
                            platformName = header.platformName,
                            modifier = pageScope.elementModifier(1, 2)
                        )
                    }
                }

                is LoginExecutionState.OAuthExchangeFailed -> {
                    val header = buildManualLoginHeaderPresentation(current.contract)
                    item(key = "header") {
                        CredentialLoginHeaderCard(
                            header = header,
                            modifier = pageScope.elementModifier(0, 2)
                        )
                    }
                    item(key = "oauth-failed") {
                        CredentialOAuthExchangeFailedCard(
                            failureKind = current.failureKind,
                            userMessage = current.userMessage,
                            onReopenBrowser = ::launchOAuthBrowser,
                            modifier = pageScope.elementModifier(1, 2)
                        )
                    }
                }

                is LoginExecutionState.BrowserReady -> {
                    val header = buildManualLoginHeaderPresentation(current.contract)
                    val preLogin = buildBrowserPreLoginPresentation(current.contract)
                    item(key = "header") {
                        CredentialLoginHeaderCard(
                            header = header,
                            modifier = pageScope.elementModifier(0, 2)
                        )
                    }
                    item(key = "browser-pre-login") {
                        CredentialBrowserPreLoginCard(
                            presentation = preLogin,
                            modifier = pageScope.elementModifier(1, 2)
                        )
                    }
                }

                is LoginExecutionState.BrowserInteracting,
                is LoginExecutionState.CapturingCredentials -> {
                    val contract = (current as? LoginExecutionState.BrowserInteracting)?.contract
                        ?: (current as LoginExecutionState.CapturingCredentials).contract
                    val header = buildManualLoginHeaderPresentation(contract)
                    item(key = "header") {
                        CredentialLoginHeaderCard(
                            header = header,
                            modifier = pageScope.elementModifier(0, 2)
                        )
                    }
                    item(key = "browser-active-hint") {
                        OptionGroup(
                            title = "正在进行网页登录",
                            modifier = pageScope.elementModifier(1, 2)
                        ) {
                            Text(
                                text = "独立临时网页登录会话运行中，请在网页窗口内完成平台登录并点击“完成登录”。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                is LoginExecutionState.BrowserSessionFailed -> {
                    val header = buildManualLoginHeaderPresentation(current.contract)
                    item(key = "header") {
                        CredentialLoginHeaderCard(
                            header = header,
                            modifier = pageScope.elementModifier(0, 2)
                        )
                    }
                    item(key = "browser-session-failed") {
                        CredentialBrowserSessionFailedCard(
                            failureKind = current.failureKind,
                            userMessage = current.userMessage,
                            onReopenSession = ::openBrowserLoginSession,
                            modifier = pageScope.elementModifier(1, 2)
                        )
                    }
                }

                is LoginExecutionState.ScriptStarting,
                is LoginExecutionState.ScriptInteracting,
                is LoginExecutionState.ScriptSessionFailed -> {
                    val contract = when (current) {
                        is LoginExecutionState.ScriptStarting -> current.contract
                        is LoginExecutionState.ScriptInteracting -> current.contract
                        else -> (current as LoginExecutionState.ScriptSessionFailed).contract
                    }
                    val header = buildManualLoginHeaderPresentation(contract)
                    credentialScriptLoginItems(
                        pageScope = pageScope,
                        state = current,
                        header = header,
                        draftState = scriptFormDraft,
                        isDispatchingAction = dispatchingScriptAction,
                        onTriggerAction = ::submitScriptAction,
                        onRetrySession = ::restartScriptLoginSession
                    )
                }

                is LoginExecutionState.VerifyingIdentity -> {
                    val header = buildManualLoginHeaderPresentation(current.contract)
                    item(key = "header") {
                        CredentialLoginHeaderCard(
                            header = header,
                            modifier = pageScope.elementModifier(0, 2)
                        )
                    }
                    item(key = "verifying") {
                        CredentialIdentityVerifyingCard(
                            platformName = header.platformName,
                            modifier = pageScope.elementModifier(1, 2)
                        )
                    }
                }

                is LoginExecutionState.IdentityVerificationFailed -> {
                    val header = buildManualLoginHeaderPresentation(current.contract)
                    val isOAuthContract = current.contract is BoundOAuthLoginContract
                    val isBrowserContract = current.contract is BoundBrowserLoginContract
                    val isScriptContract = current.contract is BoundScriptLoginContract
                    item(key = "header") {
                        CredentialLoginHeaderCard(
                            header = header,
                            modifier = pageScope.elementModifier(0, 2)
                        )
                    }
                    item(key = "verify-failed") {
                        CredentialIdentityVerificationFailedCard(
                            failureKind = current.failureKind,
                            userMessage = current.userMessage,
                            returnActionLabel = when {
                                isOAuthContract -> "重新打开浏览器"
                                isBrowserContract -> "重新开启网页登录"
                                isScriptContract -> "重新启动登录"
                                else -> "重新录入凭据"
                            },
                            onRetryVerification = {
                                if (currentTaskId != 0L) {
                                    coordinator.retryIdentityVerification(currentTaskId)
                                }
                            },
                            onReturnToEditing = {
                                if (currentTaskId != 0L) {
                                    initializedConfirmationForTask = false
                                    when {
                                        isOAuthContract -> launchOAuthBrowser()
                                        isBrowserContract -> openBrowserLoginSession()
                                        isScriptContract -> restartScriptLoginSession()
                                        else -> coordinator.returnToInputEditing(currentTaskId)
                                    }
                                }
                            },
                            modifier = pageScope.elementModifier(1, 2)
                        )
                    }
                }

                is LoginExecutionState.AwaitingSaveConfirmation,
                is LoginExecutionState.Saving -> {
                    val formState = (current as? LoginExecutionState.AwaitingSaveConfirmation)
                        ?: retainedSaveForm
                    val contract = (current as? LoginExecutionState.AwaitingSaveConfirmation)?.contract
                        ?: (current as LoginExecutionState.Saving).contract
                    val isOAuthContract = contract is BoundOAuthLoginContract
                    val isBrowserContract = contract is BoundBrowserLoginContract
                    val isScriptContract = contract is BoundScriptLoginContract
                    val isBusy = savingAccount || current is LoginExecutionState.Saving
                    val header = buildManualLoginHeaderPresentation(contract)
                    val candidates = buildMatchedAccountCandidatePresentations(
                        contract = contract,
                        matchedAccounts = formState?.matchedAccounts.orEmpty()
                    )
                    credentialLoginSaveConfirmationItems(
                        pageScope = pageScope,
                        header = header,
                        verifiedIdentity = formState?.verifiedIdentity,
                        candidatePresentations = candidates,
                        saveModeSelection = saveModeSelection,
                        onSaveModeChange = { saveModeSelection = it },
                        accountNameDraft = accountNameDraft,
                        onAccountNameChange = { accountNameDraft = it },
                        validationError = (current as? LoginExecutionState.AwaitingSaveConfirmation)?.validationError,
                        isBusy = isBusy,
                        returnActionLabel = when {
                            isOAuthContract -> "重新发起授权"
                            isBrowserContract -> "重新网页登录"
                            isScriptContract -> "重新启动登录"
                            else -> "重新录入凭据"
                        },
                        onReturnToInputEditing = {
                            if (currentTaskId != 0L) {
                                initializedConfirmationForTask = false
                                coordinator.returnToInputEditing(currentTaskId)
                            }
                        }
                    )
                }

                is LoginExecutionState.Completed -> {
                    val completion = buildManualLoginCompletionPresentation(
                        contract = current.contract,
                        savedAccount = current.savedAccount,
                        outcomeKind = current.outcomeKind
                    )
                    credentialLoginCompletedItems(
                        pageScope = pageScope,
                        completion = completion,
                        savedAccountId = current.savedAccount.id,
                        eligibleExtensionItems = eligibleItems,
                        onOpenAccountDetail = onOpenAccountDetail,
                        onOpenExtensionCredentialGrants = onOpenExtensionCredentialGrants
                    )
                }

                is LoginExecutionState.Cancelled -> {
                    val snapshotHeader = retainedHeader
                    if (exitingByUserCancel && snapshotHeader != null) {
                        item(key = "exiting-header") {
                            CredentialLoginHeaderCard(
                                header = snapshotHeader,
                                modifier = pageScope.elementModifier(0, 1)
                            )
                        }
                    } else {
                        item(key = "cancelled") {
                            OptionGroup(
                                title = fallbackMethodTitle,
                                modifier = pageScope.elementModifier(0, 1)
                            ) {
                                val message = when (current.reason) {
                                    LoginCancelReason.ExtensionUninstalledOrChanged ->
                                        "提供此登录方式的扩展已卸载或状态已变更，登录已取消，未写入任何账户。"
                                    LoginCancelReason.ReplacedByNewTask ->
                                        "当前登录任务已被新的登录操作替代，未写入任何账户。"
                                    LoginCancelReason.UserCancelled ->
                                        "已取消本次登录，未保存任何凭据。"
                                }
                                Text(
                                    text = message,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = 8.dp)
                                )
                            }
                        }
                    }
                }

                is LoginExecutionState.Failed -> {
                    item(key = "failed") {
                        OptionGroup(
                            title = fallbackMethodTitle,
                            modifier = pageScope.elementModifier(0, 1)
                        ) {
                            Text(
                                text = current.userMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(vertical = 8.dp)
                            )
                        }
                    }
                }

                LoginExecutionState.Idle -> Unit
            }
        }

        when (val current = stateForCurrentTask) {
            is LoginExecutionState.Interacting -> {
                CredentialLoginBottomBar {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(
                            onClick = ::cancelNowAndNavigateBack,
                            enabled = !submittingInputs,
                            modifier = Modifier.weight(1f).heightIn(min = 50.dp)
                        ) {
                            Text("取消")
                        }
                        Button(
                            onClick = { submitInputs(current.contract) },
                            enabled = !submittingInputs,
                            modifier = Modifier.weight(1.4f).heightIn(min = 50.dp)
                        ) {
                            Text(if (submittingInputs) "正在校验…" else "下一步")
                        }
                    }
                }
            }

            is LoginExecutionState.OAuthReadyToAuthorize -> {
                CredentialLoginBottomBar {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(
                            onClick = ::cancelNowAndNavigateBack,
                            modifier = Modifier.weight(1f).heightIn(min = 50.dp)
                        ) {
                            Text("取消")
                        }
                        Button(
                            onClick = ::launchOAuthBrowser,
                            modifier = Modifier.weight(1.4f).heightIn(min = 50.dp)
                        ) {
                            Text("打开浏览器授权")
                        }
                    }
                }
            }

            is LoginExecutionState.BrowserReady -> {
                CredentialLoginBottomBar {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(
                            onClick = ::cancelNowAndNavigateBack,
                            enabled = !current.isOpeningSession,
                            modifier = Modifier.weight(1f).heightIn(min = 50.dp)
                        ) {
                            Text("取消")
                        }
                        Button(
                            onClick = ::openBrowserLoginSession,
                            enabled = !current.isOpeningSession,
                            modifier = Modifier.weight(1.4f).heightIn(min = 50.dp)
                        ) {
                            Text(if (current.isOpeningSession) "正在创建会话…" else "进入网页登录")
                        }
                    }
                }
            }

            is LoginExecutionState.AwaitingBrowserCallback,
            is LoginExecutionState.OAuthExchangeFailed,
            is LoginExecutionState.ExchangingToken,
            is LoginExecutionState.BrowserSessionFailed,
            is LoginExecutionState.ScriptStarting,
            is LoginExecutionState.ScriptInteracting,
            is LoginExecutionState.ScriptSessionFailed,
            is LoginExecutionState.VerifyingIdentity,
            is LoginExecutionState.IdentityVerificationFailed -> {
                CredentialLoginBottomBar {
                    OutlinedButton(
                        onClick = ::cancelNowAndNavigateBack,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)
                    ) {
                        Text("取消登录")
                    }
                }
            }

            is LoginExecutionState.AwaitingSaveConfirmation,
            is LoginExecutionState.Saving -> {
                val isBusy = savingAccount || current is LoginExecutionState.Saving
                val isUpdatingExisting = saveModeSelection is LoginSaveModeSelection.UpdateExisting
                CredentialLoginBottomBar {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(
                            onClick = ::cancelNowAndNavigateBack,
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f).heightIn(min = 50.dp)
                        ) {
                            Text("取消")
                        }
                        Button(
                            onClick = ::confirmCommitAction,
                            enabled = !isBusy,
                            modifier = Modifier.weight(1.4f).heightIn(min = 50.dp)
                        ) {
                            Text(
                                when {
                                    isBusy && isUpdatingExisting -> "正在更新…"
                                    isBusy -> "正在保存…"
                                    isUpdatingExisting -> "更新账户凭据"
                                    else -> "保存新账户"
                                }
                            )
                        }
                    }
                }
            }

            is LoginExecutionState.Completed -> {
                CredentialLoginBottomBar {
                    Button(
                        onClick = onFinish,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                    ) {
                        Text("完成")
                    }
                }
            }

            is LoginExecutionState.Cancelled -> {
                if (!exitingByUserCancel) {
                    CredentialLoginBottomBar {
                        Button(
                            onClick = ::requestBack,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        ) {
                            Text("返回")
                        }
                    }
                }
            }

            is LoginExecutionState.Failed -> {
                CredentialLoginBottomBar {
                    Button(
                        onClick = ::requestBack,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                    ) {
                        Text("返回")
                    }
                }
            }

            null,
            LoginExecutionState.Idle,
            is LoginExecutionState.Preparing,
            is LoginExecutionState.BrowserInteracting,
            is LoginExecutionState.CapturingCredentials -> Unit
        }
    }

    val browserOverlayParams: QuintupleBrowserOverlay? = when (val active = stateForCurrentTask) {
        is LoginExecutionState.BrowserInteracting -> QuintupleBrowserOverlay(
            taskId = active.taskId,
            profileName = active.profileName,
            contract = active.contract,
            feedback = active.captureFeedbackMessage,
            isCapturing = false
        )
        is LoginExecutionState.CapturingCredentials -> QuintupleBrowserOverlay(
            taskId = active.taskId,
            profileName = active.profileName,
            contract = active.contract,
            feedback = null,
            isCapturing = true
        )
        else -> null
    }
    if (browserOverlayParams != null) {
        val activeSession = remember(browserOverlayParams.taskId, browserOverlayParams.profileName, executionState) {
            coordinator.activeBrowserSessionForTask(browserOverlayParams.taskId)
        }
        CredentialBrowserFullScreenOverlay(
            taskId = browserOverlayParams.taskId,
            profileName = browserOverlayParams.profileName,
            contract = browserOverlayParams.contract,
            profileSession = activeSession,
            hostActivity = hostActivity,
            isCapturingCredentials = browserOverlayParams.isCapturing,
            captureFeedbackMessage = browserOverlayParams.feedback,
            onClearCaptureFeedback = { coordinator.clearBrowserCaptureFeedback(browserOverlayParams.taskId) },
            onCompleteCapture = { coordinator.completeBrowserCredentialCapture(browserOverlayParams.taskId) },
            onConfirmCancel = ::cancelNowAndNavigateBack,
            onRenderProcessGone = { coordinator.onBrowserRenderProcessGone(browserOverlayParams.taskId) },
            onUnrecoverableSessionError = { reason ->
                coordinator.onBrowserFatalSessionError(
                    taskId = browserOverlayParams.taskId,
                    failureKind = BrowserSessionFailureKind.UnrecoverableLoadError,
                    userMessage = reason
                )
            }
        )
    }
}

private data class QuintupleBrowserOverlay(
    val taskId: Long,
    val profileName: String,
    val contract: BoundBrowserLoginContract,
    val feedback: String?,
    val isCapturing: Boolean
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ManualLoginInputFormGroup(
    inputs: List<ManualLoginInputPresentation>,
    fieldStateFor: (String) -> TextFieldState,
    secretVisibility: MutableMap<String, Boolean>,
    errorInputId: String?,
    validationError: String?,
    submittingInputs: Boolean,
    modifier: Modifier = Modifier
) {
    OptionGroup(
        title = "录入凭据",
        modifier = modifier
    ) {
        inputs.forEachIndexed { index, input ->
            key(input.inputKey) {
                val fieldState = fieldStateFor(input.inputKey)
                val isFieldError = errorInputId == input.inputKey && validationError != null
                val visible = secretVisibility[input.inputKey] == true
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = if (index == 0) 4.dp else 14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = input.label,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = input.requirementLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (input.requirementLabel == "必填") {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                    input.description?.let { desc ->
                        Text(
                            text = desc,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 3.dp)
                        )
                    }
                    if (input.secret) {
                        OutlinedSecureTextField(
                            state = fieldState,
                            label = { Text(input.label) },
                            placeholder = input.placeholder?.let { hint ->
                                { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            },
                            textObfuscationMode = if (visible) {
                                TextObfuscationMode.Visible
                            } else {
                                TextObfuscationMode.Hidden
                            },
                            trailingIcon = {
                                TextButton(
                                    onClick = { secretVisibility[input.inputKey] = !visible },
                                    enabled = !submittingInputs
                                ) {
                                    Text(if (visible) "隐藏" else "显示")
                                }
                            },
                            isError = isFieldError,
                            supportingText = if (isFieldError) {
                                { Text(validationError.orEmpty()) }
                            } else {
                                null
                            },
                            enabled = !submittingInputs,
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        )
                    } else {
                        OutlinedTextField(
                            state = fieldState,
                            label = { Text(input.label) },
                            placeholder = input.placeholder?.let { hint ->
                                { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            },
                            lineLimits = TextFieldLineLimits.MultiLine(
                                minHeightInLines = 1,
                                maxHeightInLines = 4
                            ),
                            isError = isFieldError,
                            supportingText = if (isFieldError) {
                                { Text(validationError.orEmpty()) }
                            } else {
                                null
                            },
                            enabled = !submittingInputs,
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        )
                    }
                }
            }
        }
        if (validationError != null && errorInputId == null) {
            Text(
                text = validationError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 10.dp)
            )
        }
    }
}

private fun extractStateTaskId(state: LoginExecutionState): Long? = when (state) {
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

private tailrec fun Context.findManualLoginActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findManualLoginActivity()
    else -> null
}
