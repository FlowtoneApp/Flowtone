package ink.tenqui.flowtone.data.online.credential

import ink.tenqui.flowtone.data.online.network.ExtensionHttpMethod
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger

data class LoginIdentityInjection(
    val fieldId: String,
    val injection: CredentialInjection,
    val cookieName: String? = null,
    val scheme: String? = null
)

data class LoginIdentityVerificationRequest(
    val url: String,
    val method: ExtensionHttpMethod = ExtensionHttpMethod.Get,
    val headers: Map<String, String> = emptyMap(),
    val injections: List<LoginIdentityInjection>
)

data class LoginIdentityVerificationResponse(
    val accountIdPath: String,
    val accountNamePath: String? = null,
    val avatarPath: String? = null
)

data class LoginIdentityVerificationSpec(
    val request: LoginIdentityVerificationRequest,
    val response: LoginIdentityVerificationResponse
)

internal sealed interface RestrictedJsonExtractionResult<out T> {
    data class Value<T>(val value: T) : RestrictedJsonExtractionResult<T>
    data object Missing : RestrictedJsonExtractionResult<Nothing>
    data class StructureMismatch(val reason: String) : RestrictedJsonExtractionResult<Nothing>
}

/**
 * 受限的 JSON 对象成员字段路径提取器。
 * 仅允许形如 `$.id` 或 `$.data.user.avatar_url` 的静态对象属性链（最多 8 层），
 * 明确禁止通配符、递归下降、数组下标/切片、过滤表达式与任何脚本求值。
 */
