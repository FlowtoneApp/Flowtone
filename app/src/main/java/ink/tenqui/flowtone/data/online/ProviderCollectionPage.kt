package ink.tenqui.flowtone.data.online

const val MinProviderCollectionPageSize = 1
const val MaxProviderCollectionPageSize = 100
const val DefaultArtistSongsPageSize = 50
const val DefaultArtistAlbumsPageSize = 30
const val DefaultArtistPlaylistsPageSize = 30
const val DefaultArtistSongsPreviewCount = 10
const val DefaultArtistAlbumsPreviewCount = 6
const val DefaultArtistPlaylistsPreviewCount = 6

private val UrlLikePattern = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
private val SensitivePairPattern = Regex(
    """\b(?:client_id|access_token|refresh_token|token|secret|cursor|authorization|cookie|api_key|key)\s*[=:]\s*\S+""",
    RegexOption.IGNORE_CASE
)
private val WhitespacePattern = Regex("""\s+""")

/** 空字符串或纯空白游标视为分页结束；有效非空游标必须原样保留，不得 trim 或解析。 */
internal fun normalizeProviderPaginationCursor(cursor: String?): String? =
    cursor?.takeUnless(String::isBlank)

internal fun coerceProviderCollectionPageLimit(limit: Int): Int =
    limit.coerceIn(MinProviderCollectionPageSize, MaxProviderCollectionPageSize)

/** 脱敏异常摘要：移除 URL、查询串与潜在凭据键值，仅保留安全错误描述。 */
internal fun sanitizePaginationDiagnosticText(raw: String?, maxLength: Int = 120): String {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return "none"
    val sanitized = text
        .replace(UrlLikePattern, "<url>")
        .replace(SensitivePairPattern, "<redacted>")
        .replace('"', '\'')
        .replace(WhitespacePattern, " ")
        .trim()
    if (sanitized.isEmpty()) return "none"
    return if (sanitized.length <= maxLength) sanitized else sanitized.take(maxLength) + "..."
}

/** 在线实体集合的单页请求；cursor 对 Host 完全不透明。 */
data class ProviderCollectionPageRequest(
    val id: String,
    val limit: Int,
    val cursor: String? = null
)

/** 在线实体集合的一页返回结果；是否结束仅由 nextCursor 是否为 null 决定。 */
data class ProviderCollectionPage<out T>(
    val items: List<T>,
    val nextCursor: String? = null
)
