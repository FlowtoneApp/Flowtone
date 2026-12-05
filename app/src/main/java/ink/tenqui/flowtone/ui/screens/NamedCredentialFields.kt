package ink.tenqui.flowtone.ui.screens

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import ink.tenqui.flowtone.data.online.ExtensionManager
import ink.tenqui.flowtone.data.online.credential.CredentialRequestDefinition
import ink.tenqui.flowtone.data.online.credential.CredentialSecretReadResult
import ink.tenqui.flowtone.data.online.credential.CredentialSecretState
import ink.tenqui.flowtone.data.online.credential.CredentialSource
import ink.tenqui.flowtone.data.online.credential.CredentialSourceRepository
import ink.tenqui.flowtone.data.online.credential.NamedSecretField
import ink.tenqui.flowtone.data.online.credential.NamedSecretStatus
import ink.tenqui.flowtone.data.online.credential.NamedSecretType
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 账户级具名敏感字段管理：支持手动添加、替换确认、受控系统认证明文查看、防截屏与删除。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NamedCredentialFields(
    source: CredentialSource,
    installed: InstalledExtension? = null,
    request: CredentialRequestDefinition? = null,
    onChanged: () -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val repository = remember(context) { CredentialSourceRepository.from(context) }
    val manager = remember(context) { ExtensionManager.get(context) }
    val scope = rememberCoroutineScope()
    val revealedSecret = remember(source.id) { CredentialSecretRevealState() }
    val accessGate = remember(source.id) { CredentialSecretAccessGate() }
    val hostActivity = remember(context) { context.findNamedFieldsFragmentActivity() }
    val systemAuthenticator = remember(hostActivity) { hostActivity?.let(::CredentialSecretAuthenticator) }
    val windowFlag = remember(hostActivity) { CredentialSecretWindowFlag() }
    var fields by remember(source.id) { mutableStateOf<List<NamedSecretStatus>>(emptyList()) }
    var revision by remember(source.id) { mutableIntStateOf(0) }
    var loadError by remember(source.id) { mutableStateOf(true) }
    var editing by remember(source.id) { mutableStateOf(false) }
    var chosen by remember(source.id) { mutableStateOf<NamedSecretField?>(null) }
    var deleting by remember(source.id) { mutableStateOf<NamedSecretField?>(null) }
    var error by remember(source.id) { mutableStateOf<String?>(null) }
    var busy by remember(source.id) { mutableStateOf(false) }
    var revealJob by remember(source.id) { mutableStateOf<Job?>(null) }
    var pendingKeyguardField by remember(source.id) { mutableStateOf<NamedSecretField?>(null) }
    var pendingKeyguardRequest by remember(source.id) { mutableStateOf<CredentialSecretAccessRequest?>(null) }
    var deferredAuth by remember(source.id) { mutableStateOf<Pair<CredentialSecretAccessRequest, NamedSecretField>?>(null) }
    var authenticationError by remember(source.id) { mutableStateOf<String?>(null) }
    var authenticationErrorField by remember(source.id) { mutableStateOf<String?>(null) }

    fun hideSavedSecret() {
        accessGate.activeRequest?.let(accessGate::cancelRead)
        revealJob?.cancel()
        revealJob = null
        revealedSecret.hide()
    }

    fun cancelAuthentication() {
        pendingKeyguardRequest?.let(accessGate::cancel)
        pendingKeyguardRequest = null
        pendingKeyguardField = null
        deferredAuth = null
        accessGate.cancelAll()
        systemAuthenticator?.cancel()
    }

    fun startReadAfterAuthentication(accessRequest: CredentialSecretAccessRequest, targetField: NamedSecretField) {
        if (!accessGate.authorizeRead(accessRequest, source.id)) return
        deferredAuth = null
        authenticationError = null
        authenticationErrorField = null
        revealJob?.cancel()
        revealJob = scope.launch {
            try {
                revealedSecret.reveal(accessRequest.fieldId) {
                    withContext(Dispatchers.IO) {
                        repository.readNamedSecret(accessRequest.sourceId, targetField)
                    }
                }
            } finally {
                accessGate.finishRead(accessRequest)
            }
        }
    }

    fun receiveAuthenticationSuccess(
        accessRequest: CredentialSecretAccessRequest,
        targetField: NamedSecretField,
        allowDeferred: Boolean = false
    ) {
        if (!accessGate.canCompleteAuthentication(accessRequest, source.id)) return
        if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            if (allowDeferred) deferredAuth = accessRequest to targetField else accessGate.cancel(accessRequest)
            return
        }
        startReadAfterAuthentication(accessRequest, targetField)
    }

    fun failAuthentication(accessRequest: CredentialSecretAccessRequest, message: String) {
        if (!accessGate.canCompleteAuthentication(accessRequest, source.id)) return
        accessGate.cancel(accessRequest)
        if (pendingKeyguardRequest == accessRequest) {
            pendingKeyguardRequest = null
            pendingKeyguardField = null
        }
        deferredAuth = null
        authenticationErrorField = accessRequest.fieldId
        authenticationError = message
    }

    val keyguardLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val req = pendingKeyguardRequest
        val targetField = pendingKeyguardField
        pendingKeyguardRequest = null
        pendingKeyguardField = null
        if (req != null && targetField != null) {
            if (result.resultCode == Activity.RESULT_OK) {
                receiveAuthenticationSuccess(req, targetField, allowDeferred = true)
            } else {
                failAuthentication(req, "身份认证未完成，请重试。")
            }
        }
    }

    fun startKeyguardConfirmation(accessRequest: CredentialSecretAccessRequest, targetField: NamedSecretField) {
        val activity = hostActivity
        val keyguard = activity?.getSystemService(KeyguardManager::class.java)
        if (activity == null || keyguard?.isDeviceSecure != true) {
            failAuthentication(accessRequest, "请先设置设备锁屏保护，再查看已保存的凭据。")
            return
        }
        val intent = keyguard.createConfirmDeviceCredentialIntent("验证身份", "查看已保存的凭据字段")
        if (intent == null) {
            failAuthentication(accessRequest, "系统设备认证暂不可用，请确认设备已设置安全锁屏。")
            return
        }
        pendingKeyguardRequest = accessRequest
        pendingKeyguardField = targetField
        try {
            keyguardLauncher.launch(intent)
        } catch (_: Exception) {
            pendingKeyguardRequest = null
            pendingKeyguardField = null
            failAuthentication(accessRequest, "无法启动系统设备认证，请重试。")
        }
    }

    fun requestSavedSecret(targetField: NamedSecretField) {
        if (accessGate.isBusy || busy) return
        hideSavedSecret()
        authenticationError = null
        authenticationErrorField = targetField.id
        val accessRequest = accessGate.begin(source.id, targetField.id) ?: return
        val launch = systemAuthenticator?.authenticate(
            onAuthenticated = { receiveAuthenticationSuccess(accessRequest, targetField) },
            onUseDeviceCredential = { startKeyguardConfirmation(accessRequest, targetField) },
            onFailure = { failAuthentication(accessRequest, "身份认证未完成，请重试。") },
            promptSubtitle = "查看已保存的凭据字段"
        ) ?: CredentialSecretAuthenticationLaunch.Unavailable
        when (launch) {
            CredentialSecretAuthenticationLaunch.PromptStarted -> Unit
            CredentialSecretAuthenticationLaunch.UseDeviceCredential ->
                startKeyguardConfirmation(accessRequest, targetField)
            CredentialSecretAuthenticationLaunch.MissingDeviceSecurity ->
                failAuthentication(accessRequest, "请先设置设备锁屏保护，再查看已保存的凭据。")
            CredentialSecretAuthenticationLaunch.Unavailable ->
                failAuthentication(accessRequest, "系统身份认证暂不可用，请检查设备锁屏设置后重试。")
        }
    }

    val showsPlaintext = revealedSecret.result is CredentialSecretReadResult.Available
    val currentShowsPlaintext by rememberUpdatedState(showsPlaintext)
    DisposableEffect(lifecycleOwner, revealedSecret, accessGate, source.id) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    if (currentShowsPlaintext) windowFlag.retainUntilForeground(lifecycleOwner.lifecycle)
                    hideSavedSecret()
                    if (pendingKeyguardRequest == null && deferredAuth == null) cancelAuthentication()
                }
                Lifecycle.Event.ON_START -> deferredAuth?.let { (req, field) ->
                    receiveAuthenticationSuccess(req, field)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            revealJob?.cancel()
            revealedSecret.close()
            accessGate.close()
            systemAuthenticator?.cancel()
            pendingKeyguardRequest = null
            pendingKeyguardField = null
            deferredAuth = null
            windowFlag.hide()
        }
    }

    DisposableEffect(hostActivity?.window, showsPlaintext, windowFlag) {
        val window = hostActivity?.window
        if (window != null && showsPlaintext) windowFlag.show(window) else windowFlag.hide()
        onDispose { windowFlag.hide() }
    }

    LaunchedEffect(revealedSecret.result) {
        if (revealedSecret.result is CredentialSecretReadResult.Available) {
            delay(30_000)
            hideSavedSecret()
        }
    }

    LaunchedEffect(source.id, revision) {
        runCatching { withContext(Dispatchers.IO) { repository.namedSecretFields(source.id) } }
            .onSuccess { fields = it; loadError = false }
            .onFailure { loadError = true }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(
            "账户身份未经远程验证；查看已保存明文需通过系统身份认证，展示期间启用防截屏保护。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (loadError) {
            Text(
                "字段状态暂不可用，请重试。",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
        val declared = request?.named?.fields?.sortedBy { it.id }
        if (declared == null) {
            if (fields.isEmpty() && !loadError) {
                Text(
                    "尚无具名凭据字段。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            }
            fields.forEachIndexed { index, entry ->
                val isRevealing = revealedSecret.field == entry.field.id
                val authPending = accessGate.activeRequest?.fieldId == entry.field.id
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(entry.field.id, style = MaterialTheme.typography.bodyMedium)
                            val statusText = if (authPending) {
                                "等待系统身份认证…"
                            } else {
                                "${entry.field.type} · ${namedStatusLabel(entry.state)}" +
                                    if (entry.oauthRestricted) " · 旧受限凭据，需删除后重新导入" else ""
                            }
                            Text(
                                statusText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (entry.state == CredentialSecretState.Configured && !entry.oauthRestricted) {
                            TextButton(
                                onClick = {
                                    if (isRevealing) hideSavedSecret() else requestSavedSecret(entry.field)
                                },
                                enabled = !busy && (!accessGate.isBusy || isRevealing)
                            ) {
                                Text(if (isRevealing) "隐藏" else "查看")
                            }
                        }
                        TextButton(
                            onClick = {
                                hideSavedSecret()
                                cancelAuthentication()
                                chosen = entry.field
                                editing = true
                                error = null
                            },
                            enabled = !busy && !entry.oauthRestricted
                        ) { Text("替换") }
                        TextButton(
                            onClick = {
                                hideSavedSecret()
                                cancelAuthentication()
                                deleting = entry.field
                            },
                            enabled = !busy
                        ) { Text("删除", color = MaterialTheme.colorScheme.error) }
                    }
                    if (isRevealing) {
                        when (val result = revealedSecret.result) {
                            is CredentialSecretReadResult.Available -> OutlinedTextField(
                                value = result.plaintext,
                                onValueChange = {},
                                readOnly = true,
                                label = { Text("已保存内容（30 秒后自动隐藏）") },
                                minLines = 1,
                                maxLines = 4,
                                modifier = Modifier.fillMaxWidth().padding(top = 6.dp).heightIn(max = 180.dp)
                            )
                            is CredentialSecretReadResult.Unavailable -> Text(
                                "已保存内容无法解密，请删除或替换。",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                            CredentialSecretReadResult.NotConfigured -> Text(
                                "该字段已不存在。",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                            null -> Text(
                                "正在读取…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                    if (authenticationErrorField == entry.field.id) {
                        authenticationError?.let {
                            Text(
                                it,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                }
                if (index != fields.lastIndex) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
                }
            }
            TextButton(
                onClick = {
                    hideSavedSecret()
                    cancelAuthentication()
                    chosen = null
                    editing = true
                    error = null
                },
                enabled = !busy && !loadError,
                modifier = Modifier.padding(top = 4.dp)
            ) { Text("添加具名字段") }
        } else {
            declared.forEach { field ->
                val saved = fields.firstOrNull { it.field.id == field.id }
                val mismatch = saved != null && saved.field.type != field.type
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(field.id)
                        Text(
                            "${field.type} · ${if (field.required) "必需" else "可选"} · " +
                                (if (mismatch) "类型不匹配" else namedStatusLabel(saved?.state ?: CredentialSecretState.NotConfigured)) +
                                if (saved?.oauthRestricted == true) " · 旧受限凭据，需删除后重新导入" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (saved?.oauthRestricted == true) {
                        TextButton(onClick = { deleting = saved.field }, enabled = !busy) { Text("删除") }
                    }
                    TextButton(
                        onClick = {
                            chosen = NamedSecretField(field.id, field.type)
                            editing = true
                            error = null
                        },
                        enabled = !busy && !loadError && !mismatch && saved?.oauthRestricted != true
                    ) {
                        Text(if (saved == null) "手动补充" else "替换")
                    }
                }
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
    if (editing) {
        val input = remember(source.id, chosen) { TextFieldState() }
        var id by remember(source.id, chosen) { mutableStateOf(chosen?.id.orEmpty()) }
        var type by remember(source.id, chosen) { mutableStateOf(chosen?.type ?: NamedSecretType.Cookie) }
        var confirmReplace by remember(source.id, chosen) { mutableStateOf(false) }
        val lifecycle = lifecycleOwner.lifecycle
        DisposableEffect(lifecycle, input) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) input.edit { replace(0, length, "") }
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                input.edit { replace(0, length, "") }
            }
        }
        val present = fields.any { it.field.id == id }
        AlertDialog(
            onDismissRequest = { if (!busy) editing = false },
            title = { Text(if (present) "替换具名字段" else "手动添加字段") },
            text = {
                Column {
                    Text("账户：${source.label} · ${source.realm.orEmpty()}")
                    Text("用户提供的凭据；账户身份未经验证。", style = MaterialTheme.typography.bodySmall)
                    request?.description?.let { Text("扩展用途：$it", style = MaterialTheme.typography.bodySmall) }
                    OutlinedTextField(
                        value = id,
                        onValueChange = { id = it; confirmReplace = false },
                        enabled = chosen == null && !busy,
                        label = { Text("字段 ID") },
                        singleLine = true
                    )
                    if (chosen == null) {
                        Row {
                            NamedSecretType.entries.forEach { candidate ->
                                TextButton(onClick = { type = candidate }, enabled = !busy) {
                                    Text(if (type == candidate) "✓ ${candidate.name}" else candidate.name)
                                }
                            }
                        }
                    } else {
                        Text("类型：${type.name}")
                    }
                    OutlinedSecureTextField(
                        state = input,
                        label = { Text("字段值") },
                        textObfuscationMode = TextObfuscationMode.Hidden,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (present) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = confirmReplace, onCheckedChange = { confirmReplace = it }, enabled = !busy)
                            Text("确认替换此账户中已有字段")
                        }
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && (!present || confirmReplace), onClick = {
                    val field = runCatching { NamedSecretField(id, type) }.getOrNull()
                    if (field == null || input.text.isEmpty()) {
                        error = "字段 ID 或内容无效。"
                        return@TextButton
                    }
                    val value = input.text.toString()
                    busy = true
                    error = null
                    scope.launch {
                        val result = runCatching {
                            withContext(Dispatchers.IO) {
                                if (request != null) {
                                    val boundInstalled = requireNotNull(installed)
                                    repository.importNamedSecretForRequest(
                                        boundInstalled.manifest.id,
                                        requireNotNull(boundInstalled.installationInstanceId),
                                        request.id,
                                        request,
                                        source.id,
                                        field,
                                        value,
                                        confirmReplace
                                    ) {
                                        manager.installedExtensions().firstOrNull { it.manifest.id == boundInstalled.manifest.id }
                                    }
                                } else {
                                    repository.importNamedSecret(source.id, field, value, confirmReplace)
                                }
                            }
                        }
                        busy = false
                        result.onSuccess {
                            input.edit { replace(0, length, "") }
                            hideSavedSecret()
                            editing = false
                            revision++
                            manager.invalidateCredentialContext()
                            onChanged()
                        }.onFailure {
                            error = "保存失败：账户、字段或扩展请求可能已变化，请检查后重试。"
                        }
                    }
                }) { Text(if (busy) "保存中…" else "确认保存") }
            },
            dismissButton = { TextButton(onClick = { editing = false }, enabled = !busy) { Text("取消") } }
        )
    }
    deleting?.let { field ->
        AlertDialog(
            onDismissRequest = { if (!busy) deleting = null },
            title = { Text("删除具名字段？") },
            text = { Text("将删除账户 ${source.label} 的 ${field.id}；相关授权可能暂不可用。") },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        val result = runCatching {
                            withContext(Dispatchers.IO) { repository.deleteNamedSecret(source.id, field) }
                        }
                        busy = false
                        deleting = null
                        result.onSuccess {
                            hideSavedSecret()
                            revision++
                            manager.invalidateCredentialContext()
                            onChanged()
                        }.onFailure { error = "删除失败，请重试。" }
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }, enabled = !busy) { Text("取消") } }
        )
    }
}

internal fun namedStatusLabel(state: CredentialSecretState): String = when (state) {
    CredentialSecretState.Configured -> "已配置"
    CredentialSecretState.NotConfigured -> "缺失"
    CredentialSecretState.Unavailable -> "不可用"
}

private tailrec fun Context.findNamedFieldsFragmentActivity(): FragmentActivity? = when (this) {
    is FragmentActivity -> this
    is ContextWrapper -> baseContext.findNamedFieldsFragmentActivity()
    else -> null
}
