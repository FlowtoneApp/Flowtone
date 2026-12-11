package ink.tenqui.flowtone.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import ink.tenqui.flowtone.app.ExtensionDiscardChangesConfirmation
import ink.tenqui.flowtone.data.online.ExtensionManager
import ink.tenqui.flowtone.data.online.credential.AccountAuthorizationSummary
import ink.tenqui.flowtone.data.online.credential.AccountExtensionAuthorization
import ink.tenqui.flowtone.data.online.credential.AccountExtensionAuthorizationState
import ink.tenqui.flowtone.data.online.credential.AggregatedLoginMethod
import ink.tenqui.flowtone.data.online.credential.AggregatedLoginPlatform
import ink.tenqui.flowtone.data.online.credential.CredentialGrantRepository
import ink.tenqui.flowtone.data.online.credential.CredentialRealm
import ink.tenqui.flowtone.data.online.credential.CredentialSource
import ink.tenqui.flowtone.data.online.credential.CredentialSourceInput
import ink.tenqui.flowtone.data.online.credential.CredentialSourceRepository
import ink.tenqui.flowtone.data.online.credential.CredentialSourceValidator
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodCatalog
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.ui.components.FlowtoneModalOverlayShell
import ink.tenqui.flowtone.ui.components.FlowtoneModalPanel
import ink.tenqui.flowtone.ui.components.OptionGroup
import ink.tenqui.flowtone.ui.components.PageTransitionPhase
import ink.tenqui.flowtone.ui.components.PageTransitionScope
import ink.tenqui.flowtone.ui.components.SettingsOptionSurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class CredentialHomeAccountItem(
    val source: CredentialSource,
    val platformName: String,
    val authorizationSummary: AccountAuthorizationSummary,
    val reauthRequired: Boolean = false
)

internal fun credentialAccountExtensionCountLabel(summary: AccountAuthorizationSummary): String = when {
    summary.authorizedExtensionCount > 0 -> "已授权 ${summary.authorizedExtensionCount} 个扩展"
    summary.invalidExtensionCount > 0 -> "${summary.invalidExtensionCount} 个扩展授权已失效"
    else -> "尚未授权扩展"
}

internal fun credentialAccountHomeSubtitle(item: CredentialHomeAccountItem): String =
    when {
        item.source.isLegacyUnsupported ->
            "${ExtensionLoginMethodCatalog.LegacyRetiredPlatformLabel} · 可打开后移除"
        item.reauthRequired ->
            "${item.platformName} · 登录已过期，请重新登录 · ${credentialAccountExtensionCountLabel(item.authorizationSummary)}"
        else ->
            "${item.platformName} · 已保存账户 · ${credentialAccountExtensionCountLabel(item.authorizationSummary)}"
    }

internal fun accountExtensionAuthStateLabel(state: AccountExtensionAuthorizationState): String = when (state) {
    AccountExtensionAuthorizationState.Authorized -> "已授权"
    AccountExtensionAuthorizationState.CredentialUnavailable -> "当前凭据不可用"
    AccountExtensionAuthorizationState.AuthorizationInvalid -> "授权已失效"
}

internal fun credentialSourceStatus(source: CredentialSource): String =
    if (source.isLegacyUnsupported) "旧版固定凭据已停用，可打开后移除" else "已保存账户"

internal fun credentialSourceSummary(source: CredentialSource): String =
    if (source.isLegacyUnsupported) {
        ExtensionLoginMethodCatalog.LegacyRetiredPlatformLabel
    } else {
        source.realm.orEmpty()
    }

