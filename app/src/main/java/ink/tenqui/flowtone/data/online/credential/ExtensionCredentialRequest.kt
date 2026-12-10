package ink.tenqui.flowtone.data.online.credential

import ink.tenqui.flowtone.data.online.ExtensionRequirementLevel
import java.net.URI
import java.util.Locale

enum class CredentialInjection { Cookie, Bearer, Authorization }

data class NamedCredentialRequestField(
    val id: String,
    val type: NamedSecretType,
    val required: Boolean,
    val injection: CredentialInjection,
    val cookieName: String? = null,
    val scheme: String? = null
)

fun NamedCredentialRequestField.injectionDisplayLabel(): String = when (injection) {
    CredentialInjection.Cookie -> "Cookie (${cookieName.orEmpty()})"
    CredentialInjection.Bearer -> "Bearer"
    CredentialInjection.Authorization -> "Authorization (${scheme.orEmpty()})"
}

internal object CredentialHttpHeaderRules {
    val RfcCookieName = Regex("[!#\\$%&'*+.^_`|~0-9A-Za-z-]{1,128}")
    val AuthorizationScheme = Regex("[A-Za-z][A-Za-z0-9._-]{0,31}")

    fun isValidCookieName(value: String): Boolean =
        value.length <= 128 && RfcCookieName.matches(value)

    fun isValidAuthorizationScheme(value: String): Boolean =
        value.isNotEmpty() &&
            !value.any(Char::isISOControl) &&
            AuthorizationScheme.matches(value)

    fun isValidCookieOctet(c: Char): Boolean {
        val code = c.code
        return code == 0x21 ||
            code in 0x23..0x2B ||
            code in 0x2D..0x3A ||
            code in 0x3C..0x5B ||
            code in 0x5D..0x7E
    }

    fun isValidCookieValue(chars: CharArray, start: Int = 0, end: Int = chars.size): Boolean {
        if (start < 0 || end > chars.size || start > end) return false
        for (index in start until end) {
            if (!isValidCookieOctet(chars[index])) return false
        }
        return true
    }

    fun isValidCookieValue(value: String): Boolean {
        for (element in value) {
            if (!isValidCookieOctet(element)) return false
        }
        return true
    }

    fun isValidAuthTokenSlice(chars: CharArray, start: Int = 0, end: Int = chars.size): Boolean {
        if (start < 0 || end > chars.size || start >= end) return false
        var paddingStarted = false
        for (index in start until end) {
            val c = chars[index]
            if (c == '=') {
                if (index == start) return false
                paddingStarted = true
            } else {
                if (paddingStarted) return false
                val allowed = c in 'A'..'Z' ||
                    c in 'a'..'z' ||
                    c in '0'..'9' ||
                    c == '.' || c == '_' || c == '~' || c == '+' || c == '/' || c == '-'
                if (!allowed) return false
            }
        }
        return true
    }

    fun isValidAuthTokenValue(value: String): Boolean {
        if (value.isEmpty()) return false
        var paddingStarted = false
        for (index in value.indices) {
            val c = value[index]
            if (c == '=') {
                if (index == 0) return false
                paddingStarted = true
            } else {
                if (paddingStarted) return false
                val allowed = c in 'A'..'Z' ||
                    c in 'a'..'z' ||
                    c in '0'..'9' ||
                    c == '.' || c == '_' || c == '~' || c == '+' || c == '/' || c == '-'
                if (!allowed) return false
            }
        }
        return true
    }
}

/**
 * 统一构造正式 CredentialGrant 与暂存登录身份验证的受管认证请求头，
 * 确保两处执行完全一致的 Scheme 字符集、Token/Cookie 值格式与单头唯一性校验。
 */
internal class CredentialHttpHeaderAssembler {
    private val cookieNames = LinkedHashSet<String>()
    private val cookiePairs = ArrayList<String>()
    private var authorizationHeader: String? = null

