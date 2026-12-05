package ink.tenqui.flowtone.data.online.credential

import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import java.util.Locale

data class ExtensionLoginMethodDeclaration(
    val id: String,
    val realm: String,
    val platformName: String,
    val label: String
)

data class ExtensionLoginMethodIdentity(
    val extensionId: String,
    val loginMethodId: String
)

object ExtensionLoginMethodLimits {
    const val MaxMethods = 16
    const val MaxIdLength = 64
    const val MaxPlatformNameLength = 60
    const val MaxLabelLength = 80
}

data class ExtensionLoginMethodViolation(
    val path: String,
    val reason: String
)

object ExtensionLoginMethodValidator {
    private val SafeId = Regex("[a-zA-Z][a-zA-Z0-9._-]{0,63}")

    fun validate(methods: List<ExtensionLoginMethodDeclaration>): List<ExtensionLoginMethodViolation> = buildList {
        if (methods.size > ExtensionLoginMethodLimits.MaxMethods) {
            add(ExtensionLoginMethodViolation("loginMethods", "登录方法声明数量超过上限"))
        }
        val ids = mutableSetOf<String>()
        methods.forEachIndexed { index, method ->
            val path = "loginMethods[$index]"
            if (method.id.length > ExtensionLoginMethodLimits.MaxIdLength ||
                !SafeId.matches(method.id) ||
                method.id.any(Char::isISOControl)
            ) {
                add(ExtensionLoginMethodViolation("$path.id", "登录方法 ID 非法"))
            } else if (!ids.add(method.id)) {
                add(ExtensionLoginMethodViolation("$path.id", "登录方法 ID 重复"))
            }
            if (!CredentialRealm.isValid(method.realm)) {
                add(ExtensionLoginMethodViolation("$path.realm", "realm 必须是规范的 hostname-like 服务标识"))
            }
            val trimmedPlatform = method.platformName.trim()
            if (trimmedPlatform.isEmpty() ||
                trimmedPlatform != method.platformName ||
                method.platformName.length > ExtensionLoginMethodLimits.MaxPlatformNameLength ||
                method.platformName.any(Char::isISOControl)
            ) {
                add(ExtensionLoginMethodViolation("$path.platformName", "platformName 为空、超长或包含非法字符"))
            }
            val trimmedLabel = method.label.trim()
            if (trimmedLabel.isEmpty() ||
                trimmedLabel != method.label ||
                method.label.length > ExtensionLoginMethodLimits.MaxLabelLength ||
                method.label.any(Char::isISOControl)
            ) {
                add(ExtensionLoginMethodViolation("$path.label", "label 为空、超长或包含非法字符"))
            }
        }
    }

    fun requireValid(methods: List<ExtensionLoginMethodDeclaration>) {
        val violations = validate(methods)
        require(violations.isEmpty()) {
            violations.joinToString(separator = "; ") { "${it.path}: ${it.reason}" }
        }
    }
}

data class AggregatedLoginMethod(
    val identity: ExtensionLoginMethodIdentity,
    /** 运行时绑定实例标识；仅供后续执行校验使用，不向普通用户界面展示。 */
    internal val installationInstanceId: String?,
    val realm: String,
    val platformName: String,
    val label: String,
    val displayTitle: String,
    val extensionName: String,
    val extensionAuthor: String,
    val providerSubtitle: String,
    /** 当前版本仅开放登录能力发现与入口聚合，执行能力固定为 false。 */
    val executionAvailable: Boolean = false
)

data class AggregatedLoginPlatform(
    val realm: String,
    val platformName: String,
    val methods: List<AggregatedLoginMethod>
)

object ExtensionLoginMethodCatalog {
    const val UnlinkedPlatformLabel = "未关联平台扩展"
    const val LegacyRetiredPlatformLabel = "旧版已停用凭据"

    private data class RawEntry(
        val extensionId: String,
        val extensionName: String,
        val extensionAuthor: String,
        val installationInstanceId: String?,
        val declaration: ExtensionLoginMethodDeclaration
    )

