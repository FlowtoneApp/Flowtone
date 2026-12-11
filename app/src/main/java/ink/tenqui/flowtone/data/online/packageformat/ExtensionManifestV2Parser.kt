package ink.tenqui.flowtone.data.online.packageformat

import ink.tenqui.flowtone.data.online.ExtensionRequirementLevel
import ink.tenqui.flowtone.data.online.capability.AtomicCapabilityId
import ink.tenqui.flowtone.data.online.capability.CanonicalAtomicCapabilitySet
import ink.tenqui.flowtone.data.online.configuration.ConfigurationActionDefinition
import ink.tenqui.flowtone.data.online.configuration.ConfigurationAtLeastOneGroup
import ink.tenqui.flowtone.data.online.configuration.ConfigurationChoice
import ink.tenqui.flowtone.data.online.configuration.ConfigurationFieldDefinition
import ink.tenqui.flowtone.data.online.configuration.ConfigurationFieldType
import ink.tenqui.flowtone.data.online.configuration.ConfigurationRequirementLevel
import ink.tenqui.flowtone.data.online.configuration.ConfigurationSchema
import ink.tenqui.flowtone.data.online.configuration.ConfigurationSchemaValidator
import ink.tenqui.flowtone.data.online.configuration.ConfigurationValue
import ink.tenqui.flowtone.data.online.credential.CredentialAtLeastOneGroup
import ink.tenqui.flowtone.data.online.credential.CredentialRealm
import ink.tenqui.flowtone.data.online.credential.CredentialRequestDefinition
import ink.tenqui.flowtone.data.online.credential.CredentialRequestValidator
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginExecutionSpec
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodDeclaration
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodValidator
import ink.tenqui.flowtone.data.online.credential.LoginIdentityInjection
import ink.tenqui.flowtone.data.online.credential.LoginIdentityVerificationRequest
import ink.tenqui.flowtone.data.online.credential.LoginIdentityVerificationResponse
import ink.tenqui.flowtone.data.online.credential.LoginIdentityVerificationSpec
import ink.tenqui.flowtone.data.online.credential.LoginMethodOutputField
import ink.tenqui.flowtone.data.online.credential.ManualCookieFieldMapping
import ink.tenqui.flowtone.data.online.credential.ManualLoginInputDefinition
import ink.tenqui.flowtone.data.online.credential.ManualLoginInputMapping
import ink.tenqui.flowtone.data.online.credential.BrowserCookieFieldMapping
import ink.tenqui.flowtone.data.online.credential.NamedSecretField
import ink.tenqui.flowtone.data.online.credential.NamedSecretType
import ink.tenqui.flowtone.data.online.credential.NamedCredentialRequestField
import ink.tenqui.flowtone.data.online.credential.NamedCredentialRequestContract
import ink.tenqui.flowtone.data.online.credential.OAuthClientIdSource
import ink.tenqui.flowtone.data.online.credential.OAuthTokenOutputMapping
import ink.tenqui.flowtone.data.online.credential.CredentialInjection
import ink.tenqui.flowtone.data.online.credential.CredentialTargetOrigin
import ink.tenqui.flowtone.data.online.network.ExtensionHttpMethod
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermission
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermissionParser
import org.json.JSONObject

internal object ExtensionManifestV2Parser {
    private val LegacyCapabilityIds = setOf(
        "artist_avatar",
        "artist_metadata",
        "music_provider",
        "song",
        "album"
    )

    fun parse(json: JSONObject): NormalizedExtensionDescriptor {
        val loginMethods = parseLoginMethods(json)
        val capabilityIds = if (json.has("capabilities")) {
            parseCapabilityStrings(json)
        } else if (loginMethods.isNotEmpty()) {
            emptyList()
        } else {
            parseCapabilityStrings(json)
        }
        require(capabilityIds.all { it.isNotBlank() && it == it.trim() }) {
            "Manifest v2 capability 不能为空或包含首尾空白"
        }
        require(capabilityIds.none { it in LegacyCapabilityIds }) {
            "Manifest v2 不能声明 legacy capability"
        }
        require(!json.has("credentialAcquisition")) {
            "此扩展使用了已废弃的 credentialAcquisition 登录声明，当前版本不支持"
        }
        val knownCapabilities = capabilityIds.mapNotNull(AtomicCapabilityId::fromValue).toSet()
        val unknownCapabilities = capabilityIds.filter { AtomicCapabilityId.fromValue(it) == null }.distinct()
        val configuration = parseConfiguration(json.optJSONObject("configuration"))
        val credentialRequests = parseCredentialRequests(json)
        val credentialAtLeastOneGroups = parseCredentialAtLeastOneGroups(json)
        val networkPermissions = parseNetworkPermissions(json)
        CredentialRequestValidator.requireValid(credentialRequests, credentialAtLeastOneGroups)
        ExtensionLoginMethodValidator.requireValid(loginMethods, networkPermissions, configuration)
        val manifest = ExtensionManifestJson.commonManifest(
            json = json,
            capabilities = capabilityIds,
            hasLoginMethods = loginMethods.isNotEmpty()
        )
        return NormalizedExtensionDescriptor(
            manifest = manifest,
            canonicalCapabilities = CanonicalAtomicCapabilitySet(knownCapabilities),
            unknownAtomicCapabilityIds = unknownCapabilities,
            configurationSchema = configuration,
            credentialRequests = credentialRequests,
            networkPermissions = networkPermissions,
            credentialAtLeastOneGroups = credentialAtLeastOneGroups,
            loginMethods = loginMethods
        )
    }

