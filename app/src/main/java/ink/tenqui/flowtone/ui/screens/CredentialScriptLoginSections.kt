package ink.tenqui.flowtone.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ink.tenqui.flowtone.data.online.login.LoginExecutionState
import ink.tenqui.flowtone.data.online.scriptlogin.LoginUiButtonVariant
import ink.tenqui.flowtone.data.online.scriptlogin.LoginUiCodeCharset
import ink.tenqui.flowtone.data.online.scriptlogin.LoginUiComponent
import ink.tenqui.flowtone.data.online.scriptlogin.LoginUiDocument
import ink.tenqui.flowtone.data.online.scriptlogin.LoginUiFieldValueValidator
import ink.tenqui.flowtone.data.online.scriptlogin.LoginUiTextInputType
import ink.tenqui.flowtone.data.online.scriptlogin.LoginUiTextVariant
import ink.tenqui.flowtone.data.online.scriptlogin.ScriptLoginFailureKind
import ink.tenqui.flowtone.ui.components.OptionGroup
import ink.tenqui.flowtone.ui.components.PageTransitionScope
import kotlinx.coroutines.flow.drop

internal sealed interface ScriptFormActionPreparation {
    data object RejectedStaleContext : ScriptFormActionPreparation

    data class BlockedByLocalValidation(
        val fieldErrors: Map<String, String>,
        val formError: String? = null
    ) : ScriptFormActionPreparation

    data class ReadyToSubmit(
        val documentRevision: Int,
        val actionId: String,
        val rawValues: LinkedHashMap<String, CharArray>
    ) : ScriptFormActionPreparation
}

/**
 * 严格绑定于 `(taskId, document.revision)` 的纯内存声明式登录表单草稿状态：
 * - 不实现 `Parcelable` / `Serializable`，严禁存入 `rememberSaveable`、`SavedStateHandle` 或 `Bundle`；
 * - 密码与验证码输入缓冲在 `revision` 演进、任务切换、用户取消及页面销毁时立即显式擦除；
 * - 仅在用户主动触发某个 `button` 时按该按钮 `submitFields` 白名单做本地校验并提取 `CharArray`。
 */
