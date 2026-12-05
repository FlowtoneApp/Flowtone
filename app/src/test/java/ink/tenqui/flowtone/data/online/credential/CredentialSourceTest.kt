package ink.tenqui.flowtone.data.online.credential

import ink.tenqui.flowtone.ui.screens.credentialSourceStatus
import ink.tenqui.flowtone.ui.screens.credentialSourceSummary
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialSourceTest {
    @Test
    fun accountInputRequiresLabelAndValidHostnameRealm() {
        assertEquals(
            "请输入凭证名称",
            CredentialSourceValidator.validateInput(CredentialSourceInput("  ", "music.example.com"))
                .single { it.field == "label" }
                .reason
        )
        listOf("", "  ", "https://music.example.com", "music.example.com/path", "localhost").forEach { badRealm ->
            assertTrue(
                badRealm,
                CredentialSourceValidator.validateInput(CredentialSourceInput("Music", badRealm))
                    .any { it.field == "realm" }
            )
        }
        assertTrue(
            CredentialSourceValidator.validateInput(
                CredentialSourceInput("Music", " MUSIC.163.COM ")
            ).isEmpty()
        )
    }

    @Test
    fun storeCreatesUpdatesLabelRejectsRealmMutationAndDeletes() {
        val root = Files.createTempDirectory("credential-sources").toFile()
        val store = CredentialSourceStore(root, nextId = { "cs_test-source" })
        val created = store.create(
            CredentialSourceInput(
                label = "  Music Account  ",
                realm = " MUSIC.163.COM "
            )
        )

        assertEquals("Music Account", created.label)
        assertEquals("music.163.com", created.realm)
        assertFalse(created.isLegacyUnsupported)
        assertEquals(created, store.get(created.id))
        assertEquals(listOf(created), store.list())

        val renamed = store.update(
            created.id,
            CredentialSourceInput(label = "Renamed Account", realm = "music.163.com")
        )
        assertEquals("Renamed Account", renamed.label)
        assertTrue(
            runCatching {
                store.update(created.id, CredentialSourceInput(label = "Renamed Account", realm = "other.example.com"))
            }.isFailure
        )
        assertFalse(root.resolve("sources.json").readText().contains("password", ignoreCase = true))
        assertFalse(root.resolve("sources.json").readText().contains("cookie", ignoreCase = true))
        assertTrue(store.delete(created.id))
        assertNull(store.get(created.id))
    }

    @Test
    fun storeSurvivesRestartAndMalformedData() {
        val root = Files.createTempDirectory("credential-sources").toFile()
        val store = CredentialSourceStore(root, nextId = { "cs_restart-source" })
        val created = store.create(
            CredentialSourceInput(
                label = "Music",
                realm = " MUSIC.163.COM "
            )
        )

        assertEquals(created, CredentialSourceStore(root).get(created.id))
        root.resolve("sources.json").writeText("not json")
        assertTrue(CredentialSourceStore(root).list().isEmpty())
    }

    @Test
    fun storeGeneratesUniqueIds() {
        val root = Files.createTempDirectory("credential-sources").toFile()
        val ids = listOf("cs_first-source", "cs_second-source").iterator()
        val store = CredentialSourceStore(root, nextId = { ids.next() })

        val first = store.create(CredentialSourceInput("First", "one.example.com"))
        val second = store.create(CredentialSourceInput("Second", "two.example.com"))

        assertFalse(first.id == second.id)
    }

    @Test
    fun malformedUnknownFieldIsIgnoredAsMalformedSource() {
        val root = Files.createTempDirectory("credential-sources").toFile()
        root.resolve("sources.json").writeText(
            """{"format":1,"sources":[{"id":"cs_bad-source","type":"webdav","label":"Bad","publicFields":{"unknown":"value"}}]}"""
        )

        assertTrue(CredentialSourceStore(root).list().isEmpty())
    }

    @Test
    fun legacySourcesArePreservedWithoutSilentDeletionAndCanBeExplicitlyDeleted() {
        val root = Files.createTempDirectory("legacy-sources").toFile()
        val sourceRoot = root.resolve("files/credential-sources").apply { mkdirs() }
        val secretRoot = root.resolve("noBackupFilesDir/credential-secrets")
        val grantStore = CredentialGrantStore(root.resolve("noBackupFilesDir/credential-grants"))
        sourceRoot.resolve("sources.json").writeText(
            """
            {
              "format": 1,
              "sources": [
                {"id":"cs_legacy-webdav","type":"webdav","label":"My NAS","publicFields":{"endpoint":"https://nas.example.com","username":"tenqui"}},
                {"id":"cs_legacy-pass","type":"account_password","label":"Old Account","publicFields":{"email":"user@example.com"}},
                {"id":"cs_existing-generic","type":"generic_account","label":"Existing Music","realm":"music.163.com","publicFields":{"account":"tenqui"}}
              ]
            }
            """.trimIndent()
        )
        secretRoot.resolve("cs_legacy-webdav").apply { mkdirs() }
            .resolve("password.secret").writeBytes(byteArrayOf(1, 2, 3))

        val sourceStore = CredentialSourceStore(sourceRoot, nextId = { "cs_new-account" })
        val repository = CredentialSourceRepository(
            sourceStore,
            CredentialSecretStore(secretRoot, TestKeyProvider()),
            grantStore
        )

        val initial = repository.list()
        assertEquals(3, initial.size)
        val webDav = initial.single { it.id == "cs_legacy-webdav" }
        val accountPass = initial.single { it.id == "cs_legacy-pass" }
        val existingGeneric = initial.single { it.id == "cs_existing-generic" }
        assertTrue(webDav.isLegacyUnsupported)
        assertTrue(accountPass.isLegacyUnsupported)
        assertFalse(existingGeneric.isLegacyUnsupported)
        assertTrue(credentialSourceSummary(webDav).contains("已停用"))
        assertTrue(credentialSourceStatus(webDav).contains("已停用"))
        assertEquals("music.163.com", credentialSourceSummary(existingGeneric))

        // 新建账户重写 sources.json 时，不得静默丢弃旧账户或其历史字段。
        val created = repository.save(null, CredentialSourceInput("New Music", "soundcloud.com"))
        val afterCreate = CredentialSourceStore(sourceRoot).list()
        assertEquals(4, afterCreate.size)
        val rewrittenJson = sourceRoot.resolve("sources.json").readText()
        assertTrue(rewrittenJson.contains("https://nas.example.com"))
        assertTrue(rewrittenJson.contains("user@example.com"))
        assertTrue(rewrittenJson.contains("\"account\":\"tenqui\""))

        // 旧固定类型账户不允许编辑、不允许写入具名字段，也不匹配任何新请求。
        assertTrue(runCatching { repository.save(webDav.id, CredentialSourceInput("Edited", "nas.example.com")) }.isFailure)
        assertTrue(runCatching {
            repository.putNamedSecret(webDav.id, NamedSecretField("oauth.token", NamedSecretType.Token), "secret")
        }.isFailure)
        val request = CredentialRequestDefinition(
            id = "session",
            label = "Session",
            description = "Use session",
            realm = "music.163.com",
            named = NamedCredentialRequestContract(
                origin = "https://music.163.com",
                fields = setOf(NamedCredentialRequestField("cookie.music_u", NamedSecretType.Cookie, true, CredentialInjection.Cookie, "MUSIC_U"))
            )
        )
        assertFalse(repository.match(webDav, request).contractCompatible)
        assertFalse(repository.match(accountPass, request).contractCompatible)
        assertTrue(repository.match(existingGeneric, request).contractCompatible)

        // 用户显式删除旧账户时，连同遗留固定字段密文一起安全删除。
        assertTrue(repository.delete(webDav.id))
        assertFalse(secretRoot.resolve(webDav.id).exists())
        assertNull(CredentialSourceStore(sourceRoot).get(webDav.id))
        assertEquals(created, CredentialSourceStore(sourceRoot).get(created.id))
    }

    @Test
    fun obstructedSecretDeletionKeepsAccountMetadata() {
        val root = Files.createTempDirectory("credential-source-delete-failure").toFile()
        val sourceRoot = root.resolve("files/credential-sources")
        val secretRoot = root.resolve("noBackupFilesDir/credential-secrets")
        val sourceStore = CredentialSourceStore(sourceRoot, nextId = { "cs_obstructed-123" })
        val repository = CredentialSourceRepository(
            sourceStore,
            CredentialSecretStore(secretRoot, TestKeyProvider())
        )
        val existing = repository.save(null, CredentialSourceInput("Account", "example.com"))
        val obstructedDirectory = secretRoot.resolve(existing.id)
        obstructedDirectory.mkdirs()
        obstructedDirectory.resolve("unexpected-entry").writeText("")

        assertTrue(runCatching { repository.delete(existing.id) }.isFailure)
        assertEquals(existing, sourceStore.get(existing.id))
    }

    private class TestKeyProvider : CredentialSecretKeyProvider {
        private var key: javax.crypto.SecretKey? = null

        override fun getExistingKey(): javax.crypto.SecretKey? = key

        override fun getOrCreateKey(): javax.crypto.SecretKey = key ?: javax.crypto.KeyGenerator.getInstance("AES")
            .apply { init(256) }
            .generateKey()
            .also { key = it }

        override fun recreateKey(): javax.crypto.SecretKey = javax.crypto.KeyGenerator.getInstance("AES")
            .apply { init(256) }
            .generateKey()
            .also { key = it }
    }
}