@Composable
internal fun CredentialSourcesScreen(
    pageScope: PageTransitionScope,
    onOpenAccountDetail: (String) -> Unit,
    onOpenPlatformLogin: (String, String) -> Unit,
    onOpenAdvanced: (String?) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val sourceRepository = remember(context) { CredentialSourceRepository.from(context) }
    val grantRepository = remember(context) { CredentialGrantRepository.from(context) }
    val extensionManager = remember(context) { ExtensionManager.get(context) }
    val runtimeState by extensionManager.runtimeState.collectAsState()
    var accounts by remember { mutableStateOf<List<CredentialHomeAccountItem>>(emptyList()) }
    var platforms by remember { mutableStateOf<List<AggregatedLoginPlatform>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf(false) }
    var refreshGeneration by remember { mutableIntStateOf(0) }
    var hasBeenCurrent by remember { mutableStateOf(false) }

    LaunchedEffect(refreshGeneration, runtimeState.generation, runtimeState.accountContextGeneration) {
        val result = runCatching {
            withContext(Dispatchers.IO) {
                val installed = extensionManager.installedExtensionsSnapshot()
                val aggregatedPlatforms = extensionManager.loginPlatforms()
                val platformsByRealm = aggregatedPlatforms.associateBy { it.realm }
                val savedSources = sourceRepository.list()
                val summaries = grantRepository.evaluateForCredentialSources(savedSources, installed)
                val items = savedSources.map { source ->
                    CredentialHomeAccountItem(
                        source = source,
                        platformName = ExtensionLoginMethodCatalog.platformDisplayNameForAccount(
                            source = source,
                            platformsByRealm = platformsByRealm
                        ),
                        authorizationSummary = summaries[source.id]
                            ?: AccountAuthorizationSummary(source.id, emptyList()),
                        reauthRequired = sourceRepository.isOAuthReauthRequired(source)
                    )
                }
                items to aggregatedPlatforms
            }
        }
        result.onSuccess { (loadedAccounts, loadedPlatforms) ->
            accounts = loadedAccounts
            platforms = loadedPlatforms
            error = false
        }.onFailure {
            error = true
        }
        loading = false
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && !loading) refreshGeneration++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(pageScope.phase) {
        if (pageScope.phase == PageTransitionPhase.Current) {
            if (hasBeenCurrent && !loading) refreshGeneration++
            hasBeenCurrent = true
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, top = 16.dp, end = 20.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        item(key = "my-accounts") {
            OptionGroup(
                title = "我的账户",
                modifier = pageScope.elementModifier(0, 3)
            ) {
                if (loading && accounts.isEmpty()) {
                    Text(
                        "正在读取账户…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else if (error && accounts.isEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "账户状态暂时无法读取",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { refreshGeneration++ }) { Text("重试") }
                    }
                } else if (accounts.isEmpty()) {
                    Text(
                        "还没有已保存的账户。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    if (error) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "刷新失败，显示内容可能不是最新状态",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { refreshGeneration++ }) { Text("重试") }
                        }
                    }
                    accounts.forEachIndexed { index, item ->
                        key(item.source.id) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenAccountDetail(item.source.id) }
                                    .padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        item.source.label,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        credentialAccountHomeSubtitle(item),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (item.source.isLegacyUnsupported || item.reauthRequired) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 3.dp)
                                    )
                                }
                                Icon(
                                    Icons.Rounded.ChevronRight,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        if (index != accounts.lastIndex) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
                        }
                    }
                }
            }
        }

        item(key = "login-platforms") {
            OptionGroup(
                title = "登录",
                modifier = pageScope.elementModifier(1, 3)
            ) {
                if (loading && platforms.isEmpty()) {
                    Text(
                        "正在检查可用音乐平台…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else if (platforms.isEmpty()) {
                    Text(
                        "暂无可用登录方式。安装提供登录能力的扩展后，对应音乐平台会显示在这里。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    Text(
                        "选择音乐平台查看已注册的登录方式",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    platforms.forEachIndexed { index, platform ->
                        key(platform.realm) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenPlatformLogin(platform.realm, platform.platformName) }
                                    .padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        platform.platformName,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        "${platform.methods.size} 种登录方式",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 3.dp)
                                    )
                                }
                                Icon(
                                    Icons.Rounded.ChevronRight,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        if (index != platforms.lastIndex) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
                        }
                    }
                }
            }
        }

        item(key = "advanced-entry") {
            SettingsSectionRow(
                title = "高级管理",
                subtitle = "手动创建测试账户",
                icon = Icons.Rounded.Tune,
                onClick = { onOpenAdvanced(null) },
                modifier = pageScope.elementModifier(2, 3)
            )
        }
    }
}

