package ink.tenqui.flowtone.data.online.oauth

import ink.tenqui.flowtone.data.online.configuration.ExtensionConfigStore
import ink.tenqui.flowtone.data.online.credential.CredentialGrantLifecycleLocks
import ink.tenqui.flowtone.data.online.credential.CredentialGrantStore
import ink.tenqui.flowtone.data.online.credential.CredentialRealm
import ink.tenqui.flowtone.data.online.credential.CredentialRequestContractSnapshot
import ink.tenqui.flowtone.data.online.credential.CredentialSecretReadResult
import ink.tenqui.flowtone.data.online.credential.CredentialSource
import ink.tenqui.flowtone.data.online.credential.CredentialSourceRepository
import ink.tenqui.flowtone.data.online.credential.CredentialTargetOrigin
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginExecutionSpec
import ink.tenqui.flowtone.data.online.credential.OAuthCredentialBinding
import ink.tenqui.flowtone.data.online.credential.OAuthTokenOutputMapping
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.permission.ExtensionNetworkAccessPolicy
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermission
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * 按需、单飞（single-flight）的 OAuth Access Token 自动刷新协调器：
 * - 仅在已授权业务请求即将发送且绑定账户的 Access Token 临近或已达已知过期时间时触发；
 * - 同一账户的并发请求共享同一个刷新任务，网络请求期间绝不持有 [CredentialGrantLifecycleLocks]；
 * - 严格核验最初提供该 OAuth 登录方法的扩展实例与契约未变更，禁止同 realm 的其他扩展劫持刷新流程；
 * - 刷新期间若账户被删除、用户已重新登录或契约发生变化，通过 CAS 放弃旧刷新结果；
 * - 普通 Token 刷新不递增 accountContextGeneration，避免清空分页缓存或中断当前播放。
 */