internal class ScriptLoginFormDraftState(
    val taskId: Long,
    val document: LoginUiDocument
) {
    private val textStates: LinkedHashMap<String, TextFieldState> = LinkedHashMap()
    private val defaultCheckboxes: LinkedHashMap<String, Boolean> = LinkedHashMap()
    private val defaultSelects: LinkedHashMap<String, String?> = LinkedHashMap()

    val checkboxValues = mutableStateMapOf<String, Boolean>()
    val selectValues = mutableStateMapOf<String, String?>()
    val passwordVisibility = mutableStateMapOf<String, Boolean>()
    val localFieldErrors = mutableStateMapOf<String, String>()
    var localFormError by mutableStateOf<String?>(null)
        private set

    init {
        document.components.forEach { component ->
            when (component) {
                is LoginUiComponent.TextField -> {
                    textStates[component.id] = TextFieldState()
                }
                is LoginUiComponent.PasswordField -> {
                    textStates[component.id] = TextFieldState()
                    passwordVisibility[component.id] = false
                }
                is LoginUiComponent.CodeField -> {
                    textStates[component.id] = TextFieldState()
                }
                is LoginUiComponent.Checkbox -> {
                    defaultCheckboxes[component.id] = component.defaultChecked
                    checkboxValues[component.id] = component.defaultChecked
                }
                is LoginUiComponent.Select -> {
                    defaultSelects[component.id] = component.defaultOptionId
                    selectValues[component.id] = component.defaultOptionId
                }
                is LoginUiComponent.Text,
                is LoginUiComponent.Button,
                is LoginUiComponent.ErrorMessage -> Unit
            }
        }
    }

    fun textFieldStateFor(fieldId: String): TextFieldState =
        textStates.getOrPut(fieldId) { TextFieldState() }

    fun setCheckbox(fieldId: String, checked: Boolean) {
        if (fieldId !in defaultCheckboxes) return
        checkboxValues[fieldId] = checked
        localFieldErrors.remove(fieldId)
        localFormError = null
    }

    fun setSelectOption(fieldId: String, optionId: String) {
        val select = document.inputComponentFor(fieldId) as? LoginUiComponent.Select ?: return
        if (select.options.none { it.id == optionId }) return
        selectValues[fieldId] = optionId
        localFieldErrors.remove(fieldId)
        localFormError = null
    }

    fun togglePasswordVisibility(fieldId: String) {
        if (document.inputComponentFor(fieldId) !is LoginUiComponent.PasswordField) return
        passwordVisibility[fieldId] = !(passwordVisibility[fieldId] == true)
    }

    fun clearFieldValidationError(fieldId: String) {
        localFieldErrors.remove(fieldId)
        localFormError = null
    }

    fun hideAllRevealedSecrets() {
        passwordVisibility.keys.toList().forEach { key ->
            passwordVisibility[key] = false
        }
    }

    fun hasAnyUserModifiedInput(): Boolean {
        if (textStates.values.any { it.text.isNotEmpty() }) return true
        if (defaultCheckboxes.any { (id, def) -> checkboxValues[id] != def }) return true
        if (defaultSelects.any { (id, def) -> selectValues[id] != def }) return true
        return false
    }

    fun scrubAllInputs() {
        textStates.values.forEach { state ->
            if (state.text.isNotEmpty()) {
                state.edit { replace(0, length, "") }
            }
        }
        hideAllRevealedSecrets()
        defaultCheckboxes.forEach { (id, def) -> checkboxValues[id] = def }
        defaultSelects.forEach { (id, def) -> selectValues[id] = def }
        localFieldErrors.clear()
        localFormError = null
    }

    /**
     * 仅收集并校验目标按钮 `submitFields` 明确允许提交的字段：
     * - 校验不通过时立即清零所有已提取的临时 `CharArray`，绝不向 Login Isolate 发送半成品或敏感输入；
     * - 校验通过时返回待提交 `CharArray` 映射，由调用方在提交至协调器后清零。
     */
    fun prepareActionSubmission(
        expectedTaskId: Long,
        expectedRevision: Int,
        actionId: String
    ): ScriptFormActionPreparation {
        if (expectedTaskId != taskId || expectedRevision != document.revision) {
            return ScriptFormActionPreparation.RejectedStaleContext
        }
        val allowedFieldIds = document.allowedFieldIdsForAction(actionId)
        if (allowedFieldIds == null) {
            val message = "当前表单不存在请求的操作按钮。"
            localFormError = message
            return ScriptFormActionPreparation.BlockedByLocalValidation(emptyMap(), message)
        }

        hideAllRevealedSecrets()
        localFieldErrors.clear()
        localFormError = null

        val collected = LinkedHashMap<String, CharArray>(allowedFieldIds.size)
        val errors = LinkedHashMap<String, String>()

        for (fieldId in allowedFieldIds) {
            val component = document.inputComponentFor(fieldId) ?: continue
            val chars: CharArray = when (component) {
                is LoginUiComponent.TextField,
                is LoginUiComponent.PasswordField,
                is LoginUiComponent.CodeField -> {
                    val seq = textFieldStateFor(fieldId).text
                    CharArray(seq.length) { index -> seq[index] }
                }
                is LoginUiComponent.Checkbox -> {
                    val boolStr = if (checkboxValues[fieldId] == true) "true" else "false"
                    boolStr.toCharArray()
                }
                is LoginUiComponent.Select -> {
                    (selectValues[fieldId] ?: "").toCharArray()
                }
                is LoginUiComponent.Text,
                is LoginUiComponent.Button,
                is LoginUiComponent.ErrorMessage -> continue
            }

            val validationError = LoginUiFieldValueValidator.validateForUiSubmission(component, chars)
            if (validationError != null) {
                chars.fill('\u0000')
                errors[fieldId] = validationError
            } else {
                collected[fieldId] = chars
            }
        }

        if (errors.isNotEmpty()) {
            collected.values.forEach { it.fill('\u0000') }
            collected.clear()
            localFieldErrors.putAll(errors)
            return ScriptFormActionPreparation.BlockedByLocalValidation(errors.toMap(), null)
        }

        return ScriptFormActionPreparation.ReadyToSubmit(
            documentRevision = document.revision,
            actionId = actionId,
            rawValues = collected
        )
    }

    override fun toString(): String =
        "ScriptLoginFormDraftState(taskId=$taskId, revision=${document.revision}, [redacted])"
}

