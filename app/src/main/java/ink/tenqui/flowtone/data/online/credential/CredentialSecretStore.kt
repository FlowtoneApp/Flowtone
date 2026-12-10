package ink.tenqui.flowtone.data.online.credential

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

sealed interface CredentialSecretReadResult {
    data class Available(val plaintext: String) : CredentialSecretReadResult {
        override fun toString(): String = "Available([redacted])"
    }
    data object NotConfigured : CredentialSecretReadResult
    data class Unavailable(val reason: CredentialSecretFailure) : CredentialSecretReadResult
}

enum class CredentialSecretFailure {
    KeyUnavailable,
    InvalidEnvelope,
    AuthenticationFailed,
    StorageUnavailable,
    UnsupportedField,
    InvalidInput
}

class CredentialSecretStoreException(
    val reason: CredentialSecretFailure,
    cause: Throwable? = null
) : Exception("Credential Secret storage operation failed", cause)

/** Secret 密文只存于 noBackupFilesDir；账户具名字段统一落盘于 named-v1 子目录。 */
class CredentialSecretStore internal constructor(
    private val root: File,
    private val keyProvider: CredentialSecretKeyProvider = AndroidCredentialSecretKeyProvider()
) {
    private fun putFile(target: File, sourceId: String, aadField: String, plaintext: String) {
        if (plaintext.isEmpty()) throw CredentialSecretStoreException(CredentialSecretFailure.InvalidInput)
        val plaintextBytes = plaintext.toByteArray(StandardCharsets.UTF_8)
        putFileBytes(target, sourceId, aadField, plaintextBytes)
    }

    private fun putFileChars(target: File, sourceId: String, aadField: String, plaintextChars: CharArray) {
        if (plaintextChars.isEmpty()) throw CredentialSecretStoreException(CredentialSecretFailure.InvalidInput)
        val encodedBuffer = try {
            StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(plaintextChars))
        } catch (e: Exception) {
            throw CredentialSecretStoreException(CredentialSecretFailure.InvalidInput, e)
        }
        val plaintextBytes = ByteArray(encodedBuffer.remaining())
        encodedBuffer.get(plaintextBytes)
        if (encodedBuffer.hasArray()) {
            encodedBuffer.array().fill(0)
        }
        putFileBytes(target, sourceId, aadField, plaintextBytes)
    }

    private fun putFileBytes(target: File, sourceId: String, aadField: String, plaintextBytes: ByteArray) {
        if (plaintextBytes.isEmpty()) throw CredentialSecretStoreException(CredentialSecretFailure.InvalidInput)
        try {
            var cipher = Cipher.getInstance(Transformation)
            try {
                cipher.init(Cipher.ENCRYPT_MODE, keyProvider.getOrCreateKey())
            } catch (_: InvalidKeyException) {
                // 只在用户明确写入新值时轮换不可用 key；既有密文仍会以 Unavailable 表示。
                cipher = Cipher.getInstance(Transformation)
                cipher.init(Cipher.ENCRYPT_MODE, keyProvider.recreateKey())
            }
            val iv = cipher.iv ?: throw GeneralSecurityException()
            cipher.updateAAD(aad(sourceId, aadField))
            val ciphertext = cipher.doFinal(plaintextBytes)
            try {
                val encoded = encodeEnvelope(iv, ciphertext)
                target.parentFile?.let(::ensureDirectory)
                atomicWrite(target, encoded)
            } finally {
                ciphertext.fill(0)
            }
        } catch (e: CredentialSecretStoreException) {
            throw e
        } catch (e: Exception) {
            throw CredentialSecretStoreException(CredentialSecretFailure.StorageUnavailable, e)
        } finally {
            plaintextBytes.fill(0)
        }
    }

    internal data class SecretGenerationSwapToken(
        val sourceId: String,
        val previousPointerTarget: String?,
        val newGenerationName: String
    )

    private sealed interface ActiveDirectoryResolution {
        data class Resolved(
            val directory: File,
            val pointerTarget: String?
        ) : ActiveDirectoryResolution

        data object Corrupted : ActiveDirectoryResolution
    }

    private fun resolveActiveDirectory(sourceId: String): ActiveDirectoryResolution {
        validateSourceId(sourceId)
        val srcDir = sourceDirectory(sourceId)
        if (!srcDir.exists()) {
            return ActiveDirectoryResolution.Resolved(
                directory = File(srcDir, LegacyNamedDirectoryName),
                pointerTarget = null
            )
        }
        if (!srcDir.isDirectory) return ActiveDirectoryResolution.Corrupted
        val pointerFile = File(srcDir, ActiveGenerationPointerFileName)
        if (!pointerFile.exists()) {
            return ActiveDirectoryResolution.Resolved(
                directory = File(srcDir, LegacyNamedDirectoryName),
                pointerTarget = null
            )
        }
        if (!pointerFile.isFile || pointerFile.length() !in 1..128) {
            return ActiveDirectoryResolution.Corrupted
        }
        val targetName = runCatching {
            pointerFile.readText(StandardCharsets.UTF_8).trim()
        }.getOrNull() ?: return ActiveDirectoryResolution.Corrupted
        if (!GenerationDirectoryPattern.matches(targetName)) {
            return ActiveDirectoryResolution.Corrupted
        }
        val targetDir = File(srcDir, targetName)
        if (!targetDir.isDirectory) {
            return ActiveDirectoryResolution.Corrupted
        }
        return ActiveDirectoryResolution.Resolved(
            directory = targetDir,
            pointerTarget = targetName
        )
    }

    private fun requireActiveDirectory(sourceId: String): File =
        when (val resolution = resolveActiveDirectory(sourceId)) {
            is ActiveDirectoryResolution.Resolved -> resolution.directory
            ActiveDirectoryResolution.Corrupted ->
                throw CredentialSecretStoreException(CredentialSecretFailure.StorageUnavailable)
        }

    internal fun activeGenerationToken(sourceId: String): String? =
        when (val resolution = resolveActiveDirectory(sourceId)) {
            is ActiveDirectoryResolution.Resolved -> resolution.pointerTarget ?: InitialSecretGenerationToken
            ActiveDirectoryResolution.Corrupted -> null
        }

    internal fun namedFields(sourceId: String): List<NamedSecretStatus> {
        val directory = requireActiveDirectory(sourceId)
        return namedFieldsInDirectory(sourceId, directory)
    }

    private fun namedFieldsInDirectory(sourceId: String, directory: File): List<NamedSecretStatus> {
        if (!directory.exists()) return emptyList()
        if (!directory.isDirectory) {
            throw CredentialSecretStoreException(CredentialSecretFailure.StorageUnavailable)
        }
        val files = directory.listFiles()
            ?: throw CredentialSecretStoreException(CredentialSecretFailure.StorageUnavailable)
        return files.filter { it.isFile && it.name.endsWith(".secret") }.map { file ->
            val parts = file.name.removeSuffix(".secret").split("~")
            check(parts.size == 2) { "动态凭据元数据不可识别" }
            val field = NamedSecretField(
                parts[0],
                NamedSecretType.entries.firstOrNull { it.name == parts[1] }
                    ?: error("动态凭据类型不可识别")
            )
            val restricted = oauthGuardInDirectory(directory, field).exists()
            NamedSecretStatus(field, namedStateInDirectory(sourceId, directory, field), restricted)
        }.also { fields -> check(fields.map { it.field.id }.distinct().size == fields.size) }
    }

    internal fun putNamed(sourceId: String, field: NamedSecretField, plaintext: String) {
        val directory = requireActiveDirectory(sourceId)
        val existing = namedFieldsInDirectory(sourceId, directory)
        require(existing.none { it.field.id == field.id && it.field != field }) { "字段类型不可修改" }
        require(existing.size < 64 || existing.any { it.field == field }) { "动态字段数量超过上限" }
        putFile(namedFileInDirectory(directory, field), sourceId, namedAad(field), plaintext)
    }

    internal fun putNamed(sourceId: String, field: NamedSecretField, plaintextChars: CharArray) {
        val directory = requireActiveDirectory(sourceId)
        val existing = namedFieldsInDirectory(sourceId, directory)
        require(existing.none { it.field.id == field.id && it.field != field }) { "字段类型不可修改" }
        require(existing.size < 64 || existing.any { it.field == field }) { "动态字段数量超过上限" }
        putFileChars(namedFileInDirectory(directory, field), sourceId, namedAad(field), plaintextChars)
    }

    /**
     * 在独立暂存代际目录中完整准备新密文集合（保留无关具名字段、替换本次产出字段、移除本次未产出的可选输出字段），
     * 全部回读核验通过后通过单次原子指针切换激活新代际，不原地逐个覆盖在用密文文件。
     */
    internal fun stageAndActivateManagedSecrets(
        sourceId: String,
        managedOutputFields: Set<NamedSecretField>,
        newSecrets: Map<NamedSecretField, CharArray>
    ): SecretGenerationSwapToken {
        val active = when (val resolved = resolveActiveDirectory(sourceId)) {
            is ActiveDirectoryResolution.Resolved -> resolved
            ActiveDirectoryResolution.Corrupted ->
                throw CredentialSecretStoreException(CredentialSecretFailure.StorageUnavailable)
        }
        require(newSecrets.isNotEmpty()) { "更新凭据不能为空" }
        require(newSecrets.keys.all { it in managedOutputFields }) { "存在未声明的更新输出字段" }

        val managedById = managedOutputFields.associateBy { it.id }
        require(managedById.size == managedOutputFields.size) { "输出字段定义重复" }

        val existingStatuses = namedFieldsInDirectory(sourceId, active.directory)
        existingStatuses.forEach { existing ->
            val managedField = managedById[existing.field.id]
            if (managedField != null) {
                require(existing.field == managedField) { "字段类型冲突" }
                require(!existing.oauthRestricted) { "旧受限凭据字段需先删除后再更新" }
            }
        }
        val unrelatedStatuses = existingStatuses.filter { it.field.id !in managedById }
        require(unrelatedStatuses.size + newSecrets.size <= 64) { "动态字段数量超过上限" }

        val srcDir = sourceDirectory(sourceId)
        ensureDirectory(srcDir)
        val suffix = UUID.randomUUID().toString()
        val stageDir = File(srcDir, "stage-$suffix")
        val newGenerationName = "gen-$suffix"
        val newGenerationDir = File(srcDir, newGenerationName)

        try {
            ensureDirectory(stageDir)
            unrelatedStatuses.forEach { status ->
                val srcSecret = namedFileInDirectory(active.directory, status.field)
                val dstSecret = namedFileInDirectory(stageDir, status.field)
                if (srcSecret.isFile) {
                    Files.copy(srcSecret.toPath(), dstSecret.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                val srcOAuth = oauthGuardInDirectory(active.directory, status.field)
                if (srcOAuth.isFile) {
                    val dstOAuth = oauthGuardInDirectory(stageDir, status.field)
                    Files.copy(srcOAuth.toPath(), dstOAuth.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                if (status.state == CredentialSecretState.Configured) {
                    check(namedStateInDirectory(sourceId, stageDir, status.field) == CredentialSecretState.Configured) {
                        "无关字段复制校验失败"
                    }
                }
            }

            newSecrets.forEach { (field, chars) ->
                putFileChars(namedFileInDirectory(stageDir, field), sourceId, namedAad(field), chars)
                check(namedStateInDirectory(sourceId, stageDir, field) == CredentialSecretState.Configured) {
                    "更新字段保存校验失败"
                }
            }

            try {
                Files.move(stageDir.toPath(), newGenerationDir.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(stageDir.toPath(), newGenerationDir.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }

            val pointerFile = File(srcDir, ActiveGenerationPointerFileName)
            atomicWrite(pointerFile, newGenerationName.toByteArray(StandardCharsets.UTF_8))

            return SecretGenerationSwapToken(
                sourceId = sourceId,
                previousPointerTarget = active.pointerTarget,
                newGenerationName = newGenerationName
            )
        } catch (error: Throwable) {
            runCatching { deleteDirectoryContentsAndSelf(stageDir) }
            runCatching { deleteDirectoryContentsAndSelf(newGenerationDir) }
            if (error is CredentialSecretStoreException || error is IllegalArgumentException) {
                throw error
            }
            throw CredentialSecretStoreException(CredentialSecretFailure.StorageUnavailable, error)
        }
    }

    internal fun rollbackGenerationSwap(token: SecretGenerationSwapToken) {
        validateSourceId(token.sourceId)
        val srcDir = sourceDirectory(token.sourceId)
        val pointerFile = File(srcDir, ActiveGenerationPointerFileName)
        try {
            if (token.previousPointerTarget == null) {
                Files.deleteIfExists(pointerFile.toPath())
                deleteTemporaryFiles(pointerFile)
            } else {
                atomicWrite(pointerFile, token.previousPointerTarget.toByteArray(StandardCharsets.UTF_8))
            }
        } finally {
            runCatching { deleteDirectoryContentsAndSelf(File(srcDir, token.newGenerationName)) }
        }
    }

    internal fun finalizeGenerationSwap(token: SecretGenerationSwapToken) {
        recoverInactiveArtifacts(token.sourceId)
    }

    /**
     * 清理异常退出后可能遗留的未提交 stage-* 目录、临时文件及已退役的旧代际目录。
     * 若当前指针完好，活动代际数据保持 100% 原样；若指针已损坏，不冒然删除任何目录并保持 Unavailable 状态。
     */
    internal fun recoverInactiveArtifacts(sourceId: String) {
        val active = resolveActiveDirectory(sourceId) as? ActiveDirectoryResolution.Resolved ?: return
        val srcDir = sourceDirectory(sourceId)
        if (!srcDir.isDirectory) return
        val activeDirName = active.directory.name
        val pointerFile = File(srcDir, ActiveGenerationPointerFileName)
        runCatching { deleteTemporaryFiles(pointerFile) }
        srcDir.listFiles().orEmpty().forEach { child ->
            when {
                child.isDirectory && child.name.startsWith("stage-") ->
                    runCatching { deleteDirectoryContentsAndSelf(child) }
                child.isDirectory && child.name.startsWith("gen-") && child.name != activeDirName ->
                    runCatching { deleteDirectoryContentsAndSelf(child) }
                child.isDirectory && child.name == LegacyNamedDirectoryName && active.pointerTarget != null ->
                    runCatching { deleteDirectoryContentsAndSelf(child) }
            }
        }
    }

    /** 仅用于识别旧 Host OAuth 遗留的 .oauth 伴生标记，保持旧受限凭据默认拒绝使用并可由用户显式删除。 */
    internal fun isOAuthRestricted(sourceId: String, field: NamedSecretField): Boolean =
        when (val resolved = resolveActiveDirectory(sourceId)) {
            is ActiveDirectoryResolution.Resolved -> oauthGuardInDirectory(resolved.directory, field).exists()
            ActiveDirectoryResolution.Corrupted -> {
                val srcDir = sourceDirectory(sourceId)
                srcDir.isDirectory && srcDir.listFiles().orEmpty().any { child ->
                    child.isDirectory && oauthGuardInDirectory(child, field).exists()
                }
            }
        }

    internal fun namedState(sourceId: String, field: NamedSecretField): CredentialSecretState =
        when (val resolved = resolveActiveDirectory(sourceId)) {
            is ActiveDirectoryResolution.Resolved -> namedStateInDirectory(sourceId, resolved.directory, field)
            ActiveDirectoryResolution.Corrupted -> CredentialSecretState.Unavailable
        }

    private fun namedStateInDirectory(
        sourceId: String,
        directory: File,
        field: NamedSecretField
    ): CredentialSecretState {
        val file = namedFileInDirectory(directory, field)
        return try {
            if (directory.exists() && !directory.isDirectory) return CredentialSecretState.Unavailable
            if (!file.exists()) return CredentialSecretState.NotConfigured
            val restricted = oauthGuardInDirectory(directory, field).exists()
            val bytes = decrypt(file.readBytes(), sourceId, namedAad(field) + if (restricted) ":oauth" else "")
            bytes.fill(0)
            CredentialSecretState.Configured
        } catch (_: Exception) {
            CredentialSecretState.Unavailable
        }
    }

    internal fun readNamed(sourceId: String, field: NamedSecretField): CredentialSecretReadResult {
        val directory = when (val resolved = resolveActiveDirectory(sourceId)) {
            is ActiveDirectoryResolution.Resolved -> resolved.directory
            ActiveDirectoryResolution.Corrupted ->
                return CredentialSecretReadResult.Unavailable(CredentialSecretFailure.StorageUnavailable)
        }
        return try {
            val file = namedFileInDirectory(directory, field)
            if (directory.exists() && !directory.isDirectory) {
                return CredentialSecretReadResult.Unavailable(CredentialSecretFailure.StorageUnavailable)
            }
            if (!file.exists()) return CredentialSecretReadResult.NotConfigured
            val restricted = oauthGuardInDirectory(directory, field).exists()
            val bytes = decrypt(file.readBytes(), sourceId, namedAad(field) + if (restricted) ":oauth" else "")
            try {
                CredentialSecretReadResult.Available(String(bytes, StandardCharsets.UTF_8))
            } finally {
                bytes.fill(0)
            }
        } catch (e: SecretReadException) {
            CredentialSecretReadResult.Unavailable(e.reason)
        } catch (_: Exception) {
            CredentialSecretReadResult.Unavailable(CredentialSecretFailure.StorageUnavailable)
        }
    }

    internal fun deleteNamed(sourceId: String, field: NamedSecretField) {
        val directory = requireActiveDirectory(sourceId)
        val pointerExists = File(sourceDirectory(sourceId), ActiveGenerationPointerFileName).exists()
        val file = namedFileInDirectory(directory, field)
        try {
            Files.deleteIfExists(file.toPath())
            deleteTemporaryFiles(file)
            val guard = oauthGuardInDirectory(directory, field)
            Files.deleteIfExists(guard.toPath())
            deleteTemporaryFiles(guard)
            if (!pointerExists) {
                removeEmptyParent(directory)
                removeEmptyParent(sourceDirectory(sourceId))
            }
        } catch (e: Exception) {
            throw CredentialSecretStoreException(CredentialSecretFailure.StorageUnavailable, e)
        }
    }

    private fun namedFileInDirectory(directory: File, field: NamedSecretField): File =
        File(directory, field.id + "~" + field.type.name + ".secret")

    private fun oauthGuardInDirectory(directory: File, field: NamedSecretField): File =
        File(directory, field.id + "~" + field.type.name + ".oauth")

    private fun namedAad(field: NamedSecretField): String = "named-v1:" + field.id + ":" + field.type.name

    fun deleteAll(sourceId: String) {
        validateSourceId(sourceId)
        val directory = sourceDirectory(sourceId)
        if (!directory.exists()) return
        try {
            if (!directory.isDirectory) throw GeneralSecurityException()
            // 用户显式删除账户时，一并清理旧版本遗留的固定字段密文文件及多代际指针目录。
            LegacySecretFileNames.forEach { name ->
                val file = File(directory, "$name.secret")
                Files.deleteIfExists(file.toPath())
                deleteTemporaryFiles(file)
            }
            val pointerFile = File(directory, ActiveGenerationPointerFileName)
            Files.deleteIfExists(pointerFile.toPath())
            deleteTemporaryFiles(pointerFile)

            directory.listFiles().orEmpty().forEach { child ->
                when {
                    child.isDirectory && (
                        child.name == LegacyNamedDirectoryName ||
                            child.name.startsWith("gen-") ||
                            child.name.startsWith("stage-")
                        ) -> deleteDirectoryContentsAndSelf(child)
                    child.isFile && child.name.endsWith(".tmp") -> Files.deleteIfExists(child.toPath())
                }
            }
            val remaining = directory.listFiles() ?: throw GeneralSecurityException()
            if (remaining.isNotEmpty()) throw GeneralSecurityException()
            Files.deleteIfExists(directory.toPath())
        } catch (e: Exception) {
            throw CredentialSecretStoreException(CredentialSecretFailure.StorageUnavailable, e)
        }
    }

    private fun deleteDirectoryContentsAndSelf(dir: File) {
        if (!dir.exists()) return
        if (!dir.isDirectory) throw GeneralSecurityException()
        val entries = dir.listFiles() ?: throw GeneralSecurityException()
        entries.forEach { entry ->
            if (!entry.isFile || (
                    !entry.name.endsWith(".secret") &&
                        !entry.name.endsWith(".oauth") &&
                        !entry.name.endsWith(".tmp")
                    )
            ) {
                throw GeneralSecurityException()
            }
            Files.deleteIfExists(entry.toPath())
        }
        Files.deleteIfExists(dir.toPath())
    }

    private fun decrypt(envelopeBytes: ByteArray, sourceId: String, aadField: String): ByteArray {
        val envelope = try {
            decodeEnvelope(envelopeBytes)
        } catch (e: Exception) {
            throw SecretReadException(CredentialSecretFailure.InvalidEnvelope, e)
        }
        val key = try {
            keyProvider.getExistingKey()
        } catch (e: Exception) {
            throw SecretReadException(CredentialSecretFailure.KeyUnavailable, e)
        } ?: throw SecretReadException(CredentialSecretFailure.KeyUnavailable)
        return try {
            Cipher.getInstance(Transformation).run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TagBits, envelope.iv))
                updateAAD(aad(sourceId, aadField))
                doFinal(envelope.ciphertext)
            }
        } catch (e: AEADBadTagException) {
            throw SecretReadException(CredentialSecretFailure.AuthenticationFailed, e)
        } catch (e: Exception) {
            throw SecretReadException(CredentialSecretFailure.KeyUnavailable, e)
        }
    }

    private fun sourceDirectory(sourceId: String): File {
        val rootPath = root.canonicalFile
        val directory = File(root, sourceId).canonicalFile
        if (directory.parentFile != rootPath) {
            throw CredentialSecretStoreException(CredentialSecretFailure.UnsupportedField)
        }
        return directory
    }

    private fun validateSourceId(sourceId: String) {
        if (!SafeSourceId.matches(sourceId)) {
            throw CredentialSecretStoreException(CredentialSecretFailure.UnsupportedField)
        }
    }

    private fun ensureDirectory(directory: File) {
        if (!directory.exists() && !directory.mkdirs()) throw GeneralSecurityException()
        if (!directory.isDirectory) throw GeneralSecurityException()
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw GeneralSecurityException()
        val temporary = File(parent, "${target.name}.${UUID.randomUUID()}.tmp")
        try {
            temporary.writeBytes(bytes)
            try {
                Files.move(
                    temporary.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: Exception) {
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary.toPath())
            bytes.fill(0)
        }
    }

    private fun deleteTemporaryFiles(secretFile: File) {
        secretFile.parentFile?.listFiles { file ->
            file.name.startsWith("${secretFile.name}.") && file.name.endsWith(".tmp")
        }.orEmpty().forEach { Files.deleteIfExists(it.toPath()) }
    }

    private fun removeEmptyParent(directory: File?) {
        if (directory != null && directory.isDirectory && directory.list().isNullOrEmpty()) {
            Files.deleteIfExists(directory.toPath())
        }
    }

    private fun encodeEnvelope(iv: ByteArray, ciphertext: ByteArray): ByteArray {
        require(iv.size == IvLength && ciphertext.size >= TagBits / 8)
        return ByteArrayOutputStream(EnvelopeHeaderSize + iv.size + ciphertext.size).use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(Magic)
                output.writeInt(FormatVersion)
                output.writeInt(iv.size)
                output.writeInt(ciphertext.size)
                output.write(iv)
                output.write(ciphertext)
            }
            bytes.toByteArray()
        }
    }

    private fun decodeEnvelope(bytes: ByteArray): Envelope {
        if (bytes.size < EnvelopeHeaderSize + IvLength + TagBits / 8 || bytes.size > MaxEnvelopeBytes) {
            throw GeneralSecurityException()
        }
        val buffer = ByteBuffer.wrap(bytes)
        if (buffer.int != Magic || buffer.int != FormatVersion) throw GeneralSecurityException()
        val ivLength = buffer.int
        val ciphertextLength = buffer.int
        if (ivLength != IvLength || ciphertextLength < TagBits / 8 ||
            buffer.remaining() != ivLength + ciphertextLength
        ) {
            throw GeneralSecurityException()
        }
        val iv = ByteArray(ivLength).also(buffer::get)
        val ciphertext = ByteArray(ciphertextLength).also(buffer::get)
        return Envelope(iv, ciphertext)
    }

    private fun aad(sourceId: String, aadField: String): ByteArray {
        val sourceBytes = sourceId.toByteArray(StandardCharsets.UTF_8)
        val fieldBytes = aadField.toByteArray(StandardCharsets.UTF_8)
        val prefix = AadDomain.toByteArray(StandardCharsets.UTF_8)
        return ByteBuffer.allocate(12 + prefix.size + sourceBytes.size + fieldBytes.size)
            .putInt(prefix.size).put(prefix)
            .putInt(sourceBytes.size).put(sourceBytes)
            .putInt(fieldBytes.size).put(fieldBytes)
            .array()
    }

    private data class Envelope(val iv: ByteArray, val ciphertext: ByteArray)
    private class SecretReadException(val reason: CredentialSecretFailure, cause: Throwable? = null) : Exception(cause)

    companion object {
        internal const val KeyAlias = "flowtone.credential.secret.v1"
        private const val Transformation = "AES/GCM/NoPadding"
        private const val TagBits = 128
        private const val IvLength = 12
        private const val Magic = 0x46544353 // FTCS
        private const val FormatVersion = 1
        private const val EnvelopeHeaderSize = 16
        private const val MaxEnvelopeBytes = 32 * 1024 * 1024
        private const val AadDomain = "flowtone.credential.secret.v1"
        private const val LegacyNamedDirectoryName = "named-v1"
        internal const val InitialSecretGenerationToken = LegacyNamedDirectoryName
        private const val ActiveGenerationPointerFileName = "active-v2.ptr"
        private val GenerationDirectoryPattern = Regex("gen-[a-zA-Z0-9-]{8,64}")
        private val SafeSourceId = Regex("cs_[a-zA-Z0-9-]{8,128}")
        private val LegacySecretFileNames = listOf("password", "cookie")

        fun from(context: Context): CredentialSecretStore = CredentialSecretStore(
            context.applicationContext.noBackupFilesDir.resolve("credential-secrets")
        )
    }
}

internal interface CredentialSecretKeyProvider {
    fun getExistingKey(): SecretKey?
    fun getOrCreateKey(): SecretKey
    fun recreateKey(): SecretKey
}

private class AndroidCredentialSecretKeyProvider : CredentialSecretKeyProvider {
    override fun getExistingKey(): SecretKey? = loadStore().getKey(CredentialSecretStore.KeyAlias, null) as? SecretKey

    override fun getOrCreateKey(): SecretKey = synchronized(KeyCreationLock) {
        getExistingKey() ?: generateKey()
    }

    override fun recreateKey(): SecretKey = synchronized(KeyCreationLock) {
        loadStore().deleteEntry(CredentialSecretStore.KeyAlias)
        generateKey()
    }

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, AndroidKeyStore)
        generator.init(
            KeyGenParameterSpec.Builder(
                CredentialSecretStore.KeyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KeySizeBits)
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }

    private fun loadStore(): KeyStore = KeyStore.getInstance(AndroidKeyStore).apply { load(null) }

    companion object {
        private const val AndroidKeyStore = "AndroidKeyStore"
        private const val KeySizeBits = 256
        private val KeyCreationLock = Any()
    }
}
