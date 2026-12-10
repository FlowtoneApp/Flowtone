package ink.tenqui.flowtone.data.online.oauth

import ink.tenqui.flowtone.data.online.configuration.ConfigurationFieldType
import ink.tenqui.flowtone.data.online.configuration.ConfigurationValue
import ink.tenqui.flowtone.data.online.configuration.ExtensionConfigStore
import ink.tenqui.flowtone.data.online.configuration.extensionConfigurationDraft
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginExecutionSpec
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodLimits
import ink.tenqui.flowtone.data.online.credential.LoginMethodOutputField
import ink.tenqui.flowtone.data.online.credential.NamedSecretField
import ink.tenqui.flowtone.data.online.credential.NamedSecretType
import ink.tenqui.flowtone.data.online.credential.OAuthClientIdSource
import ink.tenqui.flowtone.data.online.credential.OAuthRefreshContractSnapshot
import ink.tenqui.flowtone.data.online.credential.OAuthTokenOutputMapping
import ink.tenqui.flowtone.data.online.credential.RestrictedJsonExtractionResult
import ink.tenqui.flowtone.data.online.credential.RestrictedJsonFieldPath
import ink.tenqui.flowtone.data.online.login.SensitiveCharBuffer
import ink.tenqui.flowtone.data.online.login.StagedLoginSecrets
import ink.tenqui.flowtone.data.online.network.ExtensionHttpMethod
import ink.tenqui.flowtone.data.online.network.ExtensionHttpRequest
import ink.tenqui.flowtone.data.online.network.ExtensionHttpResponse
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkGateway
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkResourceExhaustedException
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermission
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

internal class OAuthClientIdNotConfiguredException(
    val fieldId: String,
    val fieldLabel: String
) : IllegalStateException("缺少 OAuth 公共客户端 Client ID 配置")

internal fun resolveOAuthClientId(
    installed: InstalledExtension,
    source: OAuthClientIdSource,
    configStore: ExtensionConfigStore?
): Result<String> {
    return when (source) {
        is OAuthClientIdSource.Literal -> {
            val value = source.value
            if (value.isEmpty() ||
                value != value.trim() ||
                value.length > ExtensionLoginMethodLimits.MaxOAuthClientIdLength ||
                value.any(Char::isISOControl)
            ) {
                Result.failure(IllegalArgumentException("OAuth clientId 声明非法"))
            } else {
                Result.success(value)
            }
        }
        is OAuthClientIdSource.FromConfiguration -> {
            val schema = installed.descriptor.configurationSchema
            val field = schema.fields.firstOrNull { it.id == source.fieldId }
                ?: return Result.failure(IllegalArgumentException("未找到 OAuth clientId 配置字段"))
            if (field.type != ConfigurationFieldType.Text) {
                return Result.failure(IllegalArgumentException("OAuth clientId 配置字段必须是非敏感文本类型"))
            }
            val saved = configStore?.load(installed.manifest.id).orEmpty()
            val effective = extensionConfigurationDraft(schema, saved)
            val resolved = (effective[field.id] as? ConfigurationValue.StringValue)
                ?.value
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?: return Result.failure(
                    OAuthClientIdNotConfiguredException(
                        fieldId = field.id,
                        fieldLabel = field.label
                    )
                )
            if (resolved.length > ExtensionLoginMethodLimits.MaxOAuthClientIdLength ||
                resolved.any(Char::isISOControl)
            ) {
                Result.failure(IllegalArgumentException("扩展配置中的 OAuth clientId 超长或包含非法字符"))
            } else {
                Result.success(resolved)
            }
        }
    }
}

internal enum class OAuthTokenExchangeFailureKind {
    AuthorizationRejected,
    NetworkError,
    MalformedResponse
}

internal sealed interface OAuthCodeExchangeOutcome {
    data class Exchanged(
        val stagedSecrets: StagedLoginSecrets,
        val refreshable: Boolean,
        val issuedAtEpochMillis: Long,
        val accessTokenExpiresAtEpochMillis: Long?
    ) : OAuthCodeExchangeOutcome {
        override fun toString(): String =
            "Exchanged(refreshable=$refreshable, hasExpiry=${accessTokenExpiresAtEpochMillis != null})"
    }

    data class Failed(
        val kind: OAuthTokenExchangeFailureKind,
        val userMessage: String
    ) : OAuthCodeExchangeOutcome

