package ink.tenqui.flowtone.data.online.login

import ink.tenqui.flowtone.data.online.credential.ExtensionLoginExecutionSpec
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodValidator
import ink.tenqui.flowtone.data.online.credential.LoginMethodOutputField
import ink.tenqui.flowtone.data.online.credential.ManualLoginInputDefinition
import ink.tenqui.flowtone.data.online.credential.ManualLoginInputMapping
import ink.tenqui.flowtone.data.online.credential.NamedSecretField
import ink.tenqui.flowtone.data.online.credential.NamedSecretType

internal sealed interface ManualLoginExecutionResult {
    data class Success(
        val secrets: StagedLoginSecrets
    ) : ManualLoginExecutionResult

    data class InvalidInput(
        val userMessage: String,
        val inputId: String? = null
    ) : ManualLoginExecutionResult
}

/**
 * 纯 Host 侧手动凭据解析执行器：
 * - 不启动 JavaScript Isolate，不发起网络请求；
 * - 严格按 outputs 契约提取并校验字段，未声明 Cookie 一律丢弃；
 * - 任何错误文本仅引用友好字段标题或声明的 Cookie 键名，绝不回显用户输入的敏感值。
 */
internal object ManualLoginExecutor {
    const val MaxRawInputChars = 16_384
    const val MaxExtractedSecretChars = 8_192

    fun execute(
        outputs: List<LoginMethodOutputField>,
        execution: ExtensionLoginExecutionSpec.Manual,
        rawInputs: Map<String, CharArray>
    ): ManualLoginExecutionResult {
        if (outputs.isEmpty() || execution.inputs.isEmpty()) {
            return ManualLoginExecutionResult.InvalidInput("登录方法契约无效")
        }
        val outputsById = outputs.associateBy { it.id }
        val staged = LinkedHashMap<NamedSecretField, SensitiveCharBuffer>()
        try {
            for (input in execution.inputs) {
                val raw = rawInputs[input.id] ?: EmptyChars
                if (raw.size > MaxRawInputChars) {
                    staged.values.forEach(SensitiveCharBuffer::close)
                    return ManualLoginExecutionResult.InvalidInput(
                        userMessage = "“${input.label}”输入内容超过长度限制",
                        inputId = input.id
                    )
                }
                val error = when (val mapping = input.mapping) {
                    is ManualLoginInputMapping.Direct -> extractDirectField(
                        input = input,
                        mapping = mapping,
                        raw = raw,
                        outputsById = outputsById,
                        staged = staged
                    )
                    is ManualLoginInputMapping.CookieHeader -> extractCookieHeaderFields(
                        input = input,
                        mapping = mapping,
                        raw = raw,
                        outputsById = outputsById,
                        staged = staged
                    )
                }
                if (error != null) {
                    staged.values.forEach(SensitiveCharBuffer::close)
                    return error
                }
            }

            val missingRequired = outputs.any { it.required && it.field !in staged }
            if (missingRequired || staged.isEmpty()) {
                staged.values.forEach(SensitiveCharBuffer::close)
                return ManualLoginExecutionResult.InvalidInput("请完整填写必需的凭据信息")
            }
            return ManualLoginExecutionResult.Success(StagedLoginSecrets.fromOwnedBuffers(staged))
        } catch (error: Throwable) {
            staged.values.forEach(SensitiveCharBuffer::close)
            throw error
        }
    }

