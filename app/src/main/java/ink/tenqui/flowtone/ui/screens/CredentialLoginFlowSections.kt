package ink.tenqui.flowtone.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import ink.tenqui.flowtone.data.online.credential.AccountExtensionAuthorizationState
import ink.tenqui.flowtone.data.online.credential.CredentialGrantRepository
import ink.tenqui.flowtone.data.online.credential.CredentialSource
import ink.tenqui.flowtone.data.online.credential.CredentialSourceRepository
import ink.tenqui.flowtone.data.online.credential.VerifiedRemoteAccountIdentity
import ink.tenqui.flowtone.data.online.login.AffectedAccountAuthorizationPreview
import ink.tenqui.flowtone.data.online.login.BoundBrowserLoginContract
import ink.tenqui.flowtone.data.online.login.BoundLoginContract
import ink.tenqui.flowtone.data.online.login.BoundOAuthLoginContract
import ink.tenqui.flowtone.data.online.login.BoundScriptLoginContract
import ink.tenqui.flowtone.data.online.login.IdentityVerificationFailureKind
import ink.tenqui.flowtone.data.online.login.LoginCommitOutcomeKind
import ink.tenqui.flowtone.data.online.login.MatchedExistingAccountCandidate
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.ui.components.OptionGroup
import ink.tenqui.flowtone.ui.components.PageTransitionScope

/**
 * 面向普通用户的通用登录流程头部文案。
 * 严禁直接包含内部 realm、CredentialSource ID、远程技术 ID、NamedSecretField 内部 ID 或字段映射结构。
 */
internal data class ManualLoginHeaderPresentation(
    val platformName: String,
    val methodTitle: String,
    val providerLine: String,
    val methodDescription: String?,
    val localHandlingNotice: String
)

internal data class ManualLoginCompletionPresentation(
    val title: String,
    val accountLabel: String,
    val platformName: String,
    val verifiedDisplayName: String?,
    val summaryText: String
)

internal sealed interface LoginSaveModeSelection {
    data class UpdateExisting(val sourceId: String) : LoginSaveModeSelection
    data object SaveAsNew : LoginSaveModeSelection
}

internal data class MatchedAccountCandidatePresentation(
    val sourceKey: String,
    val accountLabel: String,
    val providerNotice: String,
    val crossExtensionWarning: String?,
    val affectedGrantLines: List<String>
)

internal data class LoginEligibleExtensionItem(
    val installed: InstalledExtension,
    val statusLabel: String,
    val actionLabel: String,
    val alreadyAuthorized: Boolean
)

internal fun buildManualLoginHeaderPresentation(
    contract: BoundLoginContract
): ManualLoginHeaderPresentation = ManualLoginHeaderPresentation(
    platformName = contract.platformName,
    methodTitle = contract.displayTitle,
    providerLine = "由 ${contract.extensionAuthor} 提供 · 来源扩展：${contract.extensionName}",
    methodDescription = contract.methodDescription,
    localHandlingNotice = when {
        contract is BoundOAuthLoginContract ->
            "将通过系统浏览器或 Custom Tabs 执行标准 OAuth 2.0（PKCE）授权，并在应用安全网关内换取令牌，不会使用 WebView、不会暴露给常驻脚本或自动向任何扩展授权。"
        contract is BoundBrowserLoginContract ->
            "将在独立临时 WebView 会话中打开平台登录网页；仅在你点击“完成登录”后按声明读取目标地址会话 Cookie，随后立即销毁临时会话，不会向网页注入扩展脚本或自动向任何扩展授权。"
        contract is BoundScriptLoginContract ->
            "将在独立一次性登录沙盒中执行此扩展的登录流程：仅在你主动点击操作按钮时向该沙盒提交对应输入，并允许脚本发往此扩展已获准的 HTTPS 域名；密码与验证码不落盘，完成后立即销毁临时沙盒，不会暴露给常驻脚本或自动授予扩展访问权限。"
        contract.identityVerification == null ->
            "输入内容仅在本地解析并加密保存，不会启动扩展脚本、发起网络请求或自动向任何扩展授权。"
        else ->
            "凭据在本地提取后将通过应用安全网关向扩展声明的平台接口核验账户身份，不会暴露给常驻脚本或自动授予扩展访问权限。"
    }
)

