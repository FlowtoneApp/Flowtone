package ink.tenqui.flowtone.ui.screens

import ink.tenqui.flowtone.data.online.ExtensionRequirementLevel
import ink.tenqui.flowtone.data.online.capability.AtomicCapabilityDefinitions
import ink.tenqui.flowtone.data.online.packageformat.ExtensionInstallPreview
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageSnapshotHandle
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.credential.CredentialAtLeastOneGroup
import ink.tenqui.flowtone.data.online.credential.CredentialRequestDefinition
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginExecutionSpec
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodDeclaration
import ink.tenqui.flowtone.data.online.credential.injectionDisplayLabel
import ink.tenqui.flowtone.data.online.configuration.ConfigurationFieldType
import ink.tenqui.flowtone.data.online.configuration.ConfigurationRequirementLevel
import ink.tenqui.flowtone.data.online.configuration.ConfigurationSchema
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermission
import ink.tenqui.flowtone.data.online.permission.NetworkSecurity
import java.net.URI

internal data class ExtensionInstallChangeItems(
    val capabilities: List<String> = emptyList(),
    val networkPermissions: List<String> = emptyList(),
    val credentialRequests: List<String> = emptyList(),
    val configurationFields: List<String> = emptyList(),
    val loginMethods: List<String> = emptyList()
) {
    val isEmpty: Boolean
        get() = capabilities.isEmpty() && networkPermissions.isEmpty() &&
            credentialRequests.isEmpty() && configurationFields.isEmpty() &&
            loginMethods.isEmpty()
}

internal data class ExtensionSecurityDowngradePresentation(
    val previousOrigin: String,
    val incomingOrigin: String
)

internal data class ExtensionCredentialRequestPresentation(
    val label: String,
    val realm: String,
    val fields: List<String>,
    val requirement: ExtensionRequirementLevel,
    val description: String
)

internal data class ExtensionConfigurationFieldPresentation(
    val label: String,
    val requirement: ConfigurationRequirementLevel,
    val unavailable: Boolean
)

internal data class ExtensionLoginMethodPreviewPresentation(
    val label: String,
    val platformName: String,
    val modeSummary: String,
    val description: String?,
    val securityBoundaryLines: List<String>
)

internal fun buildExtensionLoginMethodPreviewPresentations(
    methods: List<ExtensionLoginMethodDeclaration>,
    networkPermissions: Set<NetworkOriginPermission>,
    configurationSchema: ConfigurationSchema? = null
): List<ExtensionLoginMethodPreviewPresentation> = methods.map { method ->
    val executable = method.isExecutableInCurrentHost(
        networkPermissions = networkPermissions,
        configurationSchema = configurationSchema
    )
    val verifySuffix = if (method.identityVerification != null) " · 支持远程身份核验" else ""
    when (val execution = method.execution) {
        null -> ExtensionLoginMethodPreviewPresentation(
            label = method.label,
            platformName = method.platformName,
            modeSummary = "仅登记入口，暂不可执行",
            description = method.description?.takeIf(String::isNotBlank),
            securityBoundaryLines = emptyList()
        )
        is ExtensionLoginExecutionSpec.Manual -> ExtensionLoginMethodPreviewPresentation(
            label = method.label,
            platformName = method.platformName,
            modeSummary = if (executable) "手动录入凭据$verifySuffix" else "手动录入契约无效，暂不可执行",
            description = method.description?.takeIf(String::isNotBlank),
            securityBoundaryLines = emptyList()
        )
        is ExtensionLoginExecutionSpec.OAuthPkce -> {
            val authHost = runCatching { URI(execution.authorizationEndpoint).host }.getOrNull()
                ?: execution.authorizationEndpoint
            ExtensionLoginMethodPreviewPresentation(
                label = method.label,
                platformName = method.platformName,
                modeSummary = if (executable) {
                    "标准 OAuth 2.0（外部浏览器 PKCE）$verifySuffix"
                } else {
                    "OAuth 2.0 契约无效，暂不可执行"
                },
                description = method.description?.takeIf(String::isNotBlank),
                securityBoundaryLines = if (executable) {
                    listOf("授权服务域名：$authHost（使用系统浏览器或 Custom Tabs，不使用内置 WebView）")
                } else {
                    emptyList()
                }
            )
        }
        is ExtensionLoginExecutionSpec.Browser -> {
            val originsText = execution.allowedNavigationOrigins
                .map(Any::toString)
                .sorted()
                .joinToString("、")
            ExtensionLoginMethodPreviewPresentation(
                label = method.label,
                platformName = method.platformName,
                modeSummary = if (executable) {
                    "网页交互式登录（独立临时 WebView 会话）$verifySuffix"
                } else {
                    "网页登录契约无效，暂不可执行"
                },
                description = method.description?.takeIf(String::isNotBlank),
                securityBoundaryLines = if (executable) {
                    listOf(
                        "声明的网页登录域名：$originsText（登录入口：${execution.entryUrl}）",
                        "允许获取凭据的目标：${execution.captureUrl}（仅在你点击“完成登录”时由宿主从当前临时会话读取已声明的会话 Cookie，忽略其他未声明项）",
                        "第三方资源边界：网页在内置 WebView 中运行平台自身脚本时，可能加载网页引用的公网 HTTPS 第三方静态或验证资源；WebView 网络栈不等价于扩展 HTTP 网关的完整 Origin 隔离。",
                        "网页与扩展脚本隔离：网页内仅执行网站自身脚本；扩展脚本无法控制 WebView、无法向网页注入脚本，也无法直接读取浏览器 Cookie，仅在保存账户并由你显式授权后按契约使用提取出的凭据。"
                    )
                } else {
                    emptyList()
                }
            )
        }
        is ExtensionLoginExecutionSpec.Script -> {
            ExtensionLoginMethodPreviewPresentation(
                label = method.label,
                platformName = method.platformName,
                modeSummary = if (executable) {
                    "一次性独立沙盒脚本登录$verifySuffix"
                } else {
                    "脚本登录契约无效，暂不可执行"
                },
                description = method.description?.takeIf(String::isNotBlank),
                securityBoundaryLines = if (executable) {
                    listOf(
                        "包内登录脚本入口：${execution.entry}（仅允许运行已安装扩展包内文件，禁止远程动态加载脚本）",
                        "输入与密码信任边界：仅当你在原生声明式登录表单中主动点击操作按钮时，该操作允许提交的账号、密码或验证码才会传入本次一次性独立登录沙盒，并允许脚本向此扩展已获准的 HTTPS 域名发送认证请求（宿主无法阻止受信任脚本将你主动提交的输入发往其已获准域名）。",
                        "权限与数据隔离：登录沙盒与常驻曲库脚本完全隔离，无法读取已保存账户密文、无法使用既有凭据授权、无法写入持久化存储，表单敏感输入与动态界面均不落盘，登录结束即刻销毁沙盒且不会自动授予扩展凭据权限。"
                    )
                } else {
                    emptyList()
                }
            )
        }
    }
}

