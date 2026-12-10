package ink.tenqui.flowtone.data.online.credential

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

internal sealed interface OAuthRefreshCommitResult {
    data class Committed(val updatedSource: CredentialSource) : OAuthRefreshCommitResult
    data object AbortedByConcurrentAccountChange : OAuthRefreshCommitResult
    data object AbortedByContractChange : OAuthRefreshCommitResult
    data object DegradedToReauthRequired : OAuthRefreshCommitResult
}

/** 统一编排账户元数据与具名 Secret 密文存储；CredentialSource 不承载 Secret 明文。 */
class CredentialSourceRepository(
    private val sourceStore: CredentialSourceStore,
    private val secretStore: CredentialSecretStore,
    private val grantStore: CredentialGrantStore? = null,
    private val nowEpochMillis: () -> Long = System::currentTimeMillis
) {
    /**
     * 当远程 OAuth Refresh Token 可能已被消费但本地元数据落盘失败时，
     * 在当前进程内存中强制阻断后续凭据读取与重复刷新，防止无限重放失效令牌。
     */
    private val forcedReauthSourceIds = ConcurrentHashMap.newKeySet<String>()

    fun list(): List<CredentialSource> = sourceStore.list()

    fun get(id: String): CredentialSource? = sourceStore.get(id)

    internal fun currentEpochMillis(): Long = nowEpochMillis()

    internal fun isForcedReauth(sourceId: String): Boolean = sourceId in forcedReauthSourceIds

    internal fun activeSecretGenerationToken(sourceId: String): String? =
        CredentialGrantLifecycleLocks.withSource(sourceId) {
            requireGenericSource(sourceId)
            secretStore.activeGenerationToken(sourceId)
        }

    fun isOAuthReauthRequired(
        source: CredentialSource,
        atEpochMillis: Long = nowEpochMillis()
    ): Boolean {
        val binding = source.oauthBinding ?: return false
        val activeGen = runCatching {
            CredentialGrantLifecycleLocks.withSource(source.id) {
                secretStore.activeGenerationToken(source.id)
            }
        }.getOrNull()
        return binding.isUnusableForAccountMatch(
            nowEpochMillis = atEpochMillis,
            activeSecretGeneration = activeGen,
            forcedReauth = source.id in forcedReauthSourceIds
        )
    }

    internal fun namedSecretFields(sourceId: String): List<NamedSecretStatus> =
        CredentialGrantLifecycleLocks.withSource(sourceId) {
            requireGenericSource(sourceId)
            secretStore.namedFields(sourceId)
        }

    fun match(source: CredentialSource, request: CredentialRequestDefinition): CredentialSourceMatch {
        if (source.isLegacyUnsupported || source.realm != request.contract.realm) {
            return CredentialSourceMatch(false, false, false)
        }
        val snapshot = try {
            CredentialGrantLifecycleLocks.withSource(source.id) {
                val latest = sourceStore.get(source.id) ?: source
                require(!latest.isLegacyUnsupported) { "账户不可用" }
                Triple(
                    latest,
                    secretStore.namedFields(source.id).associateBy { it.field.id },
                    secretStore.activeGenerationToken(source.id)
                )
            }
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
        val (latestSource, available, activeGeneration) = snapshot
        if (latestSource.realm != request.contract.realm) {
            return CredentialSourceMatch(false, false, false)
        }
        val oauthBinding = latestSource.oauthBinding
        val boundRefreshFieldId = oauthBinding?.contract?.refreshTokenField?.id
        val boundAccessFieldId = oauthBinding?.contract?.accessTokenField?.id
        val oauthAccessUnusable = oauthBinding?.isUnusableForAccountMatch(
            nowEpochMillis = nowEpochMillis(),
            activeSecretGeneration = activeGeneration,
            forcedReauth = latestSource.id in forcedReauthSourceIds
        ) == true

        val missing = mutableListOf<String>()
        val unavailable = mutableListOf<String>()
        val optional = mutableListOf<String>()
        val restricted = mutableListOf<String>()
        request.named.fields.sortedBy { it.id }.forEach { field ->
            val actual = available[field.id]
            // 旧 Host OAuth 遗留字段及当前绑定至宿主刷新链路的 Refresh Token 字段，均禁止授权给普通扩展使用。
            val isRefreshTokenRestricted = field.id == boundRefreshFieldId
            val compatible = actual?.oauthRestricted != true && !isRefreshTokenRestricted
            val isUnusableOAuthAccess = field.id == boundAccessFieldId && oauthAccessUnusable
            val ready = !isUnusableOAuthAccess &&
                actual?.field?.type == field.type &&
                actual.state == CredentialSecretState.Configured &&
                compatible
            if (!ready) {
                when {
                    !compatible && field.required -> restricted += field.id
                    !field.required -> optional += field.id
                    isUnusableOAuthAccess -> unavailable += field.id
                    actual != null && actual.field.type == field.type && actual.state == CredentialSecretState.Unavailable ->
                        unavailable += field.id
                    else -> missing += field.id
                }
            }
        }
        return CredentialSourceMatch(
            contractCompatible = true,
            metadataCompatible = true,
            secretReady = missing.isEmpty() && unavailable.isEmpty() && restricted.isEmpty(),
            missingRequiredFields = missing,
            unavailableRequiredFields = unavailable,
            optionalIssues = optional,
            restrictedFields = restricted
        )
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
            val source = requireGenericSource(sourceId)
            require(!secretStore.isOAuthRestricted(sourceId, field)) { "旧受限凭据字段需先删除后再手动导入" }
            detachOAuthBindingIfManagedFieldTouchedLocked(source, field)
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
        require(field.id != source.oauthBinding?.contract?.refreshTokenField?.id) {
            "OAuth Refresh Token 字段受宿主刷新隔离保护，禁止通过扩展请求导入"
        }
        importNamedSecretLocked(sourceId, field, plaintext, replaceConfirmed)
    }

    private fun importNamedSecretLocked(sourceId: String, field: NamedSecretField, plaintext: String, replaceConfirmed: Boolean) {
        val source = requireGenericSource(sourceId)
        require(!secretStore.isOAuthRestricted(sourceId, field)) { "旧受限凭据字段需先删除后再手动导入" }
        val existing = secretStore.namedFields(sourceId).firstOrNull { it.field.id == field.id }
        require(existing == null || existing.field == field) { "字段类型冲突" }
        require(existing == null || replaceConfirmed) { "替换需要确认" }
        detachOAuthBindingIfManagedFieldTouchedLocked(source, field)
        secretStore.putNamed(sourceId, field, plaintext)
        check(secretStore.namedState(sourceId, field) == CredentialSecretState.Configured) { "字段保存后不可用" }
    }

    internal fun deleteNamedSecret(sourceId: String, field: NamedSecretField) =
        CredentialGrantLifecycleLocks.withSource(sourceId) {
            val source = requireGenericSource(sourceId)
            detachOAuthBindingIfManagedFieldTouchedLocked(source, field)
            secretStore.deleteNamed(sourceId, field)
        }

    private fun detachOAuthBindingIfManagedFieldTouchedLocked(
        source: CredentialSource,
        touchedField: NamedSecretField
    ) {
        val binding = source.oauthBinding ?: return
        val accessField = binding.contract.accessTokenField
        val refreshField = binding.contract.refreshTokenField
        if (touchedField.id != accessField.id && touchedField.id != refreshField?.id) return
        sourceStore.updateOAuthBinding(source.id, null)
        forcedReauthSourceIds.remove(source.id)
        if (touchedField.id == accessField.id && refreshField != null) {
            runCatching { secretStore.deleteNamed(source.id, refreshField) }
        }
    }

    private fun requireGenericSource(sourceId: String): CredentialSource {
        val source = sourceStore.get(sourceId)
        require(source != null && !source.isLegacyUnsupported) { "账户不可用或类型不支持" }
        return source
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
        oauthBindingDraft: OAuthCredentialBindingDraft? = null,
        verifyBeforeCommit: () -> Unit = {}
    ): CredentialSource {
        val normalized = input.normalized()
        CredentialSourceValidator.requireValid(normalized)
        require(secrets.isNotEmpty()) { "登录结果缺少具名凭据字段" }
        require(secrets.keys.map { it.id }.distinct().size == secrets.size) { "登录输出字段重复" }

        val reservedId = sourceStore.allocateUniqueId()
        val initialOAuthBinding = oauthBindingDraft?.toBinding(
            secretGeneration = CredentialSecretStore.InitialSecretGenerationToken
        )
        CredentialSourceValidator.requireValid(
            CredentialSource(
                id = reservedId,
                label = normalized.label,
                realm = normalized.realm,
                remoteIdentity = remoteIdentity,
                oauthBinding = initialOAuthBinding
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
                sourceStore.createWithId(
                    id = reservedId,
                    input = normalized,
                    remoteIdentity = remoteIdentity,
                    oauthBinding = initialOAuthBinding
                )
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
     * - 仅替换或移除 [managedOutputFields]（以及旧 OAuth 绑定的令牌字段）覆盖的输出字段，不触碰无关具名字段；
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
        oauthBindingDraft: OAuthCredentialBindingDraft? = null,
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

            val effectiveManagedFields = LinkedHashMap<String, NamedSecretField>()
            managedOutputFields.forEach { effectiveManagedFields[it.id] = it }
            current.oauthBinding?.contract?.let { prevContract ->
                if (!effectiveManagedFields.containsKey(prevContract.accessTokenField.id)) {
                    effectiveManagedFields[prevContract.accessTokenField.id] = prevContract.accessTokenField
                }
                prevContract.refreshTokenField?.let { prevRefresh ->
                    if (!effectiveManagedFields.containsKey(prevRefresh.id)) {
                        effectiveManagedFields[prevRefresh.id] = prevRefresh
                    }
                }
            }

            secretStore.recoverInactiveArtifacts(sourceId)
            val swapToken = secretStore.stageAndActivateManagedSecrets(
                sourceId = sourceId,
                managedOutputFields = effectiveManagedFields.values.toSet(),
                newSecrets = secrets
            )
            val nextOAuthBinding = oauthBindingDraft?.toBinding(
                secretGeneration = swapToken.newGenerationName
            )
            val updatedSource = try {
                sourceStore.updateLoginMetadata(
                    id = sourceId,
                    remoteIdentity = verifiedIdentity,
                    oauthBinding = nextOAuthBinding
                )
            } catch (error: Throwable) {
                val rollbackFailure = runCatching {
                    secretStore.rollbackGenerationSwap(swapToken)
                }.exceptionOrNull()
                if (rollbackFailure != null) {
                    error.addSuppressed(rollbackFailure)
                }
                throw error
            }
            forcedReauthSourceIds.remove(sourceId)
            secretStore.finalizeGenerationSwap(swapToken)
            updatedSource
        }
    }

    /**
     * 提交一次 OAuth 刷新结果：
     * - 若刷新响应包含轮换后的新 Refresh Token，同时原子更新 Access Token 与 Refresh Token；
     * - 若刷新响应未返回新 Refresh Token，按 RFC 6749 §6 保留原 Refresh Token 密文，仅更新 Access Token；
     * - 提交前执行 CAS 核验（账户仍存在、oauthBinding 与 activeGeneration 均未在刷新期间变化、扩展契约仍有效）；
     * - 若远程已返回新令牌但本地落盘失败，安全降级为 [OAuthRefreshHealthState.ReauthRequired]，绝不重复重放已消费的旧令牌。
     */
    internal fun commitOAuthTokenRefresh(
        sourceId: String,
        expectedBinding: OAuthCredentialBinding,
        refreshedAccessToken: CharArray,
        rotatedRefreshToken: CharArray?,
        refreshedAtEpochMillis: Long,
        newAccessTokenExpiresAtEpochMillis: Long?,
        isProviderContractStillValid: (CredentialSource) -> Boolean
    ): OAuthRefreshCommitResult = CredentialGrantLifecycleLocks.withSource(sourceId) {
        val current = sourceStore.get(sourceId)
        if (current == null || current.isLegacyUnsupported) {
            return@withSource OAuthRefreshCommitResult.AbortedByConcurrentAccountChange
        }
        val activeGen = secretStore.activeGenerationToken(sourceId)
        if (current.oauthBinding != expectedBinding ||
            sourceId in forcedReauthSourceIds ||
            activeGen != expectedBinding.secretGeneration
        ) {
            return@withSource OAuthRefreshCommitResult.AbortedByConcurrentAccountChange
        }
        if (!isProviderContractStillValid(current)) {
            markOAuthReauthRequiredLocked(sourceId, expectedBinding)
            return@withSource OAuthRefreshCommitResult.AbortedByContractChange
        }

        val accessField = expectedBinding.contract.accessTokenField
        val refreshField = expectedBinding.contract.refreshTokenField
        if (!expectedBinding.refreshable || refreshField == null) {
            markOAuthReauthRequiredLocked(sourceId, expectedBinding)
            return@withSource OAuthRefreshCommitResult.DegradedToReauthRequired
        }
        if (rotatedRefreshToken == null &&
            secretStore.namedState(sourceId, refreshField) != CredentialSecretState.Configured
        ) {
            markOAuthReauthRequiredLocked(sourceId, expectedBinding)
            return@withSource OAuthRefreshCommitResult.DegradedToReauthRequired
        }

        val managedFields = if (rotatedRefreshToken != null) {
            setOf(accessField, refreshField)
        } else {
            setOf(accessField)
        }
        val newSecrets = if (rotatedRefreshToken != null) {
            mapOf(
                accessField to refreshedAccessToken,
                refreshField to rotatedRefreshToken
            )
        } else {
            mapOf(accessField to refreshedAccessToken)
        }

        secretStore.recoverInactiveArtifacts(sourceId)
        val swapToken = try {
            secretStore.stageAndActivateManagedSecrets(
                sourceId = sourceId,
                managedOutputFields = managedFields,
                newSecrets = newSecrets
            )
        } catch (_: Throwable) {
            markOAuthReauthRequiredLocked(sourceId, expectedBinding)
            return@withSource OAuthRefreshCommitResult.DegradedToReauthRequired
        }

        val nextBinding = expectedBinding.copy(
            issuedAtEpochMillis = refreshedAtEpochMillis,
            accessTokenExpiresAtEpochMillis = newAccessTokenExpiresAtEpochMillis,
            secretGeneration = swapToken.newGenerationName,
            healthState = OAuthRefreshHealthState.Healthy,
            lastRefreshedAtEpochMillis = refreshedAtEpochMillis
        )
        val updatedSource = try {
            sourceStore.updateOAuthBinding(sourceId, nextBinding)
        } catch (_: Throwable) {
            runCatching { secretStore.rollbackGenerationSwap(swapToken) }
            markOAuthReauthRequiredLocked(sourceId, expectedBinding)
            return@withSource OAuthRefreshCommitResult.DegradedToReauthRequired
        }
        forcedReauthSourceIds.remove(sourceId)
        secretStore.finalizeGenerationSwap(swapToken)
        OAuthRefreshCommitResult.Committed(updatedSource)
    }

    internal fun markOAuthReauthRequiredIfMatching(
        sourceId: String,
        expectedBinding: OAuthCredentialBinding
    ): Boolean = CredentialGrantLifecycleLocks.withSource(sourceId) {
        val current = sourceStore.get(sourceId) ?: return@withSource false
        if (current.isLegacyUnsupported || current.oauthBinding != expectedBinding) {
            return@withSource false
        }
        markOAuthReauthRequiredLocked(sourceId, expectedBinding)
        true
    }

    private fun markOAuthReauthRequiredLocked(
        sourceId: String,
        binding: OAuthCredentialBinding
    ) {
        forcedReauthSourceIds.add(sourceId)
        val degraded = binding.copy(healthState = OAuthRefreshHealthState.ReauthRequired)
        val persisted = runCatching {
            sourceStore.updateOAuthBinding(sourceId, degraded)
        }.isSuccess
        if (persisted) {
            val activeGen = secretStore.activeGenerationToken(sourceId)
            if (degraded.isGenerationConsistent(activeGen)) {
                forcedReauthSourceIds.remove(sourceId)
            }
        }
    }

    internal fun recoverAccountSecretStorage(sourceId: String) =
        CredentialGrantLifecycleLocks.withSource(sourceId) {
            val current = sourceStore.get(sourceId)
            if (current != null && !current.isLegacyUnsupported) {
                secretStore.recoverInactiveArtifacts(sourceId)
                val binding = current.oauthBinding
                val activeGen = secretStore.activeGenerationToken(sourceId)
                if (binding != null && !binding.isGenerationConsistent(activeGen)) {
                    forcedReauthSourceIds.add(sourceId)
                    if (binding.healthState != OAuthRefreshHealthState.ReauthRequired) {
                        runCatching {
                            sourceStore.updateOAuthBinding(
                                sourceId,
                                binding.copy(healthState = OAuthRefreshHealthState.ReauthRequired)
                            )
                        }
                    }
                }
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
        forcedReauthSourceIds.remove(id)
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
