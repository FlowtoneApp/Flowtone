package ink.tenqui.flowtone.data.online.oauth

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OAuthAcquisitionCoordinatorTest {
    private val redirectUri = "ink.example:/oauth/callback"

    private fun failure(block: () -> Any): OAuthFailure =
        (runCatching(block).exceptionOrNull() as OAuthException).code

    @Test fun pkceChallengeStateVerificationAndReplayRejection() {
        val coordinator = OAuthAcquisitionCoordinator()
        val first = coordinator.begin(redirectUri)
        val second = coordinator.begin(redirectUri)
        assertNotEquals(first.state, second.state)
        assertNotEquals(first.sessionId, second.sessionId)
        assertEquals("S256", first.codeChallengeMethod)
        assertFalse(first.toString().contains(first.state))

        val callback = "$redirectUri?state=${first.state}&code=test-code&extra=ok"
        val exchange = coordinator.accept(first.sessionId, callback)
        val expectedChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(exchange.verifier.toByteArray(StandardCharsets.US_ASCII))
        )
        assertEquals(first.codeChallenge, expectedChallenge)
        assertEquals("test-code", exchange.code)
        assertEquals("ok", exchange.parameters["extra"])
        assertFalse(exchange.toString().contains("test-code"))
        assertFalse(exchange.toString().contains(exchange.verifier))

        exchange.consume()
        assertEquals(OAuthFailure.SESSION_INVALID, failure { exchange.consume() })
        assertEquals(OAuthFailure.SESSION_INVALID, failure { coordinator.accept(first.sessionId, callback) })
    }

    @Test fun oauthErrorsAndProcessSessionLossFailClosed() {
        val first = OAuthAcquisitionCoordinator()
        val session = first.begin(redirectUri)
        val callback = "$redirectUri?state=${session.state}&error=access_denied"
        assertEquals(OAuthFailure.SESSION_INVALID, failure { OAuthAcquisitionCoordinator().accept(session.sessionId, callback) })
        assertEquals(OAuthFailure.CANCELLED, failure { first.accept(session.sessionId, callback) })
        assertEquals(OAuthFailure.SESSION_INVALID, failure { first.accept(session.sessionId, callback) })

        val second = first.begin(redirectUri)
        assertEquals(
            OAuthFailure.AUTHORIZATION_FAILED,
            failure { first.accept(second.sessionId, "$redirectUri?state=${second.state}&error=server_error") }
        )
    }

    @Test fun rejectsInvalidRedirectCallbackDuplicateParamsCancellationAndExpiry() {
        var now = 100L
        val coordinator = OAuthAcquisitionCoordinator(now = { now }, lifetimeMs = 10)
        for (badRedirect in listOf("", "not a uri", "/relative/path", "ink.example:/cb?x=1", "ink.example:/cb#frag")) {
            assertEquals(OAuthFailure.CALLBACK_INVALID, failure { coordinator.begin(badRedirect) })
        }

        val auth = coordinator.begin(redirectUri)
        assertEquals(OAuthFailure.CALLBACK_INVALID, failure { coordinator.accept(auth.sessionId, "$redirectUri?state=wrong&code=x") })
        assertEquals(OAuthFailure.CALLBACK_INVALID, failure { coordinator.accept(auth.sessionId, "ink.example:/other?state=${auth.state}&code=x") })
        assertEquals(OAuthFailure.CALLBACK_INVALID, failure { coordinator.accept(auth.sessionId, "$redirectUri?state=${auth.state}&code=x#frag") })
        assertEquals(OAuthFailure.CALLBACK_INVALID, failure { coordinator.accept(auth.sessionId, "$redirectUri?state=${auth.state}&code=a&code=b") })
        assertTrue(coordinator.randomUrlSafeToken().length >= 43)

        coordinator.cancel(auth.sessionId)
        assertEquals(OAuthFailure.SESSION_INVALID, failure { coordinator.accept(auth.sessionId, "$redirectUri?state=${auth.state}&code=x") })

        val expired = coordinator.begin(redirectUri)
        now += 10
        assertEquals(OAuthFailure.EXPIRED, failure { coordinator.accept(expired.sessionId, "$redirectUri?state=${expired.state}&code=x") })
    }
}
