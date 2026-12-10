package ink.tenqui.flowtone.data.online.credential

import android.content.Context
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension

/** Host-only lookup and validation surface for persisted user authorization. */
class CredentialGrantRepository(
    private val store: CredentialGrantStore,
    private val sources: CredentialSourceRepository,
    private val nowEpochMillis: () -> Long = System::currentTimeMillis
) {
    fun grantsForExtension(extensionId: String): List<CredentialGrant> =
        store.grantsForExtension(extensionId)

    fun grantsForCredentialSource(sourceId: String): List<CredentialGrant> =
        store.grantsForCredentialSource(sourceId)

    fun evaluateForCredentialSource(
        sourceId: String,
        installedExtensions: Collection<InstalledExtension>
    ): AccountAuthorizationSummary {
        val grants = store.grantsForCredentialSource(sourceId)
        if (grants.isEmpty()) return AccountAuthorizationSummary(sourceId, emptyList())
        return summarizeAccountGrants(
            sourceId = sourceId,
            grants = grants,
            source = sources.get(sourceId),
            installedById = installedExtensions.associateBy { it.manifest.id }
        )
    }

    fun evaluateForCredentialSources(
        accountSources: Collection<CredentialSource>,
        installedExtensions: Collection<InstalledExtension>
    ): Map<String, AccountAuthorizationSummary> {
        if (accountSources.isEmpty()) return emptyMap()
        val grantsBySourceId = store.allGrants().groupBy { it.credentialSourceId }
        val installedById = installedExtensions.associateBy { it.manifest.id }
        return accountSources.associate { source ->
            val grants = grantsBySourceId[source.id].orEmpty()
            source.id to if (grants.isEmpty()) {
                AccountAuthorizationSummary(source.id, emptyList())
            } else {
                summarizeAccountGrants(source.id, grants, source, installedById)
            }
        }
    }

    private fun summarizeAccountGrants(
        sourceId: String,
        grants: List<CredentialGrant>,
        source: CredentialSource?,
        installedById: Map<String, InstalledExtension>
    ): AccountAuthorizationSummary {
        val extensions = grants
            .groupBy { it.extensionId }
            .map { (extensionId, extensionGrants) ->
                val installed = installedById[extensionId]
                val evaluations = extensionGrants.map { grant ->
                    evaluatePersistedGrant(grant, installed, source)
                }
                val state = when {
                    evaluations.any { !it.authorizationValid } ->
                        AccountExtensionAuthorizationState.AuthorizationInvalid
                    evaluations.any { !it.sourceReady } ->
                        AccountExtensionAuthorizationState.CredentialUnavailable
                    else -> AccountExtensionAuthorizationState.Authorized
                }
                AccountExtensionAuthorization(
                    extensionId = extensionId,
                    extensionName = installed?.manifest?.name ?: extensionId,
                    installed = installed,
                    state = state
                )
            }
            .sortedWith(
                compareBy<AccountExtensionAuthorization> {
                    it.extensionName.lowercase(java.util.Locale.ROOT)
                }.thenBy { it.extensionId }
            )
        return AccountAuthorizationSummary(sourceId, extensions)
    }

    fun evaluate(installed: InstalledExtension?, requestId: String): CredentialGrantEvaluation {
        if (installed == null) {
            return CredentialGrantEvaluation(null, false, invalidReason = CredentialGrantInvalidReason.ExtensionNotInstalled)
        }
        val extensionId = installed.manifest.id
        val grant = store.find(extensionId, requestId)
            ?: return CredentialGrantEvaluation(null, false, invalidReason = CredentialGrantInvalidReason.NotGranted)
        return evaluatePersistedGrant(grant, installed, sources.get(grant.credentialSourceId))
    }

    private fun evaluatePersistedGrant(
        grant: CredentialGrant,
        installed: InstalledExtension?,
        source: CredentialSource?
    ): CredentialGrantEvaluation {
        if (installed == null) {
            return CredentialGrantEvaluation(grant, false, invalidReason = CredentialGrantInvalidReason.ExtensionNotInstalled)
        }
        if (installed.installationInstanceId == null || grant.extensionInstanceId != installed.installationInstanceId) {
            return CredentialGrantEvaluation(grant, false, invalidReason = CredentialGrantInvalidReason.ExtensionInstallationChanged)
        }
        val request = installed.descriptor.credentialRequests.firstOrNull { it.id == grant.credentialRequestId }
            ?: return CredentialGrantEvaluation(grant, false, invalidReason = CredentialGrantInvalidReason.RequestRemoved)
        val currentContract = CredentialRequestContractSnapshot.from(request)
            ?: return CredentialGrantEvaluation(grant, false, invalidReason = CredentialGrantInvalidReason.RequestContractChanged)
        if (grant.requestContract != currentContract) {
            return CredentialGrantEvaluation(grant, false, invalidReason = CredentialGrantInvalidReason.RequestContractChanged)
        }
        if (source == null) {
            return CredentialGrantEvaluation(grant, false, invalidReason = CredentialGrantInvalidReason.CredentialSourceMissing)
        }
        val match = sources.match(source, request)
        if (!match.contractCompatible) {
            return CredentialGrantEvaluation(
                grant, false, sourceMatch = match, sourceLabel = source.label,
                invalidReason = CredentialGrantInvalidReason.CredentialSourceIncompatible
            )
        }
        return CredentialGrantEvaluation(
            grant = grant,
            authorizationValid = true,
            sourceMatch = match,
            sourceLabel = source.label,
            reauthRequired = sources.isOAuthReauthRequired(source, nowEpochMillis())
        )
    }

    /** Revalidates the exact consent summary immediately before writing. */
    fun createOrReplace(
        installed: InstalledExtension,
        requestId: String,
        sourceId: String,
        confirmedContract: CredentialRequestContractSnapshot,
        confirmedInstallInstanceId: String,
        currentInstalled: () -> InstalledExtension?
    ): CredentialGrant = CredentialGrantLifecycleLocks.withGrantBinding(installed.manifest.id, sourceId) {
        val current = currentInstalled()
            ?: throw IllegalArgumentException("Extension is no longer installed")
        require(current.manifest.id == installed.manifest.id &&
            current.installationInstanceId == confirmedInstallInstanceId) {
            "Extension installation changed"
        }
        val request = current.descriptor.credentialRequests.firstOrNull { it.id == requestId }
            ?: throw IllegalArgumentException("Credential request is no longer declared")
        val contract = CredentialRequestContractSnapshot.from(request)
            ?: throw IllegalArgumentException("Credential request is invalid")
        require(contract.isUsableContract() && contract == confirmedContract) { "Credential request changed" }
        val source = sources.get(sourceId) ?: throw IllegalArgumentException("Credential source is unavailable")
        require(sources.match(source, request).fullyReady) {
            "Credential source is not ready"
        }
        val grant = CredentialGrant(
            extensionId = current.manifest.id,
            extensionInstanceId = checkNotNull(current.installationInstanceId),
            credentialRequestId = requestId,
            credentialSourceId = sourceId,
            requestContract = contract,
            createdAtEpochMillis = nowEpochMillis().coerceAtLeast(1L)
        )
        store.putOrReplace(grant)
        grant
    }

    fun revoke(extensionId: String, requestId: String): Boolean =
        CredentialGrantLifecycleLocks.withExtension(extensionId) { store.revoke(extensionId, requestId) }

    companion object {
        fun from(context: Context): CredentialGrantRepository = CredentialGrantRepository(
            CredentialGrantStore.from(context),
            CredentialSourceRepository.from(context)
        )
    }
}
