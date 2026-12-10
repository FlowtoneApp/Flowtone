package ink.tenqui.flowtone.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ink.tenqui.flowtone.data.online.login.BoundOAuthLoginContract
import ink.tenqui.flowtone.data.online.login.OAuthStepFailureKind
import ink.tenqui.flowtone.ui.components.OptionGroup

internal data class OAuthPreAuthorizePresentation(
    val platformName: String,
    val scopeSummary: String?,
    val refreshCapabilityLine: String,
    val securityNotice: String
)

internal fun buildOAuthPreAuthorizePresentation(
    contract: BoundOAuthLoginContract
): OAuthPreAuthorizePresentation {
    val scopes = contract.execution.scopes
    return OAuthPreAuthorizePresentation(
        platformName = contract.platformName,
        scopeSummary = if (scopes.isEmpty()) {
            null
        } else {
            scopes.joinToString(" · ")
        },
        refreshCapabilityLine = if (contract.execution.supportsRefreshToken) {
            "支持按需自动刷新访问令牌（具体取决于平台是否签发刷新令牌）"
        } else {
            "此登录方式仅获取单次有效期内的访问令牌，到期后需重新授权"
        },
        securityNotice = "点击下方“打开浏览器授权”后将跳转至系统浏览器或 Custom Tabs 完成平台登录。" +
            "Flowtone 不会读取你的平台密码，授权成功后也不会自动向其他扩展授予账户访问权限。"
    )
}

@Composable
internal fun CredentialOAuthPreAuthorizeCard(
    presentation: OAuthPreAuthorizePresentation,
    modifier: Modifier = Modifier
) {
    OptionGroup(
        title = "浏览器安全授权",
        modifier = modifier
    ) {
        Text(
            text = "即将在外部浏览器中向“${presentation.platformName}”请求登录授权",
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium
        )
        presentation.scopeSummary?.let { scopes ->
            Column(modifier = Modifier.padding(top = 8.dp)) {
                Text(
                    text = "请求权限范围",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = scopes,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
        Text(
            text = presentation.refreshCapabilityLine,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp)
        )
        Text(
            text = presentation.securityNotice,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp)
        )
    }
}

@Composable
internal fun CredentialOAuthAwaitingCallbackCard(
    platformName: String,
    onReopenBrowser: () -> Unit,
    modifier: Modifier = Modifier
) {
    OptionGroup(
        title = "等待浏览器授权完成",
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(22.dp),
                strokeWidth = 2.4.dp
            )
            Spacer(Modifier.width(14.dp))
            Text(
                text = "正在等待“$platformName”从浏览器返回授权结果…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            text = "若你已在浏览器中确认授权，页面将自动进入下一步。若你提前返回了应用或误关了浏览器标签页，可继续等待、重新打开浏览器，或点击底部取消本次登录。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp)
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.End
        ) {
            OutlinedButton(onClick = onReopenBrowser) {
                Text("重新打开浏览器")
            }
        }
    }
}

@Composable
internal fun CredentialOAuthExchangingTokenCard(
    platformName: String,
    modifier: Modifier = Modifier
) {
    OptionGroup(
        title = "正在完成令牌交换",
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
                text = "已收到授权回调，正在通过安全网关与“$platformName”交换访问令牌…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
internal fun CredentialOAuthExchangeFailedCard(
    failureKind: OAuthStepFailureKind,
    userMessage: String,
    onReopenBrowser: () -> Unit,
    modifier: Modifier = Modifier
) {
    val title = when (failureKind) {
        OAuthStepFailureKind.BrowserUnavailable -> "无法打开浏览器"
        OAuthStepFailureKind.AccessDenied -> "浏览器授权未确认"
        OAuthStepFailureKind.SessionExpired -> "授权会话已超时"
        OAuthStepFailureKind.AuthorizationError -> "平台未完成授权"
        OAuthStepFailureKind.InvalidCallback -> "授权回调无效"
        OAuthStepFailureKind.TokenExchangeRejected -> "令牌交换被拒绝"
        OAuthStepFailureKind.NetworkError -> "令牌交换网络异常"
        OAuthStepFailureKind.MalformedResponse -> "令牌响应不符合契约"
    }
    OptionGroup(
        title = title,
        modifier = modifier
    ) {
        Text(
            text = userMessage,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error
        )
        Text(
            text = "本次登录尚未创建或修改任何账户。你可以重新打开浏览器发起新的授权会话，或取消退出。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp)
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.End
        ) {
            OutlinedButton(onClick = onReopenBrowser) {
                Text("重新打开浏览器")
            }
        }
    }
}