    fun add(
        actualType: NamedSecretType,
        injection: CredentialInjection,
        cookieName: String?,
        scheme: String?,
        secret: String
    ) {
        when (injection) {
            CredentialInjection.Cookie -> {
                if (actualType != NamedSecretType.Cookie ||
                    scheme != null ||
                    cookieName == null ||
                    !CredentialHttpHeaderRules.isValidCookieName(cookieName) ||
                    !cookieNames.add(cookieName) ||
                    !CredentialHttpHeaderRules.isValidCookieValue(secret)
                ) {
                    throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_SCHEME_UNSUPPORTED)
                }
                cookiePairs += "$cookieName=$secret"
            }
            CredentialInjection.Bearer -> {
                if (actualType != NamedSecretType.Token ||
                    cookieName != null ||
                    scheme != null ||
                    authorizationHeader != null ||
                    !CredentialHttpHeaderRules.isValidAuthTokenValue(secret)
                ) {
                    throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_SCHEME_UNSUPPORTED)
                }
                authorizationHeader = "Bearer $secret"
            }
            CredentialInjection.Authorization -> {
                if (actualType != NamedSecretType.Token ||
                    cookieName != null ||
                    scheme == null ||
                    !CredentialHttpHeaderRules.isValidAuthorizationScheme(scheme) ||
                    authorizationHeader != null ||
                    !CredentialHttpHeaderRules.isValidAuthTokenValue(secret)
                ) {
                    throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_SCHEME_UNSUPPORTED)
                }
                authorizationHeader = "$scheme $secret"
            }
        }
    }

    fun add(
        actualType: NamedSecretType,
        injection: CredentialInjection,
        cookieName: String?,
        scheme: String?,
        secretChars: CharArray
    ) {
        when (injection) {
            CredentialInjection.Cookie -> {
                if (actualType != NamedSecretType.Cookie ||
                    scheme != null ||
                    cookieName == null ||
                    !CredentialHttpHeaderRules.isValidCookieName(cookieName) ||
                    !cookieNames.add(cookieName) ||
                    !CredentialHttpHeaderRules.isValidCookieValue(secretChars)
                ) {
                    throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_SCHEME_UNSUPPORTED)
                }
                cookiePairs += "$cookieName=${String(secretChars)}"
            }
            CredentialInjection.Bearer -> {
                if (actualType != NamedSecretType.Token ||
                    cookieName != null ||
                    scheme != null ||
                    authorizationHeader != null ||
                    !CredentialHttpHeaderRules.isValidAuthTokenSlice(secretChars)
                ) {
                    throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_SCHEME_UNSUPPORTED)
                }
                authorizationHeader = "Bearer ${String(secretChars)}"
            }
            CredentialInjection.Authorization -> {
                if (actualType != NamedSecretType.Token ||
                    cookieName != null ||
                    scheme == null ||
                    !CredentialHttpHeaderRules.isValidAuthorizationScheme(scheme) ||
                    authorizationHeader != null ||
                    !CredentialHttpHeaderRules.isValidAuthTokenSlice(secretChars)
                ) {
                    throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_SCHEME_UNSUPPORTED)
                }
                authorizationHeader = "$scheme ${String(secretChars)}"
            }
        }
    }

    fun build(requireAtLeastOneHeader: Boolean): CommittedCredentialHeaders {
        if (requireAtLeastOneHeader && cookiePairs.isEmpty() && authorizationHeader == null) {
            throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_MISSING)
        }
        val headers = LinkedHashMap<String, String>(2)
        if (cookiePairs.isNotEmpty()) {
            headers["Cookie"] = cookiePairs.joinToString("; ")
        }
        authorizationHeader?.let { value ->
            headers["Authorization"] = value
        }
        return CommittedCredentialHeaders(headers)
    }
}

/** 精确目标与字段声明不代表用户已经授予凭据权限。 */
data class NamedCredentialRequestContract(
    val origin: String,
    val fields: Set<NamedCredentialRequestField>
)