internal fun LazyListScope.credentialScriptLoginItems(
    pageScope: PageTransitionScope,
    state: LoginExecutionState,
    header: ManualLoginHeaderPresentation,
    draftState: ScriptLoginFormDraftState?,
    isDispatchingAction: Boolean,
    onTriggerAction: (actionId: String) -> Unit,
    onRetrySession: () -> Unit
) {
    when (state) {
        is LoginExecutionState.ScriptStarting -> {
            item(key = "header") {
                CredentialLoginHeaderCard(
                    header = header,
                    modifier = pageScope.elementModifier(0, 2)
                )
            }
            item(key = "script-starting") {
                CredentialScriptStartingCard(
                    platformName = header.platformName,
                    modifier = pageScope.elementModifier(1, 2)
                )
            }
        }

        is LoginExecutionState.ScriptInteracting -> {
            item(key = "header") {
                CredentialLoginHeaderCard(
                    header = header,
                    modifier = pageScope.elementModifier(0, 2)
                )
            }
            if (draftState != null &&
                draftState.taskId == state.taskId &&
                draftState.document.revision == state.document.revision
            ) {
                item(key = "script-form-rev-${state.taskId}-${state.document.revision}") {
                    ScriptLoginFormRenderer(
                        draftState = draftState,
                        isBusy = state.isSubmittingEvent || isDispatchingAction,
                        hostEventError = state.eventError,
                        onTriggerAction = onTriggerAction,
                        modifier = pageScope.elementModifier(1, 2)
                    )
                }
            }
        }

        is LoginExecutionState.ScriptSessionFailed -> {
            item(key = "header") {
                CredentialLoginHeaderCard(
                    header = header,
                    modifier = pageScope.elementModifier(0, 2)
                )
            }
            item(key = "script-failed") {
                CredentialScriptSessionFailedCard(
                    failureKind = state.failureKind,
                    userMessage = state.userMessage,
                    onRetrySession = onRetrySession,
                    modifier = pageScope.elementModifier(1, 2)
                )
            }
        }

        else -> Unit
    }
}

@Composable
internal fun CredentialScriptStartingCard(
    platformName: String,
    modifier: Modifier = Modifier
) {
    OptionGroup(
        title = "正在初始化登录环境",
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CircularProgressIndicator(
                strokeWidth = 2.5.dp,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
            Text(
                text = "正在为「$platformName」启动独立的一次性登录沙盒，尚未发送任何输入数据…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
internal fun CredentialScriptSessionFailedCard(
    failureKind: ScriptLoginFailureKind,
    userMessage: String,
    onRetrySession: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isScriptReported = failureKind == ScriptLoginFailureKind.ScriptReported
    val isRetryable = failureKind != ScriptLoginFailureKind.EngineUnavailable &&
        failureKind != ScriptLoginFailureKind.ScriptEntryInvalid
    val groupTitle = when (failureKind) {
        ScriptLoginFailureKind.ScriptReported -> "登录未通过"
        ScriptLoginFailureKind.ExecutionTimeout -> "登录脚本执行超时"
        ScriptLoginFailureKind.IdleTimeout -> "登录会话空闲已超时"
        ScriptLoginFailureKind.LifetimeExceeded -> "登录会话已超过最长时限"
        ScriptLoginFailureKind.EngineUnavailable -> "当前设备不支持脚本安全沙盒"
        ScriptLoginFailureKind.ScriptEntryInvalid -> "扩展登录脚本不可用"
        ScriptLoginFailureKind.ProtocolViolation -> "扩展登录界面协议异常"
        ScriptLoginFailureKind.RuntimeException -> "登录沙盒异常退出"
    }
    val attributionText = if (isScriptReported) {
        "扩展登录脚本反馈（非宿主系统提示）："
    } else {
        "Flowtone 宿主安全状态（前一次临时登录沙盒已销毁，未保存任何凭据）："
    }

    OptionGroup(
        title = groupTitle,
        modifier = modifier
    ) {
        Text(
            text = attributionText,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp)
        )
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.errorContainer,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp)
        ) {
            Text(
                text = userMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
            )
        }
        if (isRetryable) {
            Button(
                onClick = onRetrySession,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp)
                    .heightIn(min = 48.dp)
            ) {
                Text("重新启动登录")
            }
        }
    }
}

