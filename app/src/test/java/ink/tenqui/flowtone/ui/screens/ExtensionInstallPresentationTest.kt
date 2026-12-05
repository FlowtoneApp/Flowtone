package ink.tenqui.flowtone.ui.screens

import ink.tenqui.flowtone.data.online.packageformat.ExtensionInstallPreview
import ink.tenqui.flowtone.data.online.packageformat.ExtensionInstallPreviewBuilder
import ink.tenqui.flowtone.data.online.packageformat.ExtensionManifestParser
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageSnapshotHandle
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionInstallPresentationTest {
    @Test
    fun openDocumentInspectionProducesPendingPreview() = runBlocking {
        val expected = preview(version = "1")

        val result = inspectReplacingExtensionPreview(
            current = null,
            discard = {},
            inspect = { expected }
        )

        assertSame(expected, result.getOrThrow())
    }

    @Test
    fun inspectionFailureProducesNoPendingPreview() = runBlocking {
        val result = inspectReplacingExtensionPreview(
            current = null,
            discard = {},
            inspect = { error("broken package") }
        )

        assertTrue(result.isFailure)
        assertNull(result.getOrNull())
    }

    @Test
    fun cancelDiscardsPendingSnapshot() {
        val preview = preview(version = "1")
        var discarded: ExtensionPackageSnapshotHandle? = null

        discardExtensionPreview(preview) { discarded = it }

        assertEquals(preview.snapshotHandle, discarded)
    }

    @Test
    fun replacingPendingPreviewDiscardsPreviousBeforeInspectingNext() = runBlocking {
        val first = preview(version = "1")
        val second = preview(version = "2")
        val events = mutableListOf<String>()

        val result = inspectReplacingExtensionPreview(
            current = first,
            discard = { events += "discard:${it.token}" },
            inspect = {
                events += "inspect"
                second
            }
        )

        assertSame(second, result.getOrThrow())
        assertEquals(
            listOf("discard:${first.snapshotHandle?.token}", "inspect"),
            events
        )
    }

    @Test
    fun confirmConsumesOnlyPreviewSnapshotHandle() = runBlocking {
        val preview = preview(version = "1")
        var consumed: ExtensionPackageSnapshotHandle? = null
        val directory = Files.createTempDirectory("extension-confirm-test").toFile()
        try {
            val result = confirmExtensionPreview(preview) { handle ->
                consumed = handle
                InstalledExtension(preview.incoming, directory, runtimeAvailable = true)
            }

            assertTrue(result.isSuccess)
            assertEquals(preview.snapshotHandle, consumed)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun failedSnapshotInstallReturnsFailureForCallerToClearPendingState() = runBlocking {
        val result = confirmExtensionPreview(preview(version = "1")) {
            error("安装预览已失效，请重新选择扩展包。")
        }

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("已失效"))
    }

    @Test
    fun updatePresentationUsesUpdateTitleVersionTransitionAndHidesEmptyDiff() {
        val existing = descriptor(version = "1")
        val incoming = descriptor(version = "2")
        val preview = ExtensionInstallPreviewBuilder.fromDescriptor(
            incoming = incoming,
            existingInstallation = existing,
            snapshotHandle = handle("update")
        )

        val presentation = extensionInstallOverlayPresentation(preview)

        assertEquals("更新扩展？", presentation.title)
        assertEquals("更新", presentation.actionLabel)
        assertEquals("1 → 2", presentation.versionLine)
        assertFalse(presentation.hasUpdateChanges)
        assertTrue(shouldShowExtensionUpdateChanges(preview, presentation))
        assertEquals(ExtensionUpdateNoChangesLabel, "无权限变化")
    }

    @Test
    fun updateDiffUsesHostLabelsAndSeparatesAddedRemovedAndDowngrade() {
        val existing = descriptor(
            version = "1",
            capabilities = listOf("search.song.page", "playback.resource.resolve"),
            origins = listOf("https://old.example.com", "https://example.com"),
            credentialRequests = namedCredential("legacyCredential", "旧账户凭据", realm = "old.example.com", origin = "https://old.example.com"),
            fields = requiredField("legacyServer", "旧服务器地址")
        )
        val incoming = descriptor(
            version = "2",
            capabilities = listOf("search.album.page", "playback.resource.resolve"),
            origins = listOf("https://new.example.com", "http://example.com"),
            credentialRequests = namedCredential("newCredential", "新账户凭据", realm = "new.example.com", origin = "https://new.example.com"),
            fields = requiredField("newServer", "新服务器地址")
        )
        val presentation = extensionInstallOverlayPresentation(
            ExtensionInstallPreviewBuilder.fromDescriptor(incoming, existing, handle("diff"))
        )

        assertEquals(listOf("搜索专辑"), presentation.added.capabilities)
        assertEquals(listOf("搜索歌曲"), presentation.removed.capabilities)
        assertEquals(listOf("https://new.example.com"), presentation.added.networkPermissions)
        assertEquals(listOf("https://old.example.com"), presentation.removed.networkPermissions)
        assertTrue(presentation.added.credentialRequests.single().startsWith("新账户凭据 · 服务：new.example.com"))
        assertTrue(presentation.removed.credentialRequests.single().startsWith("旧账户凭据 · 服务：old.example.com"))
        assertEquals(listOf("运行必须：新服务器地址"), presentation.added.configurationFields)
        assertEquals(listOf("旧服务器地址"), presentation.removed.configurationFields)
        assertEquals(1, presentation.securityDowngrades.size)
        assertEquals("https://example.com", presentation.securityDowngrades.single().previousOrigin)
        assertEquals("http://example.com", presentation.securityDowngrades.single().incomingOrigin)
        assertTrue(presentation.hasInsecureNetworkPermissions)
        assertTrue(presentation.hasUpdateChanges)
        assertTrue(
            shouldShowExtensionUpdateChanges(
                ExtensionInstallPreviewBuilder.fromDescriptor(incoming, existing, handle("visible")),
                presentation
            )
        )
    }

    @Test
    fun firstInstallNeverShowsUpdateChanges() {
        val preview = preview(version = "1")

        assertFalse(
            shouldShowExtensionUpdateChanges(
                preview,
                extensionInstallOverlayPresentation(preview)
            )
        )
    }

    @Test
    fun requiredConfigurationSummaryIsBoundedAndHttpIsMarkedInsecure() {
        val preview = ExtensionInstallPreviewBuilder.fromDescriptor(
            incoming = descriptor(
                version = "1",
                origins = listOf("http://example.com"),
                fields = listOf("一", "二", "三", "四").mapIndexed { index, label ->
                    "{\"id\":\"field$index\",\"type\":\"text\",\"label\":\"$label\",\"required\":true}"
                }.joinToString(prefix = "[", postfix = "]")
            ),
            snapshotHandle = handle("http")
        )

        val presentation = extensionInstallOverlayPresentation(preview)

        assertEquals("运行必须：一、二、三 等 4 项", presentation.configurationSummary)
        assertTrue(presentation.hasInsecureNetworkPermissions)
        assertEquals(4, extensionInstallConfigurationFields(preview).size)
    }

    @Test
    fun firstInstallPresentsCompleteCredentialContractWithoutGrantingIt() {
        val preview = ExtensionInstallPreviewBuilder.fromDescriptor(
            incoming = descriptor(
                version = "1",
                credentialRequests = """
                    [{
                      "id":"cookie",
                      "type":"generic_account",
                      "label":"站点会话",
                      "realm":"example.com",
                      "description":"访问个人歌单",
                      "origin":"https://api.example.com",
                      "namedFields":[
                        {"id":"cookie.sid","type":"cookie","required":true,"injection":"cookie","cookieName":"sid"},
                        {"id":"oauth.token","type":"token","required":false,"injection":"bearer"}
                      ]
                    }]
                """.trimIndent()
            ),
            snapshotHandle = handle("credentials")
        )
        val view = preview.credentialRequests.map(::extensionCredentialRequestPresentation).single()

        assertEquals("站点会话", view.label)
        assertEquals("example.com", view.realm)
        assertEquals("访问个人歌单", view.description)
        assertTrue(view.fields.any { it.contains("https://api.example.com") })
        assertTrue(view.fields.any { it.contains("cookie.sid") && it.contains("Cookie (sid)") })
        assertTrue(view.fields.any { it.contains("oauth.token") && it.contains("Bearer") })
        assertFalse(extensionInstallOverlayPresentation(preview).hasUpdateChanges)
    }

    @Test
    fun noCredentialRequestProducesNoCredentialSectionData() {
        assertTrue(preview("1").credentialRequests.map(::extensionCredentialRequestPresentation).isEmpty())
    }

    @Test
    fun changedCredentialContractShowsBothActualScopes() {
        val old = descriptor(
            version = "1",
            credentialRequests = """[{"id":"session","type":"generic_account","label":"账户","realm":"example.com","description":"用途","origin":"https://api.example.com","namedFields":[{"id":"cookie.sid","type":"cookie","required":true,"injection":"cookie","cookieName":"sid"}]}]"""
        )
        val incoming = descriptor(
            version = "2",
            credentialRequests = """[{"id":"session","type":"generic_account","label":"账户","realm":"service.example.com","description":"用途","origin":"https://service.example.com","namedFields":[{"id":"cookie.sid","type":"cookie","required":true,"injection":"cookie","cookieName":"sid"},{"id":"oauth.token","type":"token","required":false,"injection":"bearer"}]}]"""
        )
        val presentation = extensionInstallOverlayPresentation(
            ExtensionInstallPreviewBuilder.fromDescriptor(incoming, old, handle("changed"))
        )

        assertTrue(presentation.hasUpdateChanges)
        assertEquals(1, presentation.changedCredentialRequests.size)
        assertTrue(presentation.changedCredentialRequests.single().previous.contains("服务：example.com"))
        assertTrue(presentation.changedCredentialRequests.single().incoming.contains("服务：service.example.com"))
        assertTrue(presentation.changedCredentialRequests.single().incoming.contains("oauth.token"))
    }

    @Test
    fun longIdentityAndMissingDescriptionRemainInPresentation() {
        val name = "很长的扩展名称".repeat(12)
        val preview = ExtensionInstallPreviewBuilder.fromDescriptor(
            incoming = descriptor(version = "2026.10.09", name = name, description = ""),
            snapshotHandle = handle("identity")
        )
        val identity = extensionInstallIdentityPresentation(preview)

        assertEquals(name, identity.name)
        assertEquals("版本 2026.10.09", identity.versionLine)
        assertNull(identity.description)
    }

    @Test
    fun installActionDisablesWhileBusyOrWithoutSnapshot() {
        val preview = preview("1")
        assertTrue(extensionInstallActionPresentation(preview, installing = false).enabled)
        assertFalse(extensionInstallActionPresentation(preview, installing = true).enabled)
        assertEquals("正在处理…", extensionInstallActionPresentation(preview, installing = true).label)
        assertFalse(
            extensionInstallActionPresentation(
                ExtensionInstallPreviewBuilder.fromDescriptor(descriptor("1")), installing = false
            ).enabled
        )
    }

    private fun preview(version: String): ExtensionInstallPreview =
        ExtensionInstallPreviewBuilder.fromDescriptor(
            incoming = descriptor(version),
            snapshotHandle = handle(version)
        )

    private fun descriptor(
        version: String,
        name: String = "Example Extension",
        description: String = "Description",
        capabilities: List<String> = listOf("search.song.page", "playback.resource.resolve"),
        origins: List<String> = listOf("https://example.com"),
        credentialRequests: String = "[]",
        fields: String = "[]"
    ) = ExtensionManifestParser.parseNormalized(
        """
            {
              "formatVersion":2,
              "id":"example.extension",
              "name":"$name",
              "version":"$version",
              "author":"Flowtone",
              "description":"$description",
              "entry":"main.js",
              "capabilities":[${capabilities.joinToString(",") { "\"$it\"" }}],
              "configuration":{"fields":$fields,"actions":[]},
              "credentialRequests":$credentialRequests,
              "permissions":{"network":{"origins":[${origins.joinToString(",") { "\"$it\"" }}]}}
            }
        """.trimIndent()
    )

    private fun requiredField(id: String, label: String) =
        "[{\"id\":\"$id\",\"type\":\"url\",\"label\":\"$label\",\"required\":true}]"

    private fun namedCredential(id: String, label: String, realm: String, origin: String) =
        "[{\"id\":\"$id\",\"type\":\"generic_account\",\"realm\":\"$realm\",\"label\":\"$label\",\"description\":\"用途\",\"origin\":\"$origin\",\"namedFields\":[{\"id\":\"cookie.sid\",\"type\":\"cookie\",\"required\":true,\"injection\":\"cookie\",\"cookieName\":\"sid\"}],\"required\":false}]"

    private fun handle(seed: String) = ExtensionPackageSnapshotHandle(
        token = "00000000-0000-0000-0000-${seed.hashCode().toUInt().toString(16).padStart(12, '0').takeLast(12)}",
        sha256 = seed.padEnd(64, '0').take(64)
    )
}
