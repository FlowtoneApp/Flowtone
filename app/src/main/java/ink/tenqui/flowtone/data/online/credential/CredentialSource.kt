package ink.tenqui.flowtone.data.online.credential

import java.net.InetAddress
import java.net.URI
import java.util.Locale

/**
 * 最近一次通过扩展声明式接口核验得到的远程账户身份快照。
 * 仅用于同平台账户匹配与来源展示，不代表当前已保存凭据仍持续有效。
 */
data class VerifiedRemoteAccountIdentity(
    val remoteAccountId: String,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val verifiedAtEpochMillis: Long,
    val verifiedByExtensionId: String,
    val verifiedByLoginMethodId: String
)

/** 用户拥有的服务账户元数据；敏感字段统一存于 CredentialSecretStore 的具名密文目录。 */
data class CredentialSource(
    val id: String,
    val label: String,
    val realm: String? = null,
    val remoteIdentity: VerifiedRemoteAccountIdentity? = null,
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
    private val SafeExtensionId = Regex("[a-z0-9]+([._-][a-z0-9]+)*")
    private val SafeMethodId = Regex("[a-zA-Z][a-zA-Z0-9._-]{0,63}")
    const val MaxRemoteAccountIdLength = 256
    const val MaxRemoteDisplayNameLength = 120
    const val MaxRemoteAvatarUrlLength = 1024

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
            source.remoteIdentity?.let { identity ->
                addAll(validateRemoteIdentity(identity))
            }
        } else {
            if (source.legacyType !in LegacyFixedTypes || source.realm != null) {
                add(CredentialSourceViolation("type", "不支持的旧凭据类型"))
            }
            if (source.remoteIdentity != null) {
                add(CredentialSourceViolation("remoteIdentity", "旧版固定凭据不支持远程身份记录"))
            }
        }
    }

    fun validateRemoteIdentity(identity: VerifiedRemoteAccountIdentity): List<CredentialSourceViolation> = buildList {
        val trimmedId = identity.remoteAccountId.trim()
        if (trimmedId.isEmpty() ||
            trimmedId != identity.remoteAccountId ||
            identity.remoteAccountId.length > MaxRemoteAccountIdLength ||
            identity.remoteAccountId.any(Char::isISOControl)
        ) {
            add(CredentialSourceViolation("remoteIdentity.remoteAccountId", "远程账户 ID 非法"))
        }
        identity.displayName?.let { name ->
            val trimmedName = name.trim()
            if (trimmedName.isEmpty() ||
                trimmedName != name ||
                name.length > MaxRemoteDisplayNameLength ||
                name.any(Char::isISOControl)
            ) {
                add(CredentialSourceViolation("remoteIdentity.displayName", "远程账户展示名称非法"))
            }
        }
        identity.avatarUrl?.let { url ->
            if (normalizeHttpsAvatarUrl(url) == null || url != url.trim()) {
                add(CredentialSourceViolation("remoteIdentity.avatarUrl", "远程账户头像 URL 必须是合法的公网 HTTPS 地址"))
            }
        }
        if (identity.verifiedAtEpochMillis <= 0L) {
            add(CredentialSourceViolation("remoteIdentity.verifiedAtEpochMillis", "身份验证时间非法"))
        }
        if (identity.verifiedByExtensionId.length > 128 || !SafeExtensionId.matches(identity.verifiedByExtensionId)) {
            add(CredentialSourceViolation("remoteIdentity.verifiedByExtensionId", "验证来源扩展 ID 非法"))
        }
        if (!SafeMethodId.matches(identity.verifiedByLoginMethodId)) {
            add(CredentialSourceViolation("remoteIdentity.verifiedByLoginMethodId", "验证来源登录方法 ID 非法"))
        }
    }

    internal fun normalizeHttpsAvatarUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MaxRemoteAvatarUrlLength || trimmed.any(Char::isISOControl)) {
            return null
        }
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) ||
            uri.rawUserInfo != null ||
            uri.rawFragment != null ||
            uri.host.isNullOrBlank()
        ) {
            return null
        }
        val host = uri.host.trimEnd('.').lowercase(Locale.ROOT)
        if (!CredentialRealm.isValid(host) && !isPublicIpv4Literal(host)) return null
        if (isLocalOrPrivateHost(host)) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        return trimmed
    }

    private fun isPublicIpv4Literal(host: String): Boolean {
        if (!host.all { it.isDigit() || it == '.' }) return false
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && (part == "0" || !part.startsWith('0')) &&
                part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }

    private fun isLocalOrPrivateHost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".localhost")) return true
        val isIpLiteral = host.all { it.isDigit() || it == '.' } || ':' in host
        if (!isIpLiteral) return false
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return true
        return address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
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
data class NamedSecretField(val id: String, val type: NamedSecretType) {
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
