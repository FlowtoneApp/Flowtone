package ink.tenqui.flowtone.data.online.credential

/** 用户拥有的服务账户元数据；敏感字段统一存于 CredentialSecretStore 的具名密文目录。 */
data class CredentialSource(
    val id: String,
    val label: String,
    val realm: String? = null,
    /** 仅用于识别旧版本遗留的固定凭据类型（如 webdav / account_password），新建账户恒为 null。 */
    val legacyType: String? = null,
    /** 仅用于在重写 sources.json 时原样保留旧版本遗留公开字段，不向新模型暴露。 */
    internal val legacyPublicFields: Map<String, String> = emptyMap()
) {
    val isLegacyUnsupported: Boolean get() = legacyType != null || realm == null
}

data class CredentialSourceInput(
    val label: String,
    val realm: String
)

enum class CredentialSecretState {
    NotConfigured,
    Configured,
    Unavailable
}

data class CredentialSourceViolation(
    val field: String,
    val reason: String
)

object CredentialSourceValidator {
    private val SafeSourceId = Regex("cs_[a-zA-Z0-9-]{8,128}")

    fun validate(source: CredentialSource): List<CredentialSourceViolation> = buildList {
        if (!SafeSourceId.matches(source.id)) {
            add(CredentialSourceViolation("id", "凭据 ID 非法"))
        }
        if (source.label.isBlank()) {
            add(CredentialSourceViolation("label", "请输入凭证名称"))
        } else if (source.label.length > 80) {
            add(CredentialSourceViolation("label", "凭证名称不能超过 80 个字符"))
        }
        if (source.legacyType == null) {
            if (source.realm == null || !CredentialRealm.isValid(source.realm)) {
                add(CredentialSourceViolation("realm", "realm 必须是规范的 hostname-like 服务标识"))
            }
        } else if (source.legacyType !in LegacyFixedTypes || source.realm != null) {
            add(CredentialSourceViolation("type", "不支持的旧凭据类型"))
        }
    }

    fun validateInput(input: CredentialSourceInput): List<CredentialSourceViolation> = buildList {
        if (input.label.isBlank()) {
            add(CredentialSourceViolation("label", "请输入凭证名称"))
        } else if (input.label.length > 80) {
            add(CredentialSourceViolation("label", "凭证名称不能超过 80 个字符"))
        }
        val normalizedRealm = CredentialRealm.normalize(input.realm)
        if (normalizedRealm.isBlank() || !CredentialRealm.isValid(normalizedRealm)) {
            add(CredentialSourceViolation("realm", "realm 必须是规范的 hostname-like 服务标识"))
        }
    }

    fun requireValid(source: CredentialSource) {
        require(validate(source).isEmpty()) { "凭据元数据无效" }
    }

    fun requireValid(input: CredentialSourceInput) {
        require(validateInput(input).isEmpty()) { "凭据元数据无效" }
    }

    internal val LegacyFixedTypes = setOf("webdav", "account_password")
}

internal fun CredentialSourceInput.normalized(): CredentialSourceInput = copy(
    label = label.trim(),
    realm = CredentialRealm.normalize(realm)
)

data class CredentialSourceMatch(
    val contractCompatible: Boolean,
    val metadataCompatible: Boolean,
    val secretReady: Boolean,
    val missingRequiredFields: List<String> = emptyList(),
    val unavailableRequiredFields: List<String> = emptyList(),
    val optionalIssues: List<String> = emptyList(),
    val restrictedFields: List<String> = emptyList()
) {
    val fullyReady: Boolean get() = contractCompatible && metadataCompatible && secretReady
}

/** 字段名仅标识数据；类型是描述性元数据，不授予认证权限。 */
internal data class NamedSecretField(val id: String, val type: NamedSecretType) {
    init {
        require(IdPattern.matches(id) && id.length <= 64) { "动态字段标识非法" }
    }
    companion object {
        private val IdPattern = Regex("[a-z][a-z0-9_]{0,30}(\\.[a-z][a-z0-9_]{0,30})+")
    }
}

enum class NamedSecretType { Cookie, Token, Opaque }

/** oauthRestricted 仅用于标识旧版本落盘的受限 OAuth 字段，防止其被静默当作通用共享凭据使用。 */
internal data class NamedSecretStatus(val field: NamedSecretField, val state: CredentialSecretState, val oauthRestricted: Boolean = false)
