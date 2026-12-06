package ink.tenqui.flowtone.data.search

import android.net.Uri
import ink.tenqui.flowtone.core.model.Song
import ink.tenqui.flowtone.data.online.ProviderSearchItem
import ink.tenqui.flowtone.data.online.ProviderSearchCategory
import ink.tenqui.flowtone.data.online.ProviderSearchPage
import ink.tenqui.flowtone.data.online.ProviderSearchLandingState
import ink.tenqui.flowtone.data.online.normalizeProviderPaginationCursor

sealed interface SearchResult {
    data class SongResult(
        val song: Song,
        val stableOrder: Int
    ) : SearchResult

    data class ArtistResult(
        val artist: SearchArtist,
        val stableOrder: Int
    ) : SearchResult

    data class AlbumResult(
        val albumId: Long,
        val title: String,
        val artist: String,
        val artworkUri: Uri?,
        val songCount: Int,
        val stableOrder: Int
    ) : SearchResult

    data class PlaylistResult(
        val id: String,
        val title: String
    ) : SearchResult
}

data class SearchArtist(
    val id: String,
    val name: String,
    val songCount: Int,
    val stableOrder: Int,
    /** 用于在线头像匹配的一首本地代表歌曲。 */
    val representativeSongTitle: String = ""
)

data class SearchResults(
    val songs: List<Song> = emptyList(),
    val artists: List<SearchArtist> = emptyList(),
    val albums: List<SearchResult.AlbumResult> = emptyList()
) {
    companion object {
        val Empty = SearchResults()
    }
}

data class GlobalSearchUiState(
    val queryText: String = "",
    val scope: SearchScope = SearchScope.All,
    val providerOptions: List<SearchProviderOption> = emptyList(),
    val landingState: ProviderSearchLandingState = ProviderSearchLandingState.Idle,
    val isSearching: Boolean = false,
    val songResults: List<Song> = emptyList(),
    val artistResults: List<SearchArtist> = emptyList(),
    val albumResults: List<SearchResult.AlbumResult> = emptyList(),
    val selectedProviderCategory: ProviderSearchCategory = ProviderSearchCategory.Single,
    val providerCategoryStates: Map<ProviderSearchCategory, ProviderSearchCategoryState> =
        ProviderSearchCategory.entries.associateWith { ProviderSearchCategoryState() },
    val searchGeneration: Long = 0L
) {
    val query: SearchQuery
        get() = SearchQuery.from(queryText)

    val isEmptyQuery: Boolean
        get() = query.isBlank

    val hasNoResults: Boolean
        get() = !isEmptyQuery && !isSearching && songResults.isEmpty() && artistResults.isEmpty() &&
            albumResults.isEmpty() &&
            providerCategoryStates.values.all { it.items.isEmpty() }
}

data class ProviderSearchCategoryState(
    val items: List<ProviderSearchItem> = emptyList(),
    val nextCursor: String? = null,
    val isInitialLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val hasLoaded: Boolean = false,
    val error: String? = null,
    /** 当前在途分页请求的游标；失败后保留原 nextCursor 供用户主动重试，不计入已完成游标。 */
    val loadingCursor: String? = null,
    /** 已成功返回过的非空分页游标集合，用于检测 A -> A 与 A -> B -> A 循环。 */
    val completedCursors: Set<String> = emptySet(),
    val invalidCursorTerminated: Boolean = false
) {
    val canAutoLoadMore: Boolean
        get() = nextCursor != null &&
            !isInitialLoading &&
            !isLoadingMore &&
            error == null &&
            !invalidCursorTerminated

    val canRetryLoadMore: Boolean
        get() = nextCursor != null &&
            !isInitialLoading &&
            !isLoadingMore &&
            !invalidCursorTerminated
}

fun GlobalSearchUiState.providerCategoryState(category: ProviderSearchCategory): ProviderSearchCategoryState =
    providerCategoryStates[category] ?: ProviderSearchCategoryState()

internal fun ProviderSearchCategoryState.startRequest(cursor: String?): ProviderSearchCategoryState {
    val normalizedCursor = normalizeProviderPaginationCursor(cursor)
    return copy(
        isInitialLoading = normalizedCursor == null,
        isLoadingMore = normalizedCursor != null,
        loadingCursor = normalizedCursor,
        error = null
    )
}

internal fun ProviderSearchCategoryState.acceptPage(
    page: ProviderSearchPage,
    allowNextPage: Boolean
): ProviderSearchCategoryState {
    val requestedCursor = normalizeProviderPaginationCursor(loadingCursor)
    val updatedCompleted = if (requestedCursor != null) {
        completedCursors + requestedCursor
    } else {
        completedCursors
    }
    val candidateNextCursor = if (allowNextPage) {
        normalizeProviderPaginationCursor(page.nextCursor)
    } else {
        null
    }
    val duplicateCursor = candidateNextCursor != null &&
        (candidateNextCursor == requestedCursor || candidateNextCursor in updatedCompleted)
    return copy(
        items = (items + page.results).distinctBy { it.identity },
        nextCursor = if (duplicateCursor) null else candidateNextCursor,
        isInitialLoading = false,
        isLoadingMore = false,
        hasLoaded = true,
        error = null,
        loadingCursor = null,
        completedCursors = updatedCompleted,
        invalidCursorTerminated = duplicateCursor
    )
}

internal fun ProviderSearchCategoryState.acceptFailure(error: String): ProviderSearchCategoryState = copy(
    isInitialLoading = false,
    isLoadingMore = false,
    error = error,
    loadingCursor = null
)
