package ink.tenqui.flowtone.data.online.login

import ink.tenqui.flowtone.data.online.credential.CredentialResolutionError
import ink.tenqui.flowtone.data.online.credential.CredentialResolutionException
import ink.tenqui.flowtone.data.online.credential.CredentialSourceValidator
import ink.tenqui.flowtone.data.online.credential.RestrictedJsonExtractionResult
import ink.tenqui.flowtone.data.online.credential.RestrictedJsonFieldPath
import ink.tenqui.flowtone.data.online.credential.VerifiedRemoteAccountIdentity
import ink.tenqui.flowtone.data.online.network.ExtensionHttpMethod
import ink.tenqui.flowtone.data.online.network.ExtensionHttpRequest
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkGateway
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

internal enum class IdentityVerificationFailureKind {
    AuthenticationFailed,
    NetworkError,
    MalformedResponse,
    MissingRemoteAccountId
}

internal sealed interface IdentityVerificationOutcome {
    data class Verified(
        val identity: VerifiedRemoteAccountIdentity
    ) : IdentityVerificationOutcome

    data class Failed(
        val kind: IdentityVerificationFailureKind,
        val userMessage: String
    ) : IdentityVerificationOutcome

    data object Invalidated : IdentityVerificationOutcome
}

/**
 * 通过 Host [ExtensionNetworkGateway] 执行声明式暂存凭据身份核验：
 * - 不提前创建正式账户，不写入临时 CredentialGrant，不接触常驻 JS Isolate；
 * - 严格复用扩展已获准的网络 Origin、全局并发配额、10s 超时与带凭据请求禁止自动重定向机制；
 * - 请求发送前与响应返回后双重校验任务及扩展契约有效性，且绝不记录请求头或响应正文。
 */