    private fun parseConfiguration(json: JSONObject?): ConfigurationSchema {
        if (json == null) return ConfigurationSchema()
        val fields = json.optJSONArray("fields")?.let { array ->
            List(array.length()) { index -> parseField(array.getJSONObject(index)) }
        }.orEmpty()
        val actions = json.optJSONArray("actions")?.let { array ->
            List(array.length()) { index ->
                val item = array.getJSONObject(index)
                ConfigurationActionDefinition(
                    id = item.getString("id"),
                    label = item.getString("label"),
                    requiresValidConfig = item.optBoolean("requiresValidConfig", true)
                )
            }
        }.orEmpty()
        val atLeastOneGroups = json.optJSONArray("atLeastOne")?.let { groups ->
            List(groups.length()) { groupIndex ->
                when (val group = groups.get(groupIndex)) {
                    is org.json.JSONArray -> ConfigurationAtLeastOneGroup(
                        fieldIds = List(group.length()) { fieldIndex -> group.getString(fieldIndex) }
                    )
                    is JSONObject -> {
                        val fields = group.optJSONArray("fields")
                            ?: throw IllegalArgumentException("atLeastOne group 缺少 fields")
                        ConfigurationAtLeastOneGroup(
                            fieldIds = List(fields.length()) { fieldIndex -> fields.getString(fieldIndex) },
                            requirement = group.optString("requirement")
                                .takeIf(String::isNotBlank)
                                ?.let(::parseRequirement)
                                ?: ConfigurationRequirementLevel.RuntimeRequired
                        )
                    }
                    else -> throw IllegalArgumentException("atLeastOne group 格式无效")
                }
            }
        }.orEmpty()
        return ConfigurationSchema(fields, actions, atLeastOneGroups)
            .also(ConfigurationSchemaValidator::requireValid)
    }

    private fun parseField(json: JSONObject): ConfigurationFieldDefinition {
        val type = when (json.getString("type").lowercase()) {
            "text" -> ConfigurationFieldType.Text
            "url" -> ConfigurationFieldType.Url
            "secret" -> ConfigurationFieldType.Secret
            "toggle" -> ConfigurationFieldType.Toggle
            "choice" -> ConfigurationFieldType.Choice
            else -> throw IllegalArgumentException("未知 configuration field type")
        }
        val choices = json.optJSONArray("choices")?.let { array ->
            List(array.length()) { index ->
                val item = array.getJSONObject(index)
                ConfigurationChoice(item.getString("value"), item.getString("label"))
            }
        }.orEmpty()
        val requirement = json.optionalText("requirement")
            ?.let(::parseRequirement)
        val legacyRequired = json.optBoolean("required", false)
        require(!legacyRequired || requirement == null ||
            requirement == ConfigurationRequirementLevel.RuntimeRequired
        ) { "required=true 只能与 runtime_required 同时使用" }
        return ConfigurationFieldDefinition(
            id = json.getString("id"),
            type = type,
            label = json.getString("label"),
            description = json.optionalText("description"),
            required = legacyRequired || requirement == ConfigurationRequirementLevel.RuntimeRequired,
            defaultValue = parseDefaultValue(json, type),
            placeholder = json.optionalText("placeholder"),
            choices = choices,
            requirement = requirement
        )
    }

    private fun parseRequirement(value: String): ExtensionRequirementLevel =
        when (value) {
            "runtime_required" -> ExtensionRequirementLevel.RuntimeRequired
            "recommended" -> ExtensionRequirementLevel.Recommended
            "optional" -> ExtensionRequirementLevel.Optional
            else -> throw IllegalArgumentException("未知 requirement")
        }

    private fun parseDefaultValue(
        json: JSONObject,
        type: ConfigurationFieldType
    ): ConfigurationValue? {
        if (!json.has("defaultValue") || json.isNull("defaultValue")) return null
        return when (type) {
            ConfigurationFieldType.Toggle -> ConfigurationValue.BooleanValue(json.getBoolean("defaultValue"))
            else -> ConfigurationValue.StringValue(json.getString("defaultValue"))
        }
    }

