package ink.tenqui.flowtone.ui.screens

import ink.tenqui.flowtone.data.online.credential.AccountAuthorizationSummary
import ink.tenqui.flowtone.data.online.credential.AccountExtensionAuthorization
import ink.tenqui.flowtone.data.online.credential.AccountExtensionAuthorizationState
import ink.tenqui.flowtone.data.online.credential.CredentialGrant
import ink.tenqui.flowtone.data.online.credential.CredentialGrantEvaluation
import ink.tenqui.flowtone.data.online.credential.CredentialGrantInvalidReason
import ink.tenqui.flowtone.data.online.credential.CredentialInjection
import ink.tenqui.flowtone.data.online.credential.CredentialRequestContractSnapshot
import ink.tenqui.flowtone.data.online.credential.CredentialRequestDefinition
import ink.tenqui.flowtone.data.online.credential.CredentialSource
import ink.tenqui.flowtone.data.online.credential.CredentialSourceMatch
import ink.tenqui.flowtone.data.online.credential.NamedCredentialRequestContract
import ink.tenqui.flowtone.data.online.credential.NamedCredentialRequestField
import ink.tenqui.flowtone.data.online.credential.NamedSecretType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialManagementPresentationTest {
    private val cookieRequest = CredentialRequestDefinition(
        id = "session",
        label = "账户会话",
        description = "用于读取用户喜欢状态",
        realm = "music.example.com",
        named = NamedCredentialRequestContract(
            origin = "https://music.example.com",
            fields = setOf(
                NamedCredentialRequestField("cookie.sid", NamedSecretType.Cookie, true, CredentialInjection.Cookie, "sid"),
                NamedCredentialRequestField("oauth.access_token", NamedSecretType.Token, false, CredentialInjection.Bearer)
            )
        )
    )

    private fun account(
        realm: String? = "music.example.com",
        legacyType: String? = null
    ) = CredentialSource(
        id = "cs_fixture123",
        label = "测试凭据",
        realm = realm,
        legacyType = legacyType
    )

    @Test
    fun listStatusAndHomeSubtitleUsePlatformAndSavedAccountSemanticsWithoutRawTechnicalIds() {
        val active = account()
        assertEquals("已保存账户", credentialSourceStatus(active))
        assertEquals("music.example.com", credentialSourceSummary(active))

        val homeItem = CredentialHomeAccountItem(
            source = active,
            platformName = "示例音乐平台 A",
            authorizationSummary = AccountAuthorizationSummary(
                credentialSourceId = active.id,
                extensions = listOf(
                    AccountExtensionAuthorization("ext.a", "扩展 A", null, AccountExtensionAuthorizationState.Authorized),
                    AccountExtensionAuthorization("ext.b", "扩展 B", null, AccountExtensionAuthorizationState.CredentialUnavailable)
                )
            )
        )
        val subtitle = credentialAccountHomeSubtitle(homeItem)
        assertEquals("示例音乐平台 A · 已保存账户 · 已授权 2 个扩展", subtitle)
        assertFalse(subtitle.contains("music.example.com"))
        assertFalse(subtitle.contains("cs_fixture123"))
        assertFalse(subtitle.contains("已登录"))
        assertFalse(subtitle.contains("已验证"))

        val legacyWebDav = account(realm = null, legacyType = "webdav")
        assertEquals("旧版固定凭据已停用，可打开后移除", credentialSourceStatus(legacyWebDav))
        assertTrue(credentialSourceSummary(legacyWebDav).contains("已停用"))
    }

    @Test
    fun candidateReasonsFollowNamedMatchAndNameMissingUnavailableOrRestrictedFields() {
        val active = account()
        assertTrue(
            candidateReason(
                active,
                cookieRequest,
                CredentialSourceMatch(true, true, false, missingRequiredFields = listOf("cookie.sid"))
            ).contains("cookie.sid")
        )
        assertTrue(
            candidateReason(
                active,
                cookieRequest,
                CredentialSourceMatch(true, true, false, unavailableRequiredFields = listOf("cookie.sid"))
            ).contains("不可用")
        )
        val restrictedReason = candidateReason(
            active,
            cookieRequest,
            CredentialSourceMatch(true, true, false, restrictedFields = listOf("oauth.access_token"))
        )
        assertTrue(restrictedReason.contains("oauth.access_token"))
        assertTrue(restrictedReason.contains("删除"))

        assertTrue(
            candidateReason(
                active,
                cookieRequest,
                CredentialSourceMatch(true, true, true, optionalIssues = listOf("oauth.access_token"))
            ).contains("可选字段未就绪")
        )
        assertTrue(
            candidateReason(active, cookieRequest, CredentialSourceMatch(true, true, true)).contains("可选择")
        )
        assertTrue(
            candidateReason(
                account(realm = "other.example.com"),
                cookieRequest,
                CredentialSourceMatch(false, false, false)
            ).contains("服务标识")
        )
        assertTrue(
            candidateReason(
                account(realm = null, legacyType = "account_password"),
                cookieRequest,
                CredentialSourceMatch(false, false, false)
            ).contains("旧版固定凭据")
        )
    }

    @Test
    fun grantStatusSeparatesAuthorizationFromReadinessAndInvalidity() {
        val grant = CredentialGrant(
            extensionId = "test.extension",
            extensionInstanceId = "instance-1",
            credentialRequestId = "session",
            credentialSourceId = "cs_fixture123",
            requestContract = requireNotNull(CredentialRequestContractSnapshot.from(cookieRequest)),
            createdAtEpochMillis = 1L
        )
        assertEquals("未授权", credentialGrantStatus(CredentialGrantEvaluation(null, false)))
        assertEquals(
            "已授权且可用",
            credentialGrantStatus(CredentialGrantEvaluation(grant, true, CredentialSourceMatch(true, true, true)))
        )
        assertEquals(
            "已授权，凭据当前不可用",
            credentialGrantStatus(CredentialGrantEvaluation(grant, true, CredentialSourceMatch(true, true, false)))
        )
        assertEquals(
            "请求范围已变化，需重新授权",
            credentialGrantStatus(CredentialGrantEvaluation(grant, false, invalidReason = CredentialGrantInvalidReason.RequestContractChanged))
        )
        assertEquals(
            "扩展已重新安装，需重新授权",
            credentialGrantStatus(CredentialGrantEvaluation(grant, false, invalidReason = CredentialGrantInvalidReason.ExtensionInstallationChanged))
        )
    }
}
