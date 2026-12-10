package ink.tenqui.flowtone.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import ink.tenqui.flowtone.data.online.credential.CredentialSource
import ink.tenqui.flowtone.data.online.credential.CredentialSourceRepository
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodIdentity
import ink.tenqui.flowtone.data.online.credential.ManualLoginInputMapping
import ink.tenqui.flowtone.data.online.login.BoundManualLoginContract
import ink.tenqui.flowtone.data.online.login.LoginCancelReason
import ink.tenqui.flowtone.data.online.login.LoginExecutionState
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.ui.components.OptionGroup
import ink.tenqui.flowtone.ui.components.PageTransitionScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 面向普通用户的手动登录界面头部文案。
 * 严禁直接包含内部 realm、CredentialSource ID、NamedSecretField 内部 ID 或字段映射结构。
 */
internal data class ManualLoginHeaderPresentation(
    val platformName: String,
    val methodTitle: String,
    val providerLine: String,
    val methodDescription: String?,
    val localHandlingNotice: String
)

internal data class ManualLoginInputPresentation(
    val inputKey: String,
    val label: String,
    val requirementLabel: String,
    val description: String?,
    val placeholder: String?,
    val secret: Boolean
)

internal data class ManualLoginCompletionPresentation(
    val title: String,
    val accountLabel: String,
    val platformName: String,
    val summaryText: String
)

internal fun buildManualLoginHeaderPresentation(
    contract: BoundManualLoginContract
): ManualLoginHeaderPresentation = ManualLoginHeaderPresentation(
    platformName = contract.platformName,
    methodTitle = contract.displayTitle,
    providerLine = "由 ${contract.extensionAuthor} 提供 · 来源扩展：${contract.extensionName}",
    methodDescription = contract.methodDescription,
    localHandlingNotice = "输入内容仅在本地解析并加密保存，不会启动扩展脚本、发起网络请求或自动向任何扩展授权。"
)

