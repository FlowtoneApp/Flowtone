package ink.tenqui.flowtone.data.online.credential

import ink.tenqui.flowtone.data.online.configuration.ConfigurationFieldType
import ink.tenqui.flowtone.data.online.configuration.ConfigurationSchema
import ink.tenqui.flowtone.data.online.network.ExtensionHttpMethod
import ink.tenqui.flowtone.data.online.oauth.FlowtoneOAuthRedirectUris
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.permission.ExtensionNetworkAccessPolicy
import ink.tenqui.flowtone.data.online.permission.NetworkHostScope
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermission
import ink.tenqui.flowtone.data.online.permission.NetworkSecurity
import java.net.InetAddress
import java.net.URI
import java.util.Locale

data class LoginMethodOutputField(
    val field: NamedSecretField,
    val required: Boolean
) {
    val id: String get() = this.field.id
    val type: NamedSecretType get() = this.field.type
}

data class ManualCookieFieldMapping(
    val cookieName: String,
    val outputFieldId: String
)

data class BrowserCookieFieldMapping(
    val cookieName: String,
    val outputFieldId: String
)

sealed interface ManualLoginInputMapping {
    data class Direct(
        val outputFieldId: String
    ) : ManualLoginInputMapping

    data class CookieHeader(
        val cookieMappings: List<ManualCookieFieldMapping>
    ) : ManualLoginInputMapping
}

data class ManualLoginInputDefinition(
    val id: String,
    val label: String,
    val description: String? = null,
    val placeholder: String? = null,
    val secret: Boolean = true,
    val mapping: ManualLoginInputMapping
)

sealed interface OAuthClientIdSource {
    data class Literal(
        val value: String
    ) : OAuthClientIdSource

    data class FromConfiguration(
        val fieldId: String
    ) : OAuthClientIdSource
}

data class OAuthTokenOutputMapping(
    val accessTokenFieldId: String,
    val accessTokenPath: String = DefaultAccessTokenPath,
    val refreshTokenFieldId: String? = null,
    val refreshTokenPath: String? = null,
    val expiresInPath: String = DefaultExpiresInPath,
    val tokenTypePath: String = DefaultTokenTypePath,
    val acceptedTokenTypes: List<String> = listOf(DefaultAcceptedTokenType)
) {
    companion object {
        const val DefaultAccessTokenPath = "$.access_token"
        const val DefaultRefreshTokenPath = "$.refresh_token"
        const val DefaultExpiresInPath = "$.expires_in"
        const val DefaultTokenTypePath = "$.token_type"
        const val DefaultAcceptedTokenType = "Bearer"
    }
}

sealed interface ExtensionLoginExecutionSpec {
    val kind: String

    data class Manual(
        val inputs: List<ManualLoginInputDefinition>
    ) : ExtensionLoginExecutionSpec {
        override val kind: String get() = Kind

        companion object {
            const val Kind = "manual"
        }
    }

    data class OAuthPkce(
        val authorizationEndpoint: String,
        val tokenEndpoint: String,
        val clientId: OAuthClientIdSource,
        val redirectUri: String,
        val scopes: List<String> = emptyList(),
        val supportsRefreshToken: Boolean = false,
        val tokenMapping: OAuthTokenOutputMapping,
        val extraAuthorizationParams: Map<String, String> = emptyMap(),
        val extraTokenParams: Map<String, String> = emptyMap()
    ) : ExtensionLoginExecutionSpec {
        override val kind: String get() = Kind

        companion object {
            const val Kind = "oauth_pkce"
        }
    }

    data class Browser(
        val entryUrl: String,
        val allowedNavigationOrigins: Set<NetworkOriginPermission>,
        val captureUrl: String,
        val cookieMappings: List<BrowserCookieFieldMapping>
    ) : ExtensionLoginExecutionSpec {
        override val kind: String get() = Kind

        companion object {
            const val Kind = "browser"
        }
    }

    data class Script(
        val entry: String
    ) : ExtensionLoginExecutionSpec {
        override val kind: String get() = Kind

        companion object {
            const val Kind = "script"
        }
    }
}

data class ExtensionLoginMethodDeclaration(
    val id: String,
    val realm: String,
    val platformName: String,
    val label: String,
    val description: String? = null,
    val outputs: List<LoginMethodOutputField> = emptyList(),
    val identityVerification: LoginIdentityVerificationSpec? = null,
    val execution: ExtensionLoginExecutionSpec? = null
) {
    val isExecutableInCurrentHost: Boolean
        get() = isSupportedExecutionKind() &&
            outputs.isNotEmpty() &&
            ExtensionLoginMethodValidator.validate(listOf(this)).isEmpty()

    fun isExecutableInCurrentHost(
        networkPermissions: Set<NetworkOriginPermission>,
        configurationSchema: ConfigurationSchema? = null,
        browserMultiProfileSupported: Boolean = true,
        scriptSandboxSupported: Boolean = true
    ): Boolean =
        isSupportedExecutionKind() &&
            (execution !is ExtensionLoginExecutionSpec.Browser || browserMultiProfileSupported) &&
            (execution !is ExtensionLoginExecutionSpec.Script || scriptSandboxSupported) &&
            outputs.isNotEmpty() &&
            ExtensionLoginMethodValidator.validate(
                methods = listOf(this),
                networkPermissions = networkPermissions,
                configurationSchema = configurationSchema
            ).isEmpty()

    private fun isSupportedExecutionKind(): Boolean =
        execution is ExtensionLoginExecutionSpec.Manual ||
            execution is ExtensionLoginExecutionSpec.OAuthPkce ||
            execution is ExtensionLoginExecutionSpec.Browser ||
            execution is ExtensionLoginExecutionSpec.Script
}

data class ExtensionLoginMethodIdentity(
    val extensionId: String,
    val loginMethodId: String
)

object ExtensionLoginMethodLimits {
    const val MaxMethods = 16
    const val MaxOutputs = 16
    const val MaxManualInputs = 16
    const val MaxCookieMappings = 16
    const val MaxIdentityInjections = 16
    const val MaxVerificationHeaders = 8
    const val MaxVerificationUrlLength = 1024
    const val MaxOAuthEndpointUrlLength = 1024
    const val MaxOAuthClientIdLength = 256
    const val MaxOAuthScopes = 32
    const val MaxOAuthScopeLength = 128
    const val MaxAcceptedTokenTypes = 4
    const val MaxExtraOAuthParams = 8
    const val MaxOAuthParamNameLength = 64
    const val MaxOAuthParamValueLength = 256
    const val MaxBrowserUrlLength = 1024
    const val MaxBrowserNavigationOrigins = 16
    const val MaxScriptEntryLength = 128
    const val MaxScriptPathSegments = 4
    const val MaxHeaderNameLength = 64
    const val MaxHeaderValueLength = 512
    const val MaxIdLength = 64
    const val MaxPlatformNameLength = 60
    const val MaxLabelLength = 80
    const val MaxDescriptionLength = 300
    const val MaxPlaceholderLength = 120
    const val MaxCookieNameLength = 128
}