    private fun parseCredentialRequests(json: JSONObject): List<CredentialRequestDefinition> {
        val requests = json.optJSONArray("credentialRequests")?.let { array ->
            List(array.length()) { index ->
                val item = array.getJSONObject(index)
                val type = item.getString("type").lowercase()
                require(type == "generic_account") {
                    "不支持的凭据请求类型：$type"
                }
                require(!item.has("fields") && !item.has("identifiers")) {
                    "不支持旧式固定凭据字段声明"
                }
                require(item.has("realm")) {
                    "凭据请求必须声明 realm"
                }
                require(item.has("origin") && item.has("namedFields")) {
                    "凭据请求必须声明 origin 与 namedFields"
                }
                require(item.opt("description") is String && item.getString("description").isNotBlank()) {
                    "具名凭据请求必须声明非空 description"
                }
                val namedArray = item.getJSONArray("namedFields")
                require(namedArray.length() in 1..16) { "具名字段数量超出允许范围" }
                val fields = List(namedArray.length()) { fieldIndex ->
                    val field = namedArray.getJSONObject(fieldIndex)
                    val fieldType = when (field.getString("type")) {
                        "cookie" -> NamedSecretType.Cookie
                        "token" -> NamedSecretType.Token
                        "opaque" -> NamedSecretType.Opaque
                        else -> throw IllegalArgumentException("未知具名字段类型")
                    }
                    val injection = when (field.getString("injection")) {
                        "cookie" -> CredentialInjection.Cookie
                        "bearer" -> CredentialInjection.Bearer
                        "authorization" -> CredentialInjection.Authorization
                        else -> throw IllegalArgumentException("未知认证方式")
                    }
                    require(field.opt("required") is Boolean)
                    require(!field.has("cookieName") || field.opt("cookieName") is String)
                    require(!field.has("scheme") || field.opt("scheme") is String)
                    NamedCredentialRequestField(
                        id = field.getString("id"),
                        type = fieldType,
                        required = field.getBoolean("required"),
                        injection = injection,
                        cookieName = if (field.has("cookieName")) field.getString("cookieName") else null,
                        scheme = if (field.has("scheme")) field.getString("scheme") else null
                    )
                }
                require(fields.map { it.id }.distinct().size == fields.size) { "具名字段 ID 不能重复" }
                val named = NamedCredentialRequestContract(
                    origin = CredentialTargetOrigin.normalize(item.getString("origin")),
                    fields = fields.toSet()
                )
                val requirement = item.optionalText("requirement")?.let(::parseRequirement)
                val legacyRequired = item.optBoolean("required", false)
                require(!legacyRequired || requirement == null ||
                    requirement == ExtensionRequirementLevel.RuntimeRequired
                ) { "required=true 只能与 runtime_required 同时使用" }
                CredentialRequestDefinition(
                    id = item.getString("id"),
                    label = item.getString("label"),
                    required = legacyRequired || requirement == ExtensionRequirementLevel.RuntimeRequired,
                    description = item.getString("description"),
                    realm = CredentialRealm.normalize(item.getString("realm")),
                    requirement = requirement,
                    named = named
                )
            }
        }.orEmpty()
        return requests
    }

    private fun parseCredentialAtLeastOneGroups(json: JSONObject): List<CredentialAtLeastOneGroup> {
        val groups = json.optJSONArray("credentialAtLeastOne") ?: return emptyList()
        return List(groups.length()) { groupIndex ->
            when (val group = groups.get(groupIndex)) {
                is org.json.JSONArray -> CredentialAtLeastOneGroup(
                    requestIds = List(group.length()) { requestIndex -> group.getString(requestIndex) }
                )
                is JSONObject -> {
                    val requests = group.optJSONArray("requests")
                        ?: throw IllegalArgumentException("credentialAtLeastOne group 缺少 requests")
                    CredentialAtLeastOneGroup(
                        requestIds = List(requests.length()) { requestIndex -> requests.getString(requestIndex) },
                        requirement = group.optionalText("requirement")
                            ?.let(::parseRequirement)
                            ?: ExtensionRequirementLevel.RuntimeRequired
                    )
                }
                else -> throw IllegalArgumentException("credentialAtLeastOne group 格式无效")
            }
        }
    }