internal fun buildManualLoginInputPresentations(
    contract: BoundManualLoginContract
): List<ManualLoginInputPresentation> {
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

internal fun buildManualLoginCompletionPresentation(
    contract: BoundManualLoginContract,
    savedAccount: CredentialSource
): ManualLoginCompletionPresentation = ManualLoginCompletionPresentation(
    title = "凭据已保存",
    accountLabel = savedAccount.label,
    platformName = contract.platformName,
    summaryText = "已创建新账户“${savedAccount.label}”（所属平台：${contract.platformName}）。" +
        "当前凭据仅完成本地格式校验与加密存储，未向远程平台验证账户身份，也未自动向任何扩展授予访问权限。"
)

internal fun eligibleExtensionsForSavedAccount(
    savedAccount: CredentialSource,
    installedExtensions: List<InstalledExtension>,
    sourceRepository: CredentialSourceRepository
): List<InstalledExtension> {
    if (savedAccount.isLegacyUnsupported) return emptyList()
    return installedExtensions
        .filter { installed ->
            installed.descriptor.credentialRequests.any { request ->
                sourceRepository.match(savedAccount, request).fullyReady
            }
        }
        .sortedBy { it.manifest.name.lowercase() }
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
    val runtimeState by extensionManager.runtimeState.collectAsState()
    val executionState by coordinator.state.collectAsState()

    val hostActivity = remember(context) { context.findManualLoginActivity() }
    val windowFlag = remember(hostActivity) { CredentialSecretWindowFlag() }

    var currentTaskId by remember(methodIdentity) { mutableLongStateOf(0L) }
    var submittingInputs by remember(methodIdentity) { mutableStateOf(false) }
    var savingAccount by remember(methodIdentity) { mutableStateOf(false) }
    var exitingByUserCancel by remember(methodIdentity) { mutableStateOf(false) }
    var retainedHeader by remember(methodIdentity) { mutableStateOf<ManualLoginHeaderPresentation?>(null) }
    var eligibleExtensions by remember(methodIdentity) { mutableStateOf<List<InstalledExtension>>(emptyList()) }

    // 敏感输入缓冲仅驻留于当前 Composable 内存周期，禁止使用 rememberSaveable / Bundle / SavedStateHandle。
    val inputStates = remember(currentTaskId) { mutableMapOf<String, TextFieldState>() }
    val secretVisibility = remember(currentTaskId) { mutableStateMapOf<String, Boolean>() }
    var accountNameDraft by remember(currentTaskId) { mutableStateOf("") }

    fun fieldStateFor(inputKey: String): TextFieldState =
        inputStates.getOrPut(inputKey) { TextFieldState() }

    fun scrubDraftInputs() {
        inputStates.values.forEach { state ->
            state.edit { replace(0, length, "") }
        }
        secretVisibility.clear()
        accountNameDraft = ""
    }

    LaunchedEffect(methodIdentity) {
        exitingByUserCancel = false
        currentTaskId = coordinator.startLogin(methodIdentity)
    }

    // 缓存最近一次非敏感头部展示信息，使退场动画期间保持平滑连续而不保留任何敏感文本。
    val activeContract = when (val state = executionState) {
        is LoginExecutionState.Interacting -> state.contract.takeIf { state.taskId == currentTaskId }
        is LoginExecutionState.AwaitingSaveConfirmation -> state.contract.takeIf { state.taskId == currentTaskId }
        is LoginExecutionState.Saving -> state.contract.takeIf { state.taskId == currentTaskId }
        is LoginExecutionState.Completed -> state.contract.takeIf { state.taskId == currentTaskId }
        else -> null
    }
    LaunchedEffect(activeContract) {
        if (activeContract != null) {
            retainedHeader = buildManualLoginHeaderPresentation(activeContract)
        }
    }

    val completedAccount = (executionState as? LoginExecutionState.Completed)
        ?.takeIf { it.taskId == currentTaskId }
        ?.savedAccount

    LaunchedEffect(completedAccount?.id, runtimeState.generation) {
        val saved = completedAccount
        if (saved == null) {
            eligibleExtensions = emptyList()
        } else {
            eligibleExtensions = withContext(Dispatchers.IO) {
                eligibleExtensionsForSavedAccount(
                    savedAccount = saved,
                    installedExtensions = extensionManager.installedExtensions(),
                    sourceRepository = sourceRepository
                )
            }
        }
    }

    val latestTaskId by rememberUpdatedState(currentTaskId)
    DisposableEffect(lifecycleOwner, hostActivity?.window, windowFlag, methodIdentity) {
        hostActivity?.window?.let(windowFlag::show)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                windowFlag.retainUntilForeground(lifecycleOwner.lifecycle)
                secretVisibility.clear()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            scrubDraftInputs()
            val taskId = latestTaskId
            if (taskId != 0L) {
                coordinator.cancel(taskId)
                coordinator.resetToIdleIfTerminal(taskId)
            }
            windowFlag.hide()
        }
    }

    fun cancelNowAndNavigateBack() {
        exitingByUserCancel = true
        scrubDraftInputs()
        if (currentTaskId != 0L) {
            coordinator.cancel(currentTaskId)
        }
        onDiscardChangesConfirmationChange(null)
        onBack()
    }

    val hasAnyTypedInput = inputStates.values.any { it.text.isNotEmpty() } || accountNameDraft.isNotBlank()
    val stateForCurrentTask = executionState.takeIf { extractStateTaskId(it) == currentTaskId }

    fun requestBack() {
        if (savingAccount || submittingInputs || stateForCurrentTask is LoginExecutionState.Saving) {
            return
        }
        when (stateForCurrentTask) {
            is LoginExecutionState.Completed -> {
                onDiscardChangesConfirmationChange(null)
                onFinish()
            }
            is LoginExecutionState.AwaitingSaveConfirmation -> {
                onDiscardChangesConfirmationChange(
                    ExtensionDiscardChangesConfirmation(
                        title = "取消登录？",
                        message = "当前尚未保存的凭据将被清除，不会创建任何账户。",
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
                // 已成功提取至协调器暂存槽，立即擦除输入框明文副本；若用户点击“返回修改”可重新录入。
                inputStates.values.forEach { state ->
                    state.edit { replace(0, length, "") }
                }
            }
        }
    }

    fun confirmSave() {
        if (savingAccount || currentTaskId == 0L) return
        val taskId = currentTaskId
        val draftName = accountNameDraft
        savingAccount = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    coordinator.confirmSaveNewAccount(taskId, draftName)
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
                        ManualLoginHeaderCard(
                            header = header,
                            modifier = pageScope.elementModifier(0, 2)
                        )
                    }
                    item(key = "inputs") {
                        OptionGroup(
                            title = "录入凭据",
                            modifier = pageScope.elementModifier(1, 2)
                        ) {
                            inputs.forEachIndexed { index, input ->
                                key(input.inputKey) {
                                    val fieldState = fieldStateFor(input.inputKey)
                                    val isFieldError = current.errorInputId == input.inputKey &&
                                        current.validationError != null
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
                                                        onClick = {
                                                            secretVisibility[input.inputKey] = !visible
                                                        },
                                                        enabled = !submittingInputs
                                                    ) {
                                                        Text(if (visible) "隐藏" else "显示")
                                                    }
                                                },
                                                isError = isFieldError,
                                                supportingText = if (isFieldError) {
                                                    { Text(current.validationError.orEmpty()) }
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
                                                    { Text(current.validationError.orEmpty()) }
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
                            if (current.validationError != null && current.errorInputId == null) {
                                Text(
                                    text = current.validationError,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(top = 10.dp)
                                )
                            }
                        }
                    }
                }

                is LoginExecutionState.AwaitingSaveConfirmation,
                is LoginExecutionState.Saving -> {
                    val contract = (current as? LoginExecutionState.AwaitingSaveConfirmation)?.contract
                        ?: (current as LoginExecutionState.Saving).contract
                    val validationError = (current as? LoginExecutionState.AwaitingSaveConfirmation)?.validationError
                    val isBusy = savingAccount || current is LoginExecutionState.Saving
                    val header = buildManualLoginHeaderPresentation(contract)

                    item(key = "header") {
                        ManualLoginHeaderCard(
                            header = header,
                            modifier = pageScope.elementModifier(0, 2)
                        )
                    }
                    item(key = "save-account") {
                        OptionGroup(
                            title = "保存为新账户",
                            modifier = pageScope.elementModifier(1, 2)
                        ) {
                            Text(
                                text = "已完成本地凭据格式提取，尚未经过远程平台身份验证；请为新账户命名后保存。保存后不会自动向任何扩展授予访问权限。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedTextField(
                                value = accountNameDraft,
                                onValueChange = { accountNameDraft = it },
                                label = { Text("账户名称") },
                                placeholder = { Text("例如：${contract.platformName} 账户") },
                                isError = validationError != null,
                                supportingText = {
                                    Text(
                                        validationError ?: "用于区分你保存的不同平台账户（1–80 个字符）"
                                    )
                                },
                                singleLine = true,
                                enabled = !isBusy,
                                modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(
                                    onClick = {
                                        if (currentTaskId != 0L) {
                                            coordinator.returnToInputEditing(currentTaskId)
                                        }
                                    },
                                    enabled = !isBusy
                                ) {
                                    Text("重新录入凭据")
                                }
                            }
                        }
                    }
                }

                is LoginExecutionState.Completed -> {
                    val completion = buildManualLoginCompletionPresentation(
                        contract = current.contract,
                        savedAccount = current.savedAccount
                    )
                    val totalGroups = if (eligibleExtensions.isNotEmpty()) 2 else 1
                    item(key = "completed-summary") {
                        OptionGroup(
                            title = completion.title,
                            modifier = pageScope.elementModifier(0, totalGroups)
                        ) {
                            Text(
                                text = completion.accountLabel,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "所属平台：${completion.platformName}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                            Text(
                                text = completion.summaryText,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 10.dp)
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(
                                    onClick = { onOpenAccountDetail(current.savedAccount.id) }
                                ) {
                                    Text("查看账户详情")
                                }
                            }
                        }
                    }

                    if (eligibleExtensions.isNotEmpty()) {
                        item(key = "eligible-extensions") {
                            OptionGroup(
                                title = "可手动授权的扩展",
                                modifier = pageScope.elementModifier(1, totalGroups)
                            ) {
                                Text(
                                    text = "以下已安装扩展的凭据请求与此账户匹配。如需允许扩展使用此账户，请前往对应扩展的凭据授权页面手动确认。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(bottom = 8.dp)
                                )
                                eligibleExtensions.forEachIndexed { index, installed ->
                                    key(installed.manifest.id) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Surface(
                                                shape = RoundedCornerShape(14.dp),
                                                color = MaterialTheme.colorScheme.surfaceContainer,
                                                modifier = Modifier.size(42.dp)
                                            ) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    ExtensionInstalledIcon(
                                                        installed = installed,
                                                        modifier = Modifier.size(24.dp)
                                                    )
                                                }
                                            }
                                            Spacer(Modifier.width(12.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = installed.manifest.name,
                                                    style = MaterialTheme.typography.bodyLarge,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = "尚未授权",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(top = 2.dp)
                                                )
                                            }
                                            TextButton(
                                                onClick = { onOpenExtensionCredentialGrants(installed) }
                                            ) {
                                                Text("前往凭据授权")
                                            }
                                        }
                                    }
                                    if (index != eligibleExtensions.lastIndex) {
                                        HorizontalDivider(
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                is LoginExecutionState.Cancelled -> {
                    val snapshotHeader = retainedHeader
                    if (exitingByUserCancel && snapshotHeader != null) {
                        item(key = "exiting-header") {
                            ManualLoginHeaderCard(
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
                ManualLoginBottomBar {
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

            is LoginExecutionState.AwaitingSaveConfirmation,
            is LoginExecutionState.Saving -> {
                val isBusy = savingAccount || current is LoginExecutionState.Saving
                ManualLoginBottomBar {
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
                            onClick = ::confirmSave,
                            enabled = !isBusy,
                            modifier = Modifier.weight(1.4f).heightIn(min = 50.dp)
                        ) {
                            Text(if (isBusy) "正在保存…" else "保存凭据")
                        }
                    }
                }
            }

            is LoginExecutionState.Completed -> {
                ManualLoginBottomBar {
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
                    ManualLoginBottomBar {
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
                ManualLoginBottomBar {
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
            is LoginExecutionState.Preparing -> Unit
        }
    }
}

@Composable
private fun ManualLoginHeaderCard(
    header: ManualLoginHeaderPresentation,
    modifier: Modifier = Modifier
) {
    OptionGroup(
        title = header.platformName,
        modifier = modifier
    ) {
        Text(
            text = header.methodTitle,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = header.providerLine,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp)
        )
        header.methodDescription?.let { desc ->
            Text(
                text = desc,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
        Text(
            text = header.localHandlingNotice,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp)
        )
    }
}

@Composable
private fun ManualLoginBottomBar(
    content: @Composable () -> Unit
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            content()
        }
    }
}

private fun extractStateTaskId(state: LoginExecutionState): Long? = when (state) {
    LoginExecutionState.Idle -> null
    is LoginExecutionState.Preparing -> state.taskId
    is LoginExecutionState.Interacting -> state.taskId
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
