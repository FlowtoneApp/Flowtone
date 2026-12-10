package ink.tenqui.flowtone.data.online.oauth

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

object FlowtoneOAuthRedirectUris {
    const val CallbackScheme = "ink.tenqui.flowtone"
    const val CallbackPath = "/oauth/callback"
    const val Primary = "$CallbackScheme:$CallbackPath"
    val Supported: Set<String> = setOf(Primary)

    fun isSupported(redirectUri: String): Boolean = redirectUri in Supported
}

internal enum class OAuthFailure { SESSION_INVALID, CALLBACK_INVALID, EXPIRED, CANCELLED, AUTHORIZATION_FAILED }
internal class OAuthException(val code: OAuthFailure) : Exception(code.name)

internal class OAuthAuthorizationSession internal constructor(
    internal val sessionId: String,
    val redirectUri: String,
    val state: String,
    val codeChallenge: String,
    val codeChallengeMethod: String = "S256"
) {
    override fun toString() = "OAuthAuthorizationSession([redacted])"
}

internal class OAuthCodeExchange internal constructor(
    val code: String,
    val verifier: String,
    val parameters: Map<String, String>
) {
    private var consumed = false

    @Synchronized internal fun consume() {
        if (consumed) throw OAuthException(OAuthFailure.SESSION_INVALID)
        consumed = true
    }

    override fun toString() = "OAuthCodeExchange([redacted])"
}

/** 进程内一次性 PKCE S256、State 与受控回调 URI 校验基础设施；不绑定特定平台端点。 */
internal class OAuthAcquisitionCoordinator(
    private val random: SecureRandom = SecureRandom(),
    private val now: () -> Long = System::currentTimeMillis,
    private val lifetimeMs: Long = 5 * 60_000L
) {
    private data class Session(
        val redirectUri: String,
        val state: String,
        val verifier: String,
        val expiresAt: Long
    )

    private val sessions = mutableMapOf<String, Session>()

    @Synchronized fun begin(redirectUri: String): OAuthAuthorizationSession {
        val redirect = runCatching { URI(redirectUri) }.getOrNull()
        if (redirect == null || redirect.scheme.isNullOrBlank() ||
            (redirect.rawAuthority == null && redirect.rawPath.isNullOrEmpty()) ||
            redirect.rawQuery != null || redirect.rawFragment != null
        ) {
            throw OAuthException(OAuthFailure.CALLBACK_INVALID)
        }
        if (sessions.size >= 8) throw OAuthException(OAuthFailure.SESSION_INVALID)
        val state = randomUrlSafeToken()
        val verifier = randomUrlSafeToken()
        val sessionId = randomUrlSafeToken()
        val challenge = pkceS256Challenge(verifier)
        sessions[sessionId] = Session(redirectUri, state, verifier, now() + lifetimeMs)
        return OAuthAuthorizationSession(sessionId, redirectUri, state, challenge)
    }

    @Synchronized fun cancel(sessionId: String) {
        sessions.remove(sessionId)
    }

    @Synchronized fun hasSession(sessionId: String): Boolean = sessions.containsKey(sessionId)

    @Synchronized fun accept(sessionId: String, rawUri: String): OAuthCodeExchange {
        val session = sessions[sessionId] ?: throw OAuthException(OAuthFailure.SESSION_INVALID)
        if (now() >= session.expiresAt) {
            sessions.remove(sessionId)
            throw OAuthException(OAuthFailure.EXPIRED)
        }
        if (rawUri.isEmpty() || rawUri.length > MaxCallbackUriLength || rawUri.any(Char::isISOControl)) {
            throw OAuthException(OAuthFailure.CALLBACK_INVALID)
        }
        val uri = runCatching { URI(rawUri) }.getOrNull() ?: throw OAuthException(OAuthFailure.CALLBACK_INVALID)
        val redirect = runCatching { URI(session.redirectUri) }.getOrNull() ?: throw OAuthException(OAuthFailure.CALLBACK_INVALID)
        if (uri.scheme != redirect.scheme || uri.rawAuthority != redirect.rawAuthority || uri.rawPath != redirect.rawPath ||
            uri.rawUserInfo != null || uri.rawFragment != null || redirect.rawQuery != null || uri.rawQuery.isNullOrEmpty()
        ) {
            throw OAuthException(OAuthFailure.CALLBACK_INVALID)
        }
        val pairs = runCatching {
            uri.rawQuery.split('&').map { part ->
                val parts = part.split('=', limit = 2)
                URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            }
        }.getOrElse { throw OAuthException(OAuthFailure.CALLBACK_INVALID) }
        if (pairs.groupingBy { it.first }.eachCount().any { it.value != 1 }) {
            throw OAuthException(OAuthFailure.CALLBACK_INVALID)
        }
        val params = pairs.toMap()
        val state = params["state"] ?: throw OAuthException(OAuthFailure.CALLBACK_INVALID)
        if (!MessageDigest.isEqual(state.toByteArray(StandardCharsets.UTF_8), session.state.toByteArray(StandardCharsets.UTF_8))) {
            throw OAuthException(OAuthFailure.CALLBACK_INVALID)
        }
        sessions.remove(sessionId)
        if (params.containsKey("error")) {
            throw OAuthException(if (params["error"] == "access_denied") OAuthFailure.CANCELLED else OAuthFailure.AUTHORIZATION_FAILED)
        }
        val code = params["code"]?.takeIf { it.isNotBlank() && it.length <= 4096 }
            ?: throw OAuthException(OAuthFailure.CALLBACK_INVALID)
        return OAuthCodeExchange(code, session.verifier, params)
    }

    internal fun randomUrlSafeToken(): String = ByteArray(32).also(random::nextBytes).let(::base64Url)

    companion object {
        internal const val MaxCallbackUriLength = 16_384

        internal fun pkceS256Challenge(verifier: String): String =
            base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(StandardCharsets.US_ASCII)))

        private fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