internal data class ExtensionCredentialContractChangePresentation(
    val label: String,
    val previous: String,
    val incoming: String
)

internal data class ExtensionInstallIdentityPresentation(
    val name: String,
    val versionLine: String,
    val author: String,
    val description: String?,
    val operation: String
)

internal fun extensionInstallIdentityPresentation(
    preview: ExtensionInstallPreview
): ExtensionInstallIdentityPresentation = ExtensionInstallIdentityPresentation(
    name = preview.incomingManifest.name,
    versionLine = preview.existingInstallation?.let { existing ->
        "版本 ${existing.identity.version} → ${preview.identity.version}"
    } ?: "版本 ${preview.identity.version}",
    author = preview.incomingManifest.author,
    description = preview.incomingManifest.description.takeIf(String::isNotBlank),
    operation = if (preview.isUpdate) "扩展更新" else "首次安装"
)

internal data class ExtensionInstallActionPresentation(val label: String, val enabled: Boolean)

internal fun extensionInstallActionPresentation(
    preview: ExtensionInstallPreview,
    installing: Boolean
): ExtensionInstallActionPresentation = ExtensionInstallActionPresentation(
    label = if (installing) "正在处理…" else if (preview.isUpdate) "更新扩展" else "安装扩展",
    enabled = !installing && preview.snapshotHandle != null
)

internal fun extensionCredentialRequestPresentation(
    request: CredentialRequestDefinition
): ExtensionCredentialRequestPresentation {
    val contract = request.contract
    val named = contract.named
    return ExtensionCredentialRequestPresentation(
        label = request.label,
        realm = contract.realm,
        fields = listOf("目标：${named.origin}") + named.fields.sortedBy { it.id }.map { field ->
            val mapping = field.injectionDisplayLabel()
            "${field.id} · ${field.type.name} · $mapping · ${if (field.required) "必需" else "可选"}"
        },
        requirement = request.effectiveRequirement,
        description = request.description
    )
}

internal fun extensionRequirementLabel(requirement: ExtensionRequirementLevel): String = when (requirement) {
    ExtensionRequirementLevel.RuntimeRequired -> "运行必须"
    ExtensionRequirementLevel.Recommended -> "推荐配置"
    ExtensionRequirementLevel.Optional -> "可选配置"
}