internal fun buildManualLoginCompletionPresentation(
    contract: BoundLoginContract,
    savedAccount: CredentialSource,
    outcomeKind: LoginCommitOutcomeKind = LoginCommitOutcomeKind.CreatedNewAccount
): ManualLoginCompletionPresentation {
    val remoteDisplayName = savedAccount.remoteIdentity?.displayName
    return when {
        outcomeKind == LoginCommitOutcomeKind.UpdatedExistingAccount -> ManualLoginCompletionPresentation(
            title = "账户凭据已更新",
            accountLabel = savedAccount.label,
            platformName = contract.platformName,
            verifiedDisplayName = remoteDisplayName,
            summaryText = "已通过远程账户身份核验并更新账户“${savedAccount.label}”（所属平台：${contract.platformName}）的登录凭据。" +
                "兼容的既有扩展授权已保留，身份核验仅代表当前时刻状态，未自动新增或扩大任何扩展访问权限。"
        )
        contract.identityVerification != null && savedAccount.remoteIdentity != null ->
            ManualLoginCompletionPresentation(
                title = "凭据已验证并保存",
                accountLabel = savedAccount.label,
                platformName = contract.platformName,
                verifiedDisplayName = remoteDisplayName,
                summaryText = "已通过远程账户身份核验并创建新账户“${savedAccount.label}”（所属平台：${contract.platformName}）。" +
                    "本次核验仅确认保存时刻的账户归属，不代表凭据后续持续有效，也未自动向任何扩展授予访问权限。"
            )
        contract is BoundOAuthLoginContract -> ManualLoginCompletionPresentation(
            title = "OAuth 凭据已保存",
            accountLabel = savedAccount.label,
            platformName = contract.platformName,
            verifiedDisplayName = null,
            summaryText = "已完成标准 OAuth 授权并创建新账户“${savedAccount.label}”（所属平台：${contract.platformName}）。" +
                "此登录方法未声明远程账户资料接口（尚未核验远程账户标识），也未自动向任何扩展授予访问权限。"
        )
        contract is BoundBrowserLoginContract -> ManualLoginCompletionPresentation(
            title = "网页登录凭据已保存",
            accountLabel = savedAccount.label,
            platformName = contract.platformName,
            verifiedDisplayName = null,
            summaryText = "已从独立临时网页会话提取声明凭据并创建新账户“${savedAccount.label}”（所属平台：${contract.platformName}），临时网页 Profile 已清理销毁。" +
                "此登录方法未声明远程账户资料接口（尚未核验远程账户标识），也未自动向任何扩展授予访问权限。"
        )
        contract is BoundScriptLoginContract -> ManualLoginCompletionPresentation(
            title = "登录凭据已保存",
            accountLabel = savedAccount.label,
            platformName = contract.platformName,
            verifiedDisplayName = null,
            summaryText = "已完成一次性登录沙盒校验并创建新账户“${savedAccount.label}”（所属平台：${contract.platformName}），一次性登录沙盒已销毁。" +
                "此登录方法未声明远程账户资料接口（尚未核验远程账户标识），也未自动向任何扩展授予访问权限。"
        )
        else -> ManualLoginCompletionPresentation(
            title = "凭据已保存",
            accountLabel = savedAccount.label,
            platformName = contract.platformName,
            verifiedDisplayName = null,
            summaryText = "凭据已保存，尚未验证。已创建新账户“${savedAccount.label}”（所属平台：${contract.platformName}）。" +
                "当前凭据仅完成本地格式校验与加密存储，未向远程平台验证账户身份，也未自动向任何扩展授予访问权限。"
        )
    }
}

internal fun defaultLoginSaveModeSelection(
    matchedAccounts: List<MatchedExistingAccountCandidate>
): LoginSaveModeSelection {
    val primary = matchedAccounts.firstOrNull() ?: return LoginSaveModeSelection.SaveAsNew
    // 跨扩展匹配默认不预选覆盖，防止不同扩展的身份命名空间差异或不受信任声明被误确认覆盖。
    return if (primary.sameExtensionOrigin) {
        LoginSaveModeSelection.UpdateExisting(primary.source.id)
    } else {
        LoginSaveModeSelection.SaveAsNew
    }
}

