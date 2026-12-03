package ink.tenqui.flowtone.data.online.packageformat

import ink.tenqui.flowtone.data.online.capability.AtomicCapabilityId
import ink.tenqui.flowtone.data.online.capability.ExtensionRuntimeCapabilityPolicy
import ink.tenqui.flowtone.data.online.capability.SummaryCapabilityId
import ink.tenqui.flowtone.data.online.capability.SummaryCapabilityStatus
import ink.tenqui.flowtone.data.online.configuration.ConfigurationFieldType
import ink.tenqui.flowtone.data.online.configuration.ConfigurationValue
import ink.tenqui.flowtone.data.online.credential.CredentialFieldId
import ink.tenqui.flowtone.data.online.credential.CredentialIdentifierType
import ink.tenqui.flowtone.data.online.credential.CredentialType
import ink.tenqui.flowtone.data.online.permission.NetworkHostScope
import ink.tenqui.flowtone.data.online.permission.NetworkSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class ExtensionManifestV2ParserTest {
    @Test
    fun likedCollectionAndStateCheckAreIndependentOptionalV2Capabilities() {
        val legacy = ExtensionManifestParser.parseNormalized(v2Manifest())
        val likedOnly = ExtensionManifestParser.parseNormalized(
            v2Manifest(capabilities = listOf("user.liked.songs.list"))
        )
        val checkOnly = ExtensionManifestParser.parseNormalized(
            v2Manifest(capabilities = listOf("user.liked.songs.check"))
        )
        val writeOnly = ExtensionManifestParser.parseNormalized(
            v2Manifest(capabilities = listOf("user.liked.songs.write"))
        )

        assertTrue(AtomicCapabilityId.UserLikedSongsList !in legacy.canonicalCapabilities)
        assertEquals(setOf(AtomicCapabilityId.UserLikedSongsList), likedOnly.canonicalCapabilities.values)
        assertTrue(likedOnly.unknownAtomicCapabilityIds.isEmpty())
        assertTrue(ExtensionRuntimeCapabilityPolicy.requiresMusicProviderRuntime(likedOnly.canonicalCapabilities))
        assertEquals(setOf(AtomicCapabilityId.UserLikedSongsCheck), checkOnly.canonicalCapabilities.values)
        assertTrue(checkOnly.unknownAtomicCapabilityIds.isEmpty())
        assertTrue(ExtensionRuntimeCapabilityPolicy.requiresMusicProviderRuntime(checkOnly.canonicalCapabilities))
        assertEquals(setOf(AtomicCapabilityId.UserLikedSongsWrite), writeOnly.canonicalCapabilities.values)
        assertTrue(writeOnly.unknownAtomicCapabilityIds.isEmpty())
        assertTrue(ExtensionRuntimeCapabilityPolicy.requiresMusicProviderRuntime(writeOnly.canonicalCapabilities))
    }

    @Test
    fun v1IsRejectedWithDeprecatedFormatMessage() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            ExtensionManifestParser.parseNormalized(v1Manifest())
        }

        assertTrue(error.message.orEmpty().contains("已经废弃"))
    }

    @Test
    fun v2ParsesCanonicalCapabilitiesConfigurationCredentialsAndOrigins() {
        val descriptor = ExtensionManifestParser.parseNormalized(v2Manifest())

        assertEquals(2, descriptor.manifest.formatVersion)
        assertEquals(
            setOf(
                AtomicCapabilityId.SearchSongPage,
                AtomicCapabilityId.PlaybackResourceResolve,
                AtomicCapabilityId.PlaylistSongsRead
            ),
            descriptor.canonicalCapabilities.values
        )
        assertEquals(listOf("future.discovery.mode"), descriptor.unknownAtomicCapabilityIds)
        assertEquals(4, descriptor.configurationSchema.fields.size)
        assertEquals(ConfigurationFieldType.Url, descriptor.configurationSchema.fields[0].type)
        assertEquals(ConfigurationFieldType.Secret, descriptor.configurationSchema.fields[2].type)
        assertEquals(
            ConfigurationValue.StringValue("high"),
            descriptor.configurationSchema.fields[3].defaultValue
        )
        assertEquals(1, descriptor.configurationSchema.actions.size)
        assertEquals(CredentialType.WebDav, descriptor.credentialRequests.single().credentialType)
        assertEquals(3, descriptor.networkPermissions.size)
        assertTrue(descriptor.networkPermissions.any { it.security == NetworkSecurity.Insecure })
        assertTrue(descriptor.networkPermissions.any { it.hostScope == NetworkHostScope.SubdomainsOnly })
        assertNull(descriptor.manifest.sourceTypeLabel)
    }

    @Test
    fun sourceTypeLabelIsOptionalTrimmedDisplayMetadata() {
        val manifestWithoutLabel = ExtensionManifestParser.parseNormalized(v2Manifest()).manifest
        val manifestWithLabel = ExtensionManifestParser.parseNormalized(
            withSourceTypeLabel(v2Manifest(), "\" WebDAV \"")
        ).manifest

        assertNull(manifestWithoutLabel.sourceTypeLabel)
        assertEquals("WebDAV", manifestWithLabel.sourceTypeLabel)
        assertEquals(2, manifestWithLabel.formatVersion)
    }

    @Test
    fun sourceTypeLabelRejectsInvalidStrings() {
        val overlongLabel = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnop"
        listOf(
            "\"\"",
            "42",
            "\"$overlongLabel\"",
            "\"Web\\u0001DAV\""
        ).forEach { labelJson ->
            assertThrows(IllegalArgumentException::class.java) {
                ExtensionManifestParser.parseNormalized(
                    withSourceTypeLabel(v2Manifest(), labelJson)
                )
            }
        }
    }

    @Test
    fun unknownAtomicIdIsRetainedForDiagnosticsButGrantsNoKnownCapability() {
        val descriptor = ExtensionManifestParser.parseNormalized(
            v2Manifest(capabilities = listOf("future.unknown.capability"))
        )

        assertTrue(descriptor.canonicalCapabilities.values.isEmpty())
        assertEquals(listOf("future.unknown.capability"), descriptor.unknownAtomicCapabilityIds)
        val preview = ExtensionInstallPreviewBuilder.fromDescriptor(descriptor)
        assertTrue(preview.summaryCapabilities.all { it.status == SummaryCapabilityStatus.Unsupported })
    }

    @Test
    fun v2LegacyCapabilityIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            ExtensionManifestParser.parseNormalized(v2Manifest(capabilities = listOf("music_provider")))
        }
    }

    @Test
    fun secretDefaultIsRejectedThroughSharedSchemaValidator() {
        assertThrows(IllegalArgumentException::class.java) {
            ExtensionManifestParser.parseNormalized(
                v2Manifest(
                    fields = """
                        [{"id":"password","type":"secret","label":"密码","defaultValue":"bad"}]
                    """.trimIndent()
                )
            )
        }
    }

    @Test
    fun invalidChoiceAndDuplicateFieldIdAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            ExtensionManifestParser.parseNormalized(
                v2Manifest(
                    fields = """
                        [{"id":"quality","type":"choice","label":"品质","choices":[],"defaultValue":"x"}]
                    """.trimIndent()
                )
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExtensionManifestParser.parseNormalized(
                v2Manifest(
                    fields = """
                        [
                          {"id":"server","type":"text","label":"服务器"},
                          {"id":"server","type":"url","label":"地址"}
                        ]
                    """.trimIndent()
                )
            )
        }
    }

    @Test
    fun unknownCredentialTypeIsRejectedInsteadOfSilentlyIgnored() {
        assertThrows(IllegalArgumentException::class.java) {
            ExtensionManifestParser.parseNormalized(
                v2Manifest(
                    credentialRequests = """
                        [{"id":"future","type":"oauth2","label":"未来凭证","required":true}]
                    """.trimIndent()
                )
            )
        }
    }

    @Test
    fun accountPasswordParsesOnlyHostDefinedIdentifiers() {
        val descriptor = ExtensionManifestParser.parseNormalized(
            v2Manifest(
                credentialRequests = """
                    [{"id":"account","type":"account_password","label":"Account",
                      "identifiers":["username","email"]}]
                """.trimIndent()
            )
        )
        val request = descriptor.credentialRequests.single()

        assertEquals(CredentialType.AccountPassword, request.credentialType)
        assertEquals(
            listOf(CredentialIdentifierType.Username, CredentialIdentifierType.Email),
            request.identifiers
        )
        assertEquals(
            listOf(CredentialFieldId.Username, CredentialFieldId.Email, CredentialFieldId.Password),
            request.contract.fields.map { it.id }
        )
    }

    @Test
    fun accountPasswordRejectsMissingDuplicateAndUnknownIdentifiers() {
        listOf(
            """[{"id":"account","type":"account_password","label":"Account","identifiers":[]}]""",
            """[{"id":"account","type":"account_password","label":"Account","identifiers":["email","email"]}]""",
            """[{"id":"account","type":"account_password","label":"Account","identifiers":["login_name"]}]"""
        ).forEach { credentialRequests ->
            assertThrows(IllegalArgumentException::class.java) {
                ExtensionManifestParser.parseNormalized(v2Manifest(credentialRequests = credentialRequests))
            }
        }
    }

    @Test
    fun webDavRejectsManifestIdentifiers() {
        assertThrows(IllegalArgumentException::class.java) {
            ExtensionManifestParser.parseNormalized(
                v2Manifest(
                    credentialRequests = """
                        [{"id":"webdav","type":"webdav","label":"WebDAV",
                          "identifiers":["username"]}]
                    """.trimIndent()
                )
            )
        }
    }

    @Test
    fun genericAccountParsesCanonicalRealmAndHostOrderedFields() {
        val descriptor = ExtensionManifestParser.parseNormalized(
            v2Manifest(
                credentialRequests = """
                    [
                      {"id":"account","type":"generic_account","realm":" MUSIC.163.COM ",
                       "label":"网易云账户","fields":["cookie","account"]},
                      {"id":"cookie","type":"generic_account","realm":"soundcloud.com",
                       "label":"SoundCloud","fields":["cookie"]},
                      {"id":"all","type":"generic_account","realm":"example.com",
                       "label":"Example","fields":["account","password","cookie"]}
                    ]
                """.trimIndent()
            )
        )

        val account = descriptor.credentialRequests.first()
        assertEquals(CredentialType.GenericAccount, account.credentialType)
        assertEquals("music.163.com", account.realm)
        assertEquals(
            listOf(CredentialFieldId.Account, CredentialFieldId.Cookie),
            account.genericFieldIds
        )
        assertEquals(
            listOf(CredentialFieldId.Account, CredentialFieldId.Password, CredentialFieldId.Cookie),
            descriptor.credentialRequests.last().genericFieldIds
        )
    }

    @Test
    fun genericAccountRejectsMissingInvalidAndUnsupportedContractInputs() {
        listOf(
            """[{"id":"account","type":"generic_account","label":"Account","fields":["account"]}]""",
            """[{"id":"account","type":"generic_account","realm":" ","label":"Account","fields":["account"]}]""",
            """[{"id":"account","type":"generic_account","realm":"https://music.163.com","label":"Account","fields":["account"]}]""",
            """[{"id":"account","type":"generic_account","realm":"music.163.com/path","label":"Account","fields":["account"]}]""",
            """[{"id":"account","type":"generic_account","realm":"music.163.com","label":"Account"}]""",
            """[{"id":"account","type":"generic_account","realm":"music.163.com","label":"Account","fields":[]}]""",
            """[{"id":"account","type":"generic_account","realm":"music.163.com","label":"Account","fields":["account","account"]}]""",
            """[{"id":"account","type":"generic_account","realm":"music.163.com","label":"Account","fields":["login_name"]}]""",
            """[{"id":"account","type":"generic_account","realm":"music.163.com","label":"Account","fields":["username"]}]"""
        ).forEach { credentialRequests ->
            assertThrows(IllegalArgumentException::class.java) {
                ExtensionManifestParser.parseNormalized(v2Manifest(credentialRequests = credentialRequests))
            }
        }
    }

    @Test
    fun fixedCredentialTypesRejectGenericAccountProperties() {
        listOf(
            """[{"id":"webdav","type":"webdav","realm":"music.163.com","label":"WebDAV"}]""",
            """[{"id":"webdav","type":"webdav","label":"WebDAV","fields":["account"]}]""",
            """[{"id":"account","type":"account_password","realm":"music.163.com","label":"Account","identifiers":["username"]}]""",
            """[{"id":"account","type":"account_password","label":"Account","identifiers":["username"],"fields":["account"]}]"""
        ).forEach { credentialRequests ->
            assertThrows(IllegalArgumentException::class.java) {
                ExtensionManifestParser.parseNormalized(v2Manifest(credentialRequests = credentialRequests))
            }
        }
    }

    @Test
    fun v2RejectsLegacyNetworkHostsKey() {
        val manifest = v2Manifest().replace(
            "\"origins\":[",
            "\"hosts\":["
        )

        assertThrows(IllegalArgumentException::class.java) {
            ExtensionManifestParser.parseNormalized(manifest)
        }
    }

    @Test
    fun v2PreviewUsesCanonicalSummary() {
        val preview = ExtensionInstallPreviewBuilder.fromDescriptor(
            ExtensionManifestParser.parseNormalized(v2Manifest())
        )

        assertEquals(
            SummaryCapabilityStatus.Supported,
            preview.summaryCapabilities.single { it.id == SummaryCapabilityId.Playback }.status
        )
        assertTrue(preview.requiresConfiguration)
        assertEquals(listOf("WebDAV 地址", "用户名", "密码"),
            preview.configurationSummary.requiredFields.map { it.label })
    }

    @Test
    fun configurationSummaryIsHostBounded() {
        val descriptor = ExtensionManifestParser.parseNormalized(
            v2Manifest(
                fields = """
                    [
                      {"id":"one","type":"text","label":"一","required":true},
                      {"id":"two","type":"text","label":"二","required":true},
                      {"id":"three","type":"text","label":"三","required":true},
                      {"id":"four","type":"text","label":"四","required":true}
                    ]
                """.trimIndent()
            )
        )

        val summary = ExtensionInstallPreviewBuilder.fromDescriptor(descriptor).configurationSummary

        assertEquals(listOf("一", "二", "三"), summary.requiredFields.map { it.label })
        assertEquals(1, summary.omittedFieldCount)
    }

    @Test
    fun legacyCredentialAcquisitionDeclarationIsRejectedInsteadOfSilentlyAccepted() {
        val populated = """[{"methodId":"login","type":"authorization_code_pkce","realm":"example.com","label":"Login","description":"Access account","providerProfile":"example","outputs":[{"fieldId":"oauth.access_token","type":"token","required":true}],"scopes":["read"]}]"""
        for (valueJson in listOf("[]", populated, "null")) {
            val manifest = v2Manifest().replace(
                "\"iconColor\": \"#445566\"",
                "\"credentialAcquisition\": $valueJson,\n              \"iconColor\": \"#445566\""
            )
            assertThrows(IllegalArgumentException::class.java) {
                ExtensionManifestParser.parseNormalized(manifest)
            }
        }
    }

    private fun withSourceTypeLabel(manifest: String, valueJson: String): String =
        manifest.replace(
            "\"iconColor\": \"#445566\"",
            "\"sourceTypeLabel\": $valueJson,\n              \"iconColor\": \"#445566\""
        )

    private fun v1Manifest() = """
        {
          "formatVersion": 1,
          "id": "example.v1",
          "name": "V1 Example",
          "version": "1.0",
          "author": "Test",
          "entry": "main.js",
          "capabilities": ["search.song.page"],
          "permissions": {"network":{"hosts":["example.com"]}}
        }
    """.trimIndent()

    private fun v2Manifest(
        capabilities: List<String> = listOf(
            "search.song.page",
            "playback.resource.resolve",
            "playlist.songs.read",
            "future.discovery.mode"
        ),
        fields: String = """
            [
              {"id":"server","type":"url","label":"WebDAV 地址","required":true},
              {"id":"username","type":"text","label":"用户名","required":true},
              {"id":"password","type":"secret","label":"密码","required":true},
              {"id":"quality","type":"choice","label":"品质","defaultValue":"high",
               "choices":[{"value":"high","label":"高品质"},{"value":"lossless","label":"无损"}]}
            ]
        """.trimIndent(),
        credentialRequests: String = """
            [{"id":"webdav","type":"webdav","label":"WebDAV 凭证","required":false}]
        """.trimIndent()
    ): String {
        val capabilityJson = capabilities.joinToString(",") { "\"$it\"" }
        return """
            {
              "formatVersion": 2,
              "id": "example.v2",
              "name": "V2 Example",
              "version": "2.0",
              "author": "Test",
              "description": "Example extension",
              "entry": "main.js",
              "capabilities": [$capabilityJson],
              "configuration": {
                "fields": $fields,
                "actions": [{"id":"testConnection","label":"测试连接","requiresValidConfig":true}]
              },
              "credentialRequests": $credentialRequests,
              "permissions": {"network":{"origins":[
                "https://api.example.com",
                "https://*.example.com:8443",
                "http://192.168.1.20:8080"
              ]}},
              "musicSources": ["music.example.com"],
              "color": "#112233",
              "icon": "assets/icon.svg",
              "iconColor": "#445566"
            }
        """.trimIndent()
    }
}
