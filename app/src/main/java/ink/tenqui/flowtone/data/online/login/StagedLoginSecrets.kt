package ink.tenqui.flowtone.data.online.login

import ink.tenqui.flowtone.data.online.credential.CommittedCredentialHeaders
import ink.tenqui.flowtone.data.online.credential.CredentialHttpHeaderAssembler
import ink.tenqui.flowtone.data.online.credential.CredentialResolutionError
import ink.tenqui.flowtone.data.online.credential.CredentialResolutionException
import ink.tenqui.flowtone.data.online.credential.LoginIdentityVerificationSpec
import ink.tenqui.flowtone.data.online.credential.LoginMethodOutputField
import ink.tenqui.flowtone.data.online.credential.NamedSecretField

/**
 * 可显式清零的内存敏感字符缓冲区。
 * 不实现 Serializable / Parcelable，toString 固定脱敏，避免意外写入 Bundle、日志或持久化 UI 状态。
 */
internal class SensitiveCharBuffer private constructor(
    private var buffer: CharArray?
) : AutoCloseable {
    private val lock = Any()

    val length: Int
        get() = synchronized(lock) { buffer?.size ?: 0 }

    val isClosed: Boolean
        get() = synchronized(lock) { buffer == null }

    fun <R> withChars(block: (CharArray) -> R): R = synchronized(lock) {
        val current = buffer ?: throw IllegalStateException("敏感缓冲区已释放")
        block(current)
    }

    override fun close() = synchronized(lock) {
        buffer?.fill('\u0000')
        buffer = null
    }

    override fun toString(): String = "SensitiveCharBuffer([redacted])"

    companion object {
        fun copyOf(source: CharArray, startIndex: Int = 0, endIndex: Int = source.size): SensitiveCharBuffer {
            require(startIndex in 0..endIndex && endIndex <= source.size) { "字符切片范围非法" }
            val copy = CharArray(endIndex - startIndex)
            source.copyInto(copy, destinationOffset = 0, startIndex = startIndex, endIndex = endIndex)
            return SensitiveCharBuffer(copy)
        }
    }
}

/**
 * 登录执行器产出的尚未落盘暂存凭据集合。
 * 仅供一次性账户提交消费，消费、取消或关闭后立即清零全部底层字符数组。
 */
internal class StagedLoginSecrets private constructor(
    initialEntries: Map<NamedSecretField, SensitiveCharBuffer>
) : AutoCloseable {
    private val lock = Any()
    private val entries = LinkedHashMap<NamedSecretField, SensitiveCharBuffer>(initialEntries)
    private var closed = false

    val fieldCount: Int
        get() = synchronized(lock) { if (closed) 0 else entries.size }

    val isClosed: Boolean
        get() = synchronized(lock) { closed }

    fun declaredFieldIds(): Set<String> = synchronized(lock) {
        if (closed) emptySet() else entries.keys.mapTo(linkedSetOf()) { it.id }
    }

    fun declaredFields(): Set<NamedSecretField> = synchronized(lock) {
        if (closed) emptySet() else entries.keys.toSet()
    }

    /**
     * 仅为当前登录方法明确声明的身份验证请求构建单次传输请求头。
     * 不暴露通用字段明文读取接口，且不消费暂存区，以便验证通过后提交落盘或在网络异常时重试。
     */
    fun commitVerificationHeaders(
        verification: LoginIdentityVerificationSpec,
        outputsById: Map<String, LoginMethodOutputField>,
        targetUrl: String
    ): CommittedCredentialHeaders = synchronized(lock) {
        if (closed || entries.isEmpty()) {
            throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_UNAVAILABLE)
        }
        if (targetUrl != verification.request.url) {
            throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_ORIGIN_DENIED)
        }
        val headerAssembler = CredentialHttpHeaderAssembler()
        for (injection in verification.request.injections) {
            val output = outputsById[injection.fieldId]
                ?: throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_SCHEME_UNSUPPORTED)
            val buffer = entries[output.field]
            if (buffer == null) {
                if (output.required) {
                    throw CredentialResolutionException(CredentialResolutionError.CREDENTIAL_MISSING)
                }
                continue
            }
            buffer.withChars { chars ->
                headerAssembler.add(
                    actualType = output.type,
                    injection = injection.injection,
                    cookieName = injection.cookieName,
                    scheme = injection.scheme,
                    secretChars = chars
                )
            }
        }
        headerAssembler.build(requireAtLeastOneHeader = true)
    }

    fun <R> consumeForPersistence(block: (Map<NamedSecretField, CharArray>) -> R): R {
        val snapshot = LinkedHashMap<NamedSecretField, CharArray>()
        synchronized(lock) {
            check(!closed && entries.isNotEmpty()) { "暂存凭据不可用或已提交" }
            closed = true
            try {
                entries.forEach { (field, sensitiveBuffer) ->
                    sensitiveBuffer.withChars { chars ->
                        snapshot[field] = chars.copyOf()
                    }
                }
            } finally {
                entries.values.forEach(SensitiveCharBuffer::close)
                entries.clear()
            }
        }
        return try {
            block(snapshot)
        } finally {
            snapshot.values.forEach { it.fill('\u0000') }
            snapshot.clear()
        }
    }

    override fun close() = synchronized(lock) {
        closed = true
        entries.values.forEach(SensitiveCharBuffer::close)
        entries.clear()
    }

    override fun toString(): String = "StagedLoginSecrets([redacted])"

    companion object {
        fun fromOwnedBuffers(buffers: Map<NamedSecretField, SensitiveCharBuffer>): StagedLoginSecrets {
            require(buffers.isNotEmpty()) { "暂存凭据不能为空" }
            return StagedLoginSecrets(buffers)
        }
    }
}