internal fun buildMatchedAccountCandidatePresentations(
    contract: BoundLoginContract,
    matchedAccounts: List<MatchedExistingAccountCandidate>
): List<MatchedAccountCandidatePresentation> = matchedAccounts.map { candidate ->
    val crossExtensionWarning = if (candidate.sameExtensionOrigin) {
        null
    } else {
        val previousProvider = candidate.previousVerifierExtensionName
            ?.let { "“$it”" }
            ?: "其他扩展"
        "来源提示：该账户此前由${previousProvider}完成核验；不同扩展返回的账户标识可能处于不同命名空间，" +
            "请确认你信任“${contract.extensionName}”后再选择更新此账户。"
    }
    val affectedLines = if (candidate.affectedAuthorizations.isEmpty()) {
        listOf("当前尚未向任何扩展授权此账户")
    } else {
        candidate.affectedAuthorizations.map(::formatAffectedAuthorizationLine)
    }
    MatchedAccountCandidatePresentation(
        sourceKey = candidate.source.id,
        accountLabel = candidate.source.label,
        providerNotice = "本次登录提供扩展：${contract.extensionName}（由 ${contract.extensionAuthor} 提供）",
        crossExtensionWarning = crossExtensionWarning,
        affectedGrantLines = affectedLines
    )
}

private fun formatAffectedAuthorizationLine(
    preview: AffectedAccountAuthorizationPreview
): String = when {
    preview.remainsReadyAfterUpdate -> "${preview.extensionName}：更新后保留授权且继续可用"
    preview.authorizationValid -> "${preview.extensionName}：更新后缺少部分所需字段，授权将暂停可用"
    else -> "${preview.extensionName}：既有授权已失效，需重新确认"
}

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

internal fun buildLoginEligibleExtensionItems(
    savedAccount: CredentialSource,
    installedExtensions: List<InstalledExtension>,
    sourceRepository: CredentialSourceRepository,
    grantRepository: CredentialGrantRepository? = null
): List<LoginEligibleExtensionItem> {
    val eligible = eligibleExtensionsForSavedAccount(savedAccount, installedExtensions, sourceRepository)
    if (eligible.isEmpty()) return emptyList()
    val grantStatesByExtId = grantRepository
        ?.evaluateForCredentialSource(savedAccount.id, installedExtensions)
        ?.extensions
        ?.associate { it.extensionId to it.state }
        .orEmpty()

    return eligible.map { installed ->
        when (grantStatesByExtId[installed.manifest.id]) {
            AccountExtensionAuthorizationState.Authorized -> LoginEligibleExtensionItem(
                installed = installed,
                statusLabel = "已保留有效授权",
                actionLabel = "管理授权",
                alreadyAuthorized = true
            )
            AccountExtensionAuthorizationState.CredentialUnavailable -> LoginEligibleExtensionItem(
                installed = installed,
                statusLabel = "已授权，部分字段待补充",
                actionLabel = "查看授权",
                alreadyAuthorized = false
            )
            AccountExtensionAuthorizationState.AuthorizationInvalid -> LoginEligibleExtensionItem(
                installed = installed,
                statusLabel = "授权需重新确认",
                actionLabel = "前往凭据授权",
                alreadyAuthorized = false
            )
            null -> LoginEligibleExtensionItem(
                installed = installed,
                statusLabel = "尚未授权",
                actionLabel = "前往凭据授权",
                alreadyAuthorized = false
            )
        }
    }
}

