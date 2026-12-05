package ink.tenqui.flowtone.data.online.credential

import ink.tenqui.flowtone.data.online.ExtensionRequirementLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionCredentialRequestTest {
    @Test
    fun namedGenericAccountContractNormalizesRealmAndValidatesMappings() {
        val request = request(
            id = "session",
            realm = "music.163.com",
            required = true
        )

        assertTrue(CredentialRequestValidator.validate(listOf(request)).isEmpty())
        assertEquals("music.163.com", request.contract.realm)
        assertEquals(ExtensionRequirementLevel.RuntimeRequired, request.effectiveRequirement)
        assertEquals(CredentialRequestIdentity("session"), request.identity)
    }

    @Test
    fun duplicateRequestIdsAreRejected() {
        val requests = listOf(
            request(id = "account", label = "主账号"),
            request(id = "account", label = "备用账号")
        )

        assertTrue(CredentialRequestValidator.validate(requests).any { it.reason.contains("重复") })
    }

    @Test
    fun rejectsBlankDescriptionInvalidRealmInvalidOriginAndBrokenFieldMappings() {
        val blankDescription = request(id = "blankDesc", description = "  ")
        val invalidRealm = request(id = "badRealm", realm = "music.163.com/path")
        val invalidOrigin = request(
            id = "badOrigin",
            named = NamedCredentialRequestContract(
                origin = "http://music.163.com",
                fields = defaultFields()
            )
        )
        val duplicateBearer = request(
            id = "dupBearer",
            named = NamedCredentialRequestContract(
                origin = "https://music.163.com",
                fields = setOf(
                    NamedCredentialRequestField("oauth.one", NamedSecretType.Token, true, CredentialInjection.Bearer),
                    NamedCredentialRequestField("oauth.two", NamedSecretType.Token, false, CredentialInjection.Bearer)
                )
            )
        )
        val invalidCookie = request(
            id = "badCookie",
            named = NamedCredentialRequestContract(
                origin = "https://music.163.com",
                fields = setOf(
                    NamedCredentialRequestField("cookie.sid", NamedSecretType.Token, true, CredentialInjection.Cookie, "sid")
                )
            )
        )

        val violations = CredentialRequestValidator.validate(
            listOf(blankDescription, invalidRealm, invalidOrigin, duplicateBearer, invalidCookie)
        )

        assertTrue(violations.any { it.path == "credentialRequests[0].description" })
        assertTrue(violations.any { it.path == "credentialRequests[1].realm" })
        assertTrue(violations.any { it.path == "credentialRequests[2].origin" })
        assertTrue(violations.any { it.path == "credentialRequests[3].namedFields" })
        assertTrue(violations.any { it.path == "credentialRequests[4].namedFields" })
    }

    @Test
    fun credentialAtLeastOneGroupsValidateReferencesAndUniqueness() {
        val requests = listOf(request(id = "one"), request(id = "two"))
        assertTrue(
            CredentialRequestValidator.validate(
                requests,
                listOf(CredentialAtLeastOneGroup(listOf("one", "two")))
            ).isEmpty()
        )
        assertTrue(
            CredentialRequestValidator.validate(
                requests,
                listOf(CredentialAtLeastOneGroup(listOf("one", "missing")))
            ).any { it.path == "credentialAtLeastOne[0].requests[1]" }
        )
    }

    private fun defaultFields() = setOf(
        NamedCredentialRequestField("cookie.music_u", NamedSecretType.Cookie, true, CredentialInjection.Cookie, "MUSIC_U"),
        NamedCredentialRequestField("oauth.access_token", NamedSecretType.Token, false, CredentialInjection.Bearer)
    )

    private fun request(
        id: String,
        label: String = "Account",
        realm: String = "music.163.com",
        description: String = "访问用户歌单与喜欢状态",
        required: Boolean = false,
        named: NamedCredentialRequestContract = NamedCredentialRequestContract(
            origin = "https://music.163.com",
            fields = defaultFields()
        )
    ) = CredentialRequestDefinition(
        id = id,
        label = label,
        required = required,
        description = description,
        realm = realm,
        named = named
    )
}