    private val LoginMethodRequiredKeys = setOf("id", "realm", "platformName", "label")
    private val LoginMethodAllowedKeys = LoginMethodRequiredKeys + setOf(
        "description",
        "outputs",
        "identityVerification",
        "execution"
    )
    private val LoginOutputAllowedKeys = setOf("id", "type", "required")
    private val IdentityVerificationAllowedKeys = setOf("request", "response")
    private val IdentityVerificationRequestRequiredKeys = setOf("url", "injections")
    private val IdentityVerificationRequestAllowedKeys =
        IdentityVerificationRequestRequiredKeys + setOf("method", "headers")
    private val IdentityInjectionRequiredKeys = setOf("fieldId", "injection")
    private val IdentityInjectionAllowedKeys = IdentityInjectionRequiredKeys + setOf("cookieName", "scheme")
    private val IdentityVerificationResponseRequiredKeys = setOf("accountId")
    private val IdentityVerificationResponseAllowedKeys =
        IdentityVerificationResponseRequiredKeys + setOf("accountName", "avatar")
    private val ManualExecutionAllowedKeys = setOf("kind", "inputs")
    private val ManualInputRequiredKeys = setOf("id", "label", "mapping")
    private val ManualInputAllowedKeys = ManualInputRequiredKeys + setOf("description", "placeholder", "secret")
    private val DirectMappingAllowedKeys = setOf("kind", "outputFieldId")
    private val CookieHeaderMappingAllowedKeys = setOf("kind", "cookieMappings")
    private val CookieMappingItemAllowedKeys = setOf("cookieName", "outputFieldId")
    private val OAuthExecutionRequiredKeys = setOf(
        "kind",
        "authorizationEndpoint",
        "tokenEndpoint",
        "clientId",
        "redirectUri",
        "tokenMapping"
    )
    private val OAuthExecutionAllowedKeys = OAuthExecutionRequiredKeys + setOf(
        "scopes",
        "supportsRefreshToken",
        "extraAuthorizationParams",
        "extraTokenParams"
    )
    private val OAuthClientIdConfigObjectKeys = setOf("kind", "fieldId")
    private val OAuthTokenMappingRequiredKeys = setOf("accessTokenFieldId")
    private val OAuthTokenMappingAllowedKeys = OAuthTokenMappingRequiredKeys + setOf(
        "accessTokenPath",
        "refreshTokenFieldId",
        "refreshTokenPath",
        "expiresInPath",
        "tokenTypePath",
        "acceptedTokenTypes"
    )
    private val BrowserExecutionAllowedKeys = setOf(
        "kind",
        "entryUrl",
        "allowedNavigationOrigins",
        "captureUrl",
        "cookieMappings"
    )
    private val ScriptExecutionAllowedKeys = setOf(
        "kind",
        "entry"
    )

    private fun parseLoginMethods(json: JSONObject): List<ExtensionLoginMethodDeclaration> {
        if (!json.has("loginMethods")) return emptyList()
        val raw = json.opt("loginMethods")
        require(raw is org.json.JSONArray) { "loginMethods 必须是数组" }
        return List(raw.length()) { index ->
            val entry = raw.opt(index) as? JSONObject
                ?: throw IllegalArgumentException("loginMethods[$index] 必须是对象")
            val keys = entry.keys().asSequence().toSet()
            require(LoginMethodRequiredKeys.all { it in keys } && keys.all { it in LoginMethodAllowedKeys }) {
                "loginMethods[$index] 字段集合非法"
            }
            LoginMethodRequiredKeys.forEach { key ->
                require(entry.opt(key) is String) { "loginMethods[$index].$key 必须是字符串" }
            }
            val description = entry.optionalStrictString("description", "loginMethods[$index].description")?.trim()
            val outputs = parseLoginMethodOutputs(entry, index)
            val identityVerification = parseLoginIdentityVerification(entry, index)
            val execution = parseLoginMethodExecution(entry, index)
            ExtensionLoginMethodDeclaration(
                id = entry.getString("id"),
                realm = CredentialRealm.normalize(entry.getString("realm")),
                platformName = entry.getString("platformName").trim(),
                label = entry.getString("label").trim(),
                description = description,
                outputs = outputs,
                identityVerification = identityVerification,
                execution = execution
            )
        }
    }

    private fun parseLoginMethodOutputs(entry: JSONObject, methodIndex: Int): List<LoginMethodOutputField> {
        if (!entry.has("outputs")) return emptyList()
        val rawOutputs = entry.opt("outputs") as? org.json.JSONArray
            ?: throw IllegalArgumentException("loginMethods[$methodIndex].outputs 必须是数组")
        return List(rawOutputs.length()) { outputIndex ->
            val item = rawOutputs.opt(outputIndex) as? JSONObject
                ?: throw IllegalArgumentException("loginMethods[$methodIndex].outputs[$outputIndex] 必须是对象")
            val keys = item.keys().asSequence().toSet()
            require(keys == LoginOutputAllowedKeys) {
                "loginMethods[$methodIndex].outputs[$outputIndex] 字段集合非法"
            }
            require(item.opt("id") is String && item.opt("type") is String && item.opt("required") is Boolean) {
                "loginMethods[$methodIndex].outputs[$outputIndex] 字段类型非法"
            }
            val secretType = parseNamedSecretType(item.getString("type"))
            val field = NamedSecretField(
                id = item.getString("id"),
                type = secretType
            )
            LoginMethodOutputField(
                field = field,
                required = item.getBoolean("required")
            )
        }
    }