internal class StagedLoginIdentityVerifier(
    private val gateway: ExtensionNetworkGateway = ExtensionNetworkGateway(),
    private val nowEpochMillis: () -> Long = System::currentTimeMillis
) {
    suspend fun verify(
        contract: BoundManualLoginContract,
        stagedSecrets: StagedLoginSecrets,
        isTaskAndContractValid: () -> Boolean
    ): IdentityVerificationOutcome {
        val verification = contract.identityVerification
            ?: return IdentityVerificationOutcome.Failed(
                kind = IdentityVerificationFailureKind.MalformedResponse,
                userMessage = "登录方法未声明身份验证配置。"
            )
        if (!isTaskAndContractValid()) {
            return IdentityVerificationOutcome.Invalidated
        }

        val outputsById = contract.outputs.associateBy { it.id }
        val client = gateway.createCredentialClientFor(
            extensionId = contract.identity.extensionId,
            capability = VerificationCapabilityTag,
            allowedPermissions = contract.networkPermissions
        ) { admission, requestId, targetUrl ->
            admission.requireActive()
            if (requestId != VerificationCredentialRequestId || targetUrl != verification.request.url) {
                throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_ORIGIN_DENIED)
            }
            if (!isTaskAndContractValid()) {
                throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_NOT_AUTHORIZED)
            }
            stagedSecrets.commitVerificationHeaders(
                verification = verification,
                outputsById = outputsById,
                targetUrl = targetUrl
            )
        }

        val response = try {
            client.execute(
                ExtensionHttpRequest(
                    method = verification.request.method,
                    url = verification.request.url,
                    headers = verification.request.headers,
                    body = if (verification.request.method == ExtensionHttpMethod.Post) ByteArray(0) else null,
                    credentialRequestId = VerificationCredentialRequestId
                )
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (resolutionError: CredentialResolutionException) {
            if (!isTaskAndContractValid()) {
                return IdentityVerificationOutcome.Invalidated
            }
            return when (resolutionError.code) {
                CredentialResolutionError.CREDENTIAL_ORIGIN_DENIED ->
                    IdentityVerificationOutcome.Failed(
                        kind = IdentityVerificationFailureKind.MalformedResponse,
                        userMessage = "身份验证接口未包含在扩展已获准的 HTTPS 网络权限中。"
                    )
                CredentialResolutionError.CREDENTIAL_MISSING,
                CredentialResolutionError.CREDENTIAL_SCHEME_UNSUPPORTED,
                CredentialResolutionError.CREDENTIAL_NOT_AUTHORIZED ->
                    IdentityVerificationOutcome.Failed(
                        kind = IdentityVerificationFailureKind.AuthenticationFailed,
                        userMessage = "录入的凭据缺少身份验证所需的有效字段或格式不受支持。"
                    )
                CredentialResolutionError.CREDENTIAL_UNAVAILABLE ->
                    IdentityVerificationOutcome.Invalidated
            }
        } catch (_: IOException) {
            return if (!isTaskAndContractValid()) {
                IdentityVerificationOutcome.Invalidated
            } else {
                IdentityVerificationOutcome.Failed(
                    kind = IdentityVerificationFailureKind.NetworkError,
                    userMessage = "无法连接平台身份验证服务，请检查网络连接后重试。"
                )
            }
        } catch (_: Exception) {
            return if (!isTaskAndContractValid()) {
                IdentityVerificationOutcome.Invalidated
            } else {
                IdentityVerificationOutcome.Failed(
                    kind = IdentityVerificationFailureKind.NetworkError,
                    userMessage = "身份验证请求暂时无法完成，请稍后重试。"
                )
            }
        }

        if (!isTaskAndContractValid()) {
            return IdentityVerificationOutcome.Invalidated
        }

        when (val status = response.statusCode) {
            401, 403 -> return IdentityVerificationOutcome.Failed(
                kind = IdentityVerificationFailureKind.AuthenticationFailed,
                userMessage = "凭据无效、已过期或未通过平台认证（HTTP $status），请检查后重新录入。"
            )
            in 300..399 -> return IdentityVerificationOutcome.Failed(
                kind = IdentityVerificationFailureKind.MalformedResponse,
                userMessage = "身份验证接口返回了重定向响应（HTTP $status），为保护凭据安全已中止请求。"
            )
            408, 429, in 500..599 -> return IdentityVerificationOutcome.Failed(
                kind = IdentityVerificationFailureKind.NetworkError,
                userMessage = "平台身份验证服务暂时繁忙或不可用（HTTP $status），可稍后点击重试。"
            )
            !in 200..299 -> return IdentityVerificationOutcome.Failed(
                kind = IdentityVerificationFailureKind.MalformedResponse,
                userMessage = "身份验证接口返回了异常状态（HTTP $status），未能核验账户身份。"
            )
        }

        val bodyBytes = response.body
        if (bodyBytes.isEmpty() || bodyBytes.size > MaxIdentityJsonBytes) {
            return IdentityVerificationOutcome.Failed(
                kind = IdentityVerificationFailureKind.MalformedResponse,
                userMessage = "平台返回的账户身份响应大小异常，不符合验证契约。"
            )
        }

        val rootObject = try {
            val decoded = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bodyBytes))
                .toString()
            JSONObject(decoded)
        } catch (_: Exception) {
            return IdentityVerificationOutcome.Failed(
                kind = IdentityVerificationFailureKind.MalformedResponse,
                userMessage = "平台返回的账户身份响应不是有效的 JSON 对象。"
            )
        } finally {
            bodyBytes.fill(0)
        }

        val idPath = RestrictedJsonFieldPath.parseOrNull(verification.response.accountIdPath)
            ?: return IdentityVerificationOutcome.Failed(
                kind = IdentityVerificationFailureKind.MalformedResponse,
                userMessage = "扩展声明的账户标识提取路径无效。"
            )
        val remoteAccountId = when (val extractedId = idPath.extractRequiredAccountId(rootObject)) {
            is RestrictedJsonExtractionResult.Value -> extractedId.value
            RestrictedJsonExtractionResult.Missing ->
                return IdentityVerificationOutcome.Failed(
                    kind = IdentityVerificationFailureKind.MissingRemoteAccountId,
                    userMessage = "平台响应中缺少可靠的远程账户唯一标识，无法确认账户归属。"
                )
            is RestrictedJsonExtractionResult.StructureMismatch ->
                return IdentityVerificationOutcome.Failed(
                    kind = IdentityVerificationFailureKind.MalformedResponse,
                    userMessage = "平台响应中的账户标识结构与扩展声明不符。"
                )
        }

        val displayName = verification.response.accountNamePath?.let { rawPath ->
            val path = RestrictedJsonFieldPath.parseOrNull(rawPath)
                ?: return IdentityVerificationOutcome.Failed(
                    kind = IdentityVerificationFailureKind.MalformedResponse,
                    userMessage = "扩展声明的账户名称提取路径无效。"
                )
            when (val extracted = path.extractOptionalDisplayName(rootObject)) {
                is RestrictedJsonExtractionResult.Value -> extracted.value
                RestrictedJsonExtractionResult.Missing -> null
                is RestrictedJsonExtractionResult.StructureMismatch ->
                    return IdentityVerificationOutcome.Failed(
                        kind = IdentityVerificationFailureKind.MalformedResponse,
                        userMessage = "平台响应中的账户名称字段格式与扩展声明不符。"
                    )
            }
        }

        val avatarUrl = verification.response.avatarPath?.let { rawPath ->
            val path = RestrictedJsonFieldPath.parseOrNull(rawPath)
                ?: return IdentityVerificationOutcome.Failed(
                    kind = IdentityVerificationFailureKind.MalformedResponse,
                    userMessage = "扩展声明的账户头像提取路径无效。"
                )
            when (val extracted = path.extractOptionalAvatarUrl(rootObject)) {
                is RestrictedJsonExtractionResult.Value -> extracted.value
                RestrictedJsonExtractionResult.Missing -> null
                is RestrictedJsonExtractionResult.StructureMismatch ->
                    return IdentityVerificationOutcome.Failed(
                        kind = IdentityVerificationFailureKind.MalformedResponse,
                        userMessage = "平台响应中的账户头像地址无效（需为公网 HTTPS URL）。"
                    )
            }
        }

        val verified = VerifiedRemoteAccountIdentity(
            remoteAccountId = remoteAccountId,
            displayName = displayName,
            avatarUrl = avatarUrl,
            verifiedAtEpochMillis = nowEpochMillis().coerceAtLeast(1L),
            verifiedByExtensionId = contract.identity.extensionId,
            verifiedByLoginMethodId = contract.identity.loginMethodId
        )
        if (CredentialSourceValidator.validateRemoteIdentity(verified).isNotEmpty()) {
            return IdentityVerificationOutcome.Failed(
                kind = IdentityVerificationFailureKind.MalformedResponse,
                userMessage = "核验得到的远程账户身份信息未通过安全校验。"
            )
        }
        return IdentityVerificationOutcome.Verified(verified)
    }

    companion object {
        private const val VerificationCapabilityTag = "login.identity_verify"
        private const val VerificationCredentialRequestId = "login_identity_verify"
        const val MaxIdentityJsonBytes = 256 * 1024
    }
}
