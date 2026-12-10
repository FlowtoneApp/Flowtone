package ink.tenqui.flowtone.data.online.credential

/** 仅用于在重写 grants.json 时兼容保留旧版本 v1/v2 固定字段授权记录；不可用于新授权或运行时解析。 */
internal data class LegacyFixedGrantContract(
    val credentialType: String,
    val requestedFieldIds: Set<String>,
    val identityConstraints: Set<String>
)

/** Canonical permission scope saved at the time a user approves a request. */
class CredentialRequestContractSnapshot internal constructor(
    val realm: String?,
    val named: NamedCredentialRequestContract? = null,
    internal val legacyFixed: LegacyFixedGrantContract? = null
) {
    constructor(
        realm: String?,
        named: NamedCredentialRequestContract? = null
    ) : this(realm = realm, named = named, legacyFixed = null)

    override fun equals(other: Any?): Boolean =
        this === other || (other is CredentialRequestContractSnapshot &&
            realm == other.realm &&
            named == other.named &&
            legacyFixed == other.legacyFixed)

    override fun hashCode(): Int = java.util.Objects.hash(realm, named, legacyFixed)

    override fun toString(): String =
        "CredentialRequestContractSnapshot(realm=$realm, named=$named, legacyFixed=${legacyFixed != null})"
    fun isUsableContract(): Boolean {
        if (legacyFixed != null || named == null || realm == null) return false
        val request = CredentialRequestDefinition(
            id = "snapshot",
            label = "snapshot",
            description = "snapshot",
            realm = realm,
            named = named
        )
        return CredentialRequestValidator.validate(listOf(request)).isEmpty()
    }

    fun isWellFormed(): Boolean {
        if (legacyFixed == null) return isUsableContract()
        if (named != null) return false
        val canonicalRealm = realm?.let(CredentialRealm::normalize)
        if (realm != canonicalRealm) return false
        val expectedFields = when (legacyFixed.credentialType) {
            "webdav" -> {
                if (realm != null || legacyFixed.identityConstraints.isNotEmpty()) return false
                setOf("endpoint", "username", "password")
            }

            "account_password" -> {
                if (realm != null || legacyFixed.identityConstraints.isEmpty()) return false
                if (!LegacyIdentityFields.keys.containsAll(legacyFixed.identityConstraints)) return false
                legacyFixed.identityConstraints.mapTo(mutableSetOf()) { LegacyIdentityFields.getValue(it) } + "password"
            }

            "generic_account" -> {
                if (realm == null || !CredentialRealm.isValid(realm) || legacyFixed.identityConstraints.isNotEmpty()) {
                    return false
                }
                if (legacyFixed.requestedFieldIds.isEmpty()) return false
                if (legacyFixed.requestedFieldIds.any { it !in setOf("account", "password", "cookie") }) return false
                legacyFixed.requestedFieldIds
            }

            else -> return false
        }
        return legacyFixed.requestedFieldIds == expectedFields
    }

    companion object {
        private val LegacyIdentityFields = mapOf(
            "username" to "username",
            "user_id" to "userId",
            "email" to "email",
            "phone" to "phone"
        )

        fun from(request: CredentialRequestDefinition): CredentialRequestContractSnapshot? {
            if (CredentialRequestValidator.validate(listOf(request)).isNotEmpty()) return null
            val contract = request.contract
            return CredentialRequestContractSnapshot(
                realm = CredentialRealm.normalize(contract.realm),
                named = contract.named
            ).takeIf(CredentialRequestContractSnapshot::isUsableContract)
        }
    }
}

/** A grant contains request metadata only. Secret material remains in CredentialSecretStore. */
data class CredentialGrant(
    val extensionId: String,
    val extensionInstanceId: String,
    val credentialRequestId: String,
    val credentialSourceId: String,
    val requestContract: CredentialRequestContractSnapshot,
    val createdAtEpochMillis: Long
)

/** One-shot, exact-scope token for the system authentication callback. */
data class CredentialGrantAuthorizationBinding(
    val extensionId: String,
    val extensionInstanceId: String,
    val requestId: String,
    val sourceId: String,
    val requestContract: CredentialRequestContractSnapshot
)

class CredentialGrantAuthorizationToken internal constructor(
    internal val nonce: Long,
    val binding: CredentialGrantAuthorizationBinding
)

class CredentialGrantAuthorizationGate {
    private var nextNonce = 1L
    private var active: CredentialGrantAuthorizationToken? = null
    private var keyguardConfirmationPending = false

    @Synchronized
    fun begin(binding: CredentialGrantAuthorizationBinding): CredentialGrantAuthorizationToken? {
        if (active != null || !binding.requestContract.isUsableContract()) return null
        keyguardConfirmationPending = false
        return CredentialGrantAuthorizationToken(nextNonce++, binding).also { active = it }
    }

    @Synchronized
    fun isCurrent(token: CredentialGrantAuthorizationToken): Boolean = active == token

    @Synchronized
    fun markKeyguardConfirmation(token: CredentialGrantAuthorizationToken) {
        if (active == token) keyguardConfirmationPending = true
    }

    @Synchronized
    fun finishKeyguardConfirmation(token: CredentialGrantAuthorizationToken) {
        if (active == token) keyguardConfirmationPending = false
    }

    @Synchronized
    fun isKeyguardConfirmationPending(): Boolean = active != null && keyguardConfirmationPending

    /** Holds invalidation off only for the small Host-owned persistence commit. */
    @Synchronized
    fun <T> commitIfCurrent(token: CredentialGrantAuthorizationToken, block: () -> T): T? {
        if (active != token) return null
        active = null
        keyguardConfirmationPending = false
        return block()
    }

    @Synchronized
    fun cancel(token: CredentialGrantAuthorizationToken? = null) {
        if (token == null || active == token) {
            active = null
            keyguardConfirmationPending = false
        }
    }

    @Synchronized
    fun close() {
        active = null
        keyguardConfirmationPending = false
    }
}

enum class CredentialGrantInvalidReason {
    NotGranted,
    ExtensionNotInstalled,
    ExtensionInstallationChanged,
    RequestRemoved,
    RequestContractChanged,
    CredentialSourceMissing,
    CredentialSourceIncompatible
}

data class CredentialGrantEvaluation(
    val grant: CredentialGrant?,
    /** Whether the persisted grant still names the current install, request, and compatible source. */
    val authorizationValid: Boolean,
    /** Readiness is evaluated separately; a valid grant can point to unavailable Secret data. */
    val sourceMatch: CredentialSourceMatch? = null,
    val sourceLabel: String? = null,
    val invalidReason: CredentialGrantInvalidReason? = null,
    val reauthRequired: Boolean = false
) {
    val sourceReady: Boolean get() = sourceMatch?.fullyReady == true
    val usable: Boolean get() = authorizationValid && sourceReady
}

enum class AccountExtensionAuthorizationState {
    Authorized,
    CredentialUnavailable,
    AuthorizationInvalid
}

data class AccountExtensionAuthorization(
    val extensionId: String,
    val extensionName: String,
    val installed: ink.tenqui.flowtone.data.online.packageformat.InstalledExtension?,
    val state: AccountExtensionAuthorizationState
)

data class AccountAuthorizationSummary(
    val credentialSourceId: String,
    val extensions: List<AccountExtensionAuthorization>
) {
    val authorizedExtensionCount: Int
        get() = extensions.count { it.state != AccountExtensionAuthorizationState.AuthorizationInvalid }

    val invalidExtensionCount: Int
        get() = extensions.count { it.state == AccountExtensionAuthorizationState.AuthorizationInvalid }
}