    private fun parseLoginIdentityVerification(
        entry: JSONObject,
        methodIndex: Int
    ): LoginIdentityVerificationSpec? {
        if (!entry.has("identityVerification")) return null
        val path = "loginMethods[$methodIndex].identityVerification"
        val verifyJson = entry.opt("identityVerification") as? JSONObject
            ?: throw IllegalArgumentException("$path 必须是对象")
        require(verifyJson.keys().asSequence().toSet() == IdentityVerificationAllowedKeys) {
            "$path 字段集合非法"
        }

        val reqPath = "$path.request"
        val reqJson = verifyJson.opt("request") as? JSONObject
            ?: throw IllegalArgumentException("$reqPath 必须是对象")
        val reqKeys = reqJson.keys().asSequence().toSet()
        require(
            IdentityVerificationRequestRequiredKeys.all { it in reqKeys } &&
                reqKeys.all { it in IdentityVerificationRequestAllowedKeys }
        ) {
            "$reqPath 字段集合非法"
        }
        val url = reqJson.opt("url") as? String
            ?: throw IllegalArgumentException("$reqPath.url 必须是字符串")
        val method = when (val rawMethod = reqJson.optionalStrictString("method", "$reqPath.method")) {
            null, "GET" -> ExtensionHttpMethod.Get
            "POST" -> ExtensionHttpMethod.Post
            else -> throw IllegalArgumentException("$reqPath.method 仅支持 GET 或 POST：$rawMethod")
        }
        val headers = if (reqJson.has("headers")) {
            val headersJson = reqJson.opt("headers") as? JSONObject
                ?: throw IllegalArgumentException("$reqPath.headers 必须是对象")
            buildMap {
                headersJson.keys().forEach { headerName ->
                    val headerVal = headersJson.opt(headerName) as? String
                        ?: throw IllegalArgumentException("$reqPath.headers.$headerName 必须是字符串")
                    put(headerName, headerVal)
                }
            }
        } else {
            emptyMap()
        }
        val rawInjections = reqJson.opt("injections") as? org.json.JSONArray
            ?: throw IllegalArgumentException("$reqPath.injections 必须是数组")
        val injections = List(rawInjections.length()) { injIndex ->
            val injPath = "$reqPath.injections[$injIndex]"
            val injJson = rawInjections.opt(injIndex) as? JSONObject
                ?: throw IllegalArgumentException("$injPath 必须是对象")
            val injKeys = injJson.keys().asSequence().toSet()
            require(
                IdentityInjectionRequiredKeys.all { it in injKeys } &&
                    injKeys.all { it in IdentityInjectionAllowedKeys } &&
                    injJson.opt("fieldId") is String &&
                    injJson.opt("injection") is String
            ) {
                "$injPath 字段非法"
            }
            val injectionKind = when (injJson.getString("injection")) {
                "cookie" -> CredentialInjection.Cookie
                "bearer" -> CredentialInjection.Bearer
                "authorization" -> CredentialInjection.Authorization
                else -> throw IllegalArgumentException("$injPath.injection 不支持")
            }
            val cookieName = injJson.optionalStrictString("cookieName", "$injPath.cookieName")
            val scheme = injJson.optionalStrictString("scheme", "$injPath.scheme")
            LoginIdentityInjection(
                fieldId = injJson.getString("fieldId"),
                injection = injectionKind,
                cookieName = cookieName,
                scheme = scheme
            )
        }

        val respPath = "$path.response"
        val respJson = verifyJson.opt("response") as? JSONObject
            ?: throw IllegalArgumentException("$respPath 必须是对象")
        val respKeys = respJson.keys().asSequence().toSet()
        require(
            IdentityVerificationResponseRequiredKeys.all { it in respKeys } &&
                respKeys.all { it in IdentityVerificationResponseAllowedKeys } &&
                respJson.opt("accountId") is String
        ) {
            "$respPath 字段非法"
        }
        return LoginIdentityVerificationSpec(
            request = LoginIdentityVerificationRequest(
                url = url,
                method = method,
                headers = headers,
                injections = injections
            ),
            response = LoginIdentityVerificationResponse(
                accountIdPath = respJson.getString("accountId"),
                accountNamePath = respJson.optionalStrictString("accountName", "$respPath.accountName"),
                avatarPath = respJson.optionalStrictString("avatar", "$respPath.avatar")
            )
        )
    }

    private fun parseLoginMethodExecution(entry: JSONObject, methodIndex: Int): ExtensionLoginExecutionSpec? {
        if (!entry.has("execution")) return null
        val executionJson = entry.opt("execution") as? JSONObject
            ?: throw IllegalArgumentException("loginMethods[$methodIndex].execution 必须是对象")
        val kind = executionJson.opt("kind") as? String
            ?: throw IllegalArgumentException("loginMethods[$methodIndex].execution.kind 必须是字符串")
        return when (kind) {
            ExtensionLoginExecutionSpec.Manual.Kind -> parseManualLoginExecution(executionJson, methodIndex)
            ExtensionLoginExecutionSpec.OAuthPkce.Kind -> parseOAuthPkceLoginExecution(executionJson, methodIndex)
            ExtensionLoginExecutionSpec.Browser.Kind -> parseBrowserLoginExecution(executionJson, methodIndex)
            ExtensionLoginExecutionSpec.Script.Kind -> parseScriptLoginExecution(executionJson, methodIndex)
            else -> throw IllegalArgumentException("不支持的登录执行类型：$kind")
        }
    }