data class ExtensionLoginMethodViolation(
    val path: String,
    val reason: String
)

object ExtensionLoginMethodValidator {
    private val SafeId = Regex("[a-zA-Z][a-zA-Z0-9._-]{0,63}")
    private val OAuthParamNamePattern = Regex("[a-zA-Z][a-zA-Z0-9._-]{0,63}")
    private val ScriptPathSegmentPattern = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]*")
    internal val RfcCookieName = CredentialHttpHeaderRules.RfcCookieName
    private val ForbiddenVerificationHeaders = setOf(
        "authorization",
        "cookie",
        "proxy-authorization",
        "host",
        "connection",
        "proxy-connection",
        "transfer-encoding",
        "content-length"
    )
    private val ForbiddenExtraOAuthParams = setOf(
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
    private val ForbiddenNormalizedOAuthParamNames = ForbiddenExtraOAuthParams
        .mapTo(hashSetOf()) { it.replace("_", "").replace("-", "").replace(".", "") }

    fun validate(
        methods: List<ExtensionLoginMethodDeclaration>,
        networkPermissions: Set<NetworkOriginPermission>? = null,
        configurationSchema: ConfigurationSchema? = null
    ): List<ExtensionLoginMethodViolation> = buildList {
        if (methods.size > ExtensionLoginMethodLimits.MaxMethods) {
            add(ExtensionLoginMethodViolation("loginMethods", "登录方法声明数量超过上限"))
        }
        val ids = mutableSetOf<String>()
        methods.forEachIndexed { index, method ->
            val path = "loginMethods[$index]"
            if (method.id.length > ExtensionLoginMethodLimits.MaxIdLength ||
                !SafeId.matches(method.id) ||
                method.id.any(Char::isISOControl)
            ) {
                add(ExtensionLoginMethodViolation("$path.id", "登录方法 ID 非法"))
            } else if (!ids.add(method.id)) {
                add(ExtensionLoginMethodViolation("$path.id", "登录方法 ID 重复"))
            }
            if (!CredentialRealm.isValid(method.realm)) {
                add(ExtensionLoginMethodViolation("$path.realm", "realm 必须是规范的 hostname-like 服务标识"))
            }
            val trimmedPlatform = method.platformName.trim()
            if (trimmedPlatform.isEmpty() ||
                trimmedPlatform != method.platformName ||
                method.platformName.length > ExtensionLoginMethodLimits.MaxPlatformNameLength ||
                method.platformName.any(Char::isISOControl)
            ) {
                add(ExtensionLoginMethodViolation("$path.platformName", "platformName 为空、超长或包含非法字符"))
            }
            val trimmedLabel = method.label.trim()
            if (trimmedLabel.isEmpty() ||
                trimmedLabel != method.label ||
                method.label.length > ExtensionLoginMethodLimits.MaxLabelLength ||
                method.label.any(Char::isISOControl)
            ) {
                add(ExtensionLoginMethodViolation("$path.label", "label 为空、超长或包含非法字符"))
            }
            validateOptionalDescription(method.description, "$path.description")
            validateExecutionAndOutputs(method, networkPermissions, configurationSchema, path)
        }
    }

    private fun MutableList<ExtensionLoginMethodViolation>.validateOptionalDescription(
        description: String?,
        path: String
    ) {
        if (description == null) return
        val trimmed = description.trim()
        if (trimmed.isEmpty() ||
            trimmed != description ||
            description.length > ExtensionLoginMethodLimits.MaxDescriptionLength ||
            description.any { it.isISOControl() && it != '\n' }
        ) {
            add(ExtensionLoginMethodViolation(path, "description 为空、超长或包含非法控制字符"))
        }
    }

    private fun MutableList<ExtensionLoginMethodViolation>.validateOptionalPlaceholder(
        placeholder: String?,
        path: String
    ) {
        if (placeholder == null) return
        val trimmed = placeholder.trim()
        if (trimmed.isEmpty() ||
            trimmed != placeholder ||
            placeholder.length > ExtensionLoginMethodLimits.MaxPlaceholderLength ||
            placeholder.any(Char::isISOControl)
        ) {
            add(ExtensionLoginMethodViolation(path, "placeholder 为空、超长或包含非法控制字符"))
        }
    }

    private fun MutableList<ExtensionLoginMethodViolation>.validateExecutionAndOutputs(
        method: ExtensionLoginMethodDeclaration,
        networkPermissions: Set<NetworkOriginPermission>?,
        configurationSchema: ConfigurationSchema?,
        path: String
    ) {
        val execution = method.execution
        val outputs = method.outputs
        if (execution == null) {
            if (outputs.isNotEmpty()) {
                add(ExtensionLoginMethodViolation("$path.outputs", "未声明 execution 时不能单独声明 outputs"))
            }
            if (method.identityVerification != null) {
                add(ExtensionLoginMethodViolation("$path.identityVerification", "未声明 execution 时不能单独声明 identityVerification"))
            }
            return
        }
        if (outputs.isEmpty()) {
            add(ExtensionLoginMethodViolation("$path.outputs", "可执行登录方法必须声明至少一个输出字段"))
            return
        }
        if (outputs.size > ExtensionLoginMethodLimits.MaxOutputs) {
            add(ExtensionLoginMethodViolation("$path.outputs", "输出字段数量超过上限"))
        }
        val outputsById = LinkedHashMap<String, LoginMethodOutputField>()
        outputs.forEachIndexed { outputIndex, output ->
            val outputPath = "$path.outputs[$outputIndex]"
            if (!outputsById.containsKey(output.id)) {
                outputsById[output.id] = output
            } else {
                add(ExtensionLoginMethodViolation("$outputPath.id", "输出字段 ID 重复"))
            }
        }
        if (outputs.none { it.required }) {
            add(ExtensionLoginMethodViolation("$path.outputs", "可执行登录方法至少需要一个必填输出字段"))
        }

        when (execution) {
            is ExtensionLoginExecutionSpec.Manual -> validateManualExecution(
                execution = execution,
                outputsById = outputsById,
                path = "$path.execution"
            )
            is ExtensionLoginExecutionSpec.OAuthPkce -> validateOAuthPkceExecution(
                execution = execution,
                outputsById = outputsById,
                networkPermissions = networkPermissions,
                configurationSchema = configurationSchema,
                path = "$path.execution"
            )
            is ExtensionLoginExecutionSpec.Browser -> validateBrowserExecution(
                execution = execution,
                outputsById = outputsById,
                networkPermissions = networkPermissions,
                path = "$path.execution"
            )
            is ExtensionLoginExecutionSpec.Script -> validateScriptExecution(
                execution = execution,
                path = "$path.execution"
            )
        }

        method.identityVerification?.let { verification ->
            validateIdentityVerification(
                verification = verification,
                outputsById = outputsById,
                networkPermissions = networkPermissions,
                path = "$path.identityVerification"
            )
        }
    }

    private fun MutableList<ExtensionLoginMethodViolation>.validateIdentityVerification(
        verification: LoginIdentityVerificationSpec,
        outputsById: Map<String, LoginMethodOutputField>,
        networkPermissions: Set<NetworkOriginPermission>?,
        path: String
    ) {
        val req = verification.request
        val reqPath = "$path.request"
        if (req.method != ExtensionHttpMethod.Get && req.method != ExtensionHttpMethod.Post) {
            add(ExtensionLoginMethodViolation("$reqPath.method", "声明式身份验证仅支持 GET 或 POST 请求"))
        }

        val urlValid = validateVerificationHttpsUrl(req.url)
        if (!urlValid) {
            add(ExtensionLoginMethodViolation("$reqPath.url", "身份验证接口必须使用合法的公网 HTTPS URL"))
        } else if (networkPermissions != null) {
            val allowedByExtension = runCatching {
                ExtensionNetworkAccessPolicy(networkPermissions).requireAllowed(req.url)
            }.isSuccess
            if (!allowedByExtension) {
                add(ExtensionLoginMethodViolation("$reqPath.url", "身份验证接口未包含在扩展已获准的网络 Origin 权限中"))
            }
        }

        if (req.headers.size > ExtensionLoginMethodLimits.MaxVerificationHeaders) {
            add(ExtensionLoginMethodViolation("$reqPath.headers", "身份验证静态请求头数量超过上限"))
        }
        req.headers.forEach { (name, value) ->
            val lower = name.lowercase(Locale.ROOT)
            if (name.isEmpty() ||
                name.length > ExtensionLoginMethodLimits.MaxHeaderNameLength ||
                value.length > ExtensionLoginMethodLimits.MaxHeaderValueLength ||
                lower in ForbiddenVerificationHeaders ||
                !name.all { it.code in 33..126 && it !in "()<>@,;:\\\"/[]?={} \t" } ||
                !value.all { it == '\t' || it.code in 32..126 }
            ) {
                add(ExtensionLoginMethodViolation("$reqPath.headers", "身份验证请求头非法或与受管凭据头冲突"))
            }
        }

        if (req.injections.isEmpty() || req.injections.size > ExtensionLoginMethodLimits.MaxIdentityInjections) {
            add(ExtensionLoginMethodViolation("$reqPath.injections", "身份验证凭据注入声明数量非法"))
        } else {
            val injectedFieldIds = mutableSetOf<String>()
            val cookieNames = mutableSetOf<String>()
            var authorizationHeaderCount = 0
            var hasRequiredOutputInjection = false

            req.injections.forEachIndexed { idx, inj ->
                val injPath = "$reqPath.injections[$idx]"
                if (!injectedFieldIds.add(inj.fieldId)) {
                    add(ExtensionLoginMethodViolation("$injPath.fieldId", "身份验证重复注入同一输出字段"))
                }
                val output = outputsById[inj.fieldId]
                if (output == null) {
                    add(ExtensionLoginMethodViolation("$injPath.fieldId", "身份验证引用了未声明的输出字段"))
                } else {
                    if (output.required) {
                        hasRequiredOutputInjection = true
                    }
                    when (inj.injection) {
                        CredentialInjection.Cookie -> {
                            if (output.type != NamedSecretType.Cookie ||
                                inj.scheme != null ||
                                inj.cookieName == null ||
                                inj.cookieName.length > ExtensionLoginMethodLimits.MaxCookieNameLength ||
                                !CredentialHttpHeaderRules.isValidCookieName(inj.cookieName) ||
                                !cookieNames.add(inj.cookieName)
                            ) {
                                add(ExtensionLoginMethodViolation(injPath, "身份验证 Cookie 注入映射非法或重复"))
                            }
                        }
                        CredentialInjection.Bearer -> {
                            authorizationHeaderCount++
                            if (output.type != NamedSecretType.Token ||
                                inj.cookieName != null ||
                                inj.scheme != null
                            ) {
                                add(ExtensionLoginMethodViolation(injPath, "身份验证 Bearer 注入映射非法"))
                            }
                        }
                        CredentialInjection.Authorization -> {
                            authorizationHeaderCount++
                            if (output.type != NamedSecretType.Token ||
                                inj.cookieName != null ||
                                inj.scheme == null ||
                                !CredentialHttpHeaderRules.isValidAuthorizationScheme(inj.scheme)
                            ) {
                                add(ExtensionLoginMethodViolation(injPath, "身份验证 Authorization Scheme 注入映射非法"))
                            }
                        }
                    }
                }
            }
            if (authorizationHeaderCount > 1) {
                add(ExtensionLoginMethodViolation("$reqPath.injections", "身份验证不能同时声明多个 Authorization 注入"))
            }
            if (!hasRequiredOutputInjection) {
                add(ExtensionLoginMethodViolation("$reqPath.injections", "身份验证必须至少注入一个必填输出字段"))
            }
        }

        val resp = verification.response
        val respPath = "$path.response"
        if (!RestrictedJsonFieldPath.isValid(resp.accountIdPath)) {
            add(ExtensionLoginMethodViolation("$respPath.accountId", "accountId 必须是受限的静态 JSON 字段路径（例如 $.id）"))
        }
        resp.accountNamePath?.let { namePath ->
            if (!RestrictedJsonFieldPath.isValid(namePath)) {
                add(ExtensionLoginMethodViolation("$respPath.accountName", "accountName 必须是受限的静态 JSON 字段路径"))
            }
        }
        resp.avatarPath?.let { avatarPath ->
            if (!RestrictedJsonFieldPath.isValid(avatarPath)) {
                add(ExtensionLoginMethodViolation("$respPath.avatar", "avatar 必须是受限的静态 JSON 字段路径"))
            }
        }
    }

    private fun validateVerificationHttpsUrl(url: String): Boolean {
        if (url.isEmpty() ||
            url != url.trim() ||
            url.length > ExtensionLoginMethodLimits.MaxVerificationUrlLength ||
            url.any(Char::isISOControl)
        ) {
            return false
        }
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true) ||
            uri.rawUserInfo != null ||
            uri.rawFragment != null ||
            uri.host.isNullOrBlank()
        ) {
            return false
        }
        val host = uri.host.trimEnd('.').lowercase(Locale.ROOT)
        if (host == "localhost" || host.endsWith(".localhost")) return false
        if (host.all { it.isDigit() || it == '.' } || ':' in host) {
            val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
            if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress
            ) {
                return false
            }
        }
        return runCatching {
            CredentialTargetOrigin.normalize("https://${uri.rawAuthority}")
        }.isSuccess
    }

    private fun MutableList<ExtensionLoginMethodViolation>.validateManualExecution(
        execution: ExtensionLoginExecutionSpec.Manual,
        outputsById: Map<String, LoginMethodOutputField>,
        path: String
    ) {
        if (execution.inputs.isEmpty() || execution.inputs.size > ExtensionLoginMethodLimits.MaxManualInputs) {
            add(ExtensionLoginMethodViolation("$path.inputs", "手动登录输入项数量必须在 1..${ExtensionLoginMethodLimits.MaxManualInputs} 之间"))
            return
        }
        val inputIds = mutableSetOf<String>()
        val mappedOutputIds = mutableSetOf<String>()
        execution.inputs.forEachIndexed { inputIndex, input ->
            val inputPath = "$path.inputs[$inputIndex]"
            if (input.id.length > ExtensionLoginMethodLimits.MaxIdLength ||
                !SafeId.matches(input.id) ||
                input.id.any(Char::isISOControl)
            ) {
                add(ExtensionLoginMethodViolation("$inputPath.id", "输入字段 ID 非法"))
            } else if (!inputIds.add(input.id)) {
                add(ExtensionLoginMethodViolation("$inputPath.id", "输入字段 ID 重复"))
            }
            val trimmedLabel = input.label.trim()
            if (trimmedLabel.isEmpty() ||
                trimmedLabel != input.label ||
                input.label.length > ExtensionLoginMethodLimits.MaxLabelLength ||
                input.label.any(Char::isISOControl)
            ) {
                add(ExtensionLoginMethodViolation("$inputPath.label", "输入字段标题为空、超长或包含非法字符"))
            }
            validateOptionalDescription(input.description, "$inputPath.description")
            validateOptionalPlaceholder(input.placeholder, "$inputPath.placeholder")

            when (val mapping = input.mapping) {
                is ManualLoginInputMapping.Direct -> {
                    val target = outputsById[mapping.outputFieldId]
                    if (target == null) {
                        add(ExtensionLoginMethodViolation("$inputPath.mapping.outputFieldId", "引用了未声明的输出字段"))
                    } else if (!mappedOutputIds.add(target.id)) {
                        add(ExtensionLoginMethodViolation("$inputPath.mapping.outputFieldId", "多个输入重复映射到同一输出字段"))
                    }
                }
                is ManualLoginInputMapping.CookieHeader -> {
                    if (mapping.cookieMappings.isEmpty() ||
                        mapping.cookieMappings.size > ExtensionLoginMethodLimits.MaxCookieMappings
                    ) {
                        add(ExtensionLoginMethodViolation("$inputPath.mapping.cookieMappings", "Cookie 映射数量非法"))
                    }
                    val cookieNames = mutableSetOf<String>()
                    mapping.cookieMappings.forEachIndexed { cookieIndex, cookieMapping ->
                        val cookiePath = "$inputPath.mapping.cookieMappings[$cookieIndex]"
                        if (cookieMapping.cookieName.length > ExtensionLoginMethodLimits.MaxCookieNameLength ||
                            !RfcCookieName.matches(cookieMapping.cookieName)
                        ) {
                            add(ExtensionLoginMethodViolation("$cookiePath.cookieName", "Cookie 名称非法"))
                        } else if (!cookieNames.add(cookieMapping.cookieName)) {
                            add(ExtensionLoginMethodViolation("$cookiePath.cookieName", "Cookie 名称重复"))
                        }
                        val target = outputsById[cookieMapping.outputFieldId]
                        if (target == null) {
                            add(ExtensionLoginMethodViolation("$cookiePath.outputFieldId", "引用了未声明的输出字段"))
                        } else {
                            if (target.type != NamedSecretType.Cookie) {
                                add(ExtensionLoginMethodViolation("$cookiePath.outputFieldId", "整段 Cookie 提取只能映射到 cookie 类型输出字段"))
                            }
                            if (!mappedOutputIds.add(target.id)) {
                                add(ExtensionLoginMethodViolation("$cookiePath.outputFieldId", "多个映射重复指向同一输出字段"))
                            }
                        }
                    }
                }
            }
        }

        outputsById.values.forEach { output ->
            if (output.required && output.id !in mappedOutputIds) {
                add(ExtensionLoginMethodViolation("$path.inputs", "必填输出字段 ${output.id} 缺少对应的输入映射"))
            }
        }
    }

    private fun MutableList<ExtensionLoginMethodViolation>.validateOAuthPkceExecution(
        execution: ExtensionLoginExecutionSpec.OAuthPkce,
        outputsById: Map<String, LoginMethodOutputField>,
        networkPermissions: Set<NetworkOriginPermission>?,
        configurationSchema: ConfigurationSchema?,
        path: String
    ) {
        validateOAuthEndpoint(
            url = execution.authorizationEndpoint,
            networkPermissions = networkPermissions,
            path = "$path.authorizationEndpoint",
            label = "授权端点"
        )
        validateOAuthEndpoint(
            url = execution.tokenEndpoint,
            networkPermissions = networkPermissions,
            path = "$path.tokenEndpoint",
            label = "Token 端点"
        )

        when (val clientId = execution.clientId) {
            is OAuthClientIdSource.Literal -> {
                if (clientId.value.isEmpty() ||
                    clientId.value != clientId.value.trim() ||
                    clientId.value.length > ExtensionLoginMethodLimits.MaxOAuthClientIdLength ||
                    clientId.value.any(Char::isISOControl)
                ) {
                    add(ExtensionLoginMethodViolation("$path.clientId", "OAuth clientId 为空、超长或包含非法字符"))
                }
            }
            is OAuthClientIdSource.FromConfiguration -> {
                if (clientId.fieldId.length > ExtensionLoginMethodLimits.MaxIdLength ||
                    !SafeId.matches(clientId.fieldId) ||
                    clientId.fieldId.any(Char::isISOControl)
                ) {
                    add(ExtensionLoginMethodViolation("$path.clientId.fieldId", "OAuth clientId 配置字段 ID 非法"))
                } else if (configurationSchema != null) {
                    val configField = configurationSchema.fields.firstOrNull { it.id == clientId.fieldId }
                    when {
                        configField == null -> add(
                            ExtensionLoginMethodViolation(
                                "$path.clientId.fieldId",
                                "OAuth clientId 引用了未声明的扩展配置字段 ${clientId.fieldId}"
                            )
                        )
                        configField.type != ConfigurationFieldType.Text -> add(
                            ExtensionLoginMethodViolation(
                                "$path.clientId.fieldId",
                                "OAuth 公共客户端 clientId 只能引用非敏感的 text 配置字段"
                            )
                        )
                    }
                }
            }
        }

        if (!FlowtoneOAuthRedirectUris.isSupported(execution.redirectUri)) {
            add(
                ExtensionLoginMethodViolation(
                    "$path.redirectUri",
                    "redirectUri 不受当前 Host 支持，必须使用 ${FlowtoneOAuthRedirectUris.Primary}"
                )
            )
        }

        if (execution.scopes.size > ExtensionLoginMethodLimits.MaxOAuthScopes) {
            add(ExtensionLoginMethodViolation("$path.scopes", "OAuth scopes 数量超过上限"))
        }
        val seenScopes = mutableSetOf<String>()
        execution.scopes.forEachIndexed { index, scope ->
            val scopePath = "$path.scopes[$index]"
            if (scope.isEmpty() ||
                scope != scope.trim() ||
                scope.length > ExtensionLoginMethodLimits.MaxOAuthScopeLength ||
                !isValidOAuthScopeToken(scope)
            ) {
                add(ExtensionLoginMethodViolation(scopePath, "OAuth scope 格式非法"))
            } else if (!seenScopes.add(scope)) {
                add(ExtensionLoginMethodViolation(scopePath, "OAuth scope 重复"))
            }
        }

        val mapping = execution.tokenMapping
        val mappingPath = "$path.tokenMapping"
        val mappedOutputIds = mutableSetOf<String>()
        val accessOutput = outputsById[mapping.accessTokenFieldId]
        if (accessOutput == null) {
            add(ExtensionLoginMethodViolation("$mappingPath.accessTokenFieldId", "引用了未声明的 Access Token 输出字段"))
        } else {
            mappedOutputIds.add(accessOutput.id)
            if (accessOutput.type != NamedSecretType.Token) {
                add(ExtensionLoginMethodViolation("$mappingPath.accessTokenFieldId", "Access Token 输出字段类型必须是 token"))
            }
            if (!accessOutput.required) {
                add(ExtensionLoginMethodViolation("$mappingPath.accessTokenFieldId", "Access Token 输出字段必须是 required=true"))
            }
        }
        if (!RestrictedJsonFieldPath.isValid(mapping.accessTokenPath)) {
            add(ExtensionLoginMethodViolation("$mappingPath.accessTokenPath", "accessTokenPath 必须是受限的静态 JSON 字段路径"))
        }
        if (!RestrictedJsonFieldPath.isValid(mapping.expiresInPath)) {
            add(ExtensionLoginMethodViolation("$mappingPath.expiresInPath", "expiresInPath 必须是受限的静态 JSON 字段路径"))
        }
        if (!RestrictedJsonFieldPath.isValid(mapping.tokenTypePath)) {
            add(ExtensionLoginMethodViolation("$mappingPath.tokenTypePath", "tokenTypePath 必须是受限的静态 JSON 字段路径"))
        }

        if (mapping.acceptedTokenTypes.isEmpty() ||
            mapping.acceptedTokenTypes.size > ExtensionLoginMethodLimits.MaxAcceptedTokenTypes
        ) {
            add(ExtensionLoginMethodViolation("$mappingPath.acceptedTokenTypes", "acceptedTokenTypes 数量非法"))
        } else {
            val lowerTypes = mutableSetOf<String>()
            mapping.acceptedTokenTypes.forEachIndexed { idx, tokenType ->
                val typePath = "$mappingPath.acceptedTokenTypes[$idx]"
                if (!CredentialHttpHeaderRules.isValidAuthorizationScheme(tokenType)) {
                    add(ExtensionLoginMethodViolation(typePath, "Token 类型格式非法"))
                } else if (!lowerTypes.add(tokenType.lowercase(Locale.ROOT))) {
                    add(ExtensionLoginMethodViolation(typePath, "acceptedTokenTypes 存在重复类型"))
                }
            }
        }

        if (execution.supportsRefreshToken) {
            val refreshFieldId = mapping.refreshTokenFieldId
            if (refreshFieldId == null) {
                add(ExtensionLoginMethodViolation("$mappingPath.refreshTokenFieldId", "supportsRefreshToken=true 时必须声明 refreshTokenFieldId"))
            } else if (refreshFieldId == mapping.accessTokenFieldId) {
                add(ExtensionLoginMethodViolation("$mappingPath.refreshTokenFieldId", "refreshTokenFieldId 不能与 accessTokenFieldId 相同"))
            } else {
                val refreshOutput = outputsById[refreshFieldId]
                if (refreshOutput == null) {
                    add(ExtensionLoginMethodViolation("$mappingPath.refreshTokenFieldId", "引用了未声明的 Refresh Token 输出字段"))
                } else {
                    mappedOutputIds.add(refreshOutput.id)
                    if (refreshOutput.type != NamedSecretType.Token) {
                        add(ExtensionLoginMethodViolation("$mappingPath.refreshTokenFieldId", "Refresh Token 输出字段类型必须是 token"))
                    }
                }
            }
            val refreshPath = mapping.refreshTokenPath
            if (refreshPath == null || !RestrictedJsonFieldPath.isValid(refreshPath)) {
                add(ExtensionLoginMethodViolation("$mappingPath.refreshTokenPath", "refreshTokenPath 必须是受限的静态 JSON 字段路径"))
            }
        } else {
            if (mapping.refreshTokenFieldId != null || mapping.refreshTokenPath != null) {
                add(ExtensionLoginMethodViolation(mappingPath, "supportsRefreshToken=false 时不能声明 Refresh Token 输出映射"))
            }
        }

        outputsById.values.forEach { output ->
            if (output.id !in mappedOutputIds) {
                add(ExtensionLoginMethodViolation("$path.tokenMapping", "输出字段 ${output.id} 未被 OAuth tokenMapping 映射"))
            }
        }

        validateExtraOAuthParams(
            params = execution.extraAuthorizationParams,
            path = "$path.extraAuthorizationParams"
        )
        validateExtraOAuthParams(
            params = execution.extraTokenParams,
            path = "$path.extraTokenParams"
        )
    }

    private fun MutableList<ExtensionLoginMethodViolation>.validateBrowserExecution(
        execution: ExtensionLoginExecutionSpec.Browser,
        outputsById: Map<String, LoginMethodOutputField>,
        networkPermissions: Set<NetworkOriginPermission>?,
        path: String
    ) {
        if (execution.allowedNavigationOrigins.isEmpty() ||
            execution.allowedNavigationOrigins.size > ExtensionLoginMethodLimits.MaxBrowserNavigationOrigins
        ) {
            add(
                ExtensionLoginMethodViolation(
                    "$path.allowedNavigationOrigins",
                    "网页登录导航域名白名单数量必须在 1..${ExtensionLoginMethodLimits.MaxBrowserNavigationOrigins} 之间"
                )
            )
        }

        var allNavigationOriginsValid = execution.allowedNavigationOrigins.isNotEmpty()
        execution.allowedNavigationOrigins.forEachIndexed { idx, navPerm ->
            val originPath = "$path.allowedNavigationOrigins[$idx]"
            val host = navPerm.origin.host
            if (navPerm.security != NetworkSecurity.Secure) {
                allNavigationOriginsValid = false
                add(ExtensionLoginMethodViolation(originPath, "网页登录导航域名必须使用 HTTPS"))
            } else if (isLocalOrPrivateOriginHost(host)) {
                allNavigationOriginsValid = false
                add(ExtensionLoginMethodViolation(originPath, "网页登录禁止导航至本机或私有网络地址"))
            } else if (navPerm.hostScope == NetworkHostScope.SubdomainsOnly &&
                host.indexOf('.') !in 1 until host.lastIndex
            ) {
                allNavigationOriginsValid = false
                add(ExtensionLoginMethodViolation(originPath, "网页登录子域通配必须绑定具体多级主域名"))
            } else if (networkPermissions != null && !isNavigationPermissionCoveredByExtension(navPerm, networkPermissions)) {
                add(
                    ExtensionLoginMethodViolation(
                        originPath,
                        "网页登录导航域名 $navPerm 未包含在扩展已获准的 permissions.network.origins 中"
                    )
                )
            }
        }

        val navPolicy = if (allNavigationOriginsValid) {
            ExtensionNetworkAccessPolicy(execution.allowedNavigationOrigins)
        } else {
            null
        }
        val extPolicy = networkPermissions?.let(::ExtensionNetworkAccessPolicy)

        if (!validateBrowserHttpsUrl(execution.entryUrl, allowQuery = true)) {
            add(ExtensionLoginMethodViolation("$path.entryUrl", "网页登录入口地址必须是合法的公网 HTTPS URL"))
        } else {
            if (navPolicy != null && runCatching { navPolicy.requireAllowed(execution.entryUrl) }.isFailure) {
                add(ExtensionLoginMethodViolation("$path.entryUrl", "entryUrl 必须包含在 allowedNavigationOrigins 白名单中"))
            }
            if (extPolicy != null && runCatching { extPolicy.requireAllowed(execution.entryUrl) }.isFailure) {
                add(ExtensionLoginMethodViolation("$path.entryUrl", "entryUrl 未包含在扩展已获准的网络 Origin 权限中"))
            }
        }

        if (!validateBrowserHttpsUrl(execution.captureUrl, allowQuery = false)) {
            add(ExtensionLoginMethodViolation("$path.captureUrl", "凭据获取地址 captureUrl 必须是不含查询串或片段的公网 HTTPS URL"))
        } else {
            if (navPolicy != null && runCatching { navPolicy.requireAllowed(execution.captureUrl) }.isFailure) {
                add(ExtensionLoginMethodViolation("$path.captureUrl", "captureUrl 必须包含在 allowedNavigationOrigins 白名单中"))
            }
            if (extPolicy != null && runCatching { extPolicy.requireAllowed(execution.captureUrl) }.isFailure) {
                add(ExtensionLoginMethodViolation("$path.captureUrl", "captureUrl 未包含在扩展已获准的网络 Origin 权限中"))
            }
        }

        if (execution.cookieMappings.isEmpty() ||
            execution.cookieMappings.size > ExtensionLoginMethodLimits.MaxCookieMappings
        ) {
            add(ExtensionLoginMethodViolation("$path.cookieMappings", "网页登录 Cookie 映射数量非法"))
            return
        }
        val seenCookieNames = mutableSetOf<String>()
        val mappedOutputIds = mutableSetOf<String>()
        execution.cookieMappings.forEachIndexed { idx, mapping ->
            val itemPath = "$path.cookieMappings[$idx]"
            if (mapping.cookieName.length > ExtensionLoginMethodLimits.MaxCookieNameLength ||
                !RfcCookieName.matches(mapping.cookieName)
            ) {
                add(ExtensionLoginMethodViolation("$itemPath.cookieName", "Cookie 名称非法"))
            } else if (!seenCookieNames.add(mapping.cookieName)) {
                add(ExtensionLoginMethodViolation("$itemPath.cookieName", "Cookie 名称重复"))
            }
            val targetOutput = outputsById[mapping.outputFieldId]
            if (targetOutput == null) {
                add(ExtensionLoginMethodViolation("$itemPath.outputFieldId", "引用了未声明的输出字段"))
            } else if (!mappedOutputIds.add(targetOutput.id)) {
                add(ExtensionLoginMethodViolation("$itemPath.outputFieldId", "多个 Cookie 映射重复指向同一输出字段"))
            }
        }

        outputsById.values.forEach { output ->
            if (output.id !in mappedOutputIds) {
                val reason = if (output.required) {
                    "必填输出字段 ${output.id} 缺少对应的 Cookie 提取映射"
                } else {
                    "输出字段 ${output.id} 未被 cookieMappings 映射"
                }
                add(ExtensionLoginMethodViolation("$path.cookieMappings", reason))
            }
        }
    }

    private fun isNavigationPermissionCoveredByExtension(
        requested: NetworkOriginPermission,
        approvedPermissions: Set<NetworkOriginPermission>
    ): Boolean {
        return when (requested.hostScope) {
            NetworkHostScope.Exact -> runCatching {
                ExtensionNetworkAccessPolicy(approvedPermissions).requireAllowed(requested.origin.toString())
            }.isSuccess
            NetworkHostScope.SubdomainsOnly -> approvedPermissions.any { approved ->
                approved.security == NetworkSecurity.Secure &&
                    approved.hostScope == NetworkHostScope.SubdomainsOnly &&
                    approved.origin.effectivePort == requested.origin.effectivePort &&
                    (approved.origin.host == requested.origin.host ||
                        requested.origin.host.endsWith(".${approved.origin.host}"))
            }
        }
    }

    private fun validateBrowserHttpsUrl(
        url: String,
        allowQuery: Boolean
    ): Boolean {
        if (url.isEmpty() ||
            url != url.trim() ||
            url.length > ExtensionLoginMethodLimits.MaxBrowserUrlLength ||
            url.any(Char::isISOControl)
        ) {
            return false
        }
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (!allowQuery && uri.rawQuery != null) return false
        return validateVerificationHttpsUrl(url)
    }

    private fun isLocalOrPrivateOriginHost(host: String): Boolean {
        val normalized = host.trimEnd('.').lowercase(Locale.ROOT)
        if (normalized == "localhost" || normalized.endsWith(".localhost")) return true
        val isIpLiteral = normalized.all { it.isDigit() || it == '.' } || ':' in normalized
        if (!isIpLiteral) return false
        val address = runCatching { InetAddress.getByName(normalized) }.getOrNull() ?: return true
        return address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
    }

    private fun MutableList<ExtensionLoginMethodViolation>.validateOAuthEndpoint(
        url: String,
        networkPermissions: Set<NetworkOriginPermission>?,
        path: String,
        label: String
    ) {
        if (!validateOAuthHttpsEndpointUrl(url)) {
            add(ExtensionLoginMethodViolation(path, "$label 必须使用不含查询参数或片段的合法公网 HTTPS URL"))
            return
        }
        if (networkPermissions != null) {
            val allowedByExtension = runCatching {
                ExtensionNetworkAccessPolicy(networkPermissions).requireAllowed(url)
            }.isSuccess
            if (!allowedByExtension) {
                add(ExtensionLoginMethodViolation(path, "$label 未包含在扩展已获准的网络 Origin 权限中"))
            }
        }
    }

    private fun validateOAuthHttpsEndpointUrl(url: String): Boolean {
        if (url.isEmpty() ||
            url != url.trim() ||
            url.length > ExtensionLoginMethodLimits.MaxOAuthEndpointUrlLength ||
            url.any(Char::isISOControl)
        ) {
            return false
        }
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (uri.rawQuery != null) return false
        return validateVerificationHttpsUrl(url)
    }

    private fun isValidOAuthScopeToken(scope: String): Boolean =
        scope.all { ch -> ch.code in 0x21..0x7E && ch != '"' && ch != '\\' }

    private fun MutableList<ExtensionLoginMethodViolation>.validateExtraOAuthParams(
        params: Map<String, String>,
        path: String
    ) {
        if (params.size > ExtensionLoginMethodLimits.MaxExtraOAuthParams) {
            add(ExtensionLoginMethodViolation(path, "额外 OAuth 参数数量超过上限"))
        }
        params.forEach { (key, value) ->
            val lowerKey = key.lowercase(Locale.ROOT)
            val collapsedKey = lowerKey.replace("_", "").replace("-", "").replace(".", "")
            if (key.length > ExtensionLoginMethodLimits.MaxOAuthParamNameLength ||
                !OAuthParamNamePattern.matches(key) ||
                key.any(Char::isISOControl)
            ) {
                add(ExtensionLoginMethodViolation("$path.$key", "额外 OAuth 参数名非法"))
            } else if (lowerKey in ForbiddenExtraOAuthParams ||
                collapsedKey in ForbiddenNormalizedOAuthParamNames ||
                "secret" in collapsedKey
            ) {
                add(ExtensionLoginMethodViolation("$path.$key", "额外 OAuth 参数禁止覆盖安全关键参数或携带固定密钥：$key"))
            }
            if (value.isEmpty() ||
                value != value.trim() ||
                value.length > ExtensionLoginMethodLimits.MaxOAuthParamValueLength ||
                value.any(Char::isISOControl)
            ) {
                add(ExtensionLoginMethodViolation("$path.$key", "额外 OAuth 参数值为空、超长或包含控制字符"))
            }
        }
    }

    fun isSafeScriptEntryPath(entry: String): Boolean {
        if (entry.isEmpty() ||
            entry != entry.trim() ||
            entry.length > ExtensionLoginMethodLimits.MaxScriptEntryLength ||
            entry.any(Char::isISOControl)
        ) {
            return false
        }
        if ('\\' in entry || ':' in entry || entry.startsWith('/') || entry.endsWith('/') || "//" in entry) {
            return false
        }
        if (!entry.endsWith(".js") || entry == "manifest.json") {
            return false
        }
        val segments = entry.split('/')
        if (segments.size !in 1..ExtensionLoginMethodLimits.MaxScriptPathSegments) {
            return false
        }
        if (segments.last().length <= 3) {
            return false
        }
        return segments.all { segment ->
            segment.isNotEmpty() &&
                segment != "." &&
                segment != ".." &&
                ScriptPathSegmentPattern.matches(segment)
        }
    }

    private fun MutableList<ExtensionLoginMethodViolation>.validateScriptExecution(
        execution: ExtensionLoginExecutionSpec.Script,
        path: String
    ) {
        if (!isSafeScriptEntryPath(execution.entry)) {
            add(
                ExtensionLoginMethodViolation(
                    "$path.entry",
                    "脚本登录入口必须是位于扩展包内的安全相对 .js 文件路径，禁止远程地址、绝对路径或路径穿越"
                )
            )
        }
    }

    fun requireValid(
        methods: List<ExtensionLoginMethodDeclaration>,
        networkPermissions: Set<NetworkOriginPermission>? = null,
        configurationSchema: ConfigurationSchema? = null
    ) {
        val violations = validate(methods, networkPermissions, configurationSchema)
        require(violations.isEmpty()) {
            violations.joinToString(separator = "; ") { "${it.path}: ${it.reason}" }
        }
    }
}