    data object Invalidated : OAuthCodeExchangeOutcome
}

internal sealed interface OAuthTokenRefreshOutcome {
    data class Refreshed(
        val accessToken: SensitiveCharBuffer,
        val rotatedRefreshToken: SensitiveCharBuffer?,
        val issuedAtEpochMillis: Long,
        val accessTokenExpiresAtEpochMillis: Long?
    ) : OAuthTokenRefreshOutcome {
        override fun toString(): String =
            "Refreshed(rotated=${rotatedRefreshToken != null}, hasExpiry=${accessTokenExpiresAtEpochMillis != null})"
    }

    data class RejectedRequiresReauth(
        val statusCode: Int,
        val safeOAuthError: String?
    ) : OAuthTokenRefreshOutcome

    data class UncertainOutcomeRequiresReauth(
        val reason: String
    ) : OAuthTokenRefreshOutcome

    data class TransientFailure(
        val reason: String
    ) : OAuthTokenRefreshOutcome
}

/**
 * 标准 RFC 6749 / RFC 7636 / RFC 8252 公共客户端 OAuth 2.0 授权 URL 构造与 Token 交换执行器：
 * - 安全关键参数（grant_type / code / client_id / redirect_uri / code_verifier / refresh_token / state / code_challenge）完全由宿主构造；
 * - 统一复用 [ExtensionNetworkGateway]，POST 请求永不跟随重定向；
 * - 未知有效期以 `null` 表示，绝不将其伪造为永久有效；
 * - 请求体与响应体字节数组在使用完毕后立即清零，不记录任何原始报文或令牌。
 */