@Composable
internal fun CredentialPlatformLoginScreen(
    realm: String,
    fallbackPlatformName: String,
    pageScope: PageTransitionScope,
    onOpenExecutableMethod: (AggregatedLoginMethod) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val extensionManager = remember(context) { ExtensionManager.get(context) }
    val runtimeState by extensionManager.runtimeState.collectAsState()
    var platform by remember(realm) { mutableStateOf<AggregatedLoginPlatform?>(null) }
    var loading by remember(realm) { mutableStateOf(true) }
    var selectedMethod by remember(realm) { mutableStateOf<AggregatedLoginMethod?>(null) }

    LaunchedEffect(realm, runtimeState.generation) {
        val normalizedRealm = CredentialRealm.normalize(realm)
        platform = withContext(Dispatchers.IO) {
            extensionManager.loginPlatforms().firstOrNull { it.realm == normalizedRealm }
        }
        loading = false
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, top = 16.dp, end = 20.dp, bottom = 32.dp)
    ) {
        item(key = "methods") {
            OptionGroup(
                title = platform?.platformName ?: fallbackPlatformName,
                modifier = pageScope.elementModifier(0, 1)
            ) {
                val currentPlatform = platform
                if (loading && currentPlatform == null) {
                    Text(
                        "正在读取登录方式…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else if (currentPlatform == null || currentPlatform.methods.isEmpty()) {
                    Text(
                        "提供此平台登录能力的扩展已卸载或不可用。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    val hasExecutableMethod = currentPlatform.methods.any { it.executionAvailable }
                    Text(
                        if (hasExecutableMethod) {
                            "选择登录方式以录入并保存平台凭据；保存凭据不会自动向任何扩展授予访问权限。"
                        } else {
                            "当前平台仅存在未开放执行的登录能力声明，暂不可直接发起登录。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    currentPlatform.methods.forEachIndexed { index, method ->
                        key("${method.identity.extensionId}:${method.identity.loginMethodId}") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (method.executionAvailable) {
                                            onOpenExecutableMethod(method)
                                        } else {
                                            selectedMethod = method
                                        }
                                    }
                                    .padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        method.displayTitle,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val subtitle = when {
                                        method.executionAvailable -> method.providerSubtitle
                                        method.unavailableReason != null -> "${method.providerSubtitle} · 当前环境不可用"
                                        else -> "${method.providerSubtitle} · 暂不可执行"
                                    }
                                    Text(
                                        subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 3.dp)
                                    )
                                    val detailLine = method.unavailableReason ?: method.description
                                    detailLine?.let { desc ->
                                        Text(
                                            desc,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (method.unavailableReason != null) {
                                                MaterialTheme.colorScheme.error
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(top = 2.dp)
                                        )
                                    }
                                }
                                if (method.executionAvailable) {
                                    Spacer(Modifier.width(8.dp))
                                    Icon(
                                        Icons.Rounded.ChevronRight,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        if (index != currentPlatform.methods.lastIndex) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
                        }
                    }
                }
            }
        }
    }

    selectedMethod?.let { method ->
        FlowtoneModalOverlayShell(
            visible = true,
            shadowSafePadding = 12.dp,
            onDismissRequest = { selectedMethod = null }
        ) {
            FlowtoneModalPanel {
                Text(
                    if (method.unavailableReason != null) "当前登录方式不可用" else "暂不支持执行登录",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    method.unavailableReason
                        ?: "“${method.displayTitle}”（${method.providerSubtitle}，来源扩展：${method.extensionName}）已注册发现，但当前版本尚未开放扩展登录执行能力，不会创建账户或写入任何凭据。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 10.dp)
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = { selectedMethod = null }) { Text("知道了") }
                }
            }
        }
    }
}