data class AggregatedLoginMethod(
    val identity: ExtensionLoginMethodIdentity,
    /** 运行时绑定实例标识；仅供执行与授权校验使用，不向普通用户界面展示。 */
    internal val installationInstanceId: String?,
    val realm: String,
    val platformName: String,
    val label: String,
    val displayTitle: String,
    val description: String? = null,
    val extensionName: String,
    val extensionAuthor: String,
    val providerSubtitle: String,
    val executionAvailable: Boolean = false,
    val unavailableReason: String? = null
)

data class AggregatedLoginPlatform(
    val realm: String,
    val platformName: String,
    val methods: List<AggregatedLoginMethod>
)

object ExtensionLoginMethodCatalog {
    const val UnlinkedPlatformLabel = "未关联平台扩展"
    const val LegacyRetiredPlatformLabel = "旧版已停用凭据"
    const val BrowserMultiProfileUnsupportedReason =
        "当前设备系统 WebView 版本不支持独立多配置会话隔离（MULTI_PROFILE）。为防止混用其他登录会话的 Cookie，此网页登录方式暂不可用；请在系统应用商店更新 Android System WebView，或改用此平台的其他登录方式。"
    const val ScriptSandboxUnsupportedReason =
        "当前设备系统 WebView 组件不支持独立 JavaScript 安全沙盒（需支持消息通道与异步 Promise 执行）。为保证登录隔离安全，此脚本登录方式暂不可用；请在系统应用商店更新 Android System WebView，或改用此平台的其他登录方式。"

