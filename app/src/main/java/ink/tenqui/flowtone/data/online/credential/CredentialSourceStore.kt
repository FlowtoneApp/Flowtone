package ink.tenqui.flowtone.data.online.credential

import android.content.Context
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** App-private metadata store. Secret values deliberately have no serialization path. */
class CredentialSourceStore(
    private val root: File,
    private val nextId: () -> String = { "cs_${UUID.randomUUID()}" }
) {
    fun list(): List<CredentialSource> = readSources().sortedBy { it.label.lowercase() }

    fun get(id: String): CredentialSource? = readSources().firstOrNull { it.id == id }

    fun create(input: CredentialSourceInput): CredentialSource {
        val normalized = input.normalized()
        CredentialSourceValidator.requireValid(normalized)
        val existing = readSources()
        val id = generateUniqueId(existing.mapTo(hashSetOf()) { it.id })
        return createInternal(id = id, normalized = normalized, existing = existing)
    }

    internal fun allocateUniqueId(): String =
        generateUniqueId(readSources().mapTo(hashSetOf()) { it.id })

    internal fun createWithId(
        id: String,
        input: CredentialSourceInput,
        remoteIdentity: VerifiedRemoteAccountIdentity? = null,
        oauthBinding: OAuthCredentialBinding? = null
    ): CredentialSource {
        val normalized = input.normalized()
        CredentialSourceValidator.requireValid(normalized)
        val existing = readSources()
        require(existing.none { it.id == id }) { "凭据 ID 已存在" }
        return createInternal(
            id = id,
            normalized = normalized,
            remoteIdentity = remoteIdentity,
            oauthBinding = oauthBinding,
            existing = existing
        )
    }

    private fun createInternal(
        id: String,
        normalized: CredentialSourceInput,
        existing: List<CredentialSource>,
        remoteIdentity: VerifiedRemoteAccountIdentity? = null,
        oauthBinding: OAuthCredentialBinding? = null
    ): CredentialSource {
        val source = CredentialSource(
            id = id,
            label = normalized.label,
            realm = normalized.realm,
            remoteIdentity = remoteIdentity,
            oauthBinding = oauthBinding
        )
        CredentialSourceValidator.requireValid(source)
        writeSources(existing + source)
        return source
    }

    internal fun updateRemoteIdentity(
        id: String,
        remoteIdentity: VerifiedRemoteAccountIdentity
    ): CredentialSource = updateLoginMetadata(
        id = id,
        remoteIdentity = remoteIdentity,
        oauthBinding = null
    )

    internal fun updateLoginMetadata(
        id: String,
        remoteIdentity: VerifiedRemoteAccountIdentity,
        oauthBinding: OAuthCredentialBinding?
    ): CredentialSource {
        val existing = readSources()
        val current = existing.firstOrNull { it.id == id } ?: throw NoSuchElementException("凭据不存在")
        require(!current.isLegacyUnsupported) { "旧版固定凭据不可更新远程身份" }
        val updated = current.copy(
            remoteIdentity = remoteIdentity,
            oauthBinding = oauthBinding
        )
        CredentialSourceValidator.requireValid(updated)
        writeSources(existing.map { if (it.id == id) updated else it })
        return updated
    }

    internal fun updateOAuthBinding(
        id: String,
        oauthBinding: OAuthCredentialBinding?
    ): CredentialSource {
        val existing = readSources()
        val current = existing.firstOrNull { it.id == id } ?: throw NoSuchElementException("凭据不存在")
        require(!current.isLegacyUnsupported) { "旧版固定凭据不可更新 OAuth 绑定" }
        val updated = current.copy(oauthBinding = oauthBinding)
        CredentialSourceValidator.requireValid(updated)
        writeSources(existing.map { if (it.id == id) updated else it })
        return updated
    }

    fun update(id: String, input: CredentialSourceInput): CredentialSource {
        val existing = readSources()
        val current = existing.firstOrNull { it.id == id } ?: throw NoSuchElementException("凭据不存在")
        require(!current.isLegacyUnsupported) { "旧版固定凭据不可编辑" }
        val normalized = input.normalized()
        CredentialSourceValidator.requireValid(normalized)
        require(current.realm == normalized.realm) { "服务标识不可修改" }
        val updated = current.copy(label = normalized.label)
        CredentialSourceValidator.requireValid(updated)
        writeSources(existing.map { if (it.id == id) updated else it })
        return updated
    }

    internal fun delete(id: String): Boolean {
        val existing = readSources()
        val retained = existing.filterNot { it.id == id }
        if (retained.size == existing.size) return false
        writeSources(retained)
        return true
    }

    private fun readSources(): List<CredentialSource> {
        val file = sourceFile
        if (!file.isFile) return emptyList()
        return runCatching {
            val entries = JSONObject(file.readText(StandardCharsets.UTF_8)).optJSONArray("sources") ?: JSONArray()
            List(entries.length()) { index -> parse(entries.getJSONObject(index)) }
                .filterNotNull()
        }.getOrDefault(emptyList())
    }

    private fun parse(json: JSONObject): CredentialSource? = runCatching {
        val rawType = json.getString("type")
        val allowedPublicKeys = when (rawType) {
            GenericAccountType -> setOf("account")
            "webdav" -> setOf("endpoint", "username")
            "account_password" -> setOf("username", "userId", "email", "phone")
            else -> return@runCatching null
        }
        val legacyPublicFields = json.optJSONObject("publicFields")?.let { fields ->
            buildMap {
                fields.keys().forEach { key ->
                    require(key in allowedPublicKeys) { "未知凭据字段" }
                    val value = fields.optString(key)
                    if (value.isNotBlank()) put(key, value)
                }
            }
        }.orEmpty()
        if (rawType == "webdav") {
            val endpoint = legacyPublicFields["endpoint"] ?: return@runCatching null
            if (!isValidLegacyEndpoint(endpoint)) return@runCatching null
        }
        val remoteIdentity = if (rawType == GenericAccountType &&
            json.has("remoteIdentity") &&
            !json.isNull("remoteIdentity")
        ) {
            parseRemoteIdentity(json.getJSONObject("remoteIdentity"))
        } else {
            null
        }
        val oauthBinding = if (rawType == GenericAccountType &&
            json.has("oauthBinding") &&
            !json.isNull("oauthBinding")
        ) {
            parseOAuthBinding(json.getJSONObject("oauthBinding"))
        } else {
            null
        }
        CredentialSource(
            id = json.getString("id"),
            label = json.getString("label"),
            realm = json.optString("realm").takeIf(String::isNotBlank),
            remoteIdentity = remoteIdentity,
            oauthBinding = oauthBinding,
            legacyType = rawType.takeIf { it != GenericAccountType },
            legacyPublicFields = legacyPublicFields
        ).takeIf { CredentialSourceValidator.validate(it).isEmpty() }
    }.getOrNull()

    private fun parseRemoteIdentity(json: JSONObject): VerifiedRemoteAccountIdentity {
        val allowedKeys = setOf(
            "remoteAccountId",
            "displayName",
            "avatarUrl",
            "verifiedAtEpochMillis",
            "verifiedByExtensionId",
            "verifiedByLoginMethodId"
        )
        require(json.keys().asSequence().all { it in allowedKeys }) { "未知远程账户身份字段" }
        return VerifiedRemoteAccountIdentity(
            remoteAccountId = json.getString("remoteAccountId"),
            displayName = if (json.has("displayName") && !json.isNull("displayName")) {
                json.getString("displayName")
            } else {
                null
            },
            avatarUrl = if (json.has("avatarUrl") && !json.isNull("avatarUrl")) {
                json.getString("avatarUrl")
            } else {
                null
            },
            verifiedAtEpochMillis = json.getLong("verifiedAtEpochMillis"),
            verifiedByExtensionId = json.getString("verifiedByExtensionId"),
            verifiedByLoginMethodId = json.getString("verifiedByLoginMethodId")
        )
    }

    private fun parseOAuthBinding(json: JSONObject): OAuthCredentialBinding {
        val allowedKeys = setOf(
            "contract",
            "refreshable",
            "issuedAtEpochMillis",
            "accessTokenExpiresAtEpochMillis",
            "secretGeneration",
            "healthState",
            "lastRefreshedAtEpochMillis"
        )
        require(json.keys().asSequence().all { it in allowedKeys }) { "未知 OAuth 绑定字段" }
        val contractJson = json.getJSONObject("contract")
        val allowedContractKeys = setOf(
            "providerExtensionId",
            "providerInstallationInstanceId",
            "loginMethodId",
            "realm",
            "tokenEndpoint",
            "clientId",
            "accessTokenField",
            "refreshTokenField",
            "accessTokenPath",
            "refreshTokenPath",
            "expiresInPath",
            "tokenTypePath",
            "acceptedTokenTypes",
            "extraTokenParams"
        )
        require(contractJson.keys().asSequence().all { it in allowedContractKeys }) { "未知 OAuth 契约快照字段" }
        val acceptedTypesArray = contractJson.getJSONArray("acceptedTokenTypes")
        val acceptedTypes = List(acceptedTypesArray.length()) { index ->
            acceptedTypesArray.getString(index)
        }
        val extraParams = contractJson.optJSONObject("extraTokenParams")?.let { paramsObj ->
            buildMap {
                paramsObj.keys().forEach { key ->
                    val paramVal = paramsObj.opt(key) as? String ?: error("extraTokenParams 值类型非法")
                    put(key, paramVal)
                }
            }
        }.orEmpty()
        val contract = OAuthRefreshContractSnapshot(
            providerExtensionId = contractJson.getString("providerExtensionId"),
            providerInstallationInstanceId = contractJson.getString("providerInstallationInstanceId"),
            loginMethodId = contractJson.getString("loginMethodId"),
            realm = contractJson.getString("realm"),
            tokenEndpoint = contractJson.getString("tokenEndpoint"),
            clientId = contractJson.getString("clientId"),
            accessTokenField = parseNamedSecretField(contractJson.getJSONObject("accessTokenField")),
            refreshTokenField = if (contractJson.has("refreshTokenField") && !contractJson.isNull("refreshTokenField")) {
                parseNamedSecretField(contractJson.getJSONObject("refreshTokenField"))
            } else {
                null
            },
            accessTokenPath = contractJson.getString("accessTokenPath"),
            refreshTokenPath = if (contractJson.has("refreshTokenPath") && !contractJson.isNull("refreshTokenPath")) {
                contractJson.getString("refreshTokenPath")
            } else {
                null
            },
            expiresInPath = contractJson.getString("expiresInPath"),
            tokenTypePath = contractJson.getString("tokenTypePath"),
            acceptedTokenTypes = acceptedTypes,
            extraTokenParams = extraParams
        )
        val healthState = OAuthRefreshHealthState.entries.firstOrNull {
            it.name == json.getString("healthState")
        } ?: error("未知 OAuth 健康状态")
        return OAuthCredentialBinding(
            contract = contract,
            refreshable = json.getBoolean("refreshable"),
            issuedAtEpochMillis = json.getLong("issuedAtEpochMillis"),
            accessTokenExpiresAtEpochMillis = if (json.has("accessTokenExpiresAtEpochMillis") &&
                !json.isNull("accessTokenExpiresAtEpochMillis")
            ) {
                json.getLong("accessTokenExpiresAtEpochMillis")
            } else {
                null
            },
            secretGeneration = json.getString("secretGeneration"),
            healthState = healthState,
            lastRefreshedAtEpochMillis = if (json.has("lastRefreshedAtEpochMillis") &&
                !json.isNull("lastRefreshedAtEpochMillis")
            ) {
                json.getLong("lastRefreshedAtEpochMillis")
            } else {
                null
            }
        )
    }

    private fun parseNamedSecretField(json: JSONObject): NamedSecretField {
        require(json.keys().asSequence().toSet() == setOf("id", "type")) { "具名字段快照格式非法" }
        val type = NamedSecretType.entries.firstOrNull { it.name == json.getString("type") }
            ?: error("未知具名字段类型")
        return NamedSecretField(
            id = json.getString("id"),
            type = type
        )
    }

    private fun serializeNamedSecretField(field: NamedSecretField): JSONObject =
        JSONObject()
            .put("id", field.id)
            .put("type", field.type.name)

    private fun writeSources(sources: List<CredentialSource>) {
        sources.forEach(CredentialSourceValidator::requireValid)
        sourceFile.parentFile?.mkdirs()
        val json = JSONObject().put("format", FormatVersion).put(
            "sources",
            JSONArray().apply {
                sources.forEach { source ->
                    put(JSONObject().apply {
                        put("id", source.id)
                        put("type", source.legacyType ?: GenericAccountType)
                        put("label", source.label)
                        source.realm?.let { put("realm", it) }
                        source.remoteIdentity?.let { identity ->
                            put("remoteIdentity", JSONObject().apply {
                                put("remoteAccountId", identity.remoteAccountId)
                                identity.displayName?.let { put("displayName", it) }
                                identity.avatarUrl?.let { put("avatarUrl", it) }
                                put("verifiedAtEpochMillis", identity.verifiedAtEpochMillis)
                                put("verifiedByExtensionId", identity.verifiedByExtensionId)
                                put("verifiedByLoginMethodId", identity.verifiedByLoginMethodId)
                            })
                        }
                        source.oauthBinding?.let { binding ->
                            put("oauthBinding", JSONObject().apply {
                                put("refreshable", binding.refreshable)
                                put("issuedAtEpochMillis", binding.issuedAtEpochMillis)
                                binding.accessTokenExpiresAtEpochMillis?.let {
                                    put("accessTokenExpiresAtEpochMillis", it)
                                }
                                put("secretGeneration", binding.secretGeneration)
                                put("healthState", binding.healthState.name)
                                binding.lastRefreshedAtEpochMillis?.let {
                                    put("lastRefreshedAtEpochMillis", it)
                                }
                                put("contract", JSONObject().apply {
                                    put("providerExtensionId", binding.contract.providerExtensionId)
                                    put("providerInstallationInstanceId", binding.contract.providerInstallationInstanceId)
                                    put("loginMethodId", binding.contract.loginMethodId)
                                    put("realm", binding.contract.realm)
                                    put("tokenEndpoint", binding.contract.tokenEndpoint)
                                    put("clientId", binding.contract.clientId)
                                    put("accessTokenField", serializeNamedSecretField(binding.contract.accessTokenField))
                                    binding.contract.refreshTokenField?.let {
                                        put("refreshTokenField", serializeNamedSecretField(it))
                                    }
                                    put("accessTokenPath", binding.contract.accessTokenPath)
                                    binding.contract.refreshTokenPath?.let { put("refreshTokenPath", it) }
                                    put("expiresInPath", binding.contract.expiresInPath)
                                    put("tokenTypePath", binding.contract.tokenTypePath)
                                    put("acceptedTokenTypes", JSONArray().apply {
                                        binding.contract.acceptedTokenTypes.forEach(::put)
                                    })
                                    put("extraTokenParams", JSONObject().apply {
                                        binding.contract.extraTokenParams.forEach { (k, v) -> put(k, v) }
                                    })
                                })
                            })
                        }
                        put("publicFields", JSONObject().apply {
                            source.legacyPublicFields.forEach { (field, value) -> put(field, value) }
                        })
                    })
                }
            }
        )
        val temporary = File(sourceFile.parentFile, "${sourceFile.name}.tmp")
        temporary.writeText(json.toString(), StandardCharsets.UTF_8)
        runCatching {
            Files.move(
                temporary.toPath(), sourceFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
            )
        }.getOrElse {
            Files.move(temporary.toPath(), sourceFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun generateUniqueId(existing: Set<String>): String {
        repeat(8) {
            val id = nextId()
            if (id !in existing) return id
        }
        error("无法生成唯一凭据 ID")
    }

    private val sourceFile: File get() = root.resolve("sources.json")

    companion object {
        private const val FormatVersion = 1
        private const val GenericAccountType = "generic_account"

        private fun isValidLegacyEndpoint(value: String): Boolean = runCatching {
            val uri = URI(value.trim())
            val scheme = uri.scheme?.lowercase()
            (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
        }.getOrDefault(false)

        fun from(context: Context): CredentialSourceStore =
            CredentialSourceStore(context.applicationContext.filesDir.resolve("credential-sources"))
    }
}
