package ink.tenqui.flowtone.ui.screens

import ink.tenqui.flowtone.data.online.credential.CredentialSecretFailure
import ink.tenqui.flowtone.data.online.credential.CredentialSecretReadResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialSecretRevealStateTest {
    @Test
    fun savedSecretIsReadOnlyAfterExplicitRevealAndHideDropsPlaintext() = runBlocking {
        val state = CredentialSecretRevealState()
        var reads = 0
        assertNull(state.result)
        assertEquals(0, reads)

        state.reveal("oauth.access_token") {
            reads++
            CredentialSecretReadResult.Available("fixture secret")
        }
        assertEquals(1, reads)
        assertTrue(state.result is CredentialSecretReadResult.Available)
        state.hide()
        assertNull(state.field)
        assertNull(state.result)
        assertFalse(state.loading)
    }

    @Test
    fun lateReadCannotShowAfterHideOrPageClose() = runBlocking {
        val state = CredentialSecretRevealState()
        val firstResult = CompletableDeferred<CredentialSecretReadResult>()
        val firstRead = async(start = CoroutineStart.UNDISPATCHED) {
            state.reveal("cookie.sid") { firstResult.await() }
        }
        assertTrue(state.loading)
        state.hide()
        firstResult.complete(CredentialSecretReadResult.Available("fixture cookie"))
        firstRead.await()
        assertNull(state.result)

        val secondResult = CompletableDeferred<CredentialSecretReadResult>()
        val secondRead = async(start = CoroutineStart.UNDISPATCHED) {
            state.reveal("oauth.access_token") { secondResult.await() }
        }
        state.close()
        secondResult.complete(CredentialSecretReadResult.Available("fixture secret"))
        secondRead.await()
        assertNull(state.result)
        assertNull(state.field)
    }

    @Test
    fun unavailableReadIsVisibleAsFailureAndCanBeHidden() = runBlocking {
        val state = CredentialSecretRevealState()
        state.reveal("oauth.access_token") {
            CredentialSecretReadResult.Unavailable(CredentialSecretFailure.KeyUnavailable)
        }
        assertTrue(state.result is CredentialSecretReadResult.Unavailable)
        state.hide()
        assertNull(state.result)
    }
}
