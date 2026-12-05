package ink.tenqui.flowtone.data.online.credential

import ink.tenqui.flowtone.data.online.packageformat.ExtensionManifestParser
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageInspector
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageInstaller
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionLoginMethodCatalogTest {
    @Test
    fun parsesValidLoginMethodsPureLoginExtensionsAndPreservesLegacyExtensionsWithoutLoginMethods() {
        val legacyManifest = """
            {
              "formatVersion": 2,
              "id": "legacy.music.ext",
              "name": "旧扩展",
              "version": "1.0",
              "author": "Dev",
              "entry": "main.js",
              "capabilities": ["artist.avatar.lookup"]
            }
        """.trimIndent()
        val legacyDescriptor = ExtensionManifestParser.parseNormalized(legacyManifest)
        assertTrue(legacyDescriptor.loginMethods.isEmpty())

        val pureLoginManifest = """
            {
              "formatVersion": 2,
              "id": "pure.login.ext",
              "name": "纯登录扩展",
              "version": "1.0",
              "author": "开发者甲",
              "entry": "main.js",
              "capabilities": [],
              "loginMethods": [
                {"id": "oauth", "realm": " MUSIC.EXAMPLE.COM ", "platformName": " 音乐平台 A ", "label": " OAuth 登录 "},
                {"id": "qr", "realm": "other.example.com", "platformName": "音乐平台 B", "label": "扫码登录"}
              ]
            }
        """.trimIndent()
        val pureLoginDescriptor = ExtensionManifestParser.parseNormalized(pureLoginManifest)
        assertTrue(pureLoginDescriptor.canonicalCapabilities.values.isEmpty())
        assertEquals(2, pureLoginDescriptor.loginMethods.size)
        assertEquals("music.example.com", pureLoginDescriptor.loginMethods[0].realm)
        assertEquals("音乐平台 A", pureLoginDescriptor.loginMethods[0].platformName)
        assertEquals("OAuth 登录", pureLoginDescriptor.loginMethods[0].label)
    }

    @Test
    fun rejectsEmptyExtensionAndMalformedOrUnapprovedLoginMethodDeclarations() {
        val neitherCapabilityNorLogin = """
            {
              "formatVersion": 2,
              "id": "empty.ext",
              "name": "空扩展",
              "version": "1.0",
              "author": "Dev",
              "entry": "main.js",
              "capabilities": []
            }
        """.trimIndent()
        assertThrows(IllegalArgumentException::class.java) {
            ExtensionManifestParser.parseNormalized(neitherCapabilityNorLogin)
        }

        val invalidLoginMethods = listOf(
            "null",
            """[{"id":"oauth","realm":"music.example.com","platformName":"平台","label":"登录","handler":"login"}]""",
            """[{"id":"oauth","realm":"music.example.com","platformName":"平台","label":"登录","protocol":"oauth2"}]""",
            """[{"id":"1bad","realm":"music.example.com","platformName":"平台","label":"登录"}]""",
            """[{"id":"dup","realm":"music.example.com","platformName":"平台","label":"一"},{"id":"dup","realm":"music.example.com","platformName":"平台","label":"二"}]""",
            """[{"id":"oauth","realm":"https://music.example.com","platformName":"平台","label":"登录"}]""",
            """[{"id":"oauth","realm":"music.example.com","platformName":"   ","label":"登录"}]""",
            """[{"id":"oauth","realm":"music.example.com","platformName":"平台","label":"   "}]""",
            """[{"id":"oauth","realm":"music.example.com","platformName":"平台\u0001","label":"登录"}]""",
            (0..ExtensionLoginMethodLimits.MaxMethods).joinToString(prefix = "[", postfix = "]") { idx ->
                """{"id":"m$idx","realm":"music.example.com","platformName":"平台","label":"方式 $idx"}"""
            }
        )
        invalidLoginMethods.forEach { loginJson ->
            val manifest = """
                {
                  "formatVersion": 2,
                  "id": "invalid.login.ext",
                  "name": "无效登录扩展",
                  "version": "1.0",
                  "author": "Dev",
                  "entry": "main.js",
                  "capabilities": ["artist.avatar.lookup"],
                  "loginMethods": $loginJson
                }
            """.trimIndent()
            assertThrows(loginJson, IllegalArgumentException::class.java) {
                ExtensionManifestParser.parseNormalized(manifest)
            }
        }
    }

    @Test
    fun aggregatesByRealmDisambiguatesCollidingLabelsAndHandlesDuplicateExtensionNames() {
        val extA = installed(
            id = "ext.alpha",
            name = "扩展 A",
            author = "开发者 A",
            methods = """
                [
                  {"id":"oauth","realm":"music.example.com","platformName":"平台 A","label":"OAuth 登录"},
                  {"id":"cookie","realm":"music.example.com","platformName":"平台 A","label":"Cookie 信息登录"}
                ]
            """.trimIndent()
        )
        val extB = installed(
            id = "ext.beta",
            name = "扩展 B",
            author = "开发者 B",
            methods = """
                [
                  {"id":"oauth","realm":"music.example.com","platformName":"平台 A","label":"OAuth 登录"}
                ]
            """.trimIndent()
        )

        val platforms = ExtensionLoginMethodCatalog.aggregatePlatforms(listOf(extB, extA))
        assertEquals(1, platforms.size)
        val platform = platforms.single()
        assertEquals("music.example.com", platform.realm)
        assertEquals("平台 A", platform.platformName)
        assertEquals(
            listOf("Cookie 信息登录", "OAuth 登录（扩展 A）", "OAuth 登录（扩展 B）"),
            platform.methods.map { it.displayTitle }
        )
        assertEquals(
            listOf("由 开发者 A 提供", "由 开发者 A 提供", "由 开发者 B 提供"),
            platform.methods.map { it.providerSubtitle }
        )
        assertTrue(platform.methods.none { it.executionAvailable })

        // 若扩展名称也重复，继续通过开发者名称或唯一扩展 ID 保证可区分。
        val dupNameDiffAuthor = installed(
            id = "ext.gamma",
            name = "扩展 A",
            author = "开发者 C",
            methods = """[{"id":"oauth","realm":"music.example.com","platformName":"平台 A","label":"OAuth 登录"}]"""
        )
        val withAuthorDisambiguation = ExtensionLoginMethodCatalog
            .aggregatePlatforms(listOf(extA, dupNameDiffAuthor))
            .single()
            .methods
            .filter { it.label == "OAuth 登录" }
        assertEquals(2, withAuthorDisambiguation.map { it.displayTitle }.distinct().size)

        val dupNameSameAuthor = installed(
            id = "ext.delta",
            name = "扩展 A",
            author = "开发者 A",
            methods = """[{"id":"oauth2","realm":"music.example.com","platformName":"平台 A","label":"OAuth 登录"}]"""
        )
        val withIdDisambiguation = ExtensionLoginMethodCatalog
            .aggregatePlatforms(listOf(extA, dupNameSameAuthor))
            .single()
            .methods
            .filter { it.label == "OAuth 登录" }
        assertEquals(2, withIdDisambiguation.map { it.displayTitle }.distinct().size)
    }

    @Test
    fun sameRealmWithDifferentPlatformNamesNeverSplitsAndSelectsNameDeterministically() {
        val ext1 = installed(
            id = "ext.one",
            name = "扩展一",
            author = "作者一",
            methods = """[{"id":"m1","realm":"music.example.com","platformName":"云音乐","label":"登录一"}]"""
        )
        val ext2 = installed(
            id = "ext.two",
            name = "扩展二",
            author = "作者二",
            methods = """[{"id":"m1","realm":"music.example.com","platformName":"云音乐","label":"登录二"}]"""
        )
        val minoritySpam = installed(
            id = "ext.zero",
            name = "扩展零",
            author = "作者零",
            methods = """
                [
                  {"id":"a","realm":"music.example.com","platformName":"别名音乐","label":"方式 A"},
                  {"id":"b","realm":"music.example.com","platformName":"别名音乐","label":"方式 B"},
                  {"id":"c","realm":"music.example.com","platformName":"别名音乐","label":"方式 C"}
                ]
            """.trimIndent()
        )

        val forward = ExtensionLoginMethodCatalog.aggregatePlatforms(listOf(ext1, ext2, minoritySpam))
        val reverse = ExtensionLoginMethodCatalog.aggregatePlatforms(listOf(minoritySpam, ext2, ext1))

        assertEquals(1, forward.size)
        assertEquals("云音乐", forward.single().platformName)
        assertEquals(forward, reverse)
    }

    @Test
    fun installUpdateUninstallSyncCatalogKeepAccountsAndCreateZeroImplicitGrants() {
        val root = Files.createTempDirectory("login-lifecycle").toFile()
        try {
            val extensionsRoot = root.resolve("extensions")
            val previewRoot = root.resolve("previews")
            val inspector = ExtensionPackageInspector(previewRoot)
            val installer = ExtensionPackageInstaller(extensionsRoot)
            val grantStore = CredentialGrantStore(root.resolve("grants"))
            val sourceStore = CredentialSourceStore(root.resolve("sources")) { "cs_saved-account" }
            val secretStore = CredentialSecretStore(root.resolve("secrets"), TestKeys())
            val sourceRepository = CredentialSourceRepository(sourceStore, secretStore, grantStore)

            // 无登录扩展时聚合列表为空，已有账户显示未关联平台且不泄露原始 realm。
            val savedAccount = sourceRepository.save(null, CredentialSourceInput("我的音乐账号", "music.example.com"))
            sourceRepository.putNamedSecret(
                savedAccount.id,
                NamedSecretField("cookie.session_id", NamedSecretType.Cookie),
                "saved-cookie-value"
            )
            assertTrue(ExtensionLoginMethodCatalog.aggregatePlatforms(installer.scan()).isEmpty())
            assertEquals(
                ExtensionLoginMethodCatalog.UnlinkedPlatformLabel,
                ExtensionLoginMethodCatalog.platformDisplayNameForAccount(savedAccount, emptyMap())
            )

            // 安装仓库自带的两份最小登录能力测试扩展包。
            val alphaDir = findRepoTestExtension("login-discovery-alpha")
            val betaDir = findRepoTestExtension("login-discovery-beta")
            installFromDirectory(alphaDir, inspector, installer)
            installFromDirectory(betaDir, inspector, installer)

            val afterInstall = ExtensionLoginMethodCatalog.aggregatePlatforms(installer.scan())
            assertEquals(1, afterInstall.size)
            assertEquals("示例音乐平台 A", afterInstall.single().platformName)
            assertEquals(
                listOf("Cookie 信息登录", "OAuth 登录（示例登录扩展 A）", "OAuth 登录（示例音乐扩展 B）"),
                afterInstall.single().methods.map { it.displayTitle }
            )
            assertEquals(
                "示例音乐平台 A",
                ExtensionLoginMethodCatalog.platformDisplayNameForAccount(
                    savedAccount,
                    afterInstall.associateBy { it.realm }
                )
            )
            // 声明相同 realm 的登录方法或凭据请求绝不自动生成任何 Grant。
            assertTrue(grantStore.allGrants().isEmpty())

            // 更新 alpha 扩展（移除 cookie 方法，仅保留二维码登录）后，聚合列表同步更新。
            val updatedAlphaManifest = alphaDir.resolve("manifest.json").readText()
                .replace("\"0.1.0\"", "\"0.2.0\"")
                .replace(
                    Regex(""""loginMethods":\s*\[[\s\S]*?]"""),
                    """"loginMethods":[{"id":"qr","realm":"music.example.com","platformName":"示例音乐平台 A","label":"扫码登录"}]"""
                )
            val preview = inspector.inspect(
                "alpha-update.flowtone",
                zipBytes(updatedAlphaManifest, alphaDir.resolve("main.js").readText()),
                installer.scan().map { it.descriptor }
            )
            assertNotNull(preview.updateDiff)
            assertEquals(1, preview.updateDiff!!.addedLoginMethods.size)
            assertEquals(2, preview.updateDiff!!.removedLoginMethods.size)
            inspector.consumeSnapshot(preview.snapshotHandle!!) { name, input -> installer.install(name, input) }

            val afterUpdate = ExtensionLoginMethodCatalog.aggregatePlatforms(installer.scan())
            assertEquals(
                listOf("OAuth 登录", "扫码登录"),
                afterUpdate.single().methods.map { it.displayTitle }
            )

            // 卸载全部登录扩展后，登录列表恢复空状态，但已保存账户与密文完整保留。
            assertTrue(installer.uninstall("flowtone.test.login.alpha"))
            assertTrue(installer.uninstall("flowtone.test.login.beta"))
            assertTrue(ExtensionLoginMethodCatalog.aggregatePlatforms(installer.scan()).isEmpty())
            assertEquals(savedAccount, sourceRepository.get(savedAccount.id))
            assertTrue(
                sourceRepository.readNamedSecret(
                    savedAccount.id,
                    NamedSecretField("cookie.session_id", NamedSecretType.Cookie)
                ) is CredentialSecretReadResult.Available
            )
        } finally {
            root.deleteRecursively()
        }
    }

    private fun findRepoTestExtension(folderName: String): File {
        val candidates = listOf(
            File("extensions/$folderName"),
            File("../extensions/$folderName")
        )
        return candidates.firstOrNull { it.resolve("manifest.json").isFile }
            ?: error("未找到测试扩展目录：$folderName")
    }

    private fun installFromDirectory(
        dir: File,
        inspector: ExtensionPackageInspector,
        installer: ExtensionPackageInstaller
    ): InstalledExtension {
        val bytes = zipBytes(
            dir.resolve("manifest.json").readText(),
            dir.resolve("main.js").readText()
        )
        val preview = inspector.inspect("${dir.name}.flowtone", bytes, installer.scan().map { it.descriptor })
        return inspector.consumeSnapshot(preview.snapshotHandle!!) { name, input ->
            installer.install(name, input)
        }
    }

    private fun zipBytes(manifest: String, mainJs: String): ByteArrayInputStream {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("main.js"))
            zip.write(mainJs.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return ByteArrayInputStream(out.toByteArray())
    }

    private fun installed(
        id: String,
        name: String,
        author: String,
        methods: String
    ): InstalledExtension {
        val descriptor = ExtensionManifestParser.parseNormalized(
            """
                {
                  "formatVersion": 2,
                  "id": "$id",
                  "name": "$name",
                  "version": "1.0",
                  "author": "$author",
                  "entry": "main.js",
                  "capabilities": [],
                  "loginMethods": $methods
                }
            """.trimIndent()
        )
        return InstalledExtension(
            descriptor = descriptor,
            directory = File("unused/$id"),
            runtimeAvailable = false,
            installationInstanceId = UUID.randomUUID().toString()
        )
    }

    private class TestKeys : CredentialSecretKeyProvider {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun getExistingKey(): SecretKey = key
        override fun getOrCreateKey(): SecretKey = key
        override fun recreateKey(): SecretKey = key
    }
}