internal class OAuthTokenExchanger(
    private val gateway: ExtensionNetworkGateway = ExtensionNetworkGateway(),
    private val nowEpochMillis: () -> Long = System::currentTimeMillis
) {
    fun buildAuthorizationUrl(
        execution: ExtensionLoginExecutionSpec.OAuthPkce,
        resolvedClientId: String,
        session: OAuthAuthorizationSession
    ): String {
        val baseUri = runCatching { URI(execution.authorizationEndpoint) }.getOrNull()
        require(
            baseUri != null &&
                baseUri.scheme.equals("https", ignoreCase = true) &&
                baseUri.rawUserInfo == null &&
                baseUri.rawQuery == null &&
                baseUri.rawFragment == null &&
                !baseUri.host.isNullOrBlank()
        ) { "OAuth 授权端点 URL 非法" }
        require(FlowtoneOAuthRedirectUris.isSupported(session.redirectUri)) { "OAuth 回调 URI 不受支持" }
        require(resolvedClientId.isNotBlank() && !resolvedClientId.any(Char::isISOControl)) { "OAuth clientId 非法" }

        val queryPairs = ArrayList<Pair<String, String>>(execution.extraAuthorizationParams.size + 7)
        execution.extraAuthorizationParams.forEach { (key, value) ->
            requireAllowedExtraParamKey(key)
            queryPairs += key to value
        }
        queryPairs += "response_type" to "code"
        queryPairs += "client_id" to resolvedClientId
        queryPairs += "redirect_uri" to session.redirectUri
        queryPairs += "state" to session.state
        queryPairs += "code_challenge" to session.codeChallenge
        queryPairs += "code_challenge_method" to session.codeChallengeMethod
        if (execution.scopes.isNotEmpty()) {
            queryPairs += "scope" to execution.scopes.joinToString(" ")
        }

        val encodedQuery = queryPairs.joinToString("&") { (key, value) ->
            "${encodeUriQueryComponent(key)}=${encodeUriQueryComponent(value)}"
        }
        return "${execution.authorizationEndpoint}?$encodedQuery"
    }

    suspend fun exchangeAuthorizationCode(
        extensionId: String,
        allowedPermissions: Set<NetworkOriginPermission>,
        outputs: List<LoginMethodOutputField>,
        execution: ExtensionLoginExecutionSpec.OAuthPkce,
        resolvedClientId: String,
        exchange: OAuthCodeExchange,
        isTaskAndContractValid: () -> Boolean
    ): OAuthCodeExchangeOutcome {
        try {
            exchange.consume()
        } catch (_: OAuthException) {
            return OAuthCodeExchangeOutcome.Failed(
                kind = OAuthTokenExchangeFailureKind.AuthorizationRejected,
                userMessage = "授权码已被消费或会话已失效，请重新发起授权。"
            )
        }
        if (!isTaskAndContractValid()) {
            return OAuthCodeExchangeOutcome.Invalidated
        }

        val outputsById = outputs.associateBy { it.id }
        val accessOutput = outputsById[execution.tokenMapping.accessTokenFieldId]
        if (accessOutput == null || accessOutput.type != NamedSecretType.Token || !accessOutput.required) {
            return OAuthCodeExchangeOutcome.Failed(
                kind = OAuthTokenExchangeFailureKind.MalformedResponse,
                userMessage = "扩展声明的 OAuth Access Token 输出映射无效。"
            )
        }
        val refreshOutput = if (execution.supportsRefreshToken) {
            val refreshId = execution.tokenMapping.refreshTokenFieldId
            val candidate = refreshId?.let(outputsById::get)
            if (candidate == null || candidate.type != NamedSecretType.Token) {
                return OAuthCodeExchangeOutcome.Failed(
                    kind = OAuthTokenExchangeFailureKind.MalformedResponse,
                    userMessage = "扩展声明的 OAuth Refresh Token 输出映射无效。"
                )
            }
            candidate
        } else {
            null
        }

        val bodyBytes = try {
            buildFormUrlEncodedBody { form ->
                execution.extraTokenParams.forEach { (key, value) ->
                    requireAllowedExtraParamKey(key)
                    form.appendStringParam(key, value)
                }
                form.appendStringParam("grant_type", "authorization_code")
                form.appendStringParam("code", exchange.code)
                form.appendStringParam("client_id", resolvedClientId)
                form.appendStringParam("redirect_uri", execution.redirectUri)
                form.appendStringParam("code_verifier", exchange.verifier)
            }
        } catch (_: Exception) {
            return OAuthCodeExchangeOutcome.Failed(
                kind = OAuthTokenExchangeFailureKind.MalformedResponse,
                userMessage = "OAuth Token 请求参数未通过安全校验。"
            )
        }

        val client = gateway.createClientFor(
            extensionId = extensionId,
            capability = TokenExchangeCapabilityTag,
            allowedPermissions = allowedPermissions
        )
        val response = try {
            client.execute(
                ExtensionHttpRequest(
                    method = ExtensionHttpMethod.Post,
                    url = execution.tokenEndpoint,
                    headers = TokenEndpointHeaders,
                    body = bodyBytes,
                    credentialRequestId = null
                )
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            return if (!isTaskAndContractValid()) {
                OAuthCodeExchangeOutcome.Invalidated
            } else {
                OAuthCodeExchangeOutcome.Failed(
                    kind = OAuthTokenExchangeFailureKind.MalformedResponse,
                    userMessage = "Token 端点未包含在扩展已获准的 HTTPS 网络权限中。"
                )
            }
        } catch (_: IOException) {
            return if (!isTaskAndContractValid()) {
                OAuthCodeExchangeOutcome.Invalidated
            } else {
                OAuthCodeExchangeOutcome.Failed(
                    kind = OAuthTokenExchangeFailureKind.NetworkError,
                    userMessage = "无法连接平台 Token 交换服务，请检查网络后重新授权。"
                )
            }
        } catch (_: Exception) {
            return if (!isTaskAndContractValid()) {
                OAuthCodeExchangeOutcome.Invalidated
            } else {
                OAuthCodeExchangeOutcome.Failed(
                    kind = OAuthTokenExchangeFailureKind.NetworkError,
                    userMessage = "Token 交换请求暂时无法完成，请重新发起授权。"
                )
            }
        } finally {
            bodyBytes.fill(0)
        }

        val parsed = try {
            if (!isTaskAndContractValid()) {
                response.body.fill(0)
                return OAuthCodeExchangeOutcome.Invalidated
            }
            when (val status = response.statusCode) {
                400, 401, 403 -> {
                    val safeError = extractSafeOAuthErrorCode(response.body)
                    val detail = if (safeError != null) "（$safeError）" else "（HTTP $status）"
                    return OAuthCodeExchangeOutcome.Failed(
                        kind = OAuthTokenExchangeFailureKind.AuthorizationRejected,
                        userMessage = "平台拒绝了授权码交换$detail，授权码可能已过期，请重新打开浏览器授权。"
                    )
                }
                in 300..399 -> return OAuthCodeExchangeOutcome.Failed(
                    kind = OAuthTokenExchangeFailureKind.MalformedResponse,
                    userMessage = "Token 端点返回了重定向响应（HTTP $status），为保护凭据安全已中止登录。"
                )
                408, 429, in 500..599 -> return OAuthCodeExchangeOutcome.Failed(
                    kind = OAuthTokenExchangeFailureKind.NetworkError,
                    userMessage = "平台授权服务暂时繁忙或不可用（HTTP $status），请稍后重新授权。"
                )
                !in 200..299 -> return OAuthCodeExchangeOutcome.Failed(
                    kind = OAuthTokenExchangeFailureKind.MalformedResponse,
                    userMessage = "Token 端点返回了异常状态（HTTP $status），未能获取访问令牌。"
                )
            }
            parseValidatedTokenPayload(
                response = response,
                accessTokenPath = execution.tokenMapping.accessTokenPath,
                refreshTokenPath = if (execution.supportsRefreshToken) {
                    execution.tokenMapping.refreshTokenPath ?: OAuthTokenOutputMapping.DefaultRefreshTokenPath
                } else {
                    null
                },
                expiresInPath = execution.tokenMapping.expiresInPath,
                tokenTypePath = execution.tokenMapping.tokenTypePath,
                acceptedTokenTypes = execution.tokenMapping.acceptedTokenTypes
            )
        } finally {
            response.body.fill(0)
        }

        return when (parsed) {
            is ParsedTokenPayload.Invalid -> OAuthCodeExchangeOutcome.Failed(
                kind = OAuthTokenExchangeFailureKind.MalformedResponse,
                userMessage = parsed.userMessage
            )
            is ParsedTokenPayload.Valid -> {
                val stagedBuffers = LinkedHashMap<NamedSecretField, SensitiveCharBuffer>(2)
                var ownershipTransferred = false
                try {
                    if (refreshOutput != null && refreshOutput.required && parsed.refreshToken == null) {
                        return OAuthCodeExchangeOutcome.Failed(
                            kind = OAuthTokenExchangeFailureKind.MalformedResponse,
                            userMessage = "平台未返回此登录方法要求的必填 Refresh Token。"
                        )
                    }
                    stagedBuffers[accessOutput.field] = parsed.accessToken
                    if (refreshOutput != null && parsed.refreshToken != null) {
                        stagedBuffers[refreshOutput.field] = parsed.refreshToken
                    } else {
                        parsed.refreshToken?.close()
                    }
                    val staged = StagedLoginSecrets.fromOwnedBuffers(stagedBuffers)
                    ownershipTransferred = true
                    OAuthCodeExchangeOutcome.Exchanged(
                        stagedSecrets = staged,
                        refreshable = refreshOutput != null && staged.declaredFields().contains(refreshOutput.field),
                        issuedAtEpochMillis = parsed.issuedAtEpochMillis,
                        accessTokenExpiresAtEpochMillis = parsed.accessTokenExpiresAtEpochMillis
                    )
                } finally {
                    if (!ownershipTransferred) {
                        parsed.accessToken.close()
                        parsed.refreshToken?.close()
                        stagedBuffers.values.forEach(SensitiveCharBuffer::close)
                    }
                }
            }
        }
    }

    suspend fun refreshAccessToken(
        contract: OAuthRefreshContractSnapshot,
        allowedPermissions: Set<NetworkOriginPermission>,
        refreshTokenChars: CharArray
    ): OAuthTokenRefreshOutcome {
        if (refreshTokenChars.isEmpty() || contract.refreshTokenField == null) {
            return OAuthTokenRefreshOutcome.RejectedRequiresReauth(
                statusCode = 400,
                safeOAuthError = "invalid_grant"
            )
        }

        val bodyBytes = try {
            buildFormUrlEncodedBody { form ->
                contract.extraTokenParams.forEach { (key, value) ->
                    requireAllowedExtraParamKey(key)
                    form.appendStringParam(key, value)
                }
                form.appendStringParam("grant_type", "refresh_token")
                form.appendCharsParam("refresh_token", refreshTokenChars)
                form.appendStringParam("client_id", contract.clientId)
            }
        } catch (_: Exception) {
            return OAuthTokenRefreshOutcome.TransientFailure("invalid_refresh_request_contract")
        }

        val response = try {
            gateway.executeHostManagedOAuthPost(
                extensionId = contract.providerExtensionId,
                capability = TokenRefreshCapabilityTag,
                allowedPermissions = allowedPermissions,
                url = contract.tokenEndpoint,
                headers = TokenEndpointHeaders,
                body = bodyBytes
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            return OAuthTokenRefreshOutcome.TransientFailure("origin_not_permitted")
        } catch (_: ExtensionNetworkResourceExhaustedException) {
            return OAuthTokenRefreshOutcome.TransientFailure("network_limiter_exhausted")
        } catch (_: IOException) {
            // 请求可能已到达远程服务器并触发 Refresh Token 轮换，不能无限重试旧令牌。
            return OAuthTokenRefreshOutcome.UncertainOutcomeRequiresReauth("transport_io_or_timeout")
        } catch (_: Exception) {
            return OAuthTokenRefreshOutcome.UncertainOutcomeRequiresReauth("unexpected_transport_failure")
        } finally {
            bodyBytes.fill(0)
        }

        return try {
            when (val status = response.statusCode) {
                400, 401, 403 -> OAuthTokenRefreshOutcome.RejectedRequiresReauth(
                    statusCode = status,
                    safeOAuthError = extractSafeOAuthErrorCode(response.body)
                )
                in 300..399 -> OAuthTokenRefreshOutcome.UncertainOutcomeRequiresReauth("unexpected_redirect_$status")
                429, in 500..599 -> OAuthTokenRefreshOutcome.TransientFailure("server_busy_$status")
                !in 200..299 -> OAuthTokenRefreshOutcome.UncertainOutcomeRequiresReauth("unexpected_http_$status")
                else -> {
                    val parsed = parseValidatedTokenPayload(
                        response = response,
                        accessTokenPath = contract.accessTokenPath,
                        refreshTokenPath = contract.refreshTokenPath ?: OAuthTokenOutputMapping.DefaultRefreshTokenPath,
                        expiresInPath = contract.expiresInPath,
                        tokenTypePath = contract.tokenTypePath,
                        acceptedTokenTypes = contract.acceptedTokenTypes
                    )
                    when (parsed) {
                        is ParsedTokenPayload.Invalid ->
                            OAuthTokenRefreshOutcome.UncertainOutcomeRequiresReauth("malformed_2xx_response")
                        is ParsedTokenPayload.Valid ->
                            OAuthTokenRefreshOutcome.Refreshed(
                                accessToken = parsed.accessToken,
                                rotatedRefreshToken = parsed.refreshToken,
                                issuedAtEpochMillis = parsed.issuedAtEpochMillis,
                                accessTokenExpiresAtEpochMillis = parsed.accessTokenExpiresAtEpochMillis
                            )
                    }
                }
            }
        } finally {
            response.body.fill(0)
        }
    }

    private sealed interface ParsedTokenPayload {
        data class Valid(
            val accessToken: SensitiveCharBuffer,
            val refreshToken: SensitiveCharBuffer?,
            val issuedAtEpochMillis: Long,
            val accessTokenExpiresAtEpochMillis: Long?
        ) : ParsedTokenPayload

        data class Invalid(val userMessage: String) : ParsedTokenPayload
    }

    private fun parseValidatedTokenPayload(
        response: ExtensionHttpResponse,
        accessTokenPath: String,
        refreshTokenPath: String?,
        expiresInPath: String,
        tokenTypePath: String,
        acceptedTokenTypes: List<String>
    ): ParsedTokenPayload {
        val bodyBytes = response.body
        if (bodyBytes.isEmpty() || bodyBytes.size > MaxOAuthTokenJsonBytes) {
            return ParsedTokenPayload.Invalid("平台返回的 Token 响应大小超出安全限制或为空。")
        }

        var decodedChars: CharBuffer? = null
        val rootObject = try {
            decodedChars = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bodyBytes))
            JSONObject(decodedChars.toString())
        } catch (_: Exception) {
            return ParsedTokenPayload.Invalid("平台返回的 Token 响应不是有效的 JSON 对象。")
        } finally {
            if (decodedChars != null && decodedChars.hasArray()) {
                decodedChars.array().fill('\u0000')
            }
        }

        val parsedTypePath = RestrictedJsonFieldPath.parseOrNull(tokenTypePath)
            ?: return ParsedTokenPayload.Invalid("扩展声明的 tokenTypePath 无效。")
        val tokenType = when (val extractedType = parsedTypePath.extractRequiredTokenType(rootObject)) {
            is RestrictedJsonExtractionResult.Value -> extractedType.value
            RestrictedJsonExtractionResult.Missing ->
                return ParsedTokenPayload.Invalid("平台返回的 Token 响应缺少必填的 token_type 字段。")
            is RestrictedJsonExtractionResult.StructureMismatch ->
                return ParsedTokenPayload.Invalid("平台返回的 token_type 字段格式非法。")
        }
        if (acceptedTokenTypes.none { it.equals(tokenType, ignoreCase = true) }) {
            return ParsedTokenPayload.Invalid("平台返回的 Token 类型不受当前登录契约支持。")
        }

        val parsedExpiresPath = RestrictedJsonFieldPath.parseOrNull(expiresInPath)
            ?: return ParsedTokenPayload.Invalid("扩展声明的 expiresInPath 无效。")
        val expiresInSeconds: Long? = when (val extractedExpires = parsedExpiresPath.extractOptionalExpiresInSeconds(rootObject)) {
            is RestrictedJsonExtractionResult.Value -> extractedExpires.value
            RestrictedJsonExtractionResult.Missing -> null
            is RestrictedJsonExtractionResult.StructureMismatch ->
                return ParsedTokenPayload.Invalid("平台返回的 expires_in 有效期格式非法。")
        }

        val parsedAccessPath = RestrictedJsonFieldPath.parseOrNull(accessTokenPath)
            ?: return ParsedTokenPayload.Invalid("扩展声明的 accessTokenPath 无效。")
        val accessTokenRaw = when (val extractedAccess = parsedAccessPath.extractRequiredSecretToken(rootObject)) {
            is RestrictedJsonExtractionResult.Value -> extractedAccess.value
            RestrictedJsonExtractionResult.Missing ->
                return ParsedTokenPayload.Invalid("平台返回的 Token 响应缺少有效的访问令牌。")
            is RestrictedJsonExtractionResult.StructureMismatch ->
                return ParsedTokenPayload.Invalid("平台返回的访问令牌格式不符合安全限制。")
        }

        val refreshTokenRaw: String? = if (refreshTokenPath != null) {
            val parsedRefreshPath = RestrictedJsonFieldPath.parseOrNull(refreshTokenPath)
                ?: return ParsedTokenPayload.Invalid("扩展声明的 refreshTokenPath 无效。")
            when (val extractedRefresh = parsedRefreshPath.extractOptionalSecretToken(rootObject)) {
                is RestrictedJsonExtractionResult.Value -> extractedRefresh.value
                RestrictedJsonExtractionResult.Missing -> null
                is RestrictedJsonExtractionResult.StructureMismatch ->
                    return ParsedTokenPayload.Invalid("平台返回的 Refresh Token 格式不符合安全限制。")
            }
        } else {
            null
        }

        val issuedAt = nowEpochMillis().coerceAtLeast(1L)
        val expiresAt = expiresInSeconds?.let { seconds ->
            runCatching { Math.addExact(issuedAt, Math.multiplyExact(seconds, 1000L)) }.getOrNull()
                ?: return ParsedTokenPayload.Invalid("平台返回的 expires_in 超出时间计算范围。")
        }

        val accessChars = accessTokenRaw.toCharArray()
        val refreshChars = refreshTokenRaw?.toCharArray()
        var accessBuffer: SensitiveCharBuffer? = null
        var refreshBuffer: SensitiveCharBuffer? = null
        return try {
            accessBuffer = SensitiveCharBuffer.copyOf(accessChars)
            refreshBuffer = refreshChars?.let(SensitiveCharBuffer::copyOf)
            val valid = ParsedTokenPayload.Valid(
                accessToken = accessBuffer,
                refreshToken = refreshBuffer,
                issuedAtEpochMillis = issuedAt,
                accessTokenExpiresAtEpochMillis = expiresAt
            )
            accessBuffer = null
            refreshBuffer = null
            valid
        } finally {
            accessChars.fill('\u0000')
            refreshChars?.fill('\u0000')
            accessBuffer?.close()
            refreshBuffer?.close()
        }
    }

    private fun extractSafeOAuthErrorCode(bodyBytes: ByteArray): String? {
        if (bodyBytes.isEmpty() || bodyBytes.size > 16 * 1024) return null
        return runCatching {
            val json = JSONObject(String(bodyBytes, StandardCharsets.UTF_8))
            val rawError = json.optString("error").trim()
            rawError.takeIf { it in KnownRfcOAuthErrors }
        }.getOrNull()
    }

    private fun requireAllowedExtraParamKey(key: String) {
        val lower = key.lowercase(Locale.ROOT)
        val collapsed = lower.replace("_", "").replace("-", "").replace(".", "")
        require(
            key.isNotEmpty() &&
                !key.any(Char::isISOControl) &&
                lower !in ReservedOAuthParameters &&
                collapsed !in CollapsedReservedOAuthParameters &&
                "secret" !in collapsed
        ) { "禁止覆盖宿主安全关键 OAuth 参数：$key" }
    }

    private fun encodeUriQueryComponent(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private class FormUrlEncodedBuilder {
        private val out = ByteArrayOutputStream(256)
        private var hasField = false

        fun appendStringParam(name: String, value: String) {
            if (hasField) out.write('&'.code)
            hasField = true
            val encodedName = URLEncoder.encode(name, "UTF-8").toByteArray(StandardCharsets.US_ASCII)
            val encodedValue = URLEncoder.encode(value, "UTF-8").toByteArray(StandardCharsets.US_ASCII)
            try {
                out.write(encodedName)
                out.write('='.code)
                out.write(encodedValue)
            } finally {
                encodedName.fill(0)
                encodedValue.fill(0)
            }
        }

        fun appendCharsParam(name: String, chars: CharArray) {
            if (hasField) out.write('&'.code)
            hasField = true
            val encodedName = URLEncoder.encode(name, "UTF-8").toByteArray(StandardCharsets.US_ASCII)
            val utf8Buffer = StandardCharsets.UTF_8.encode(CharBuffer.wrap(chars))
            val rawBytes = ByteArray(utf8Buffer.remaining())
            utf8Buffer.get(rawBytes)
            if (utf8Buffer.hasArray()) {
                utf8Buffer.array().fill(0)
            }
            try {
                out.write(encodedName)
                out.write('='.code)
                rawBytes.forEach { b ->
                    val unsigned = b.toInt() and 0xFF
                    if (isUnreservedFormByte(unsigned)) {
                        out.write(unsigned)
                    } else if (unsigned == ' '.code) {
                        out.write('+'.code)
                    } else {
                        out.write('%'.code)
                        out.write(HexUpper[(unsigned ushr 4) and 0x0F].code)
                        out.write(HexUpper[unsigned and 0x0F].code)
                    }
                }
            } finally {
                encodedName.fill(0)
                rawBytes.fill(0)
            }
        }

        fun toByteArrayAndWipe(): ByteArray {
            val bytes = out.toByteArray()
            out.reset()
            return bytes
        }

        private fun isUnreservedFormByte(byteVal: Int): Boolean =
            byteVal in 'a'.code..'z'.code ||
                byteVal in 'A'.code..'Z'.code ||
                byteVal in '0'.code..'9'.code ||
                byteVal == '-'.code ||
                byteVal == '_'.code ||
                byteVal == '.'.code ||
                byteVal == '*'.code
    }

    private fun buildFormUrlEncodedBody(block: (FormUrlEncodedBuilder) -> Unit): ByteArray {
        val builder = FormUrlEncodedBuilder()
        block(builder)
        return builder.toByteArrayAndWipe()
    }

    companion object {
        const val MaxOAuthTokenJsonBytes = 256 * 1024
        private const val TokenExchangeCapabilityTag = "oauth.token_exchange"
        private const val TokenRefreshCapabilityTag = "oauth.token_refresh"
        private const val HexUpper = "0123456789ABCDEF"
        private val TokenEndpointHeaders = mapOf(
            "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
            "Accept" to "application/json",
            "Cache-Control" to "no-store"
        )
        private val KnownRfcOAuthErrors = setOf(
            "invalid_request",
            "invalid_client",
            "invalid_grant",
            "unauthorized_client",
            "unsupported_grant_type",
            "invalid_scope"
        )
        private val ReservedOAuthParameters = setOf(
            "response_type",
            "response_mode",
            "client_id",
            "client_secret",
            "client_assertion",
            "client_assertion_type",
            "redirect_uri",
            "state",
            "code_challenge",
            "code_challenge_method",
            "scope",
            "code",
            "code_verifier",
            "grant_type",
            "refresh_token",
            "username",
            "password",
            "assertion",
            "request",
            "request_uri"
        )
        private val CollapsedReservedOAuthParameters = ReservedOAuthParameters
            .mapTo(hashSetOf()) { it.replace("_", "").replace("-", "").replace(".", "") }
    }
}