internal fun extensionCredentialAtLeastOneGroupLabels(
    groups: List<CredentialAtLeastOneGroup>,
    requests: List<CredentialRequestDefinition>
): List<String> {
    val labelsById = requests.associate { it.id to it.label }
    return groups.map { group ->
        val labels = group.requestIds.mapNotNull(labelsById::get)
        "${extensionRequirementLabel(group.requirement)}：至少授权一项：${labels.joinToString("、")}"
    }
}

internal fun extensionInstallConfigurationFields(
    preview: ExtensionInstallPreview
): List<ExtensionConfigurationFieldPresentation> = preview.configurationSchema.fields.map { field ->
    ExtensionConfigurationFieldPresentation(
        label = field.label,
        requirement = field.effectiveRequirement,
        unavailable = field.type == ConfigurationFieldType.Secret
    )
}

internal fun extensionCredentialContractDescription(request: CredentialRequestDefinition): String {
    val view = extensionCredentialRequestPresentation(request)
    return "服务：${view.realm} · 字段：${view.fields.joinToString("、")}"
}

internal data class ExtensionInstallOverlayPresentation(
    val title: String,
    val actionLabel: String,
    val versionLine: String,
    val configurationSummary: String?,
    val hasInsecureNetworkPermissions: Boolean,
    val added: ExtensionInstallChangeItems,
    val removed: ExtensionInstallChangeItems,
    val changedCredentialRequests: List<ExtensionCredentialContractChangePresentation>,
    val securityDowngrades: List<ExtensionSecurityDowngradePresentation>
) {
    val hasUpdateChanges: Boolean
        get() = !added.isEmpty || !removed.isEmpty || changedCredentialRequests.isNotEmpty() ||
            securityDowngrades.isNotEmpty()
}