internal class RestrictedJsonFieldPath private constructor(
    val raw: String,
    private val segments: List<String>
) {
    fun extractRequiredAccountId(root: JSONObject): RestrictedJsonExtractionResult<String> {
        return when (val resolved = resolveLeaf(root)) {
            LeafResolution.Missing -> RestrictedJsonExtractionResult.Missing
            is LeafResolution.Mismatch -> RestrictedJsonExtractionResult.StructureMismatch(resolved.reason)
            is LeafResolution.Present -> when (val rawValue = resolved.value) {
                is String -> {
                    val trimmed = rawValue.trim()
                    when {
                        trimmed.isEmpty() -> RestrictedJsonExtractionResult.Missing
                        trimmed.length > CredentialSourceValidator.MaxRemoteAccountIdLength ||
                            trimmed.any(Char::isISOControl) ->
                            RestrictedJsonExtractionResult.StructureMismatch("远程账户 ID 超过长度上限或包含控制字符")
                        else -> RestrictedJsonExtractionResult.Value(trimmed)
                    }
                }
                is Int, is Long, is Short, is Byte, is BigInteger -> {
                    val text = rawValue.toString()
                    if (text.length > CredentialSourceValidator.MaxRemoteAccountIdLength) {
                        RestrictedJsonExtractionResult.StructureMismatch("远程账户数字 ID 超过长度上限")
                    } else {
                        RestrictedJsonExtractionResult.Value(text)
                    }
                }
                else -> RestrictedJsonExtractionResult.StructureMismatch("远程账户 ID 字段必须是字符串或整数")
            }
        }
    }

    fun extractOptionalDisplayName(root: JSONObject): RestrictedJsonExtractionResult<String?> {
        return when (val resolved = resolveLeaf(root)) {
            LeafResolution.Missing -> RestrictedJsonExtractionResult.Value(null)
            is LeafResolution.Mismatch -> RestrictedJsonExtractionResult.StructureMismatch(resolved.reason)
            is LeafResolution.Present -> when (val rawValue = resolved.value) {
                is String -> {
                    val trimmed = rawValue.trim()
                    when {
                        trimmed.isEmpty() -> RestrictedJsonExtractionResult.Value(null)
                        trimmed.length > CredentialSourceValidator.MaxRemoteDisplayNameLength ||
                            trimmed.any(Char::isISOControl) ->
                            RestrictedJsonExtractionResult.StructureMismatch("账户展示名称超长或包含控制字符")
                        else -> RestrictedJsonExtractionResult.Value(trimmed)
                    }
                }
                else -> RestrictedJsonExtractionResult.StructureMismatch("账户展示名称字段必须是字符串")
            }
        }
    }

    fun extractOptionalAvatarUrl(root: JSONObject): RestrictedJsonExtractionResult<String?> {
        return when (val resolved = resolveLeaf(root)) {
            LeafResolution.Missing -> RestrictedJsonExtractionResult.Value(null)
            is LeafResolution.Mismatch -> RestrictedJsonExtractionResult.StructureMismatch(resolved.reason)
            is LeafResolution.Present -> when (val rawValue = resolved.value) {
                is String -> {
                    val trimmed = rawValue.trim()
                    if (trimmed.isEmpty()) {
                        RestrictedJsonExtractionResult.Value(null)
                    } else {
                        val normalized = CredentialSourceValidator.normalizeHttpsAvatarUrl(trimmed)
                        if (normalized != null) {
                            RestrictedJsonExtractionResult.Value(normalized)
                        } else {
                            RestrictedJsonExtractionResult.StructureMismatch("账户头像地址必须是合法的公网 HTTPS URL")
                        }
                    }
                }
                else -> RestrictedJsonExtractionResult.StructureMismatch("账户头像字段必须是字符串")
            }
        }
    }

    fun extractRequiredSecretToken(
        root: JSONObject,
        maxChars: Int = MaxOAuthTokenChars
    ): RestrictedJsonExtractionResult<String> {
        return when (val resolved = resolveLeaf(root)) {
            LeafResolution.Missing -> RestrictedJsonExtractionResult.Missing
            is LeafResolution.Mismatch -> RestrictedJsonExtractionResult.StructureMismatch(resolved.reason)
            is LeafResolution.Present -> when (val rawValue = resolved.value) {
                is String -> {
                    val trimmed = rawValue.trim()
                    when {
                        trimmed.isEmpty() -> RestrictedJsonExtractionResult.Missing
                        trimmed != rawValue ||
                            rawValue.length > maxChars ||
                            rawValue.any(Char::isISOControl) ->
                            RestrictedJsonExtractionResult.StructureMismatch("令牌字段格式非法、超长或包含控制字符")
                        else -> RestrictedJsonExtractionResult.Value(rawValue)
                    }
                }
                else -> RestrictedJsonExtractionResult.StructureMismatch("令牌字段必须是字符串")
            }
        }
    }

    fun extractOptionalSecretToken(
        root: JSONObject,
        maxChars: Int = MaxOAuthTokenChars
    ): RestrictedJsonExtractionResult<String?> {
        return when (val resolved = resolveLeaf(root)) {
            LeafResolution.Missing -> RestrictedJsonExtractionResult.Value(null)
            is LeafResolution.Mismatch -> RestrictedJsonExtractionResult.StructureMismatch(resolved.reason)
            is LeafResolution.Present -> when (val rawValue = resolved.value) {
                is String -> {
                    val trimmed = rawValue.trim()
                    when {
                        trimmed.isEmpty() -> RestrictedJsonExtractionResult.StructureMismatch("可选令牌字段存在但为空字符串")
                        trimmed != rawValue ||
                            rawValue.length > maxChars ||
                            rawValue.any(Char::isISOControl) ->
                            RestrictedJsonExtractionResult.StructureMismatch("可选令牌字段格式非法、超长或包含控制字符")
                        else -> RestrictedJsonExtractionResult.Value(rawValue)
                    }
                }
                else -> RestrictedJsonExtractionResult.StructureMismatch("可选令牌字段必须是字符串")
            }
        }
    }

    fun extractRequiredTokenType(root: JSONObject): RestrictedJsonExtractionResult<String> {
        return when (val resolved = resolveLeaf(root)) {
            LeafResolution.Missing -> RestrictedJsonExtractionResult.Missing
            is LeafResolution.Mismatch -> RestrictedJsonExtractionResult.StructureMismatch(resolved.reason)
            is LeafResolution.Present -> when (val rawValue = resolved.value) {
                is String -> {
                    val trimmed = rawValue.trim()
                    when {
                        trimmed.isEmpty() -> RestrictedJsonExtractionResult.Missing
                        trimmed != rawValue || !CredentialHttpHeaderRules.isValidAuthorizationScheme(rawValue) ->
                            RestrictedJsonExtractionResult.StructureMismatch("token_type 格式非法")
                        else -> RestrictedJsonExtractionResult.Value(rawValue)
                    }
                }
                else -> RestrictedJsonExtractionResult.StructureMismatch("token_type 字段必须是字符串")
            }
        }
    }

    fun extractOptionalExpiresInSeconds(
        root: JSONObject,
        maxSeconds: Long = MaxOAuthExpiresInSeconds
    ): RestrictedJsonExtractionResult<Long?> {
        return when (val resolved = resolveLeaf(root)) {
            LeafResolution.Missing -> RestrictedJsonExtractionResult.Value(null)
            is LeafResolution.Mismatch -> RestrictedJsonExtractionResult.StructureMismatch(resolved.reason)
            is LeafResolution.Present -> when (val rawValue = resolved.value) {
                is Int -> validatePositiveExpiresIn(rawValue.toLong(), maxSeconds)
                is Long -> validatePositiveExpiresIn(rawValue, maxSeconds)
                is Short -> validatePositiveExpiresIn(rawValue.toLong(), maxSeconds)
                is Byte -> validatePositiveExpiresIn(rawValue.toLong(), maxSeconds)
                is BigInteger -> {
                    val asLong = if (rawValue.bitLength() <= 62) rawValue.toLong() else -1L
                    validatePositiveExpiresIn(asLong, maxSeconds)
                }
                else -> RestrictedJsonExtractionResult.StructureMismatch("expires_in 字段必须是正整数秒")
            }
        }
    }

    private fun validatePositiveExpiresIn(
        seconds: Long,
        maxSeconds: Long
    ): RestrictedJsonExtractionResult<Long?> {
        return if (seconds in 1L..maxSeconds) {
            RestrictedJsonExtractionResult.Value(seconds)
        } else {
            RestrictedJsonExtractionResult.StructureMismatch("expires_in 必须是 1..$maxSeconds 范围内的正整数秒")
        }
    }

    private sealed interface LeafResolution {
        data class Present(val value: Any) : LeafResolution
        data object Missing : LeafResolution
        data class Mismatch(val reason: String) : LeafResolution
    }

    private fun resolveLeaf(root: JSONObject): LeafResolution {
        var current = root
        for (index in 0 until segments.lastIndex) {
            val key = segments[index]
            if (!current.has(key) || current.isNull(key)) {
                return LeafResolution.Missing
            }
            val next = current.opt(key)
            if (next !is JSONObject) {
                return LeafResolution.Mismatch("路径中间节点 $key 不是 JSON 对象")
            }
            current = next
        }
        val leafKey = segments.last()
        if (!current.has(leafKey) || current.isNull(leafKey)) {
            return LeafResolution.Missing
        }
        val value = current.opt(leafKey) ?: return LeafResolution.Missing
        if (value === JSONObject.NULL) return LeafResolution.Missing
        if (value is JSONObject || value is JSONArray) {
            return LeafResolution.Mismatch("目标字段 $leafKey 不能是嵌套对象或数组")
        }
        return LeafResolution.Present(value)
    }

    companion object {
        const val MaxPathLength = 256
        const val MaxOAuthTokenChars = 8_192
        const val MaxOAuthExpiresInSeconds = 315_360_000L
        private val StrictMemberPathPattern = Regex("""^\$(?:\.[A-Za-z_][A-Za-z0-9_-]{0,63}){1,8}$""")

        fun isValid(raw: String): Boolean =
            raw.length <= MaxPathLength &&
                !raw.any(Char::isISOControl) &&
                StrictMemberPathPattern.matches(raw)

        fun parseOrNull(raw: String): RestrictedJsonFieldPath? {
            if (!isValid(raw)) return null
            val segments = raw.removePrefix("$.").split('.')
            if (segments.isEmpty() || segments.any(String::isEmpty)) return null
            return RestrictedJsonFieldPath(raw = raw, segments = segments)
        }
    }
}