    private fun parseScriptLoginExecution(
        executionJson: JSONObject,
        methodIndex: Int
    ): ExtensionLoginExecutionSpec.Script {
        val path = "loginMethods[$methodIndex].execution"
        val keys = executionJson.keys().asSequence().toSet()
        require(keys == ScriptExecutionAllowedKeys) {
            "$path 字段集合非法（仅允许声明 kind 与包内 entry）"
        }
        val entry = executionJson.opt("entry") as? String
            ?: throw IllegalArgumentException("$path.entry 必须是字符串")
        return ExtensionLoginExecutionSpec.Script(entry = entry)
    }

    private fun parseBrowserLoginExecution(
        executionJson: JSONObject,
        methodIndex: Int
    ): ExtensionLoginExecutionSpec.Browser {
        val path = "loginMethods[$methodIndex].execution"
        val keys = executionJson.keys().asSequence().toSet()
        require(keys == BrowserExecutionAllowedKeys) {
            "$path 字段集合非法（不允许声明自定义脚本、Profile 名称或未知字段）"
        }
        val entryUrl = executionJson.opt("entryUrl") as? String
            ?: throw IllegalArgumentException("$path.entryUrl 必须是字符串")
        val captureUrl = executionJson.opt("captureUrl") as? String
            ?: throw IllegalArgumentException("$path.captureUrl 必须是字符串")

        val rawOrigins = executionJson.opt("allowedNavigationOrigins") as? org.json.JSONArray
            ?: throw IllegalArgumentException("$path.allowedNavigationOrigins 必须是字符串数组")
        require(rawOrigins.length() in 1..ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodLimits.MaxBrowserNavigationOrigins) {
            "$path.allowedNavigationOrigins 数量超出允许范围"
        }
        val parsedOrigins = linkedSetOf<NetworkOriginPermission>()
        for (originIdx in 0 until rawOrigins.length()) {
            val rawOrigin = rawOrigins.opt(originIdx) as? String
                ?: throw IllegalArgumentException("$path.allowedNavigationOrigins[$originIdx] 必须是字符串")
            val parsed = NetworkOriginPermissionParser.parse(rawOrigin)
            require(parsedOrigins.add(parsed)) {
                "$path.allowedNavigationOrigins[$originIdx] 重复声明了同一导航域名"
            }
        }

        val rawMappings = executionJson.opt("cookieMappings") as? org.json.JSONArray
            ?: throw IllegalArgumentException("$path.cookieMappings 必须是数组")
        val mappings = List(rawMappings.length()) { mappingIdx ->
            val itemPath = "$path.cookieMappings[$mappingIdx]"
            val item = rawMappings.opt(mappingIdx) as? JSONObject
                ?: throw IllegalArgumentException("$itemPath 必须是对象")
            require(
                item.keys().asSequence().toSet() == CookieMappingItemAllowedKeys &&
                    item.opt("cookieName") is String &&
                    item.opt("outputFieldId") is String
            ) {
                "$itemPath 字段集合或类型非法"
            }
            BrowserCookieFieldMapping(
                cookieName = item.getString("cookieName"),
                outputFieldId = item.getString("outputFieldId")
            )
        }

        return ExtensionLoginExecutionSpec.Browser(
            entryUrl = entryUrl,
            allowedNavigationOrigins = parsedOrigins,
            captureUrl = captureUrl,
            cookieMappings = mappings
        )
    }

