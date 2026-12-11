package ink.tenqui.flowtone.data.online.browserlogin

import ink.tenqui.flowtone.data.online.credential.CredentialHttpHeaderRules
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginExecutionSpec
import ink.tenqui.flowtone.data.online.credential.LoginMethodOutputField
import ink.tenqui.flowtone.data.online.credential.NamedSecretField
import ink.tenqui.flowtone.data.online.credential.NamedSecretType
import ink.tenqui.flowtone.data.online.login.ManualLoginExecutor
import ink.tenqui.flowtone.data.online.login.SensitiveCharBuffer
import ink.tenqui.flowtone.data.online.login.StagedLoginSecrets

internal sealed interface BrowserCookieCaptureOutcome {
    data class Captured(
        val stagedSecrets: StagedLoginSecrets
    ) : BrowserCookieCaptureOutcome {
        override fun toString(): String = "Captured(fieldCount=${stagedSecrets.fieldCount})"
    }

    /** 必填 Cookie 尚未产生（例如用户尚未完成网页登录）；应保留当前网页会话供用户继续操作。 */
    data class MissingRequiredCookies(
        val userMessage: String
    ) : BrowserCookieCaptureOutcome

    /** 目标 Cookie 重复歧义或格式不符合输出字段安全规则。 */
    data class InvalidCapturedCookie(
        val userMessage: String
    ) : BrowserCookieCaptureOutcome
}

/**
 * 从当前登录任务专属 Profile 的 `CookieManager.getCookie(captureUrl)` 结果中受控提取声明凭据：
 * - 严格核对实际读取 URL 与契约 `captureUrl` 一致；
 * - 忽略所有未在 `cookieMappings` 中声明的无关 Cookie，绝不保存整串浏览器 Cookie；
 * - 拒绝同名目标 Cookie 重复出现的歧义情况；
 * - 支持将网页 Cookie 值按输出契约校验并映射为 [NamedSecretType.Cookie]、[NamedSecretType.Token] 或 [NamedSecretType.Opaque]；
 * - 原始 Cookie 字符缓冲在解析结束后立即清零。
 */
internal object BrowserCookieCredentialExtractor {
    const val MaxRawCookieHeaderChars = 65_536

    fun extract(
        outputs: List<LoginMethodOutputField>,
        execution: ExtensionLoginExecutionSpec.Browser,
        actualCaptureUrl: String,
        rawCookieHeader: String?
    ): BrowserCookieCaptureOutcome {
        if (outputs.isEmpty() || execution.cookieMappings.isEmpty()) {
            return BrowserCookieCaptureOutcome.InvalidCapturedCookie("网页登录输出契约配置无效。")
        }
        if (actualCaptureUrl != execution.captureUrl) {
            return BrowserCookieCaptureOutcome.InvalidCapturedCookie("凭据读取目标地址与登录契约不匹配，已拒绝提取。")
        }
        if (rawCookieHeader.isNullOrBlank()) {
            return BrowserCookieCaptureOutcome.MissingRequiredCookies(
                "尚未检测到所需的登录凭据，请先在网页中完成登录，再点击“完成登录”。"
            )
        }
        if (rawCookieHeader.length > MaxRawCookieHeaderChars) {
            return BrowserCookieCaptureOutcome.InvalidCapturedCookie("网页返回的 Cookie 数据超过安全长度上限。")
        }

        val raw = rawCookieHeader.toCharArray()
        val outputsById = outputs.associateBy { it.id }
        val mappingsByCookieName = execution.cookieMappings.associateBy { it.cookieName }
        val staged = LinkedHashMap<NamedSecretField, SensitiveCharBuffer>()
        var ownershipTransferred = false

        return try {
            for (ch in raw) {
                if (ch == '\r' || ch == '\n' || (ch.isISOControl() && ch != '\t')) {
                    return BrowserCookieCaptureOutcome.InvalidCapturedCookie("网页 Cookie 包含非法控制字符，已拒绝提取。")
                }
            }

            val seenTargetCookies = HashSet<String>()
            var cursor = 0
            val end = raw.size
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
                    if (eq > segStart && eq <= segEnd) {
                        val (nameStart, nameEnd) = trimHorizontalWhitespace(raw, segStart, eq)
                        if (nameStart < nameEnd) {
                            val cookieName = String(raw, nameStart, nameEnd - nameStart)
                            val targetMapping = mappingsByCookieName[cookieName]
                            if (targetMapping != null) {
                                if (!seenTargetCookies.add(cookieName)) {
                                    return BrowserCookieCaptureOutcome.InvalidCapturedCookie(
                                        "检测到重复的会话凭据项（$cookieName），存在歧义，请刷新网页重新登录。"
                                    )
                                }
                                val output = outputsById[targetMapping.outputFieldId]
                                    ?: return BrowserCookieCaptureOutcome.InvalidCapturedCookie("网页登录输出字段引用无效。")
                                if (eq < segEnd) {
                                    var (valStart, valEnd) = trimHorizontalWhitespace(raw, eq + 1, segEnd)
                                    if (valEnd - valStart >= 2 &&
                                        raw[valStart] == '"' &&
                                        raw[valEnd - 1] == '"'
                                    ) {
                                        valStart += 1
                                        valEnd -= 1
                                    }
                                    val valueLen = valEnd - valStart
                                    if (valueLen > 0) {
                                        if (valueLen > ManualLoginExecutor.MaxExtractedSecretChars) {
                                            return BrowserCookieCaptureOutcome.InvalidCapturedCookie(
                                                "提取到的登录凭据长度超出安全上限。"
                                            )
                                        }
                                        val formatValid = when (output.type) {
                                            NamedSecretType.Cookie ->
                                                CredentialHttpHeaderRules.isValidCookieValue(raw, valStart, valEnd)
                                            NamedSecretType.Token ->
                                                CredentialHttpHeaderRules.isValidAuthTokenSlice(raw, valStart, valEnd)
                                            NamedSecretType.Opaque ->
                                                (valStart until valEnd).none { idx -> raw[idx].isISOControl() }
                                        }
                                        if (!formatValid) {
                                            return BrowserCookieCaptureOutcome.InvalidCapturedCookie(
                                                "网页会话凭据（$cookieName）格式不符合目标凭据安全要求。"
                                            )
                                        }
                                        staged[output.field] = SensitiveCharBuffer.copyOf(raw, valStart, valEnd)
                                    }
                                }
                            }
                        }
                    }
                }
                if (semicolon >= end) break
                cursor = semicolon + 1
            }

            val missingRequired = outputs.any { it.required && it.field !in staged }
            if (missingRequired || staged.isEmpty()) {
                return BrowserCookieCaptureOutcome.MissingRequiredCookies(
                    "尚未获取登录所需的会话凭据，请确认已在网页中完成账号登录，随后再次点击“完成登录”。"
                )
            }

            val secrets = StagedLoginSecrets.fromOwnedBuffers(staged)
            ownershipTransferred = true
            BrowserCookieCaptureOutcome.Captured(secrets)
        } finally {
            raw.fill('\u0000')
            if (!ownershipTransferred) {
                staged.values.forEach(SensitiveCharBuffer::close)
                staged.clear()
            }
        }
    }

    private fun trimHorizontalWhitespace(chars: CharArray, from: Int, to: Int): Pair<Int, Int> {
        var s = from
        var e = to
        while (s < e && (chars[s] == ' ' || chars[s] == '\t')) s++
        while (e > s && (chars[e - 1] == ' ' || chars[e - 1] == '\t')) e--
        return s to e
    }
}