    private fun extractDirectField(
        input: ManualLoginInputDefinition,
        mapping: ManualLoginInputMapping.Direct,
        raw: CharArray,
        outputsById: Map<String, LoginMethodOutputField>,
        staged: MutableMap<NamedSecretField, SensitiveCharBuffer>
    ): ManualLoginExecutionResult.InvalidInput? {
        val output = outputsById[mapping.outputFieldId]
            ?: return ManualLoginExecutionResult.InvalidInput("登录方法输出配置无效", input.id)
        val (start, end) = trimHorizontalWhitespace(raw, 0, raw.size)
        if (start >= end) {
            return if (output.required) {
                ManualLoginExecutionResult.InvalidInput("请填写“${input.label}”", input.id)
            } else {
                null
            }
        }
        val length = end - start
        if (length > MaxExtractedSecretChars) {
            return ManualLoginExecutionResult.InvalidInput("“${input.label}”内容超过长度限制", input.id)
        }
        when (output.type) {
            NamedSecretType.Cookie -> {
                for (i in start until end) {
                    if (!isRfcCookieOctet(raw[i])) {
                        return ManualLoginExecutionResult.InvalidInput(
                            userMessage = "“${input.label}”格式无效（不能包含空格、分号、引号或控制字符）",
                            inputId = input.id
                        )
                    }
                }
            }
            NamedSecretType.Token -> {
                if (!isValidBearerTokenSlice(raw, start, end)) {
                    return ManualLoginExecutionResult.InvalidInput(
                        userMessage = "“${input.label}”格式无效（请粘贴纯令牌内容，勿包含空格、换行或 Bearer 前缀）",
                        inputId = input.id
                    )
                }
            }
            NamedSecretType.Opaque -> {
                for (i in start until end) {
                    if (raw[i].isISOControl()) {
                        return ManualLoginExecutionResult.InvalidInput(
                            userMessage = "“${input.label}”不能包含控制字符或换行",
                            inputId = input.id
                        )
                    }
                }
            }
        }
        staged[output.field] = SensitiveCharBuffer.copyOf(raw, start, end)
        return null
    }

    private fun extractCookieHeaderFields(
        input: ManualLoginInputDefinition,
        mapping: ManualLoginInputMapping.CookieHeader,
        raw: CharArray,
        outputsById: Map<String, LoginMethodOutputField>,
        staged: MutableMap<NamedSecretField, SensitiveCharBuffer>
    ): ManualLoginExecutionResult.InvalidInput? {
        val targetsByCookieName = mapping.cookieMappings.associateBy { it.cookieName }
        val anyRequired = mapping.cookieMappings.any { outputsById[it.outputFieldId]?.required == true }
        for (c in raw) {
            if (c == '\r' || c == '\n' || c.isISOControl() && c != '\t') {
                return ManualLoginExecutionResult.InvalidInput(
                    userMessage = "“${input.label}”不能包含多行请求头或控制字符",
                    inputId = input.id
                )
            }
        }
        var (start, end) = trimHorizontalWhitespace(raw, 0, raw.size)
        if (start >= end) {
            return if (anyRequired) {
                ManualLoginExecutionResult.InvalidInput("请填写“${input.label}”", input.id)
            } else {
                null
            }
        }
        if (startsWithAsciiCookiePrefix(raw, start, end)) {
            val trimmedAfterPrefix = trimHorizontalWhitespace(raw, start + CookieHeaderPrefix.length, end)
            start = trimmedAfterPrefix.first
            end = trimmedAfterPrefix.second
            if (start >= end) {
                return ManualLoginExecutionResult.InvalidInput("“${input.label}”中没有有效的 Cookie 内容", input.id)
            }
        }

        val seenTargetCookies = HashSet<String>()
        var parsedPairs = 0
        var cursor = start
        while (cursor <= end) {
            var semicolon = cursor
            while (semicolon < end && raw[semicolon] != ';') {
                semicolon++
            }
            val (segStart, segEnd) = trimHorizontalWhitespace(raw, cursor, semicolon)
            if (segStart < segEnd) {
                var eq = segStart
                while (eq < segEnd && raw[eq] != '=') {
                    eq++
                }
                if (eq == segStart || eq >= segEnd) {
                    return ManualLoginExecutionResult.InvalidInput(
                        userMessage = "“${input.label}”格式无效，请粘贴形如 name=value; name2=value2 的 Cookie 字符串",
                        inputId = input.id
                    )
                }
                val (nameStart, nameEnd) = trimHorizontalWhitespace(raw, segStart, eq)
                if (nameStart >= nameEnd) {
                    return ManualLoginExecutionResult.InvalidInput(
                        userMessage = "“${input.label}”包含空的 Cookie 名称",
                        inputId = input.id
                    )
                }
                val cookieName = String(raw, nameStart, nameEnd - nameStart)
                if (!ExtensionLoginMethodValidator.RfcCookieName.matches(cookieName)) {
                    return ManualLoginExecutionResult.InvalidInput(
                        userMessage = "“${input.label}”包含非法的 Cookie 名称格式",
                        inputId = input.id
                    )
                }
                parsedPairs++

                val targetMapping = targetsByCookieName[cookieName]
                if (targetMapping != null) {
                    if (!seenTargetCookies.add(cookieName)) {
                        return ManualLoginExecutionResult.InvalidInput(
                            userMessage = "“${input.label}”中存在重复的登录凭据项，请仅保留唯一有效值",
                            inputId = input.id
                        )
                    }
                    val output = outputsById[targetMapping.outputFieldId]
                        ?: return ManualLoginExecutionResult.InvalidInput("登录方法输出配置无效", input.id)
                    if (output.type != NamedSecretType.Cookie) {
                        return ManualLoginExecutionResult.InvalidInput("登录方法输出字段类型不匹配", input.id)
                    }
                    var (valStart, valEnd) = trimHorizontalWhitespace(raw, eq + 1, segEnd)
                    if (valEnd - valStart >= 2 && raw[valStart] == '"' && raw[valEnd - 1] == '"') {
                        valStart += 1
                        valEnd -= 1
                    }
                    if (valStart >= valEnd) {
                        if (output.required) {
                            return ManualLoginExecutionResult.InvalidInput(
                                userMessage = "“${input.label}”中的必填凭据项不能为空",
                                inputId = input.id
                            )
                        }
                    } else {
                        if (valEnd - valStart > MaxExtractedSecretChars) {
                            return ManualLoginExecutionResult.InvalidInput(
                                userMessage = "“${input.label}”中的凭据项超过长度限制",
                                inputId = input.id
                            )
                        }
                        for (i in valStart until valEnd) {
                            if (!isRfcCookieOctet(raw[i])) {
                                return ManualLoginExecutionResult.InvalidInput(
                                    userMessage = "“${input.label}”中的凭据项包含非法字符",
                                    inputId = input.id
                                )
                            }
                        }
                        staged[output.field] = SensitiveCharBuffer.copyOf(raw, valStart, valEnd)
                    }
                }
            }
            if (semicolon >= end) break
            cursor = semicolon + 1
        }

        if (parsedPairs == 0) {
            return ManualLoginExecutionResult.InvalidInput(
                userMessage = "“${input.label}”中没有可解析的 Cookie 内容",
                inputId = input.id
            )
        }

        val missingCookieNames = mapping.cookieMappings.mapNotNull { cookieMapping ->
            val output = outputsById[cookieMapping.outputFieldId] ?: return@mapNotNull null
            if (output.required && output.field !in staged) cookieMapping.cookieName else null
        }
        if (missingCookieNames.isNotEmpty()) {
            return ManualLoginExecutionResult.InvalidInput(
                userMessage = "“${input.label}”中缺少必填的登录凭据项，请检查粘贴内容是否完整",
                inputId = input.id
            )
        }
        return null
    }