object CredentialTargetOrigin {
    fun normalize(value: String): String {
        val uri = URI(value)
        require(uri.scheme.equals("https", true) && uri.rawUserInfo == null && uri.host != null &&
            uri.rawPath.isNullOrEmpty() && uri.rawQuery == null && uri.rawFragment == null)
        val host = uri.host.lowercase(Locale.ROOT)
        require(CredentialRealm.isValid(host) && uri.port in -1..65535 && uri.port != 0)
        if (host.all { it.isDigit() || it == '.' }) {
            val parts = host.split('.')
            require(parts.size == 4 && parts.all { part ->
                part.isNotEmpty() && (part == "0" || !part.startsWith('0')) &&
                    part.toIntOrNull()?.let { it in 0..255 } == true
            })
        }
        require(uri.rawAuthority.lowercase(Locale.ROOT) == host + if (uri.port == -1) "" else ":${uri.port}")
        return "https://$host" + if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
    }
}

object CredentialRealm {
    private val HostnameLike = Regex(
        "(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
    )

    fun normalize(value: String): String = value.trim().lowercase(Locale.ROOT)

    fun isValid(value: String): Boolean = value == normalize(value) && HostnameLike.matches(value)
}

data class CredentialRequestContract(
    val realm: String,
    val named: NamedCredentialRequestContract
)

data class CredentialRequestDefinition(
    val id: String,
    val label: String,
    /** Legacy spelling; true maps to RuntimeRequired. */
    val required: Boolean = false,
    val description: String,
    val realm: String,
    val requirement: ExtensionRequirementLevel? = null,
    val named: NamedCredentialRequestContract
) {
    val effectiveRequirement: ExtensionRequirementLevel
        get() = requirement ?: if (required) {
            ExtensionRequirementLevel.RuntimeRequired
        } else {
            ExtensionRequirementLevel.Optional
        }

    val contract: CredentialRequestContract
        get() = CredentialRequestContract(
            realm = CredentialRealm.normalize(realm),
            named = named
        )
}

data class CredentialRequestIdentity(
    val id: String
)

val CredentialRequestDefinition.identity: CredentialRequestIdentity
    get() = CredentialRequestIdentity(id)

data class CredentialAtLeastOneGroup(
    val requestIds: List<String>,
    val requirement: ExtensionRequirementLevel = ExtensionRequirementLevel.RuntimeRequired
)

object CredentialRequestLimits {
    const val MaxRequests = 16
    const val MaxAtLeastOneGroups = 16
    const val MaxIdLength = 64
    const val MaxLabelLength = 80
    const val MaxDescriptionLength = 300
}

data class CredentialRequestViolation(
    val path: String,
    val reason: String
)

object CredentialRequestValidator {
    private val SafeId = Regex("[a-zA-Z][a-zA-Z0-9._-]{0,63}")