    private data class RawEntry(
        val extensionId: String,
        val extensionName: String,
        val extensionAuthor: String,
        val installationInstanceId: String?,
        val networkPermissions: Set<NetworkOriginPermission>,
        val configurationSchema: ConfigurationSchema,
        val declaration: ExtensionLoginMethodDeclaration
    )

    fun aggregatePlatforms(
        installedExtensions: Collection<InstalledExtension>,
        browserMultiProfileSupported: Boolean = true,
        scriptSandboxSupported: Boolean = true
    ): List<AggregatedLoginPlatform> {
        val rawEntries = installedExtensions.flatMap { installed ->
            val manifest = installed.manifest
            val extensionName = manifest.name.trim()
            val extensionAuthor = manifest.author.trim().ifEmpty { extensionName }
            installed.descriptor.loginMethods.map { declaration ->
                RawEntry(
                    extensionId = manifest.id,
                    extensionName = extensionName,
                    extensionAuthor = extensionAuthor,
                    installationInstanceId = installed.installationInstanceId,
                    networkPermissions = installed.descriptor.networkPermissions,
                    configurationSchema = installed.descriptor.configurationSchema,
                    declaration = declaration.copy(
                        realm = CredentialRealm.normalize(declaration.realm),
                        platformName = declaration.platformName.trim(),
                        label = declaration.label.trim(),
                        description = declaration.description?.trim()
                    )
                )
            }
        }
        if (rawEntries.isEmpty()) return emptyList()

        return rawEntries
            .groupBy { it.declaration.realm }
            .map { (realm, entriesForRealm) ->
                val resolvedPlatformName = selectPlatformDisplayName(entriesForRealm)
                val sortedEntries = entriesForRealm.sortedWith(
                    compareBy<RawEntry> { it.declaration.label.lowercase(Locale.ROOT) }
                        .thenBy { it.declaration.label }
                        .thenBy { it.extensionName.lowercase(Locale.ROOT) }
                        .thenBy { it.extensionName }
                        .thenBy { it.extensionAuthor.lowercase(Locale.ROOT) }
                        .thenBy { it.extensionId }
                        .thenBy { it.declaration.id }
                )
                val labelCounts = sortedEntries.groupingBy { it.declaration.label }.eachCount()
                val labelAndExtensionCounts = sortedEntries
                    .groupingBy { it.declaration.label to it.extensionName }
                    .eachCount()
                val labelExtensionAndAuthorCounts = sortedEntries
                    .groupingBy { Triple(it.declaration.label, it.extensionName, it.extensionAuthor) }
                    .eachCount()

                val methods = sortedEntries.map { entry ->
                    val label = entry.declaration.label
                    val hasLabelConflict = (labelCounts[label] ?: 0) > 1
                    val hasExtensionNameConflict =
                        (labelAndExtensionCounts[label to entry.extensionName] ?: 0) > 1
                    val hasAuthorConflict =
                        (labelExtensionAndAuthorCounts[Triple(label, entry.extensionName, entry.extensionAuthor)] ?: 0) > 1
                    val displayTitle = when {
                        !hasLabelConflict -> label
                        !hasExtensionNameConflict -> "$label（${entry.extensionName}）"
                        !hasAuthorConflict -> "$label（${entry.extensionName} · ${entry.extensionAuthor}）"
                        else -> "$label（${entry.extensionName} · ${entry.extensionId}）"
                    }
                    val contractExecutable = !entry.installationInstanceId.isNullOrBlank() &&
                        entry.declaration.isExecutableInCurrentHost(
                            networkPermissions = entry.networkPermissions,
                            configurationSchema = entry.configurationSchema,
                            browserMultiProfileSupported = true,
                            scriptSandboxSupported = true
                        )
                    val requiresUnsupportedBrowserProfile = contractExecutable &&
                        entry.declaration.execution is ExtensionLoginExecutionSpec.Browser &&
                        !browserMultiProfileSupported
                    val requiresUnsupportedScriptSandbox = contractExecutable &&
                        entry.declaration.execution is ExtensionLoginExecutionSpec.Script &&
                        !scriptSandboxSupported
                    AggregatedLoginMethod(
                        identity = ExtensionLoginMethodIdentity(
                            extensionId = entry.extensionId,
                            loginMethodId = entry.declaration.id
                        ),
                        installationInstanceId = entry.installationInstanceId,
                        realm = realm,
                        platformName = resolvedPlatformName,
                        label = label,
                        displayTitle = displayTitle,
                        description = entry.declaration.description,
                        extensionName = entry.extensionName,
                        extensionAuthor = entry.extensionAuthor,
                        providerSubtitle = "由 ${entry.extensionAuthor} 提供",
                        executionAvailable = contractExecutable &&
                            !requiresUnsupportedBrowserProfile &&
                            !requiresUnsupportedScriptSandbox,
                        unavailableReason = when {
                            requiresUnsupportedBrowserProfile -> BrowserMultiProfileUnsupportedReason
                            requiresUnsupportedScriptSandbox -> ScriptSandboxUnsupportedReason
                            else -> null
                        }
                    )
                }
                AggregatedLoginPlatform(
                    realm = realm,
                    platformName = resolvedPlatformName,
                    methods = methods
                )
            }
            .sortedWith(
                compareBy<AggregatedLoginPlatform> { it.platformName.lowercase(Locale.ROOT) }
                    .thenBy { it.platformName }
                    .thenBy { it.realm }
            )
    }