/**
 * 原生声明式登录表单渲染器：
 * - 扩展文档的 `title` 仅作为本表单卡片分组标题，不覆盖宿主顶栏、平台名称与扩展归属；
 * - 明确区分宿主本地输入检查、宿主忙碌/事件提示与扩展脚本提供的 `error` 组件；
 * - 扁平纵向排列，遵循 Material 3 动态配色、深色主题与小屏/软键盘自适应约束。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScriptLoginFormRenderer(
    draftState: ScriptLoginFormDraftState,
    isBusy: Boolean,
    hostEventError: String?,
    onTriggerAction: (actionId: String) -> Unit,
    modifier: Modifier = Modifier
) {
    val document = draftState.document
    val scriptErrorsByField: Map<String, List<String>> = buildMap<String, MutableList<String>> {
        document.components
            .filterIsInstance<LoginUiComponent.ErrorMessage>()
            .forEach { err ->
                val targetId = err.fieldId ?: return@forEach
                getOrPut(targetId) { mutableListOf() }.add(err.message)
            }
    }

    OptionGroup(
        title = document.title,
        modifier = modifier.testTag("script_login_form_rev_${document.revision}")
    ) {
        if (isBusy) {
            HostControlledBusyNotice(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
            )
        }

        val effectiveHostError = hostEventError ?: draftState.localFormError
        if (effectiveHostError != null) {
            HostControlledErrorNotice(
                message = effectiveHostError,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
            )
        }

        document.description?.let { desc ->
            Text(
                text = desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
            )
        }

        document.components.forEachIndexed { index, component ->
            // 与具体字段绑定的 error 已内联展示在对应输入项下方，避免同一错误重复渲染两次。
            if (component is LoginUiComponent.ErrorMessage && component.fieldId != null) {
                return@forEachIndexed
            }
            val itemKey = when (component) {
                is LoginUiComponent.Text -> "text_${index}_${component.id.orEmpty()}"
                is LoginUiComponent.TextField -> "tf_${component.id}"
                is LoginUiComponent.PasswordField -> "pf_${component.id}"
                is LoginUiComponent.CodeField -> "cf_${component.id}"
                is LoginUiComponent.Checkbox -> "cb_${component.id}"
                is LoginUiComponent.Select -> "sel_${component.id}"
                is LoginUiComponent.Button -> "btn_${component.actionId}"
                is LoginUiComponent.ErrorMessage -> "err_${index}_${component.id.orEmpty()}"
            }
            key(itemKey) {
                val topSpacing = if (index == 0) 4.dp else 14.dp
                when (component) {
                    is LoginUiComponent.Text -> {
                        ScriptTextComponentItem(
                            component = component,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = topSpacing)
                        )
                    }

                    is LoginUiComponent.ErrorMessage -> {
                        ScriptStandaloneErrorNotice(
                            message = component.message,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = topSpacing)
                        )
                    }

                    is LoginUiComponent.TextField -> {
                        ScriptTextFieldItem(
                            component = component,
                            draftState = draftState,
                            scriptFieldErrors = scriptErrorsByField[component.id].orEmpty(),
                            isBusy = isBusy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = topSpacing)
                        )
                    }

                    is LoginUiComponent.PasswordField -> {
                        ScriptPasswordFieldItem(
                            component = component,
                            draftState = draftState,
                            scriptFieldErrors = scriptErrorsByField[component.id].orEmpty(),
                            isBusy = isBusy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = topSpacing)
                        )
                    }

                    is LoginUiComponent.CodeField -> {
                        ScriptCodeFieldItem(
                            component = component,
                            draftState = draftState,
                            scriptFieldErrors = scriptErrorsByField[component.id].orEmpty(),
                            isBusy = isBusy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = topSpacing)
                        )
                    }

                    is LoginUiComponent.Checkbox -> {
                        ScriptCheckboxItem(
                            component = component,
                            checked = draftState.checkboxValues[component.id] == true,
                            isBusy = isBusy,
                            onCheckedChange = { draftState.setCheckbox(component.id, it) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = topSpacing)
                        )
                    }

                    is LoginUiComponent.Select -> {
                        ScriptSelectItem(
                            component = component,
                            selectedOptionId = draftState.selectValues[component.id],
                            localError = draftState.localFieldErrors[component.id],
                            scriptFieldErrors = scriptErrorsByField[component.id].orEmpty(),
                            isBusy = isBusy,
                            onSelectOption = { optId -> draftState.setSelectOption(component.id, optId) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = topSpacing)
                        )
                    }

                    is LoginUiComponent.Button -> {
                        ScriptActionButtonItem(
                            component = component,
                            isBusy = isBusy,
                            onClick = { onTriggerAction(component.actionId) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = topSpacing)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HostControlledBusyNotice(modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = modifier.testTag("script_login_busy_banner")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CircularProgressIndicator(
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = "正在登录沙盒中执行此步骤，请稍候（可随时在下方取消本次登录）…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
    }
}

@Composable
private fun HostControlledErrorNotice(
    message: String,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text(
                text = "Flowtone 宿主提示",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

@Composable
private fun ScriptStandaloneErrorNotice(
    message: String,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
        modifier = modifier.testTag("script_provided_error_banner")
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text(
                text = "扩展登录反馈",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.padding(top = 3.dp)
            )
        }
    }
}

@Composable
private fun ScriptTextComponentItem(
    component: LoginUiComponent.Text,
    modifier: Modifier = Modifier
) {
    when (component.variant) {
        LoginUiTextVariant.Heading -> Text(
            text = component.text,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = modifier
        )
        LoginUiTextVariant.Normal -> Text(
            text = component.text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = modifier
        )
        LoginUiTextVariant.Secondary -> Text(
            text = component.text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier
        )
    }
}

@Composable
private fun ScriptFieldHeaderRow(
    label: String,
    required: Boolean
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = if (required) "必填" else "选填",
            style = MaterialTheme.typography.labelMedium,
            color = if (required) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}

@Composable
private fun observeClearFieldErrorOnTextEdit(
    fieldState: TextFieldState,
    fieldId: String,
    draftState: ScriptLoginFormDraftState
) {
    LaunchedEffect(fieldState, fieldId, draftState) {
        snapshotFlow { fieldState.text.toString().length }
            .drop(1)
            .collect {
                draftState.clearFieldValidationError(fieldId)
            }
    }
}

@Composable
private fun ScriptTextFieldItem(
    component: LoginUiComponent.TextField,
    draftState: ScriptLoginFormDraftState,
    scriptFieldErrors: List<String>,
    isBusy: Boolean,
    modifier: Modifier = Modifier
) {
    val fieldState = draftState.textFieldStateFor(component.id)
    observeClearFieldErrorOnTextEdit(fieldState, component.id, draftState)

    val localError = draftState.localFieldErrors[component.id]
    val scriptError = scriptFieldErrors.firstOrNull()
    val hasError = localError != null || scriptError != null
    val keyboardType = when (component.inputType) {
        LoginUiTextInputType.Text -> KeyboardType.Text
        LoginUiTextInputType.Email -> KeyboardType.Email
        LoginUiTextInputType.Username -> KeyboardType.Ascii
        LoginUiTextInputType.Number -> KeyboardType.Number
        LoginUiTextInputType.Phone -> KeyboardType.Phone
    }
    val autoCorrect = component.inputType == LoginUiTextInputType.Text

    Column(modifier = modifier) {
        ScriptFieldHeaderRow(label = component.label, required = component.required)
        OutlinedTextField(
            state = fieldState,
            label = { Text(component.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            placeholder = component.placeholder?.let { hint ->
                { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            },
            lineLimits = TextFieldLineLimits.SingleLine,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = autoCorrect,
                keyboardType = keyboardType,
                imeAction = ImeAction.Next
            ),
            isError = hasError,
            supportingText = {
                FieldSupportingRow(
                    localError = localError,
                    scriptError = scriptError,
                    counterText = "${fieldState.text.length}/${component.maxLength}"
                )
            },
            enabled = !isBusy,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .testTag("script_field_${component.id}")
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScriptPasswordFieldItem(
    component: LoginUiComponent.PasswordField,
    draftState: ScriptLoginFormDraftState,
    scriptFieldErrors: List<String>,
    isBusy: Boolean,
    modifier: Modifier = Modifier
) {
    val fieldState = draftState.textFieldStateFor(component.id)
    observeClearFieldErrorOnTextEdit(fieldState, component.id, draftState)

    val visible = draftState.passwordVisibility[component.id] == true
    val localError = draftState.localFieldErrors[component.id]
    val scriptError = scriptFieldErrors.firstOrNull()
    val hasError = localError != null || scriptError != null

    Column(modifier = modifier) {
        ScriptFieldHeaderRow(label = component.label, required = component.required)
        OutlinedSecureTextField(
            state = fieldState,
            label = { Text(component.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            placeholder = component.placeholder?.let { hint ->
                { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            },
            textObfuscationMode = if (visible) {
                TextObfuscationMode.Visible
            } else {
                TextObfuscationMode.Hidden
            },
            trailingIcon = {
                TextButton(
                    onClick = { draftState.togglePasswordVisibility(component.id) },
                    enabled = !isBusy,
                    modifier = Modifier.testTag("script_pw_toggle_${component.id}")
                ) {
                    Text(if (visible) "隐藏" else "显示")
                }
            },
            isError = hasError,
            supportingText = {
                FieldSupportingRow(
                    localError = localError,
                    scriptError = scriptError,
                    counterText = "${fieldState.text.length}/${component.maxLength}"
                )
            },
            enabled = !isBusy,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .testTag("script_field_${component.id}")
        )
    }
}

@Composable
private fun ScriptCodeFieldItem(
    component: LoginUiComponent.CodeField,
    draftState: ScriptLoginFormDraftState,
    scriptFieldErrors: List<String>,
    isBusy: Boolean,
    modifier: Modifier = Modifier
) {
    val fieldState = draftState.textFieldStateFor(component.id)
    observeClearFieldErrorOnTextEdit(fieldState, component.id, draftState)

    val localError = draftState.localFieldErrors[component.id]
    val scriptError = scriptFieldErrors.firstOrNull()
    val hasError = localError != null || scriptError != null
    val keyboardType = when (component.charset) {
        LoginUiCodeCharset.Digits -> KeyboardType.NumberPassword
        LoginUiCodeCharset.Alphanumeric -> KeyboardType.Password
    }
    val lengthHint = if (component.exactLength != null) {
        "${fieldState.text.length}/${component.exactLength} 位"
    } else {
        "${fieldState.text.length}/${component.maxLength}"
    }

    Column(modifier = modifier) {
        ScriptFieldHeaderRow(label = component.label, required = component.required)
        OutlinedTextField(
            state = fieldState,
            label = { Text(component.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            placeholder = component.placeholder?.let { hint ->
                { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            },
            lineLimits = TextFieldLineLimits.SingleLine,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = keyboardType,
                imeAction = ImeAction.Done
            ),
            isError = hasError,
            supportingText = {
                FieldSupportingRow(
                    localError = localError,
                    scriptError = scriptError,
                    counterText = lengthHint
                )
            },
            enabled = !isBusy,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .testTag("script_field_${component.id}")
        )
    }
}

@Composable
private fun FieldSupportingRow(
    localError: String?,
    scriptError: String?,
    counterText: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        val errorMessage = when {
            localError != null -> localError
            scriptError != null -> "扩展登录反馈：$scriptError"
            else -> ""
        }
        Text(
            text = errorMessage,
            style = MaterialTheme.typography.bodySmall,
            color = if (errorMessage.isNotEmpty()) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = counterText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ScriptCheckboxItem(
    component: LoginUiComponent.Checkbox,
    checked: Boolean,
    isBusy: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(
                enabled = !isBusy,
                role = Role.Checkbox,
                onClick = { onCheckedChange(!checked) }
            )
            .padding(vertical = 8.dp, horizontal = 4.dp)
            .testTag("script_checkbox_${component.id}"),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = null,
            enabled = !isBusy
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = component.label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isBusy) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun ScriptSelectItem(
    component: LoginUiComponent.Select,
    selectedOptionId: String?,
    localError: String?,
    scriptFieldErrors: List<String>,
    isBusy: Boolean,
    onSelectOption: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val scriptError = scriptFieldErrors.firstOrNull()
    Column(modifier = modifier.testTag("script_select_${component.id}")) {
        ScriptFieldHeaderRow(label = component.label, required = component.required)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            component.options.forEach { option ->
                val isSelected = selectedOptionId == option.id
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .selectable(
                            selected = isSelected,
                            enabled = !isBusy,
                            role = Role.RadioButton,
                            onClick = { onSelectOption(option.id) }
                        )
                        .padding(horizontal = 8.dp, vertical = 10.dp)
                        .testTag("script_select_${component.id}_${option.id}"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = isSelected,
                        onClick = null,
                        enabled = !isBusy
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = option.label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (isBusy) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
        val displayedError = localError ?: scriptError?.let { "扩展登录反馈：$it" }
        if (displayedError != null) {
            Text(
                text = displayedError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}

@Composable
private fun ScriptActionButtonItem(
    component: LoginUiComponent.Button,
    isBusy: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val taggedModifier = modifier
        .heightIn(min = 48.dp)
        .testTag("script_btn_${component.actionId}")
    when (component.variant) {
        LoginUiButtonVariant.Primary -> {
            Button(
                onClick = onClick,
                enabled = !isBusy,
                modifier = taggedModifier
            ) {
                Text(
                    text = component.label,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        LoginUiButtonVariant.Secondary -> {
            OutlinedButton(
                onClick = onClick,
                enabled = !isBusy,
                modifier = taggedModifier
            ) {
                Text(
                    text = component.label,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        LoginUiButtonVariant.Text -> {
            TextButton(
                onClick = onClick,
                enabled = !isBusy,
                modifier = taggedModifier
            ) {
                Text(
                    text = component.label,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
