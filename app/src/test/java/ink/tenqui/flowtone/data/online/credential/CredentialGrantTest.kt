package ink.tenqui.flowtone.data.online.credential

import ink.tenqui.flowtone.data.online.packageformat.ExtensionManifestParser
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import java.nio.file.Files
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialGrantTest {
    @Test
    fun namedGrantsRequireReadyFieldsAndReevaluateWithoutRevoking() {
        val root = Files.createTempDirectory("named-grants").toFile()
        val grants = CredentialGrantStore(root.resolve("grants"))
        val ids = listOf("cs_account-one", "cs_account-two").iterator()
        val sourceStore = CredentialSourceStore(root.resolve("sources")) { ids.next() }
        val secrets = CredentialSecretStore(root.resolve("secrets"), TestKeyProvider())
        val sources = CredentialSourceRepository(sourceStore, secrets, grants)
        val first = sourceStore.create(CredentialSourceInput("One", realm = "example.com"))
        val second = sourceStore.create(CredentialSourceInput("Two", realm = "example.com"))
        val field = NamedCredentialRequestField("cookie.sid", NamedSecretType.Cookie, true, CredentialInjection.Cookie, "sid")
        val optional = NamedCredentialRequestField("oauth.token", NamedSecretType.Token, false, CredentialInjection.Bearer)
        val request = CredentialRequestDefinition(
            id = "login",
            label = "Login",
            description = "Use",
            realm = "example.com",
            named = NamedCredentialRequestContract("https://example.com", setOf(field, optional))
        )
        val base = installed()
        val installed = base.copy(descriptor = base.descriptor.copy(credentialRequests = listOf(request)))
        val snapshot = CredentialRequestContractSnapshot.from(request)!!
        val repo = CredentialGrantRepository(grants, sources) { 42L }
        assertThrows(IllegalArgumentException::class.java) {
            repo.createOrReplace(installed, "login", first.id, snapshot, installed.installationInstanceId!!) { installed }
        }
        sources.putNamedSecret(first.id, NamedSecretField(field.id, field.type), "fixture-private-value")
        val created = repo.createOrReplace(installed, "login", first.id, snapshot, installed.installationInstanceId!!) { installed }
        assertTrue(repo.evaluate(installed, "login").usable)
        assertEquals(listOf(optional.id), repo.evaluate(installed, "login").sourceMatch!!.optionalIssues)
        assertThrows(IllegalArgumentException::class.java) {
            repo.createOrReplace(installed, "login", second.id, snapshot, installed.installationInstanceId!!) { installed }
        }
        val other = installed(extensionId = "extension.two").let { it.copy(descriptor = it.descriptor.copy(credentialRequests = listOf(request))) }
        repo.createOrReplace(other, "login", first.id, snapshot, other.installationInstanceId!!) { other }
        assertEquals(2, listOf(repo.evaluate(installed, "login"), repo.evaluate(other, "login")).count { it.usable })
        assertFalse(root.resolve("grants/grants.json").readText().contains("fixture-private-value"))
        val changed = request.copy(named = request.named.copy(origin = "https://other.example.com"))
        assertEquals(CredentialGrantInvalidReason.RequestContractChanged, repo.evaluate(installed.copy(descriptor = installed.descriptor.copy(credentialRequests = listOf(changed))), "login").invalidReason)
        assertEquals(CredentialGrantInvalidReason.ExtensionInstallationChanged, repo.evaluate(installed.copy(installationInstanceId = uuid()), "login").invalidReason)
        root.resolve("secrets/${first.id}/named-v1/${field.id}~Cookie.secret").writeText("damaged")
        assertTrue(repo.evaluate(installed, "login").authorizationValid)
        assertFalse(repo.evaluate(installed, "login").sourceReady)
        assertEquals(listOf(field.id), repo.evaluate(installed, "login").sourceMatch!!.unavailableRequiredFields)
        assertTrue(repo.revoke(installed.manifest.id, "login"))
        assertEquals(CredentialGrantInvalidReason.NotGranted, repo.evaluate(installed, "login").invalidReason)
        assertEquals(created.requestContract, snapshot)
    }

    @Test
    fun versionOneMigratesAndMixedRecordsFailClosed() {
        val root = Files.createTempDirectory("grant-migration").toFile()
        val store = CredentialGrantStore(root)
        val old = legacyGrant()
        store.putOrReplace(old)
        val file = root.resolve("grants.json")
        val legacy = org.json.JSONObject(file.readText())
        legacy.put("formatVersion", 1)
        legacy.getJSONArray("grants").getJSONObject(0).getJSONObject("requestContract").remove("named")
        file.writeText(legacy.toString())
        assertEquals(old, CredentialGrantStore(root).find(old.extensionId, old.credentialRequestId))
        val named = NamedCredentialRequestContract(
            "https://example.com",
            setOf(NamedCredentialRequestField("oauth.token", NamedSecretType.Token, true, CredentialInjection.Bearer))
        )
        val snapshot = CredentialRequestContractSnapshot("example.com", named)
        val newer = old.copy(extensionId = "extension.two", requestContract = snapshot)
        store.putOrReplace(newer)
        assertEquals(old, CredentialGrantStore(root).find(old.extensionId, old.credentialRequestId))
        assertEquals(newer, CredentialGrantStore(root).find(newer.extensionId, newer.credentialRequestId))
        val corrupted = file.readText().replace("\"Bearer\"", "\"Unknown\"")
        file.writeText(corrupted)
        assertThrows(CredentialGrantStoreException::class.java) { store.revoke(old.extensionId, old.credentialRequestId) }
        assertEquals(corrupted, file.readText())
    }

    @Test
    fun namedContractCannotUseOrSilentlyRemoveLegacyGrant() {
        val root = Files.createTempDirectory("grant-named").toFile()
        val store = CredentialGrantStore(root)
        val old = legacyGrant()
        store.putOrReplace(old)
        val request = CredentialRequestDefinition(
            id = "login",
            label = "Account",
            realm = "example.com",
            description = "Test",
            named = NamedCredentialRequestContract(
                "https://example.com",
                setOf(NamedCredentialRequestField("oauth.token", NamedSecretType.Token, true, CredentialInjection.Bearer))
            )
        )
        assertFalse(old.requestContract.isUsableContract())
        assertTrue(CredentialRequestContractSnapshot.from(request) != old.requestContract)
        assertEquals(0, store.reconcileExtension(old.extensionId, old.extensionInstanceId, listOf(request)))
        assertEquals(old, store.find(old.extensionId, "login"))
    }

    @Test
    fun grantStorePersistsAcrossInstancesAndIsolatesExtensionAndRequest() {
        val root = Files.createTempDirectory("credential-grants").toFile()
        val store = CredentialGrantStore(root)
        val first = grant(extensionId = "extension.one", requestId = "login")
        val otherRequest = grant(extensionId = "extension.one", requestId = "backup")
        val otherExtension = grant(extensionId = "extension.two", requestId = "login")
        store.putOrReplace(first)
        store.putOrReplace(otherRequest)
        store.putOrReplace(otherExtension)

        val reopened = CredentialGrantStore(root)
        assertEquals(first, reopened.find("extension.one", "login"))
        assertEquals(2, reopened.grantsForExtension("extension.one").size)
        assertNull(reopened.find("extension.two", "backup"))
        assertEquals(1, reopened.grantsForExtension("extension.two").size)
        assertFalse(root.resolve("grants.json").readText().contains("fixture-secret-value"))
    }

    @Test
    fun revokeAndBulkCleanupRemoveOnlyMatchingGrants() {
        val store = CredentialGrantStore(Files.createTempDirectory("grant-cleanup").toFile())
        store.putOrReplace(grant("extension.one", "login", "cs_source-one"))
        store.putOrReplace(grant("extension.one", "backup", "cs_source-two"))
        store.putOrReplace(grant("extension.two", "login", "cs_source-one"))

        assertTrue(store.revoke("extension.one", "login"))
        assertEquals(1, store.deleteForCredentialSource("cs_source-one"))
        assertEquals(1, store.deleteForExtension("extension.one"))
        assertTrue(store.grantsForExtension("extension.one").isEmpty())
        assertTrue(store.grantsForExtension("extension.two").isEmpty())
    }

    @Test
    fun malformedUnknownFieldsAndInvalidReferencesFailClosed() {
        val root = Files.createTempDirectory("grant-corrupt").toFile()
        val store = CredentialGrantStore(root)
        store.putOrReplace(grant())
        val file = root.resolve("grants.json")
        file.writeText(file.readText().replace("\"createdAtEpochMillis\":1234", "\"createdAtEpochMillis\":1234,\"secret\":\"fixture\""))

        assertThrows(CredentialGrantStoreException::class.java) {
            CredentialGrantStore(root).find("extension.one", "login")
        }
        assertThrows(CredentialGrantStoreException::class.java) {
            store.revoke("extension.one", "login")
        }
        assertTrue(file.readText().contains("\"secret\""))
    }

    @Test
    fun malformedJsonDoesNotTurnIntoAnEmptyWritableStore() {
        val root = Files.createTempDirectory("grant-malformed").toFile()
        root.resolve("grants.json").writeText("not-json")
        val store = CredentialGrantStore(root)

        assertThrows(CredentialGrantStoreException::class.java) { store.grantsForExtension("extension.one") }
        assertThrows(CredentialGrantStoreException::class.java) { store.deleteForExtension("extension.one") }
        assertEquals("not-json", root.resolve("grants.json").readText())
    }

    @Test
    fun updateKeepsUnchangedRequestButRevokesChangedOrRemovedContracts() {
        val store = CredentialGrantStore(Files.createTempDirectory("grant-update").toFile())
        val unchanged = grant()
        store.putOrReplace(unchanged)
        assertEquals(
            0,
            store.reconcileExtension(
                unchanged.extensionId,
                unchanged.extensionInstanceId,
                listOf(namedRequest("login", label = "renamed", cookieName = "sid"))
            )
        )
        assertEquals(1, store.grantsForExtension(unchanged.extensionId).size)

        assertEquals(
            1,
            store.reconcileExtension(
                unchanged.extensionId,
                unchanged.extensionInstanceId,
                listOf(namedRequest("login", label = "changed", cookieName = "other_sid"))
            )
        )
        assertTrue(store.grantsForExtension(unchanged.extensionId).isEmpty())

        store.putOrReplace(unchanged)
        assertEquals(1, store.reconcileExtension(unchanged.extensionId, unchanged.extensionInstanceId, emptyList()))
        store.putOrReplace(unchanged)
        assertEquals(
            1,
            store.reconcileExtension(
                unchanged.extensionId,
                uuid(),
                listOf(namedRequest("login", label = "same", cookieName = "sid"))
            )
        )
    }

    @Test
    fun normalizedContractCapturesRealmOriginAndFieldMappings() {
        val base = CredentialRequestContractSnapshot.from(
            namedRequest("session", label = "Session", realm = "music.example.com", cookieName = "sid")
        )!!
        val labelChanged = CredentialRequestContractSnapshot.from(
            namedRequest("session", label = "Renamed", realm = "music.example.com", cookieName = "sid")
        )!!
        assertEquals(base, labelChanged)

        val cookieChanged = CredentialRequestContractSnapshot.from(
            namedRequest("session", label = "Session", realm = "music.example.com", cookieName = "other")
        )!!
        val realmChanged = CredentialRequestContractSnapshot.from(
            namedRequest("session", label = "Session", realm = "other.example.com", cookieName = "sid")
        )!!
        assertFalse(base == cookieChanged)
        assertFalse(base == realmChanged)
    }

    @Test
    fun repositorySeparatesAuthorizationFromSourceReadinessAndBindsContract() {
        val root = Files.createTempDirectory("grant-evaluation").toFile()
        val grantStore = CredentialGrantStore(root.resolve("noBackupFilesDir/credential-grants"))
        val sourceRoot = root.resolve("files/credential-sources")
        val secretRoot = root.resolve("noBackupFilesDir/credential-secrets")
        val sourceStore = CredentialSourceStore(sourceRoot, nextId = { "cs_account-source" })
        val source = sourceStore.create(CredentialSourceInput("Test account", realm = "example.com"))
        val sourceRepository = CredentialSourceRepository(
            sourceStore,
            CredentialSecretStore(secretRoot, TestKeyProvider()),
            grantStore
        )
        val repository = CredentialGrantRepository(grantStore, sourceRepository) { 1234L }
        val installed = installed()
        val missing = repository.evaluate(installed, "login")
        assertFalse(missing.authorizationValid)
        assertEquals(CredentialGrantInvalidReason.NotGranted, missing.invalidReason)
        assertEquals(CredentialGrantInvalidReason.ExtensionNotInstalled, repository.evaluate(null, "login").invalidReason)

        val contract = CredentialRequestContractSnapshot.from(installed.descriptor.credentialRequests.single())!!
        val savedGrant = grant(
            extensionId = installed.manifest.id,
            requestId = "login",
            sourceId = source.id,
            contract = contract,
            instanceId = installed.installationInstanceId!!
        )
        grantStore.putOrReplace(savedGrant)

        val evaluation = repository.evaluate(installed, "login")
        assertTrue(evaluation.authorizationValid)
        assertFalse(evaluation.sourceReady)
        assertFalse(evaluation.usable)
        assertEquals("Test account", evaluation.sourceLabel)
        secretRoot.resolve("${source.id}/named-v1").mkdirs()
        secretRoot.resolve("${source.id}/named-v1/cookie.sid~Cookie.secret").writeText("damaged envelope")
        val unavailableSecret = repository.evaluate(installed, "login")
        assertTrue(unavailableSecret.authorizationValid)
        assertFalse(unavailableSecret.sourceReady)
        assertEquals(CredentialGrantInvalidReason.NotGranted, repository.evaluate(installed, "new-request").invalidReason)
        val addedRequest = namedRequest("added", label = "Added", cookieName = "extra")
        val updatedWithNewRequest = installed.copy(
            descriptor = installed.descriptor.copy(credentialRequests = installed.descriptor.credentialRequests + addedRequest)
        )
        assertEquals(CredentialGrantInvalidReason.NotGranted, repository.evaluate(updatedWithNewRequest, "added").invalidReason)
        assertEquals(
            CredentialGrantInvalidReason.NotGranted,
            repository.evaluate(installed(extensionId = "other.extension"), "login").invalidReason
        )
        assertEquals(
            CredentialGrantInvalidReason.ExtensionInstallationChanged,
            repository.evaluate(installed.copy(installationInstanceId = uuid()), "login").invalidReason
        )

        val changedContract = installed(cookieName = "other_sid")
        assertEquals(
            CredentialGrantInvalidReason.RequestContractChanged,
            repository.evaluate(changedContract.copy(installationInstanceId = installed.installationInstanceId), "login").invalidReason
        )
        sourceStore.delete(source.id)
        assertEquals(
            CredentialGrantInvalidReason.CredentialSourceMissing,
            repository.evaluate(installed, "login").invalidReason
        )
    }

    @Test
    fun creatingGrantRequiresReadySourceAndConfirmedCurrentContract() {
        val root = Files.createTempDirectory("grant-create").toFile()
        val grants = CredentialGrantStore(root.resolve("credential-grants"))
        val sourceStore = CredentialSourceStore(root.resolve("credential-sources"), nextId = { "cs_ready-source" })
        val keys = TestKeyProvider()
        val secretStore = CredentialSecretStore(root.resolve("credential-secrets"), keys)
        val sourceRepository = CredentialSourceRepository(sourceStore, secretStore, grants)
        val source = sourceStore.create(CredentialSourceInput("Ready fixture", realm = "example.com"))
        val repo = CredentialGrantRepository(grants, sourceRepository) { 2000L }
        val installed = installed()
        val snapshot = CredentialRequestContractSnapshot.from(installed.descriptor.credentialRequests.single())!!

        assertThrows(IllegalArgumentException::class.java) {
            repo.createOrReplace(installed, "login", source.id, snapshot, installed.installationInstanceId!!) { installed }
        }
        sourceRepository.putNamedSecret(source.id, NamedSecretField("cookie.sid", NamedSecretType.Cookie), "unit-only-fixture")
        assertThrows(IllegalArgumentException::class.java) {
            repo.createOrReplace(
                installed, "login", source.id, snapshot, installed.installationInstanceId!!
            ) { null }
        }
        assertTrue(grants.grantsForExtension(installed.manifest.id).isEmpty())
        val created = repo.createOrReplace(installed, "login", source.id, snapshot, installed.installationInstanceId!!) { installed }

        assertEquals(1, grants.grantsForExtension(installed.manifest.id).size)
        assertEquals(2000L, created.createdAtEpochMillis)
        assertFalse(root.resolve("credential-grants/grants.json").readText().contains("unit-only-fixture"))
        assertThrows(IllegalArgumentException::class.java) {
            repo.createOrReplace(installed, "login", source.id, installed(cookieName = "other_sid").let {
                CredentialRequestContractSnapshot.from(it.descriptor.credentialRequests.single())!!
            }, installed.installationInstanceId!!) { installed }
        }
    }

    @Test
    fun sourceRepositoryDeletionAlsoRevokesAssociatedGrants() {
        val root = Files.createTempDirectory("grant-source-delete").toFile()
        val grantStore = CredentialGrantStore(root.resolve("grants"))
        val sourceStore = CredentialSourceStore(root.resolve("sources"), nextId = { "cs_delete-source" })
        val sources = CredentialSourceRepository(
            sourceStore,
            CredentialSecretStore(root.resolve("secrets"), TestKeyProvider()),
            grantStore
        )
        val source = sourceStore.create(CredentialSourceInput("Account", realm = "example.com"))
        grantStore.putOrReplace(grant(sourceId = source.id))

        assertTrue(sources.delete(source.id))
        assertTrue(grantStore.grantsForExtension("extension.one").isEmpty())
        assertNull(sourceStore.get(source.id))
    }

    @Test
    fun failedGrantCleanupAbortsSourceDeletion() {
        val root = Files.createTempDirectory("grant-source-delete-failure").toFile()
        val grantsDirectory = root.resolve("grants")
        grantsDirectory.mkdirs()
        grantsDirectory.resolve("grants.json").writeText("damaged")
        val sourceStore = CredentialSourceStore(root.resolve("sources"), nextId = { "cs_keep-source" })
        val source = sourceStore.create(CredentialSourceInput("Keep source", realm = "example.com"))
        val repository = CredentialSourceRepository(
            sourceStore,
            CredentialSecretStore(root.resolve("secrets"), TestKeyProvider()),
            CredentialGrantStore(grantsDirectory)
        )

        assertThrows(CredentialGrantStoreException::class.java) { repository.delete(source.id) }
        assertEquals(source, sourceStore.get(source.id))
    }

    @Test
    fun authorizationGateIsOneShotAndRejectsCanceledStaleOrLegacyCallback() {
        val gate = CredentialGrantAuthorizationGate()
        val legacyBinding = legacyGrant().let {
            CredentialGrantAuthorizationBinding(
                it.extensionId,
                it.extensionInstanceId,
                it.credentialRequestId,
                it.credentialSourceId,
                it.requestContract
            )
        }
        assertNull(gate.begin(legacyBinding))

        val binding = grant().let {
            CredentialGrantAuthorizationBinding(
                it.extensionId,
                it.extensionInstanceId,
                it.credentialRequestId,
                it.credentialSourceId,
                it.requestContract
            )
        }
        var commits = 0
        val canceled = gate.begin(binding)!!
        gate.cancel(canceled)
        assertNull(gate.commitIfCurrent(canceled) { commits++ })
        assertEquals(0, commits)

        val active = gate.begin(binding)!!
        assertNull(gate.begin(binding))
        gate.markKeyguardConfirmation(active)
        assertTrue(gate.isKeyguardConfirmationPending())
        gate.finishKeyguardConfirmation(active)
        assertFalse(gate.isKeyguardConfirmationPending())
        assertEquals(1, gate.commitIfCurrent(active) { ++commits })
        assertEquals(1, commits)
        assertNull(gate.commitIfCurrent(active) { ++commits })
        gate.close()
    }

    @Test
    fun accountAuthorizationSummaryDeduplicatesByExtensionAndDistinguishesStates() {
        val root = Files.createTempDirectory("account-grant-summary").toFile()
        val grantStore = CredentialGrantStore(root.resolve("grants"))
        val sourceStore = CredentialSourceStore(root.resolve("sources")) { "cs_shared-account" }
        val secretStore = CredentialSecretStore(root.resolve("secrets"), TestKeyProvider())
        val sources = CredentialSourceRepository(sourceStore, secretStore, grantStore)
        val account = sourceStore.create(CredentialSourceInput("共享账户", realm = "example.com"))
        sources.putNamedSecret(account.id, NamedSecretField("cookie.sid", NamedSecretType.Cookie), "sid-value")
        sources.putNamedSecret(account.id, NamedSecretField("oauth.token", NamedSecretType.Token), "token-value")

        val reqOne = namedRequest("login", "登录会话", cookieName = "sid")
        val reqTwo = CredentialRequestDefinition(
            id = "api",
            label = "接口令牌",
            description = "访问在线接口",
            realm = "example.com",
            named = NamedCredentialRequestContract(
                origin = "https://example.com",
                fields = setOf(
                    NamedCredentialRequestField("oauth.token", NamedSecretType.Token, true, CredentialInjection.Bearer)
                )
            )
        )
        val extOneBase = installed("extension.one")
        val extOne = extOneBase.copy(
            descriptor = extOneBase.descriptor.copy(credentialRequests = listOf(reqOne, reqTwo)),
            installationInstanceId = "00000000-0000-0000-0000-000000000011"
        )
        val extTwoBase = installed("extension.two")
        val extTwo = extTwoBase.copy(
            descriptor = extTwoBase.descriptor.copy(credentialRequests = listOf(reqOne)),
            installationInstanceId = "00000000-0000-0000-0000-000000000022"
        )

        val repo = CredentialGrantRepository(grantStore, sources) { 5000L }
        // extension.one 对同一账户拥有 2 条请求级 Grant，extension.two 拥有 1 条 Grant。
        repo.createOrReplace(extOne, "login", account.id, CredentialRequestContractSnapshot.from(reqOne)!!, extOne.installationInstanceId!!) { extOne }
        repo.createOrReplace(extOne, "api", account.id, CredentialRequestContractSnapshot.from(reqTwo)!!, extOne.installationInstanceId!!) { extOne }
        repo.createOrReplace(extTwo, "login", account.id, CredentialRequestContractSnapshot.from(reqOne)!!, extTwo.installationInstanceId!!) { extTwo }

        assertEquals(3, repo.grantsForCredentialSource(account.id).size)
        val allAuthorized = repo.evaluateForCredentialSource(account.id, listOf(extOne, extTwo))
        assertEquals(2, allAuthorized.extensions.size)
        assertEquals(2, allAuthorized.authorizedExtensionCount)
        assertEquals(0, allAuthorized.invalidExtensionCount)
        assertTrue(allAuthorized.extensions.all { it.state == AccountExtensionAuthorizationState.Authorized })

        // 删除其中一个必需具名字段：extension.one 变为 CredentialUnavailable，extension.two 仍为 Authorized。
        sources.deleteNamedSecret(account.id, NamedSecretField("oauth.token", NamedSecretType.Token))
        val partialUnavailable = repo.evaluateForCredentialSource(account.id, listOf(extOne, extTwo))
        assertEquals(
            AccountExtensionAuthorizationState.CredentialUnavailable,
            partialUnavailable.extensions.single { it.extensionId == "extension.one" }.state
        )
        assertEquals(
            AccountExtensionAuthorizationState.Authorized,
            partialUnavailable.extensions.single { it.extensionId == "extension.two" }.state
        )
        assertEquals(2, partialUnavailable.authorizedExtensionCount)

        // 重装导致 extension.two 实例 ID 变化：extension.two 变为 AuthorizationInvalid，有效扩展数降为 1。
        val extTwoReinstalled = extTwo.copy(installationInstanceId = uuid())
        val afterReinstall = repo.evaluateForCredentialSources(listOf(account), listOf(extOne, extTwoReinstalled))
            .getValue(account.id)
        assertEquals(
            AccountExtensionAuthorizationState.AuthorizationInvalid,
            afterReinstall.extensions.single { it.extensionId == "extension.two" }.state
        )
        assertEquals(1, afterReinstall.authorizedExtensionCount)
        assertEquals(1, afterReinstall.invalidExtensionCount)
    }

    private fun namedRequest(
        id: String = "login",
        label: String = "Sign in",
        realm: String = "example.com",
        cookieName: String = "sid"
    ) = CredentialRequestDefinition(
        id = id,
        label = label,
        description = "Use account session",
        realm = realm,
        named = NamedCredentialRequestContract(
            origin = "https://$realm",
            fields = setOf(
                NamedCredentialRequestField("cookie.sid", NamedSecretType.Cookie, true, CredentialInjection.Cookie, cookieName)
            )
        )
    )

    private fun grant(
        extensionId: String = "extension.one",
        requestId: String = "login",
        sourceId: String = "cs_source-one",
        contract: CredentialRequestContractSnapshot = CredentialRequestContractSnapshot.from(namedRequest())!!,
        instanceId: String = InstallInstance
    ) = CredentialGrant(extensionId, instanceId, requestId, sourceId, contract, 1234L)

    private fun legacyGrant() = CredentialGrant(
        extensionId = "extension.one",
        extensionInstanceId = InstallInstance,
        credentialRequestId = "login",
        credentialSourceId = "cs_source-one",
        requestContract = CredentialRequestContractSnapshot(
            realm = null,
            named = null,
            legacyFixed = LegacyFixedGrantContract(
                credentialType = "account_password",
                requestedFieldIds = setOf("email", "password"),
                identityConstraints = setOf("email")
            )
        ),
        createdAtEpochMillis = 1234L
    )

    private fun installed(
        extensionId: String = "extension.one",
        cookieName: String = "sid"
    ): InstalledExtension {
        val descriptor = ExtensionManifestParser.parseNormalized(
            """{"formatVersion":2,"id":"$extensionId","name":"Test extension","version":"1","author":"Test","entry":"main.js","capabilities":["artist.avatar.lookup"],"credentialRequests":[{"id":"login","type":"generic_account","label":"Sign in","realm":"example.com","description":"Use account session","origin":"https://example.com","namedFields":[{"id":"cookie.sid","type":"cookie","required":true,"injection":"cookie","cookieName":"$cookieName"}]}]}"""
        )
        return InstalledExtension(descriptor, Files.createTempDirectory("installed-extension").toFile(), false, InstallInstance)
    }

    private fun uuid(): String = UUID.randomUUID().toString()

    private class TestKeyProvider : CredentialSecretKeyProvider {
        private var key: SecretKey? = null
        override fun getExistingKey(): SecretKey? = key
        override fun getOrCreateKey(): SecretKey = key ?: KeyGenerator.getInstance("AES")
            .apply { init(256) }.generateKey().also { key = it }
        override fun recreateKey(): SecretKey = getOrCreateKey()
    }

    private companion object {
        const val InstallInstance = "00000000-0000-0000-0000-000000000001"
    }
}