    private fun parseOAuthPkceLoginExecution(
        executionJson: JSONObject,
        methodIndex: Int
    ): ExtensionLoginExecutionSpec.OAuthPkce {
        val path = "loginMethods[$methodIndex].execution"
        val keys = executionJson.keys().asSequence().toSet()
        require(OAuthExecutionRequiredKeys.all { it in keys } && keys.all { it in OAuthExecutionAllowedKeys }) {
            "$path 字段集合非法（不允许声明 clientSecret 或未授权字段）"
        }
        val authorizationEndpoint = executionJson.opt("authorizationEndpoint") as? String
            ?: throw IllegalArgumentException("$path.authorizationEndpoint 必须是字符串")
        val tokenEndpoint = executionJson.opt("tokenEndpoint") as? String
            ?: throw IllegalArgumentException("$path.tokenEndpoint 必须是字符串")
        val redirectUri = executionJson.opt("redirectUri") as? String
            ?: throw IllegalArgumentException("$path.redirectUri 必须是字符串")

        val clientId = when (val rawClientId = executionJson.opt("clientId")) {
            is String -> OAuthClientIdSource.Literal(rawClientId)
            is JSONObject -> {
                require(
                    rawClientId.keys().asSequence().toSet() == OAuthClientIdConfigObjectKeys &&
                        rawClientId.opt("kind") == "config_field" &&
                        rawClientId.opt("fieldId") is String
                ) {
                    "$path.clientId 配置引用对象格式非法"
                }
                OAuthClientIdSource.FromConfiguration(rawClientId.getString("fieldId"))
            }
            else -> throw IllegalArgumentException("$path.clientId 必须是字符串或 config_field 引用对象")
        }

        val scopes = if (executionJson.has("scopes")) {
            val rawScopes = executionJson.opt("scopes") as? org.json.JSONArray
                ?: throw IllegalArgumentException("$path.scopes 必须是字符串数组")
            List(rawScopes.length()) { scopeIdx ->
                rawScopes.opt(scopeIdx) as? String
                    ?: throw IllegalArgumentException("$path.scopes[$scopeIdx] 必须是字符串")
            }
        } else {
            emptyList()
        }

        val supportsRefreshToken = if (executionJson.has("supportsRefreshToken")) {
            require(executionJson.opt("supportsRefreshToken") is Boolean) {
                "$path.supportsRefreshToken 必须是布尔值"
            }
            executionJson.getBoolean("supportsRefreshToken")
        } else {
            false
        }

        val mappingPath = "$path.tokenMapping"
        val mappingJson = executionJson.opt("tokenMapping") as? JSONObject
            ?: throw IllegalArgumentException("$mappingPath 必须是对象")
        val mappingKeys = mappingJson.keys().asSequence().toSet()
        require(
            OAuthTokenMappingRequiredKeys.all { it in mappingKeys } &&
                mappingKeys.all { it in OAuthTokenMappingAllowedKeys } &&
                mappingJson.opt("accessTokenFieldId") is String
        ) {
            "$mappingPath 字段集合非法"
        }
        val acceptedTokenTypes = if (mappingJson.has("acceptedTokenTypes")) {
            val rawTypes = mappingJson.opt("acceptedTokenTypes") as? org.json.JSONArray
                ?: throw IllegalArgumentException("$mappingPath.acceptedTokenTypes 必须是字符串数组")
            List(rawTypes.length()) { typeIdx ->
                rawTypes.opt(typeIdx) as? String
                    ?: throw IllegalArgumentException("$mappingPath.acceptedTokenTypes[$typeIdx] 必须是字符串")
            }
        } else {
            listOf(OAuthTokenOutputMapping.DefaultAcceptedTokenType)
        }
        val explicitRefreshTokenPath =
            mappingJson.optionalStrictString("refreshTokenPath", "$mappingPath.refreshTokenPath")
        val tokenMapping = OAuthTokenOutputMapping(
            accessTokenFieldId = mappingJson.getString("accessTokenFieldId"),
            accessTokenPath = mappingJson.optionalStrictString("accessTokenPath", "$mappingPath.accessTokenPath")
                ?: OAuthTokenOutputMapping.DefaultAccessTokenPath,
            refreshTokenFieldId = mappingJson.optionalStrictString("refreshTokenFieldId", "$mappingPath.refreshTokenFieldId"),
            refreshTokenPath = explicitRefreshTokenPath
                ?: if (supportsRefreshToken) OAuthTokenOutputMapping.DefaultRefreshTokenPath else null,
            expiresInPath = mappingJson.optionalStrictString("expiresInPath", "$mappingPath.expiresInPath")
                ?: OAuthTokenOutputMapping.DefaultExpiresInPath,
            tokenTypePath = mappingJson.optionalStrictString("tokenTypePath", "$mappingPath.tokenTypePath")
                ?: OAuthTokenOutputMapping.DefaultTokenTypePath,
            acceptedTokenTypes = acceptedTokenTypes
        )

        val extraAuthorizationParams = parseStrictStringMap(
            parent = executionJson,
            key = "extraAuthorizationParams",
            path = "$path.extraAuthorizationParams"
        )
        val extraTokenParams = parseStrictStringMap(
            parent = executionJson,
            key = "extraTokenParams",
            path = "$path.extraTokenParams"
        )

        return ExtensionLoginExecutionSpec.OAuthPkce(
            authorizationEndpoint = authorizationEndpoint,
            tokenEndpoint = tokenEndpoint,
            clientId = clientId,
            redirectUri = redirectUri,
            scopes = scopes,
            supportsRefreshToken = supportsRefreshToken,
            tokenMapping = tokenMapping,
            extraAuthorizationParams = extraAuthorizationParams,
            extraTokenParams = extraTokenParams
        )
    }

    private fun parseStrictStringMap(
        parent: JSONObject,
        key: String,
        path: String
    ): Map<String, String> {
        if (!parent.has(key)) return emptyMap()
        val obj = parent.opt(key) as? JSONObject
            ?: throw IllegalArgumentException("$path 必须是对象")
        return buildMap {
            obj.keys().forEach { paramName ->
                val paramValue = obj.opt(paramName) as? String
                    ?: throw IllegalArgumentException("$path.$paramName 必须是字符串")
                put(paramName, paramValue)
            }
        }
    }

