package ink.tenqui.flowtone.data.online.credential

import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialSecretStoreTest {
    @Test
    fun namedSecretsRoundTripAndSurviveStoreRecreation() {
        val root = Files.createTempDirectory("credential-secrets-no-backup").toFile()
        val keys = TestKeyProvider()
        val firstStore = CredentialSecretStore(root, keys)

        firstStore.putNamed(SourceA, TokenField, TokenValue)
        firstStore.putNamed(SourceA, CookieField, CookieValue)

        val rebuiltStore = CredentialSecretStore(root, keys)
        assertTrue(rebuiltStore.readNamed(SourceA, TokenField).hasPlaintext(TokenValue))
        assertTrue(rebuiltStore.readNamed(SourceA, CookieField).hasPlaintext(CookieValue))
        assertTrue(root.resolve("$SourceA/named-v1/oauth.access_token~Token.secret").isFile)
        assertTrue(root.resolve("$SourceA/named-v1/cookie.sid~Cookie.secret").isFile)
        assertTrue(root.walkTopDown().filter(File::isFile).all { it.name.endsWith(".secret") })
    }

    @Test
    fun repeatedWritesUseDifferentRandomIvAndCiphertext() {
        val root = Files.createTempDirectory("credential-secrets-random").toFile()
        val store = CredentialSecretStore(root, TestKeyProvider())
        store.putNamed(SourceA, TokenField, TokenValue)
        val file = root.resolve("$SourceA/named-v1/oauth.access_token~Token.secret")
        val first = file.readBytes()
        store.putNamed(SourceA, TokenField, TokenValue)
        val second = file.readBytes()

        assertFalse(first.contentEquals(second))
        assertFalse(first.copyOfRange(16, 28).contentEquals(second.copyOfRange(16, 28)))
        assertFalse(first.copyOfRange(28, first.size).contentEquals(second.copyOfRange(28, second.size)))
    }

    @Test
    fun ciphertextAndIvTamperingAreUnavailable() {
        val root = Files.createTempDirectory("credential-secrets-tamper").toFile()
        val store = CredentialSecretStore(root, TestKeyProvider())
        val file = root.resolve("$SourceA/named-v1/oauth.access_token~Token.secret")
        store.putNamed(SourceA, TokenField, TokenValue)
        val original = file.readBytes()

        val changedCiphertext = original.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        file.writeBytes(changedCiphertext)
        assertTrue(store.readNamed(SourceA, TokenField) is CredentialSecretReadResult.Unavailable)

        val changedIv = original.copyOf().also { it[16] = (it[16].toInt() xor 1).toByte() }
        file.writeBytes(changedIv)
        assertTrue(store.readNamed(SourceA, TokenField) is CredentialSecretReadResult.Unavailable)
    }

    @Test
    fun ciphertextIsBoundToSourceFieldAndType() {
        val root = Files.createTempDirectory("credential-secrets-aad").toFile()
        val store = CredentialSecretStore(root, TestKeyProvider())
        store.putNamed(SourceA, TokenField, TokenValue)
        val tokenBlob = root.resolve("$SourceA/named-v1/oauth.access_token~Token.secret").readBytes()

        root.resolve("$SourceB/named-v1").mkdirs()
        root.resolve("$SourceB/named-v1/oauth.access_token~Token.secret").writeBytes(tokenBlob)
        root.resolve("$SourceA/named-v1/cookie.sid~Cookie.secret").writeBytes(tokenBlob)

        assertTrue(store.readNamed(SourceB, TokenField) is CredentialSecretReadResult.Unavailable)
        assertTrue(store.readNamed(SourceA, CookieField) is CredentialSecretReadResult.Unavailable)
    }

    @Test
    fun missingKeystoreKeyReturnsUnavailableWithoutCreatingReplacementOnRead() {
        val root = Files.createTempDirectory("credential-secrets-missing-key").toFile()
        CredentialSecretStore(root, TestKeyProvider()).putNamed(SourceA, TokenField, TokenValue)
        val missingKeyStore = CredentialSecretStore(root, MissingKeyProvider())

        assertTrue(missingKeyStore.readNamed(SourceA, TokenField) is CredentialSecretReadResult.Unavailable)
        assertEquals(CredentialSecretState.Unavailable, missingKeyStore.namedState(SourceA, TokenField))
        assertTrue(root.resolve("$SourceA/named-v1/oauth.access_token~Token.secret").isFile)

        val wrongKeyStore = CredentialSecretStore(root, TestKeyProvider())
        wrongKeyStore.putNamed(SourceB, TokenField, "unrelated-test-value")
        assertTrue(wrongKeyStore.readNamed(SourceA, TokenField) is CredentialSecretReadResult.Unavailable)
    }

    @Test
    fun writingAfterInvalidKeyCreatesKeyForNewValueAndLeavesOldCiphertextUnavailable() {
        val root = Files.createTempDirectory("credential-secrets-invalid-key").toFile()
        val keys = InvalidThenRecoveringKeyProvider()
        val store = CredentialSecretStore(root, keys)
        store.putNamed(SourceA, TokenField, TokenValue)
        store.putNamed(SourceA, CookieField, CookieValue)
        keys.invalid = true

        assertEquals(CredentialSecretState.Unavailable, store.namedState(SourceA, TokenField))
        store.putNamed(SourceA, TokenField, "replacement-unit-value")

        assertEquals(CredentialSecretState.Configured, store.namedState(SourceA, TokenField))
        assertEquals(CredentialSecretState.Unavailable, store.namedState(SourceA, CookieField))
    }

    @Test
    fun namedFieldDeletionAndDeleteAllWithLegacySecretFilesWork() {
        val root = Files.createTempDirectory("credential-secrets-delete").toFile()
        val store = CredentialSecretStore(root, TestKeyProvider())

        store.putNamed(SourceA, TokenField, TokenValue)
        store.putNamed(SourceA, CookieField, CookieValue)
        // 模拟旧版本遗留的固定字段密文文件：平时不主动清理，显式删除账户时一并删除。
        root.resolve("$SourceA/password.secret").writeBytes(byteArrayOf(1, 2, 3))
        root.resolve("$SourceA/cookie.secret").writeBytes(byteArrayOf(4, 5, 6))

        store.deleteNamed(SourceA, TokenField)
        assertEquals(CredentialSecretState.NotConfigured, store.namedState(SourceA, TokenField))
        assertEquals(CredentialSecretState.Configured, store.namedState(SourceA, CookieField))
        assertTrue(root.resolve("$SourceA/password.secret").isFile)
        assertTrue(root.resolve("$SourceA/cookie.secret").isFile)

        store.deleteAll(SourceA)
        assertFalse(root.resolve(SourceA).exists())
    }

    @Test
    fun sourceIdCannotEscapeSecretRoot() {
        val root = Files.createTempDirectory("credential-secrets-path").toFile()
        val store = CredentialSecretStore(root, TestKeyProvider())

        assertTrue(runCatching {
            store.putNamed("../outside", TokenField, "path-test-value")
        }.isFailure)
        assertTrue(root.listFiles().isNullOrEmpty())
        assertFalse(root.resolveSibling("outside").exists())
    }

    private fun CredentialSecretReadResult.hasPlaintext(expected: String): Boolean =
        this is CredentialSecretReadResult.Available && plaintext == expected

    private class TestKeyProvider : CredentialSecretKeyProvider {
        private var key: SecretKey? = null

        override fun getExistingKey(): SecretKey? = key

        override fun getOrCreateKey(): SecretKey = key ?: KeyGenerator.getInstance("AES")
            .apply { init(256) }
            .generateKey()
            .also { key = it }

        override fun recreateKey(): SecretKey = KeyGenerator.getInstance("AES")
            .apply { init(256) }
            .generateKey()
            .also { key = it }
    }

    private class MissingKeyProvider : CredentialSecretKeyProvider {
        override fun getExistingKey(): SecretKey? = null
        override fun getOrCreateKey(): SecretKey = error("Read path must not create a key")
        override fun recreateKey(): SecretKey = error("Read path must not recreate a key")
    }

    private class InvalidThenRecoveringKeyProvider : CredentialSecretKeyProvider {
        private var key: SecretKey = newKey()
        var invalid: Boolean = false

        override fun getExistingKey(): SecretKey = if (invalid) SecretKeySpec(ByteArray(8), "AES") else key

        override fun getOrCreateKey(): SecretKey = getExistingKey()

        override fun recreateKey(): SecretKey {
            key = newKey()
            invalid = false
            return key
        }

        private fun newKey(): SecretKey = KeyGenerator.getInstance("AES")
            .apply { init(256) }
            .generateKey()
    }

    private companion object {
        const val SourceA = "cs_source-a123"
        const val SourceB = "cs_source-b123"
        val TokenField = NamedSecretField("oauth.access_token", NamedSecretType.Token)
        val CookieField = NamedSecretField("cookie.sid", NamedSecretType.Cookie)
        const val TokenValue = "unit-test-token"
        const val CookieValue = "unit-test-cookie"
    }
}
