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
        val available = try {
            namedSecretFields(source.id).associateBy { it.field.id }
        } catch (_: Exception) {
            val sortedFields = request.named.fields.sortedBy { it.id }
            return CredentialSourceMatch(
                contractCompatible = true,
                metadataCompatible = true,
                secretReady = false,
                unavailableRequiredFields = sortedFields.filter { it.required }.map { it.id },
                optionalIssues = sortedFields.filter { !it.required }.map { it.id }
            )
        }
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

    /**
     * 两阶段新账户创建与失败补偿：
     * 1. 先在未公开于 sources.json 的预分配 sourceId 下加密写入并回读核验全部具名敏感字段（中间态对 UI 与授权层完全不可见）；
     * 2. 全部字段就绪后再通过单次原子写发布 CredentialSource 元数据；
     * 3. 任一步骤失败均立即清理预分配 sourceId 下的密文与元数据，绝不留下可被授权的半成品账户。
     */
    internal fun createAccountWithNamedSecrets(
        extensionId: String,
        input: CredentialSourceInput,
        secrets: Map<NamedSecretField, CharArray>,
        remoteIdentity: VerifiedRemoteAccountIdentity? = null,
        verifyBeforeCommit: () -> Unit = {}
    ): CredentialSource {
        val normalized = input.normalized()
        CredentialSourceValidator.requireValid(normalized)
        require(secrets.isNotEmpty()) { "登录结果缺少具名凭据字段" }
        require(secrets.keys.map { it.id }.distinct().size == secrets.size) { "登录输出字段重复" }

        val reservedId = sourceStore.allocateUniqueId()
        CredentialSourceValidator.requireValid(
            CredentialSource(
                id = reservedId,
                label = normalized.label,
                realm = normalized.realm,
                remoteIdentity = remoteIdentity
            )
        )
        return CredentialGrantLifecycleLocks.withGrantBinding(extensionId, reservedId) {
            verifyBeforeCommit()
            require(sourceStore.get(reservedId) == null && secretStore.namedFields(reservedId).isEmpty()) {
                "预分配账户标识冲突"
            }
            try {
                secrets.forEach { (field, chars) ->
                    secretStore.putNamed(reservedId, field, chars)
                    check(secretStore.namedState(reservedId, field) == CredentialSecretState.Configured) {
                        "字段保存后不可用"
                    }
                }
                sourceStore.createWithId(reservedId, normalized, remoteIdentity)
            } catch (error: Throwable) {
                val cleanupFailure = runCatching {
                    sourceStore.delete(reservedId)
                    secretStore.deleteAll(reservedId)
                }.exceptionOrNull()
                if (cleanupFailure != null) {
                    error.addSuppressed(cleanupFailure)
                }
                throw error
            }
        }
    }

    /**
     * 更新同一已核验远程账户的具名敏感字段与最新身份核验快照：
     * - 保留既有 sourceId、realm、用户自定义 label 与兼容的既有 CredentialGrant；
     * - 仅替换或移除 [managedOutputFields] 覆盖的输出字段，不触碰无关具名字段；
     * - 通过 [CredentialGrantLifecycleLocks] 与不可变代际指针原子切换防止并发读取到新旧混合凭据；
     * - 任一步骤失败均完整回滚密文指针与元数据，不留部分更新。
     */
    internal fun updateAccountWithNamedSecrets(
        extensionId: String,
        sourceId: String,
        expectedRealm: String,
        managedOutputFields: Set<NamedSecretField>,
        secrets: Map<NamedSecretField, CharArray>,
        verifiedIdentity: VerifiedRemoteAccountIdentity,
        verifyBeforeCommit: () -> Unit = {}
    ): CredentialSource {
        val normalizedRealm = CredentialRealm.normalize(expectedRealm)
        require(CredentialRealm.isValid(normalizedRealm)) { "realm 非法" }
        require(CredentialSourceValidator.validateRemoteIdentity(verifiedIdentity).isEmpty()) {
            "远程账户身份记录无效"
        }
        require(managedOutputFields.isNotEmpty() && secrets.isNotEmpty()) { "登录输出字段不能为空" }

        return CredentialGrantLifecycleLocks.withGrantBinding(extensionId, sourceId) {
            verifyBeforeCommit()
            val current = sourceStore.get(sourceId)
                ?: throw NoSuchElementException("目标账户已不存在")
            require(!current.isLegacyUnsupported && current.realm == normalizedRealm) {
                "目标账户服务范围不匹配"
            }
            val currentRemoteId = current.remoteIdentity?.remoteAccountId
            require(!currentRemoteId.isNullOrBlank() && currentRemoteId == verifiedIdentity.remoteAccountId) {
                "目标账户远程身份不匹配，禁止覆盖"
            }

            secretStore.recoverInactiveArtifacts(sourceId)
            val swapToken = secretStore.stageAndActivateManagedSecrets(
                sourceId = sourceId,
                managedOutputFields = managedOutputFields,
                newSecrets = secrets
            )
            val updatedSource = try {
                sourceStore.updateRemoteIdentity(sourceId, verifiedIdentity)
            } catch (error: Throwable) {
                val rollbackFailure = runCatching {
                    secretStore.rollbackGenerationSwap(swapToken)
                }.exceptionOrNull()
                if (rollbackFailure != null) {
                    error.addSuppressed(rollbackFailure)
                }
                throw error
            }
            secretStore.finalizeGenerationSwap(swapToken)
            updatedSource
        }
    }

    internal fun recoverAccountSecretStorage(sourceId: String) =
        CredentialGrantLifecycleLocks.withSource(sourceId) {
            if (sourceStore.get(sourceId)?.isLegacyUnsupported == false) {
                secretStore.recoverInactiveArtifacts(sourceId)
            }
        }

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