internal class OAuthRefreshCoordinator(
    private val grants: CredentialGrantStore,
    private val sources: CredentialSourceRepository,
    private val tokenExchanger: OAuthTokenExchanger,
    private val currentInstalled: (String) -> InstalledExtension?,
    private val configStore: ExtensionConfigStore? = null,
    private val isExtensionEnabled: (InstalledExtension) -> Boolean = { !it.installationInstanceId.isNullOrBlank() },
    private val nowEpochMillis: () -> Long = System::currentTimeMillis,
    refreshDispatcher: CoroutineDispatcher = Dispatchers.IO
) : AutoCloseable {
    private val singleFlightLock = Any()
    private val refreshScope = CoroutineScope(SupervisorJob() + refreshDispatcher)
    private val inFlightBySourceId = ConcurrentHashMap<String, Deferred<Unit>>()

    suspend fun ensureFreshForAuthorizedRequest(
        callerExtensionId: String,
        callerInstallationInstanceId: String,
        requestId: String,
        targetUrl: String
    ) {
        val candidateSourceId = resolveAuthorizedCandidateSourceForRefresh(
            callerExtensionId = callerExtensionId,
            callerInstallationInstanceId = callerInstallationInstanceId,
            requestId = requestId,
            targetUrl = targetUrl
        ) ?: return

        val sharedRefresh: Deferred<Unit> = synchronized(singleFlightLock) {
            val active = inFlightBySourceId[candidateSourceId]?.takeIf { it.isActive }
            if (active != null) {
                active
            } else {
                lateinit var created: Deferred<Unit>
                created = refreshScope.async {
                    try {
                        executeSingleSourceRefresh(candidateSourceId)
                    } finally {
                        synchronized(singleFlightLock) {
                            inFlightBySourceId.remove(candidateSourceId, created)
                        }
                    }
                }
                inFlightBySourceId[candidateSourceId] = created
                created
            }
        }
        sharedRefresh.await()
    }

    override fun close() {
        refreshScope.cancel()
        synchronized(singleFlightLock) {
            inFlightBySourceId.clear()
        }
    }

    private fun resolveAuthorizedCandidateSourceForRefresh(
        callerExtensionId: String,
        callerInstallationInstanceId: String,
        requestId: String,
        targetUrl: String
    ): String? {
        val grant = grants.find(callerExtensionId, requestId) ?: return null
        if (grant.extensionInstanceId != callerInstallationInstanceId) return null
        val callerInstalled = currentInstalled(callerExtensionId) ?: return null
        if (callerInstalled.manifest.id != callerExtensionId ||
            callerInstalled.installationInstanceId != callerInstallationInstanceId
        ) {
            return null
        }
        val requestDef = callerInstalled.descriptor.credentialRequests
            .firstOrNull { it.id == requestId }
            ?: return null
        val contractSnapshot = CredentialRequestContractSnapshot.from(requestDef) ?: return null
        if (contractSnapshot != grant.requestContract || !contractSnapshot.isUsableContract()) {
            return null
        }
        val named = contractSnapshot.named ?: return null
        val uri = runCatching { URI(targetUrl) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) ||
            uri.host == null ||
            uri.rawUserInfo != null ||
            uri.rawFragment != null
        ) {
            return null
        }
        val normalizedOrigin = runCatching {
            CredentialTargetOrigin.normalize("${uri.scheme}://${uri.rawAuthority}")
        }.getOrNull() ?: return null
        if (normalizedOrigin != named.origin) return null
        val allowedByCaller = runCatching {
            ExtensionNetworkAccessPolicy(callerInstalled.descriptor.networkPermissions).requireAllowed(targetUrl)
        }.isSuccess
        if (!allowedByCaller) return null

        val source = sources.get(grant.credentialSourceId) ?: return null
        if (source.isLegacyUnsupported || source.realm != contractSnapshot.realm) return null
        val binding = source.oauthBinding ?: return null
        if (named.fields.none { it.id == binding.contract.accessTokenField.id }) return null
        if (sources.isForcedReauth(source.id)) return null
        if (!binding.isProactiveRefreshDue(nowEpochMillis())) return null
        return source.id
    }

    private data class RefreshPreparationSnapshot(
        val binding: OAuthCredentialBinding,
        val providerPermissions: Set<NetworkOriginPermission>,
        val refreshTokenChars: CharArray
    )

    private suspend fun executeSingleSourceRefresh(sourceId: String) {
        val prepared: RefreshPreparationSnapshot = CredentialGrantLifecycleLocks.withSource(sourceId) {
            val currentSource = sources.get(sourceId) ?: return@withSource null
            if (currentSource.isLegacyUnsupported) return@withSource null
            val binding = currentSource.oauthBinding ?: return@withSource null
            val activeGeneration = sources.activeSecretGenerationToken(sourceId)
            if (!binding.isGenerationConsistent(activeGeneration)) {
                sources.recoverAccountSecretStorage(sourceId)
                return@withSource null
            }
            if (sources.isForcedReauth(sourceId) || !binding.isProactiveRefreshDue(nowEpochMillis())) {
                return@withSource null
            }
            val providerPermissions = resolveLiveRefreshProviderPermissions(currentSource, binding)
                ?: return@withSource null
            val refreshField = binding.contract.refreshTokenField ?: return@withSource null
            val refreshTokenChars = when (val read = sources.readNamedSecret(sourceId, refreshField)) {
                is CredentialSecretReadResult.Available -> read.plaintext.toCharArray()
                CredentialSecretReadResult.NotConfigured,
                is CredentialSecretReadResult.Unavailable -> {
                    sources.markOAuthReauthRequiredIfMatching(sourceId, binding)
                    return@withSource null
                }
            }
            RefreshPreparationSnapshot(
                binding = binding,
                providerPermissions = providerPermissions,
                refreshTokenChars = refreshTokenChars
            )
        } ?: return

        val refreshOutcome = try {
            tokenExchanger.refreshAccessToken(
                contract = prepared.binding.contract,
                allowedPermissions = prepared.providerPermissions,
                refreshTokenChars = prepared.refreshTokenChars
            )
        } finally {
            prepared.refreshTokenChars.fill('\u0000')
        }

        when (refreshOutcome) {
            is OAuthTokenRefreshOutcome.TransientFailure -> Unit

            is OAuthTokenRefreshOutcome.RejectedRequiresReauth,
            is OAuthTokenRefreshOutcome.UncertainOutcomeRequiresReauth -> {
                sources.markOAuthReauthRequiredIfMatching(sourceId, prepared.binding)
            }

            is OAuthTokenRefreshOutcome.Refreshed -> {
                var accessChars: CharArray? = null
                var rotatedRefreshChars: CharArray? = null
                try {
                    accessChars = refreshOutcome.accessToken.withChars { it.copyOf() }
                    rotatedRefreshChars = refreshOutcome.rotatedRefreshToken?.withChars { it.copyOf() }
                    sources.commitOAuthTokenRefresh(
                        sourceId = sourceId,
                        expectedBinding = prepared.binding,
                        refreshedAccessToken = accessChars,
                        rotatedRefreshToken = rotatedRefreshChars,
                        refreshedAtEpochMillis = refreshOutcome.issuedAtEpochMillis,
                        newAccessTokenExpiresAtEpochMillis = refreshOutcome.accessTokenExpiresAtEpochMillis,
                        isProviderContractStillValid = { latestSource ->
                            resolveLiveRefreshProviderPermissions(latestSource, prepared.binding) != null
                        }
                    )
                } finally {
                    accessChars?.fill('\u0000')
                    rotatedRefreshChars?.fill('\u0000')
                    refreshOutcome.accessToken.close()
                    refreshOutcome.rotatedRefreshToken?.close()
                }
            }
        }
    }

    private fun resolveLiveRefreshProviderPermissions(
        source: CredentialSource,
        binding: OAuthCredentialBinding
    ): Set<NetworkOriginPermission>? {
        val snapshot = binding.contract
        if (source.isLegacyUnsupported || source.realm != snapshot.realm) return null
        val provider = currentInstalled(snapshot.providerExtensionId) ?: return null
        if (!isExtensionEnabled(provider)) return null
        if (provider.manifest.id != snapshot.providerExtensionId ||
            provider.installationInstanceId != snapshot.providerInstallationInstanceId
        ) {
            return null
        }
        val declaration = provider.descriptor.loginMethods
            .firstOrNull { it.id == snapshot.loginMethodId }
            ?: return null
        if (!declaration.isExecutableInCurrentHost(
                networkPermissions = provider.descriptor.networkPermissions,
                configurationSchema = provider.descriptor.configurationSchema
            )
        ) {
            return null
        }
        if (CredentialRealm.normalize(declaration.realm) != snapshot.realm) return null
        val oauthSpec = declaration.execution as? ExtensionLoginExecutionSpec.OAuthPkce ?: return null
        val resolvedClientId = resolveOAuthClientId(
            installed = provider,
            source = oauthSpec.clientId,
            configStore = configStore
        ).getOrNull() ?: return null

        val expectedRefreshPath = if (oauthSpec.supportsRefreshToken) {
            oauthSpec.tokenMapping.refreshTokenPath ?: OAuthTokenOutputMapping.DefaultRefreshTokenPath
        } else {
            null
        }
        val contractMatches = oauthSpec.supportsRefreshToken &&
            oauthSpec.tokenEndpoint == snapshot.tokenEndpoint &&
            resolvedClientId == snapshot.clientId &&
            oauthSpec.tokenMapping.accessTokenFieldId == snapshot.accessTokenField.id &&
            oauthSpec.tokenMapping.refreshTokenFieldId == snapshot.refreshTokenField?.id &&
            oauthSpec.tokenMapping.accessTokenPath == snapshot.accessTokenPath &&
            expectedRefreshPath == snapshot.refreshTokenPath &&
            oauthSpec.tokenMapping.expiresInPath == snapshot.expiresInPath &&
            oauthSpec.tokenMapping.tokenTypePath == snapshot.tokenTypePath &&
            oauthSpec.tokenMapping.acceptedTokenTypes == snapshot.acceptedTokenTypes &&
            oauthSpec.extraTokenParams == snapshot.extraTokenParams
        if (!contractMatches) return null

        val endpointAllowed = runCatching {
            ExtensionNetworkAccessPolicy(provider.descriptor.networkPermissions)
                .requireAllowed(snapshot.tokenEndpoint)
        }.isSuccess
        return provider.descriptor.networkPermissions.takeIf { endpointAllowed }
    }
}
