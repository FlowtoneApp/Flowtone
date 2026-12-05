package ink.tenqui.flowtone.data.online.credential

import android.content.Context

/** 统一编排账户元数据与具名 Secret 密文存储；CredentialSource 不承载 Secret 明文。 */
class CredentialSourceRepository(
    private val sourceStore: CredentialSourceStore,
    private val secretStore: CredentialSecretStore,
    private val grantStore: CredentialGrantStore? = null
) {
    fun list(): List<CredentialSource> = sourceStore.list()

    fun get(id: String): CredentialSource? = sourceStore.get(id)

    internal fun namedSecretFields(sourceId: String): List<NamedSecretStatus> =
        CredentialGrantLifecycleLocks.withSource(sourceId) {
            requireGenericSource(sourceId)
            secretStore.namedFields(sourceId)
        }

    fun match(source: CredentialSource, request: CredentialRequestDefinition): CredentialSourceMatch {
        if (source.isLegacyUnsupported || source.realm != request.contract.realm) {
            return CredentialSourceMatch(false, false, false)
        }
        val available = namedSecretFields(source.id).associateBy { it.field.id }
        val missing = mutableListOf<String>()
        val unavailable = mutableListOf<String>()
        val optional = mutableListOf<String>()
        val restricted = mutableListOf<String>()
        request.named.fields.sortedBy { it.id }.forEach { field ->
            val actual = available[field.id]
            // 旧 Host OAuth 遗留字段保留来源限制，不得静默降级为无限制的共享凭据。
            val compatible = actual?.oauthRestricted != true
            val ready = actual?.field?.type == field.type && actual.state == CredentialSecretState.Configured && compatible
            if (!ready) {
                if (!compatible && field.required) restricted += field.id
                else if (!field.required) optional += field.id
                else if (actual != null && actual.field.type == field.type && actual.state == CredentialSecretState.Unavailable) unavailable += field.id
                else missing += field.id
            }
        }
        return CredentialSourceMatch(true, true, missing.isEmpty() && unavailable.isEmpty() && restricted.isEmpty(), missing, unavailable, optional, restricted)
    }

    internal fun namedSecretState(sourceId: String, field: NamedSecretField): CredentialSecretState =
        CredentialGrantLifecycleLocks.withSource(sourceId) {
            requireGenericSource(sourceId)
            secretStore.namedState(sourceId, field)
        }

    internal fun readNamedSecret(sourceId: String, field: NamedSecretField): CredentialSecretReadResult =
        CredentialGrantLifecycleLocks.withSource(sourceId) {
            requireGenericSource(sourceId)
            secretStore.readNamed(sourceId, field)
        }

    internal fun putNamedSecret(sourceId: String, field: NamedSecretField, plaintext: String) =
        CredentialGrantLifecycleLocks.withSource(sourceId) {
            requireGenericSource(sourceId)
            require(!secretStore.isOAuthRestricted(sourceId, field)) { "旧受限凭据字段需先删除后再手动导入" }
            secretStore.putNamed(sourceId, field, plaintext)
        }

    internal fun importNamedSecret(sourceId: String, field: NamedSecretField, plaintext: String, replaceConfirmed: Boolean) =
        CredentialGrantLifecycleLocks.withSource(sourceId) {
            importNamedSecretLocked(sourceId, field, plaintext, replaceConfirmed)
        }

    internal fun importNamedSecretForRequest(
        extensionId: String, instanceId: String, requestId: String,
        confirmedRequest: CredentialRequestDefinition, sourceId: String,
        field: NamedSecretField, plaintext: String, replaceConfirmed: Boolean,
        currentInstalled: () -> ink.tenqui.flowtone.data.online.packageformat.InstalledExtension?
    ) = CredentialGrantLifecycleLocks.withGrantBinding(extensionId, sourceId) {
        val installed = currentInstalled()
        require(installed?.manifest?.id == extensionId && installed.installationInstanceId == instanceId)
        val request = installed.descriptor.credentialRequests.firstOrNull { it.id == requestId }
        require(request != null && request == confirmedRequest && CredentialRequestContractSnapshot.from(request) != null)
        require(request.named.fields.any { it.id == field.id && it.type == field.type })
        val source = sourceStore.get(sourceId)
        require(source != null && !source.isLegacyUnsupported && source.realm == request.contract.realm)
        importNamedSecretLocked(sourceId, field, plaintext, replaceConfirmed)
    }

    private fun importNamedSecretLocked(sourceId: String, field: NamedSecretField, plaintext: String, replaceConfirmed: Boolean) {
        requireGenericSource(sourceId)
        require(!secretStore.isOAuthRestricted(sourceId, field)) { "旧受限凭据字段需先删除后再手动导入" }
        val existing = secretStore.namedFields(sourceId).firstOrNull { it.field.id == field.id }
        require(existing == null || existing.field == field) { "字段类型冲突" }
        require(existing == null || replaceConfirmed) { "替换需要确认" }
        secretStore.putNamed(sourceId, field, plaintext)
        check(secretStore.namedState(sourceId, field) == CredentialSecretState.Configured) { "字段保存后不可用" }
    }

    internal fun deleteNamedSecret(sourceId: String, field: NamedSecretField) =
        CredentialGrantLifecycleLocks.withSource(sourceId) {
            requireGenericSource(sourceId)
            secretStore.deleteNamed(sourceId, field)
        }

    private fun requireGenericSource(sourceId: String) {
        val source = sourceStore.get(sourceId)
        require(source != null && !source.isLegacyUnsupported) { "账户不可用或类型不支持" }
    }

    fun save(id: String?, input: CredentialSourceInput): CredentialSource =
        if (id == null) saveLocked(null, input)
        else CredentialGrantLifecycleLocks.withSource(id) { saveLocked(id, input) }

    private fun saveLocked(id: String?, input: CredentialSourceInput): CredentialSource {
        CredentialSourceValidator.requireValid(input)
        return if (id == null) {
            sourceStore.create(input)
        } else {
            sourceStore.update(id, input)
        }
    }

    /** 先撤销引用，再删除 Secret 和 metadata；中途失败会向调用方报告且不留下可用授权。 */
    fun delete(id: String): Boolean = CredentialGrantLifecycleLocks.withSource(id) {
        if (sourceStore.get(id) == null) return@withSource false
        // Revoke references first so a partially failed deletion cannot leave usable authorization.
        grantStore?.deleteForCredentialSource(id)
        secretStore.deleteAll(id)
        sourceStore.delete(id)
    }

    companion object {
        fun from(context: Context): CredentialSourceRepository {
            val appContext = context.applicationContext
            return CredentialSourceRepository(
                CredentialSourceStore(appContext.filesDir.resolve("credential-sources")),
                CredentialSecretStore(appContext.noBackupFilesDir.resolve("credential-secrets")),
                CredentialGrantStore.from(appContext)
            )
        }
    }
}