    private fun trimHorizontalWhitespace(chars: CharArray, from: Int, to: Int): Pair<Int, Int> {
        var s = from
        var e = to
        while (s < e && (chars[s] == ' ' || chars[s] == '\t')) s++
        while (e > s && (chars[e - 1] == ' ' || chars[e - 1] == '\t')) e--
        return s to e
    }

    private fun startsWithAsciiCookiePrefix(chars: CharArray, start: Int, end: Int): Boolean {
        if (end - start < CookieHeaderPrefix.length) return false
        for (i in CookieHeaderPrefix.indices) {
            if (chars[start + i].lowercaseChar() != CookieHeaderPrefix[i]) return false
        }
        return true
    }

    private fun isRfcCookieOctet(c: Char): Boolean {
        val code = c.code
        return code in 0x21..0x7E && c != '"' && c != ',' && c != ';' && c != '\\'
    }

    private fun isValidBearerTokenSlice(chars: CharArray, start: Int, end: Int): Boolean {
        if (start >= end) return false
        var paddingStarted = false
        for (i in start until end) {
            val c = chars[i]
            if (c == '=') {
                if (i == start) return false
                paddingStarted = true
            } else {
                if (paddingStarted) return false
                val ok = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
                    c == '.' || c == '_' || c == '~' || c == '+' || c == '/' || c == '-'
                if (!ok) return false
            }
        }
        return true
    }

    private const val CookieHeaderPrefix = "cookie:"
    private val EmptyChars = CharArray(0)
}