@Composable
internal fun CredentialAccountDetailScreen(
    sourceId: String,
    pageScope: PageTransitionScope,
    onOpenExtensionCredentialGrants: (InstalledExtension) -> Unit,
    onOpenAdvanced: () -> Unit,
    onBack: () -> Unit,
    onDiscardChangesConfirmationChange: (ExtensionDiscardChangesConfirmation?) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val sourceRepository = remember(context) { CredentialSourceRepository.from(context) }
    val grantRepository = remember(context) { CredentialGrantRepository.from(context) }
    val extensionManager = remember(context) { ExtensionManager.get(context) }
    val runtimeState by extensionManager.runtimeState.collectAsState()
    var source by remember(sourceId) { mutableStateOf<CredentialSource?>(null) }
    var platformName by remember(sourceId) { mutableStateOf("") }
    var summary by remember(sourceId) { mutableStateOf(AccountAuthorizationSummary(sourceId, emptyList())) }
    var reauthRequired by remember(sourceId) { mutableStateOf(false) }
    var loading by remember(sourceId) { mutableStateOf(true) }
    var loadError by remember(sourceId) { mutableStateOf(false) }
    var renaming by remember(sourceId) { mutableStateOf(false) }
    var renameDraft by remember(sourceId) { mutableStateOf("") }
    var renameError by remember(sourceId) { mutableStateOf<String?>(null) }
    var savingRename by remember(sourceId) { mutableStateOf(false) }
    var deleting by remember(sourceId) { mutableStateOf(false) }
    var operationError by remember(sourceId) { mutableStateOf<String?>(null) }
    var refreshGeneration by remember(sourceId) { mutableIntStateOf(0) }
    var hasBeenCurrent by remember(sourceId) { mutableStateOf(false) }

    LaunchedEffect(sourceId, refreshGeneration, runtimeState.generation, runtimeState.accountContextGeneration) {
        val result = runCatching {
            withContext(Dispatchers.IO) {
                val loadedSource = sourceRepository.get(sourceId) ?: return@withContext null
                val installed = extensionManager.installedExtensionsSnapshot()
                val platformsByRealm = extensionManager.loginPlatforms().associateBy { it.realm }
                val resolvedPlatform = ExtensionLoginMethodCatalog.platformDisplayNameForAccount(
                    source = loadedSource,
                    platformsByRealm = platformsByRealm
                )
                val authSummary = grantRepository.evaluateForCredentialSource(sourceId, installed)
                val needsReauth = sourceRepository.isOAuthReauthRequired(loadedSource)
                Quadruple(loadedSource, resolvedPlatform, authSummary, needsReauth)
            }
        }
        val loaded = result.getOrNull()
        source = loaded?.source
        platformName = loaded?.platformName.orEmpty()
        summary = loaded?.summary ?: AccountAuthorizationSummary(sourceId, emptyList())
        reauthRequired = loaded?.reauthRequired == true
        loadError = loaded == null
        loading = false
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && !loading) refreshGeneration++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            onDiscardChangesConfirmationChange(null)
        }
    }

    LaunchedEffect(pageScope.phase) {
        if (pageScope.phase == PageTransitionPhase.Current) {
            if (hasBeenCurrent && !loading) refreshGeneration++
            hasBeenCurrent = true
        }
    }

    fun requestDelete(target: CredentialSource) {
        if (deleting || savingRename) return
        onDiscardChangesConfirmationChange(
            ExtensionDiscardChangesConfirmation(
                title = "移除账户？",
                message = "确定移除“${target.label}”？已保存的凭据字段及相关扩展授权都会被撤销并删除。",
                keepLabel = "取消",
                discardLabel = "移除",
                onKeepEditing = { onDiscardChangesConfirmationChange(null) },
                onDiscard = {
                    onDiscardChangesConfirmationChange(null)
                    deleting = true
                    operationError = null
                    scope.launch {
                        val result = runCatching {
                            withContext(Dispatchers.IO) { sourceRepository.delete(target.id) }
                        }
                        deleting = false
                        result.onSuccess { deleted ->
                            if (deleted) {
                                extensionManager.invalidateCredentialContext()
                                onBack()
                            } else {
                                operationError = "账户已不存在。"
                            }
                        }.onFailure {
                            operationError = "移除账户失败，请稍后重试。"
                        }
                    }
                }
            )
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, top = 16.dp, end = 20.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        if (loading && source == null) {
            item { Text("正在读取账户详情…", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        } else if (loadError || source == null) {
            item { Text("账户不存在或暂时无法读取。", color = MaterialTheme.colorScheme.error) }
        } else {
            val currentSource = source!!
            if (currentSource.isLegacyUnsupported) {
                item(key = "legacy-info") {
                    OptionGroup(
                        title = currentSource.label,
                        modifier = pageScope.elementModifier(0, 2)
                    ) {
                        Text(
                            ExtensionLoginMethodCatalog.LegacyRetiredPlatformLabel,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                        Text(
                            "此记录来自旧版固定凭据模型，不再用于扩展授权。你可以直接移除此记录。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
                item(key = "legacy-delete") {
                    RemoveAccountActionSurface(
                        deleting = deleting,
                        errorMessage = operationError,
                        onClick = { requestDelete(currentSource) },
                        modifier = pageScope.elementModifier(1, 2)
                    )
                }
            } else {
                item(key = "account-info") {
                    OptionGroup(
                        title = "账户信息",
                        modifier = pageScope.elementModifier(0, 4)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    currentSource.label,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    if (reauthRequired) {
                                        "所属平台：$platformName · 登录已过期，请重新登录"
                                    } else {
                                        "所属平台：$platformName · 已保存账户"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (reauthRequired) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                                currentSource.oauthBinding?.let { binding ->
                                    val oauthStatusLine = when {
                                        reauthRequired ->
                                            "OAuth 状态：访问令牌已失效或刷新未通过，请通过平台登录方式重新登录并选择更新此账户。"
                                        binding.refreshable ->
                                            "OAuth 状态：支持按需自动刷新访问令牌"
                                        else ->
                                            "OAuth 状态：单次访问令牌（平台未签发自动刷新令牌）"
                                    }
                                    Text(
                                        oauthStatusLine,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (reauthRequired) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.padding(top = 2.dp)
                                    )
                                }
                                currentSource.remoteIdentity?.let { remote ->
                                    val identitySummary = remote.displayName
                                        ?.let { "最近核验远程账户：$it（不代表凭据持续有效）" }
                                        ?: "已完成一次远程账户身份核验（不代表凭据持续有效）"
                                    Text(
                                        identitySummary,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 2.dp)
                                    )
                                }
                            }
                            TextButton(
                                onClick = {
                                    renameDraft = currentSource.label
                                    renameError = null
                                    renaming = true
                                },
                                enabled = !deleting && !savingRename
                            ) {
                                Text("修改名称")
                            }
                        }
                    }
                }

                item(key = "authorized-extensions") {
                    OptionGroup(
                        title = "扩展授权",
                        modifier = pageScope.elementModifier(1, 4)
                    ) {
                        if (summary.extensions.isEmpty()) {
                            Text(
                                "尚未向任何扩展授权此账户。可在扩展详情页的“凭据授权”中选择此账户。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 6.dp)
                            )
                        } else {
                            summary.extensions.forEachIndexed { index, item ->
                                key(item.extensionId) {
                                    AuthorizedExtensionLine(
                                        item = item,
                                        onClick = {
                                            item.installed?.let(onOpenExtensionCredentialGrants)
                                        }
                                    )
                                }
                                if (index != summary.extensions.lastIndex) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f)
                                    )
                                }
                            }
                        }
                    }
                }

                item(key = "advanced") {
                    SettingsSectionRow(
                        title = "高级管理",
                        subtitle = "管理具名凭据字段与查看服务标识",
                        icon = Icons.Rounded.Tune,
                        onClick = onOpenAdvanced,
                        modifier = pageScope.elementModifier(2, 4)
                    )
                }

                item(key = "remove") {
                    RemoveAccountActionSurface(
                        deleting = deleting,
                        errorMessage = operationError,
                        onClick = { requestDelete(currentSource) },
                        modifier = pageScope.elementModifier(3, 4)
                    )
                }
            }
        }
    }

    if (renaming && source != null) {
        val currentSource = source!!
        AlertDialog(
            onDismissRequest = { if (!savingRename) renaming = false },
            title = { Text("修改账户名称") },
            text = {
                Column {
                    OutlinedTextField(
                        value = renameDraft,
                        onValueChange = { renameDraft = it; renameError = null },
                        label = { Text("账户名称") },
                        isError = renameError != null,
                        supportingText = { renameError?.let { Text(it) } },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !savingRename,
                    onClick = {
                        val realm = currentSource.realm ?: return@TextButton
                        val input = CredentialSourceInput(renameDraft, realm)
                        val violations = CredentialSourceValidator.validateInput(input)
                        if (violations.isNotEmpty()) {
                            renameError = violations.first().reason
                            return@TextButton
                        }
                        savingRename = true
                        scope.launch {
                            val result = runCatching {
                                withContext(Dispatchers.IO) {
                                    sourceRepository.save(currentSource.id, input)
                                }
                            }
                            savingRename = false
                            result.onSuccess { updated ->
                                source = updated
                                renaming = false
                                extensionManager.invalidateCredentialContext()
                            }.onFailure {
                                renameError = "保存失败，请重试。"
                            }
                        }
                    }
                ) { Text(if (savingRename) "正在保存…" else "保存") }
            },
            dismissButton = {
                TextButton(onClick = { renaming = false }, enabled = !savingRename) { Text("取消") }
            }
        )
    }
}

@Composable
private fun AuthorizedExtensionLine(
    item: AccountExtensionAuthorization,
    onClick: () -> Unit
) {
    val clickable = item.installed != null
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (clickable) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.size(44.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (item.installed != null) {
                    ExtensionInstalledIcon(item.installed, Modifier.size(26.dp))
                } else {
                    Icon(
                        Icons.Rounded.Extension,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                item.extensionName,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                accountExtensionAuthStateLabel(item.state),
                style = MaterialTheme.typography.bodySmall,
                color = when (item.state) {
                    AccountExtensionAuthorizationState.Authorized -> MaterialTheme.colorScheme.primary
                    AccountExtensionAuthorizationState.CredentialUnavailable -> MaterialTheme.colorScheme.onSurfaceVariant
                    AccountExtensionAuthorizationState.AuthorizationInvalid -> MaterialTheme.colorScheme.error
                },
                modifier = Modifier.padding(top = 3.dp)
            )
        }
        if (clickable) {
            Icon(
                Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun RemoveAccountActionSurface(
    deleting: Boolean,
    errorMessage: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    SettingsOptionSurface(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = !deleting, onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Box(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (deleting) "正在移除…" else "移除账户",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error
                )
            }
            errorMessage?.let { message ->
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

/** 高级管理页面：已有账户提供具名字段与服务标识管理；无 sourceId 时提供手动创建测试账户入口。 */
@Composable
internal fun CredentialSourceEditScreen(
    sourceId: String?,
    pageScope: PageTransitionScope,
    onBack: () -> Unit,
    onCreatedAccount: (String) -> Unit,
    onBackActionChange: ((() -> Unit)?) -> Unit,
    onDiscardChangesConfirmationChange: (ExtensionDiscardChangesConfirmation?) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = remember(context) { CredentialSourceRepository.from(context) }
    val extensionManager = remember(context) { ExtensionManager.get(context) }
    var existing by remember(sourceId) { mutableStateOf<CredentialSource?>(null) }
    var sourceLoading by remember(sourceId) { mutableStateOf(sourceId != null) }
    var sourceLoadError by remember(sourceId) { mutableStateOf(false) }
    var label by remember(sourceId) { mutableStateOf("") }
    var realm by remember(sourceId) { mutableStateOf("") }
    var errors by remember(sourceId) { mutableStateOf(emptyMap<String, String>()) }
    var operationError by remember(sourceId) { mutableStateOf<String?>(null) }
    var saving by remember(sourceId) { mutableStateOf(false) }

    LaunchedEffect(sourceId) {
        if (sourceId == null) {
            sourceLoading = false
            return@LaunchedEffect
        }
        val result = runCatching { withContext(Dispatchers.IO) { repository.get(sourceId) } }
        existing = result.getOrNull()
        sourceLoadError = existing == null
        sourceLoading = false
    }

    val isManualCreate = sourceId == null
    val hasUnsavedChanges = isManualCreate && (label.isNotBlank() || realm.isNotBlank())

    fun requestBack() {
        if (saving) return
        if (!hasUnsavedChanges) onBack() else onDiscardChangesConfirmationChange(
            ExtensionDiscardChangesConfirmation(
                title = "放弃未保存的输入？",
                message = "未创建的测试账户信息将会丢失。",
                onKeepEditing = { onDiscardChangesConfirmationChange(null) },
                onDiscard = { onDiscardChangesConfirmationChange(null); onBack() }
            )
        )
    }

    val currentBackActionChange by rememberUpdatedState(onBackActionChange)
    val currentConfirmationChange by rememberUpdatedState(onDiscardChangesConfirmationChange)
    DisposableEffect(hasUnsavedChanges, saving) {
        currentBackActionChange(::requestBack)
        onDispose {
            currentBackActionChange(null)
            currentConfirmationChange(null)
        }
    }
    BackHandler(onBack = ::requestBack)

    fun createManualAccount() {
        if (saving || !isManualCreate) return
        val draft = CredentialSourceInput(label = label, realm = realm)
        val validation = CredentialSourceValidator.validateInput(draft)
        errors = validation.associate { it.field to it.reason }
        operationError = null
        if (validation.isNotEmpty()) return
        saving = true
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { repository.save(null, draft) }
            }
            saving = false
            result.onSuccess { created ->
                extensionManager.invalidateCredentialContext()
                onCreatedAccount(created.id)
            }.onFailure {
                operationError = "账户创建失败，请检查输入后重试。"
            }
        }
    }

    Column(modifier = modifier.fillMaxSize().imePadding()) {
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(start = 20.dp, top = 16.dp, end = 20.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            if (sourceLoading) {
                item { Text("正在读取高级管理信息…", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            } else if (sourceLoadError) {
                item { Text("账户不存在或暂时无法读取。", color = MaterialTheme.colorScheme.error) }
            } else if (isManualCreate) {
                item(key = "manual-create") {
                    OptionGroup(
                        title = "手动创建测试账户",
                        modifier = pageScope.elementModifier(0, 1)
                    ) {
                        Text(
                            "仅供开发调试或在缺少平台登录扩展时手动准备账户；创建后可继续添加具名凭据字段。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = label,
                            onValueChange = { label = it; errors = errors - "label" },
                            label = { Text("账户名称") },
                            isError = "label" in errors,
                            supportingText = { errors["label"]?.let { Text(it) } },
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = realm,
                            onValueChange = { realm = it; errors = errors - "realm" },
                            label = { Text("服务标识（realm）") },
                            isError = "realm" in errors,
                            supportingText = {
                                Text(
                                    if ("realm" in errors) {
                                        "请输入有效的服务域名，例如 music.example.com"
                                    } else {
                                        "用于限定账户所属服务范围，创建后不可修改"
                                    }
                                )
                            },
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                            singleLine = true
                        )
                    }
                }
            } else {
                val currentSource = existing!!
                if (currentSource.isLegacyUnsupported) {
                    item(key = "legacy-advanced") {
                        OptionGroup(
                            title = "旧版已停用凭据",
                            modifier = pageScope.elementModifier(0, 1)
                        ) {
                            Text(
                                "此记录不支持具名字段管理，请返回账户详情页面移除。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    item(key = "service-meta") {
                        OptionGroup(
                            title = "服务信息",
                            modifier = pageScope.elementModifier(0, 2)
                        ) {
                            Text(
                                currentSource.label,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                "服务标识（realm）：${currentSource.realm.orEmpty()}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                    item(key = "named-fields") {
                        OptionGroup(
                            title = "具名凭据字段",
                            modifier = pageScope.elementModifier(1, 2)
                        ) {
                            NamedCredentialFields(source = currentSource)
                        }
                    }
                }
            }
        }

        if (isManualCreate && !sourceLoading) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 12.dp)
                ) {
                    operationError?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                    }
                    Button(
                        onClick = ::createManualAccount,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                    ) { Text(if (saving) "正在创建…" else "创建并进入高级管理") }
                }
            }
        }
    }
}

private data class Quadruple(
    val source: CredentialSource,
    val platformName: String,
    val summary: AccountAuthorizationSummary,
    val reauthRequired: Boolean
)