    fun validate(
        requests: List<CredentialRequestDefinition>,
        atLeastOneGroups: List<CredentialAtLeastOneGroup> = emptyList()
    ): List<CredentialRequestViolation> = buildList {
        if (requests.size > CredentialRequestLimits.MaxRequests) {
            add(CredentialRequestViolation("credentialRequests", "凭证请求数量超过上限"))
        }
        val ids = mutableSetOf<String>()
        requests.forEachIndexed { index, request ->
            val path = "credentialRequests[$index]"
            val named = request.named
            if (request.description.isBlank()) {
                add(CredentialRequestViolation("$path.description", "具名字段请求必须说明用途"))
            } else if (request.description.length > CredentialRequestLimits.MaxDescriptionLength) {
                add(CredentialRequestViolation("$path.description", "description 超过长度上限"))
            }
            if (runCatching { CredentialTargetOrigin.normalize(named.origin) == named.origin }.getOrDefault(false).not()) {
                add(CredentialRequestViolation("$path.origin", "Origin 非法"))
            }
            if (named.fields.size !in 1..16 || named.fields.map { it.id }.distinct().size != named.fields.size) {
                add(CredentialRequestViolation("$path.namedFields", "字段数量非法或 ID 重复"))
            }
            val cookies = mutableSetOf<String>()
            named.fields.forEach { field ->
                if (runCatching { NamedSecretField(field.id, field.type) }.isFailure) {
                    add(CredentialRequestViolation("$path.namedFields", "字段 ID 非法"))
                }
                when (field.injection) {
                    CredentialInjection.Cookie -> if (
                        field.type != NamedSecretType.Cookie ||
                        field.scheme != null ||
                        field.cookieName == null ||
                        !CredentialHttpHeaderRules.isValidCookieName(field.cookieName) ||
                        !cookies.add(field.cookieName)
                    ) {
                        add(CredentialRequestViolation("$path.namedFields", "Cookie 映射非法或重复"))
                    }
                    CredentialInjection.Bearer -> if (
                        field.type != NamedSecretType.Token ||
                        field.cookieName != null ||
                        field.scheme != null
                    ) {
                        add(CredentialRequestViolation("$path.namedFields", "Bearer 映射非法"))
                    }
                    CredentialInjection.Authorization -> if (
                        field.type != NamedSecretType.Token ||
                        field.cookieName != null ||
                        field.scheme == null ||
                        !CredentialHttpHeaderRules.isValidAuthorizationScheme(field.scheme)
                    ) {
                        add(CredentialRequestViolation("$path.namedFields", "Authorization Scheme 映射非法"))
                    }
                }
            }
            if (named.fields.count {
                    it.injection == CredentialInjection.Bearer ||
                        it.injection == CredentialInjection.Authorization
                } > 1
            ) {
                add(CredentialRequestViolation("$path.namedFields", "Authorization 映射重复"))
            }
            if (request.id.length > CredentialRequestLimits.MaxIdLength || !SafeId.matches(request.id)) {
                add(CredentialRequestViolation("$path.id", "ID 必须使用安全稳定字符且长度不超过上限"))
            }
            if (!ids.add(request.id)) {
                add(CredentialRequestViolation("$path.id", "凭证请求 ID 重复"))
            }
            if (request.required && request.requirement != null &&
                request.requirement != ExtensionRequirementLevel.RuntimeRequired
            ) {
                add(CredentialRequestViolation("$path.requirement", "required=true 只能与运行必须要求同时使用"))
            }
            if (request.label.isBlank() || request.label.length > CredentialRequestLimits.MaxLabelLength) {
                add(CredentialRequestViolation("$path.label", "label 为空或过长"))
            }
            if (!CredentialRealm.isValid(request.realm)) {
                add(CredentialRequestViolation("$path.realm", "realm 必须是规范的 hostname-like 服务标识"))
            }
        }

        if (atLeastOneGroups.size > CredentialRequestLimits.MaxAtLeastOneGroups) {
            add(CredentialRequestViolation("credentialAtLeastOne", "至少一项凭据约束数量超过上限"))
        }
        val requestIds = requests.mapTo(mutableSetOf()) { it.id }
        val groupKeys = mutableSetOf<Set<String>>()
        atLeastOneGroups.forEachIndexed { index, group ->
            val path = "credentialAtLeastOne[$index]"
            if (group.requirement == ExtensionRequirementLevel.Optional) {
                add(CredentialRequestViolation("$path.requirement", "至少一项约束不能声明为可选配置"))
            }
            if (group.requestIds.size !in 2..CredentialRequestLimits.MaxRequests) {
                add(CredentialRequestViolation(
                    path,
                    "每组必须引用 2 到 ${CredentialRequestLimits.MaxRequests} 个凭据请求"
                ))
            }
            if (group.requestIds.distinct().size != group.requestIds.size) {
                add(CredentialRequestViolation("$path.requests", "同一组内凭据请求不能重复"))
            }
            if (!groupKeys.add(group.requestIds.toSet())) {
                add(CredentialRequestViolation(path, "至少一项凭据约束重复"))
            }
            group.requestIds.forEachIndexed { requestIndex, requestId ->
                if (requestId !in requestIds) {
                    add(CredentialRequestViolation("$path.requests[$requestIndex]", "引用了未声明的凭据请求"))
                }
            }
        }
    }

    fun requireValid(
        requests: List<CredentialRequestDefinition>,
        atLeastOneGroups: List<CredentialAtLeastOneGroup> = emptyList()
    ) {
        val violations = validate(requests, atLeastOneGroups)
        require(violations.isEmpty()) {
            violations.joinToString(separator = "; ") { "${it.path}: ${it.reason}" }
        }
    }
}