    fun aggregatePlatforms(installedExtensions: Collection<InstalledExtension>): List<AggregatedLoginPlatform> {
        val rawEntries = installedExtensions.flatMap { installed ->
            val manifest = installed.manifest
            val extensionName = manifest.name.trim()
            val extensionAuthor = manifest.author.trim().ifEmpty { extensionName }
            installed.descriptor.loginMethods.map { declaration ->
                RawEntry(
                    extensionId = manifest.id,
                    extensionName = extensionName,
                    extensionAuthor = extensionAuthor,
                    installationInstanceId = installed.installationInstanceId,
                    declaration = declaration.copy(
                        realm = CredentialRealm.normalize(declaration.realm),
                        platformName = declaration.platformName.trim(),
                        label = declaration.label.trim()
                    )
                )
            }
        }
        if (rawEntries.isEmpty()) return emptyList()

        return rawEntries
            .groupBy { it.declaration.realm }
            .map { (realm, entriesForRealm) ->
                val resolvedPlatformName = selectPlatformDisplayName(entriesForRealm)
                val sortedEntries = entriesForRealm.sortedWith(
                    compareBy<RawEntry> { it.declaration.label.lowercase(Locale.ROOT) }
                        .thenBy { it.declaration.label }
                        .thenBy { it.extensionName.lowercase(Locale.ROOT) }
                        .thenBy { it.extensionName }
                        .thenBy { it.extensionAuthor.lowercase(Locale.ROOT) }
                        .thenBy { it.extensionId }
                        .thenBy { it.declaration.id }
                )
                val labelCounts = sortedEntries.groupingBy { it.declaration.label }.eachCount()
                val labelAndExtensionCounts = sortedEntries
                    .groupingBy { it.declaration.label to it.extensionName }
                    .eachCount()
                val labelExtensionAndAuthorCounts = sortedEntries
                    .groupingBy { Triple(it.declaration.label, it.extensionName, it.extensionAuthor) }
                    .eachCount()

                val methods = sortedEntries.map { entry ->
                    val label = entry.declaration.label
                    val hasLabelConflict = (labelCounts[label] ?: 0) > 1
                    val hasExtensionNameConflict =
                        (labelAndExtensionCounts[label to entry.extensionName] ?: 0) > 1
                    val hasAuthorConflict =
                        (labelExtensionAndAuthorCounts[Triple(label, entry.extensionName, entry.extensionAuthor)] ?: 0) > 1
                    val displayTitle = when {
                        !hasLabelConflict -> label
                        !hasExtensionNameConflict -> "$label（${entry.extensionName}）"
                        !hasAuthorConflict -> "$label（${entry.extensionName} · ${entry.extensionAuthor}）"
                        else -> "$label（${entry.extensionName} · ${entry.extensionId}）"
                    }
                    AggregatedLoginMethod(
                        identity = ExtensionLoginMethodIdentity(
                            extensionId = entry.extensionId,
                            loginMethodId = entry.declaration.id
                        ),
                        installationInstanceId = entry.installationInstanceId,
                        realm = realm,
                        platformName = resolvedPlatformName,
                        label = label,
                        displayTitle = displayTitle,
                        extensionName = entry.extensionName,
                        extensionAuthor = entry.extensionAuthor,
                        providerSubtitle = "由 ${entry.extensionAuthor} 提供",
                        executionAvailable = false
                    )
                }
                AggregatedLoginPlatform(
                    realm = realm,
                    platformName = resolvedPlatformName,
                    methods = methods
                )
            }
            .sortedWith(
                compareBy<AggregatedLoginPlatform> { it.platformName.lowercase(Locale.ROOT) }
                    .thenBy { it.platformName }
                    .thenBy { it.realm }
            )
    }

    /**
     * 同一 realm 下存在不同 platformName 时的确定性选择规则：
     * 1. 优先选择声明该名称的不同扩展（extensionId）数量最多的名称；
     * 2. 若仍并列，选择声明该名称的登录方法总数最多的名称；
     * 3. 若仍并列，按最小 (extensionId, loginMethodId) 字典序决定，保证与磁盘扫描顺序无关。
     */
    private fun selectPlatformDisplayName(entries: List<RawEntry>): String {
        return entries
            .groupBy { it.declaration.platformName }
            .entries
            .minWith(
                compareByDescending<Map.Entry<String, List<RawEntry>>> { candidate ->
                    candidate.value.mapTo(hashSetOf()) { it.extensionId }.size
                }
                    .thenByDescending { it.value.size }
                    .thenBy { candidate ->
                        candidate.value.minOf { "${it.extensionId}\u0000${it.declaration.id}" }
                    }
            )
            .key
    }

    fun platformDisplayNameForAccount(
        source: CredentialSource,
        platformsByRealm: Map<String, AggregatedLoginPlatform>
    ): String {
        if (source.isLegacyUnsupported) return LegacyRetiredPlatformLabel
        val normalizedRealm = source.realm?.let(CredentialRealm::normalize)
        return normalizedRealm?.let { platformsByRealm[it]?.platformName } ?: UnlinkedPlatformLabel
    }
}