@Composable
internal fun CredentialLoginHeaderCard(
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
internal fun CredentialIdentityVerifyingCard(
    platformName: String,
    modifier: Modifier = Modifier
) {
    OptionGroup(
        title = "正在核验账户身份",
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(22.dp),
                strokeWidth = 2.4.dp
            )
            Spacer(Modifier.width(14.dp))
            Text(
                text = "正在向“$platformName”验证所录凭据并识别关联账户，请稍候…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
internal fun CredentialIdentityVerificationFailedCard(
    failureKind: IdentityVerificationFailureKind,
    userMessage: String,
    onRetryVerification: () -> Unit,
    onReturnToEditing: () -> Unit,
    returnActionLabel: String = "重新录入凭据",
    modifier: Modifier = Modifier
) {
    val groupTitle = when (failureKind) {
        IdentityVerificationFailureKind.AuthenticationFailed -> "凭据未能通过平台验证"
        IdentityVerificationFailureKind.NetworkError -> "身份验证请求失败"
        IdentityVerificationFailureKind.MalformedResponse -> "身份验证响应异常"
        IdentityVerificationFailureKind.MissingRemoteAccountId -> "未能识别平台账户标识"
    }
    OptionGroup(
        title = groupTitle,
        modifier = modifier
    ) {
        Text(
            text = userMessage,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error
        )
        Text(
            text = "声明了身份验证的登录方式在验证通过前不会创建或修改任何账户。你可以重试验证、重新发起登录或取消退出。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp)
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
        ) {
            TextButton(onClick = onReturnToEditing) {
                Text(returnActionLabel)
            }
            OutlinedButton(onClick = onRetryVerification) {
                Text("重试验证")
            }
        }
    }
}

internal fun LazyListScope.credentialLoginSaveConfirmationItems(
    pageScope: PageTransitionScope,
    header: ManualLoginHeaderPresentation,
    verifiedIdentity: VerifiedRemoteAccountIdentity?,
    candidatePresentations: List<MatchedAccountCandidatePresentation>,
    saveModeSelection: LoginSaveModeSelection,
    onSaveModeChange: (LoginSaveModeSelection) -> Unit,
    accountNameDraft: String,
    onAccountNameChange: (String) -> Unit,
    validationError: String?,
    isBusy: Boolean,
    returnActionLabel: String = "重新录入凭据",
    onReturnToInputEditing: () -> Unit
) {
    val hasMatchedAccounts = candidatePresentations.isNotEmpty()
    val hasVerifiedCard = verifiedIdentity != null
    val totalGroups = 2 + (if (hasVerifiedCard) 1 else 0)
    var groupOrder = 0

    item(key = "header") {
        CredentialLoginHeaderCard(
            header = header,
            modifier = pageScope.elementModifier(groupOrder++, totalGroups)
        )
    }

    if (verifiedIdentity != null) {
        val verifiedOrder = groupOrder++
        item(key = "verified-identity") {
            CredentialVerifiedRemoteIdentityCard(
                platformName = header.platformName,
                verifiedIdentity = verifiedIdentity,
                modifier = pageScope.elementModifier(verifiedOrder, totalGroups)
            )
        }
    }

    val saveCardOrder = groupOrder
    item(key = "save-confirmation") {
        if (!hasMatchedAccounts) {
            OptionGroup(
                title = "保存为新账户",
                modifier = pageScope.elementModifier(saveCardOrder, totalGroups)
            ) {
                Text(
                    text = if (verifiedIdentity != null) {
                        "已确认远程平台账户身份，当前未发现同一账户的历史记录；请设置账户名称后保存。保存后不会自动向任何扩展授予访问权限。"
                    } else {
                        "已完成本地凭据格式提取，尚未经过远程平台身份验证；请为新账户命名后保存。保存后不会自动向任何扩展授予访问权限。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                AccountLabelInputField(
                    accountNameDraft = accountNameDraft,
                    onAccountNameChange = onAccountNameChange,
                    platformName = header.platformName,
                    validationError = validationError,
                    enabled = !isBusy
                )
                ReturnToEditingRow(
                    label = returnActionLabel,
                    enabled = !isBusy,
                    onClick = onReturnToInputEditing
                )
            }
        } else {
            OptionGroup(
                title = "检测到同一平台账户",
                modifier = pageScope.elementModifier(saveCardOrder, totalGroups)
            ) {
                Text(
                    text = "已找到与此远程账户匹配的本地账户记录。请选择更新已有账户凭据，或另存为独立的新账户：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                candidatePresentations.forEach { candidate ->
                    key(candidate.sourceKey) {
                        val selected = saveModeSelection == LoginSaveModeSelection.UpdateExisting(candidate.sourceKey)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp)
                                .clickable(enabled = !isBusy) {
                                    onSaveModeChange(LoginSaveModeSelection.UpdateExisting(candidate.sourceKey))
                                }
                                .padding(vertical = 4.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(
                                    selected = selected,
                                    onClick = {
                                        onSaveModeChange(LoginSaveModeSelection.UpdateExisting(candidate.sourceKey))
                                    },
                                    enabled = !isBusy
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "更新已有账户“${candidate.accountLabel}”",
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = candidate.providerNotice,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 2.dp)
                                    )
                                }
                            }
                            Column(modifier = Modifier.padding(start = 48.dp, top = 4.dp)) {
                                candidate.crossExtensionWarning?.let { warning ->
                                    Text(
                                        text = warning,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.padding(bottom = 6.dp)
                                    )
                                }
                                Text(
                                    text = "关联扩展授权影响：",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                candidate.affectedGrantLines.forEach { line ->
                                    Text(
                                        text = "• $line",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 2.dp)
                                    )
                                }
                            }
                        }
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f),
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                }

                val saveNewSelected = saveModeSelection is LoginSaveModeSelection.SaveAsNew
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .clickable(enabled = !isBusy) {
                            onSaveModeChange(LoginSaveModeSelection.SaveAsNew)
                        }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = saveNewSelected,
                        onClick = { onSaveModeChange(LoginSaveModeSelection.SaveAsNew) },
                        enabled = !isBusy
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "另存为新账户",
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "不修改已有账户凭据与授权，单独创建一条新的账户记录",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                }

                if (saveNewSelected) {
                    AccountLabelInputField(
                        accountNameDraft = accountNameDraft,
                        onAccountNameChange = onAccountNameChange,
                        platformName = header.platformName,
                        validationError = validationError,
                        enabled = !isBusy
                    )
                } else if (validationError != null) {
                    Text(
                        text = validationError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }

                ReturnToEditingRow(
                    label = returnActionLabel,
                    enabled = !isBusy,
                    onClick = onReturnToInputEditing
                )
            }
        }
    }
}