internal fun extensionInstallOverlayPresentation(
    preview: ExtensionInstallPreview
): ExtensionInstallOverlayPresentation {
    val diff = preview.updateDiff
    val downgradeOld = diff?.securityDowngrades.orEmpty().mapTo(hashSetOf()) { it.previous }
    val downgradeNew = diff?.securityDowngrades.orEmpty().mapTo(hashSetOf()) { it.incoming }
    return ExtensionInstallOverlayPresentation(
        title = if (preview.isUpdate) "更新扩展？" else "安装扩展？",
        actionLabel = if (preview.isUpdate) "更新" else "安装",
        versionLine = preview.existingInstallation?.let { existing ->
            "${existing.identity.version} → ${preview.identity.version}"
        } ?: preview.identity.version,
        configurationSummary = buildList {
            preview.configurationSummary.requiredFields
                .takeIf { it.isNotEmpty() }
                ?.let { fields ->
                    val labels = fields.joinToString("、") { it.label }
                    add(
                        "运行必须：" + if (preview.configurationSummary.omittedFieldCount > 0) {
                            labels + " 等 " +
                                (fields.size + preview.configurationSummary.omittedFieldCount) + " 项"
                        } else {
                            labels
                        }
                    )
                }
            preview.configurationSummary.atLeastOneGroups.forEach { group ->
                var labels = group.fields.joinToString("、") { it.label }
                if (group.omittedFieldCount > 0) {
                    labels += " 等 " + (group.fields.size + group.omittedFieldCount) + " 项"
                }
                add("运行必须：至少填写一项：" + labels)
            }
            if (preview.configurationSummary.omittedAtLeastOneGroupCount > 0) {
                add("另有 " + preview.configurationSummary.omittedAtLeastOneGroupCount + " 组运行必须项需至少填写一项")
            }
            preview.configurationSummary.recommendedFields
                .takeIf { it.isNotEmpty() }
                ?.let { fields ->
                    val labels = fields.joinToString("、") { it.label }
                    add(
                        "推荐配置：" + labels +
                            if (preview.configurationSummary.omittedRecommendedFieldCount > 0) {
                                " 等 " + (fields.size + preview.configurationSummary.omittedRecommendedFieldCount) + " 项"
                            } else {
                                ""
                            }
                    )
                }
            preview.configurationSummary.recommendedAtLeastOneGroups.forEach { group ->
                var labels = group.fields.joinToString("、") { it.label }
                if (group.omittedFieldCount > 0) {
                    labels += " 等 " + (group.fields.size + group.omittedFieldCount) + " 项"
                }
                add("推荐配置：至少填写一项：" + labels)
            }
            if (preview.configurationSummary.omittedRecommendedAtLeastOneGroupCount > 0) {
                add("另有 " + preview.configurationSummary.omittedRecommendedAtLeastOneGroupCount + " 组推荐配置需至少填写一项")
            }
        }.takeIf { it.isNotEmpty() }?.joinToString("；"),
        hasInsecureNetworkPermissions = preview.networkPermissions.any {
            it.security == NetworkSecurity.Insecure
        },
        added = ExtensionInstallChangeItems(
            capabilities = diff?.addedCapabilities.orEmpty()
                .sortedBy { AtomicCapabilityDefinitions.get(it).order }
                .map { AtomicCapabilityDefinitions.get(it).label },
            networkPermissions = diff?.addedNetworkPermissions.orEmpty()
                .filterNot { it in downgradeNew }
                .map(Any::toString)
                .sorted(),
            credentialRequests = diff?.addedCredentialRequests.orEmpty().map {
                "${it.label} · ${extensionCredentialContractDescription(it)}"
            },
            configurationFields = buildList {
                diff?.addedRequiredFields.orEmpty().forEach { add("运行必须：${it.label}") }
                diff?.addedRecommendedFields.orEmpty().forEach { add("推荐配置：${it.label}") }
            },
            loginMethods = diff?.addedLoginMethods.orEmpty().map {
                "${it.platformName} · ${it.label}"
            }
        ),
        removed = ExtensionInstallChangeItems(
            capabilities = diff?.removedCapabilities.orEmpty()
                .sortedBy { AtomicCapabilityDefinitions.get(it).order }
                .map { AtomicCapabilityDefinitions.get(it).label },
            networkPermissions = diff?.removedNetworkPermissions.orEmpty()
                .filterNot { it in downgradeOld }
                .map(Any::toString)
                .sorted(),
            credentialRequests = diff?.removedCredentialRequests.orEmpty().map {
                "${it.label} · ${extensionCredentialContractDescription(it)}"
            },
            configurationFields = diff?.removedFields.orEmpty().map { it.label },
            loginMethods = diff?.removedLoginMethods.orEmpty().map {
                "${it.platformName} · ${it.label}"
            }
        ),
        changedCredentialRequests = buildList {
            diff?.changedCredentialRequests.orEmpty().forEach { change ->
                add(
                    ExtensionCredentialContractChangePresentation(
                        label = change.incoming.label,
                        previous = "${extensionCredentialContractDescription(change.previous)} · ${extensionRequirementLabel(change.previous.effectiveRequirement)}",
                        incoming = "${extensionCredentialContractDescription(change.incoming)} · ${extensionRequirementLabel(change.incoming.effectiveRequirement)}"
                    )
                )
            }
            val previousRequests = preview.existingInstallation?.credentialRequests.orEmpty()
                .associateBy { it.id }
            val incomingRequests = preview.credentialRequests.associateBy { it.id }
            diff?.changedCredentialAtLeastOneGroups.orEmpty().forEach { change ->
                add(
                    ExtensionCredentialContractChangePresentation(
                        label = "凭据约束",
                        previous = change.previous?.let {
                            extensionCredentialAtLeastOneGroupLabels(listOf(it), previousRequests.values.toList()).single()
                        } ?: "未声明",
                        incoming = change.incoming?.let {
                            extensionCredentialAtLeastOneGroupLabels(listOf(it), incomingRequests.values.toList()).single()
                        } ?: "未声明"
                    )
                )
            }
        },
        securityDowngrades = diff?.securityDowngrades.orEmpty().map {
            ExtensionSecurityDowngradePresentation(
                previousOrigin = it.previous.toString(),
                incomingOrigin = it.incoming.toString()
            )
        }
    )
}

internal fun shouldShowExtensionUpdateChanges(
    preview: ExtensionInstallPreview,
    presentation: ExtensionInstallOverlayPresentation
): Boolean = preview.isUpdate

internal const val ExtensionUpdateNoChangesLabel = "无权限变化"

internal suspend fun inspectReplacingExtensionPreview(
    current: ExtensionInstallPreview?,
    discard: (ExtensionPackageSnapshotHandle) -> Unit,
    inspect: suspend () -> ExtensionInstallPreview
): Result<ExtensionInstallPreview> {
    current?.snapshotHandle?.let(discard)
    return runCatching { inspect() }
}

internal fun discardExtensionPreview(
    preview: ExtensionInstallPreview?,
    discard: (ExtensionPackageSnapshotHandle) -> Unit
) {
    preview?.snapshotHandle?.let(discard)
}

internal suspend fun confirmExtensionPreview(
    preview: ExtensionInstallPreview,
    install: suspend (ExtensionPackageSnapshotHandle) -> InstalledExtension
): Result<InstalledExtension> {
    val handle = preview.snapshotHandle
        ?: return Result.failure(IllegalStateException("安装预览缺少 snapshot handle"))
    return runCatching { install(handle) }
}
