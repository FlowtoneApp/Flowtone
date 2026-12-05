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
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodDeclaration
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodValidator
import ink.tenqui.flowtone.data.online.credential.NamedSecretType
import ink.tenqui.flowtone.data.online.credential.NamedCredentialRequestField
import ink.tenqui.flowtone.data.online.credential.NamedCredentialRequestContract
import ink.tenqui.flowtone.data.online.credential.CredentialInjection
import ink.tenqui.flowtone.data.online.credential.CredentialTargetOrigin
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
        CredentialRequestValidator.requireValid(credentialRequests, credentialAtLeastOneGroups)
        ExtensionLoginMethodValidator.requireValid(loginMethods)
        val networkPermissions = parseNetworkPermissions(json)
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
                        else -> throw IllegalArgumentException("未知认证方式")
                    }
                    require(field.opt("required") is Boolean)
                    require(!field.has("cookieName") || field.opt("cookieName") is String)
                    NamedCredentialRequestField(
                        id = field.getString("id"),
                        type = fieldType,
                        required = field.getBoolean("required"),
                        injection = injection,
                        cookieName = if (field.has("cookieName")) field.getString("cookieName") else null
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

    private val LoginMethodAllowedKeys = setOf("id", "realm", "platformName", "label")

    private fun parseLoginMethods(json: JSONObject): List<ExtensionLoginMethodDeclaration> {
        if (!json.has("loginMethods")) return emptyList()
        val raw = json.opt("loginMethods")
        require(raw is org.json.JSONArray) { "loginMethods 必须是数组" }
        return List(raw.length()) { index ->
            val entry = raw.opt(index) as? JSONObject
                ?: throw IllegalArgumentException("loginMethods[$index] 必须是对象")
            val keys = entry.keys().asSequence().toSet()
            require(keys == LoginMethodAllowedKeys) {
                "loginMethods[$index] 字段集合非法，仅允许 id、realm、platformName、label"
            }
            LoginMethodAllowedKeys.forEach { key ->
                require(entry.opt(key) is String) { "loginMethods[$index].$key 必须是字符串" }
            }
            ExtensionLoginMethodDeclaration(
                id = entry.getString("id"),
                realm = CredentialRealm.normalize(entry.getString("realm")),
                platformName = entry.getString("platformName").trim(),
                label = entry.getString("label").trim()
            )
        }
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