@Composable
private fun CredentialVerifiedRemoteIdentityCard(
    platformName: String,
    verifiedIdentity: VerifiedRemoteAccountIdentity,
    modifier: Modifier = Modifier
) {
    OptionGroup(
        title = "已核验平台账户",
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.size(46.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    val avatarUrl = verifiedIdentity.avatarUrl
                    if (avatarUrl != null) {
                        AsyncImage(
                            model = avatarUrl,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize().clip(CircleShape)
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.AccountCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = verifiedIdentity.displayName ?: "$platformName 已验证账户",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "已通过平台接口确认账户身份（仅代表当前核验时刻状态）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
    }
}

@Composable
private fun AccountLabelInputField(
    accountNameDraft: String,
    onAccountNameChange: (String) -> Unit,
    platformName: String,
    validationError: String?,
    enabled: Boolean
) {
    OutlinedTextField(
        value = accountNameDraft,
        onValueChange = onAccountNameChange,
        label = { Text("账户名称") },
        placeholder = { Text("例如：$platformName 账户") },
        isError = validationError != null,
        supportingText = {
            Text(validationError ?: "用于区分你保存的不同平台账户（1–80 个字符）")
        },
        singleLine = true,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
    )
}

@Composable
private fun ReturnToEditingRow(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        horizontalArrangement = Arrangement.End
    ) {
        TextButton(onClick = onClick, enabled = enabled) {
            Text(label)
        }
    }
}

internal fun LazyListScope.credentialLoginCompletedItems(
    pageScope: PageTransitionScope,
    completion: ManualLoginCompletionPresentation,
    savedAccountId: String,
    eligibleExtensionItems: List<LoginEligibleExtensionItem>,
    onOpenAccountDetail: (String) -> Unit,
    onOpenExtensionCredentialGrants: (InstalledExtension) -> Unit
) {
    val totalGroups = if (eligibleExtensionItems.isNotEmpty()) 2 else 1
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
            val platformLine = if (completion.verifiedDisplayName != null) {
                "所属平台：${completion.platformName} · 远程账户：${completion.verifiedDisplayName}"
            } else {
                "所属平台：${completion.platformName}"
            }
            Text(
                text = platformLine,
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
                TextButton(onClick = { onOpenAccountDetail(savedAccountId) }) {
                    Text("查看账户详情")
                }
            }
        }
    }

    if (eligibleExtensionItems.isNotEmpty()) {
        item(key = "eligible-extensions") {
            OptionGroup(
                title = "扩展凭据授权",
                modifier = pageScope.elementModifier(1, totalGroups)
            ) {
                Text(
                    text = "以下已安装扩展的凭据请求与此账户匹配。扩展访问权限与登录相互独立，如需新增或调整授权，请前往对应扩展页面手动确认。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                eligibleExtensionItems.forEachIndexed { index, item ->
                    key(item.installed.manifest.id) {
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
                                        installed = item.installed,
                                        modifier = Modifier.size(24.dp)
                                    )
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.installed.manifest.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = item.statusLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (item.alreadyAuthorized) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(top = 2.dp)
                                )
                            }
                            TextButton(
                                onClick = { onOpenExtensionCredentialGrants(item.installed) }
                            ) {
                                Text(item.actionLabel)
                            }
                        }
                    }
                    if (index != eligibleExtensionItems.lastIndex) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f)
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun CredentialLoginBottomBar(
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
