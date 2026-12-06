package ink.tenqui.flowtone.data.online

const val MinProviderCollectionPageSize = 1
const val MaxProviderCollectionPageSize = 100
const val DefaultArtistSongsPageSize = 20
const val DefaultArtistAlbumsPageSize = 12
const val DefaultArtistPlaylistsPageSize = 12

/** 空字符串或纯空白游标视为分页结束；有效非空游标必须原样保留，不得 trim 或解析。 */
internal fun normalizeProviderPaginationCursor(cursor: String?): String? =
    cursor?.takeUnless(String::isBlank)

internal fun coerceProviderCollectionPageLimit(limit: Int): Int =
    limit.coerceIn(MinProviderCollectionPageSize, MaxProviderCollectionPageSize)

/** 在线实体集合的单页请求；cursor 对 Host 完全不透明。 */
data class ProviderCollectionPageRequest(
    val id: String,
    val limit: Int,
    val cursor: String? = null
)

/** 单页分页诊断摘要；仅包含计数与耗时，禁止携带游标、URL、凭据或原始载荷。 */
internal data class ProviderCollectionPageDiagnostics(
    val requestedLimit: Int = 0,
    val sentLimit: Int? = null,
    val rawCount: Int? = null,
    val extensionConvertedCount: Int? = null,
    val extensionFilterInvalidKind: Int = 0,
    val extensionFilterAlbumSet: Int = 0,
    val extensionFilterUnplayable: Int = 0,
    val extensionFilterMissingIdOrTitle: Int = 0,
    val extensionFilterPageDuplicate: Int = 0,
    val hostParseDroppedCount: Int = 0,
    val hostParseDedupeDroppedCount: Int = 0,
    val hostReceivedCount: Int = 0,
    val hostOwnershipDroppedCount: Int = 0,
    val hostScopedDedupeDroppedCount: Int = 0,
    val elapsedMs: Long = 0L
)

/** 在线实体集合的一页返回结果；是否结束仅由 nextCursor 是否为 null 决定。 */
data class ProviderCollectionPage<out T>(
    val items: List<T>,
    val nextCursor: String? = null
) {
    internal var diagnostics: ProviderCollectionPageDiagnostics? = null
        private set

    internal fun withDiagnostics(
        value: ProviderCollectionPageDiagnostics?
    ): ProviderCollectionPage<T> = apply {
        diagnostics = value
    }
}