    private fun parseManualLoginExecution(
        executionJson: JSONObject,
        methodIndex: Int
    ): ExtensionLoginExecutionSpec.Manual {
        val path = "loginMethods[$methodIndex].execution"
        val keys = executionJson.keys().asSequence().toSet()
        require(keys == ManualExecutionAllowedKeys) { "$path 字段集合非法" }
        val inputsArray = executionJson.opt("inputs") as? org.json.JSONArray
            ?: throw IllegalArgumentException("$path.inputs 必须是数组")
        val inputs = List(inputsArray.length()) { inputIndex ->
            val inputPath = "$path.inputs[$inputIndex]"
            val item = inputsArray.opt(inputIndex) as? JSONObject
                ?: throw IllegalArgumentException("$inputPath 必须是对象")
            val itemKeys = item.keys().asSequence().toSet()
            require(ManualInputRequiredKeys.all { it in itemKeys } && itemKeys.all { it in ManualInputAllowedKeys }) {
                "$inputPath 字段集合非法"
            }
            require(item.opt("id") is String && item.opt("label") is String) {
                "$inputPath.id 与 label 必须是字符串"
            }
            val secret = if (item.has("secret")) {
                require(item.opt("secret") is Boolean) { "$inputPath.secret 必须是布尔值" }
                item.getBoolean("secret")
            } else {
                true
            }
            val description = item.optionalStrictString("description", "$inputPath.description")?.trim()
            val placeholder = item.optionalStrictString("placeholder", "$inputPath.placeholder")?.trim()
            val mappingJson = item.opt("mapping") as? JSONObject
                ?: throw IllegalArgumentException("$inputPath.mapping 必须是对象")
            val mapping = parseManualInputMapping(mappingJson, "$inputPath.mapping")
            ManualLoginInputDefinition(
                id = item.getString("id"),
                label = item.getString("label").trim(),
                description = description,
                placeholder = placeholder,
                secret = secret,
                mapping = mapping
            )
        }
        return ExtensionLoginExecutionSpec.Manual(inputs = inputs)
    }

    private fun parseManualInputMapping(
        mappingJson: JSONObject,
        path: String
    ): ManualLoginInputMapping {
        val kind = mappingJson.opt("kind") as? String
            ?: throw IllegalArgumentException("$path.kind 必须是字符串")
        val keys = mappingJson.keys().asSequence().toSet()
        return when (kind) {
            "direct" -> {
                require(keys == DirectMappingAllowedKeys && mappingJson.opt("outputFieldId") is String) {
                    "$path direct 映射字段非法"
                }
                ManualLoginInputMapping.Direct(outputFieldId = mappingJson.getString("outputFieldId"))
            }
            "cookie_header" -> {
                require(keys == CookieHeaderMappingAllowedKeys) {
                    "$path cookie_header 映射字段非法"
                }
                val rawMappings = mappingJson.opt("cookieMappings") as? org.json.JSONArray
                    ?: throw IllegalArgumentException("$path.cookieMappings 必须是数组")
                val mappings = List(rawMappings.length()) { idx ->
                    val itemPath = "$path.cookieMappings[$idx]"
                    val item = rawMappings.opt(idx) as? JSONObject
                        ?: throw IllegalArgumentException("$itemPath 必须是对象")
                    require(
                        item.keys().asSequence().toSet() == CookieMappingItemAllowedKeys &&
                            item.opt("cookieName") is String &&
                            item.opt("outputFieldId") is String
                    ) {
                        "$itemPath 字段非法"
                    }
                    ManualCookieFieldMapping(
                        cookieName = item.getString("cookieName"),
                        outputFieldId = item.getString("outputFieldId")
                    )
                }
                ManualLoginInputMapping.CookieHeader(cookieMappings = mappings)
            }
            else -> throw IllegalArgumentException("不支持的手动输入映射类型：$kind")
        }
    }

    private fun parseNamedSecretType(raw: String): NamedSecretType = when (raw) {
        "cookie" -> NamedSecretType.Cookie
        "token" -> NamedSecretType.Token
        "opaque" -> NamedSecretType.Opaque
        else -> throw IllegalArgumentException("未知具名字段类型")
    }

    private fun JSONObject.optionalStrictString(name: String, path: String): String? {
        if (!has(name)) return null
        return opt(name) as? String ?: throw IllegalArgumentException("$path 必须是字符串")
    }

    private fun parseNetworkPermissions(json: JSONObject): Set<NetworkOriginPermission> {
        val network = json.optJSONObject("permissions")?.optJSONObject("network") ?: return emptySet()
        require(!network.has("hosts")) { "Manifest v2 网络权限必须使用 origins" }
        return with(ExtensionManifestJson) { network.stringListOrEmpty("origins") }
            .mapTo(linkedSetOf(), NetworkOriginPermissionParser::parse)
    }

    private fun parseCapabilityStrings(json: JSONObject): List<String> {
        require(json.has("capabilities")) { "Manifest v2 缺少 capabilities" }
        val raw = json.opt("capabilities") as? org.json.JSONArray
            ?: throw IllegalArgumentException("capabilities 必须是字符串数组")
        return List(raw.length()) { index ->
            raw.opt(index) as? String
                ?: throw IllegalArgumentException("capabilities[$index] 必须是字符串")
        }
    }

    private fun JSONObject.optionalText(name: String): String? =
        optString(name).takeIf(String::isNotEmpty)
}
