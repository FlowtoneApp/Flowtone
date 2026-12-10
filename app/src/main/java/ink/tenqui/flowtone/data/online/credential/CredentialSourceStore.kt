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
        remoteIdentity: VerifiedRemoteAccountIdentity? = null
    ): CredentialSource {
        val normalized = input.normalized()
        CredentialSourceValidator.requireValid(normalized)
        val existing = readSources()
        require(existing.none { it.id == id }) { "凭据 ID 已存在" }
        return createInternal(
            id = id,
            normalized = normalized,
            remoteIdentity = remoteIdentity,
            existing = existing
        )
    }

    private fun createInternal(
        id: String,
        normalized: CredentialSourceInput,
        existing: List<CredentialSource>,
        remoteIdentity: VerifiedRemoteAccountIdentity? = null
    ): CredentialSource {
        val source = CredentialSource(
            id = id,
            label = normalized.label,
            realm = normalized.realm,
            remoteIdentity = remoteIdentity
        )
        CredentialSourceValidator.requireValid(source)
        writeSources(existing + source)
        return source
    }

    internal fun updateRemoteIdentity(
        id: String,
        remoteIdentity: VerifiedRemoteAccountIdentity
    ): CredentialSource {
        val existing = readSources()
        val current = existing.firstOrNull { it.id == id } ?: throw NoSuchElementException("凭据不存在")
        require(!current.isLegacyUnsupported) { "旧版固定凭据不可更新远程身份" }
        val updated = current.copy(remoteIdentity = remoteIdentity)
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
        CredentialSource(
            id = json.getString("id"),
            label = json.getString("label"),
            realm = json.optString("realm").takeIf(String::isNotBlank),
            remoteIdentity = remoteIdentity,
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