    /**
     * 同一 realm 下存在不同 platformName 时的确定性选择规则：
     * 1. 优先选择声明该名称的不同扩展（extensionId）数量最多的名称；
     * 2. 若仍并列，选择声明该名称的登录方法总数最多的名称；
     * 3. 若仍并列，按最小 (extensionId, loginMethodId) 字典序决定，保证与磁盘扫描顺序无关。
     */
    private fun selectPlatformDisplayName(entries: List<RawEntry>): String {
        return entries
            .groupBy { it.declaration.platformName }
            .entries
            .minWith(
                compareByDescending<Map.Entry<String, List<RawEntry>>> { candidate ->
                    candidate.value.mapTo(hashSetOf()) { it.extensionId }.size
                }
                    .thenByDescending { it.value.size }
                    .thenBy { candidate ->
                        candidate.value.minOf { "${it.extensionId}\u0000${it.declaration.id}" }
                    }
            )
            .key
    }

    fun platformDisplayNameForAccount(
        source: CredentialSource,
        platformsByRealm: Map<String, AggregatedLoginPlatform>
    ): String {
        if (source.isLegacyUnsupported) return LegacyRetiredPlatformLabel
        val normalizedRealm = source.realm?.let(CredentialRealm::normalize)
        return normalizedRealm?.let { platformsByRealm[it]?.platformName } ?: UnlinkedPlatformLabel
    }
}
