package ink.tenqui.flowtone.data.search

import android.util.Log
import ink.tenqui.flowtone.data.online.ProviderSearchCallResult
import ink.tenqui.flowtone.data.online.ProviderSearchCategory
import ink.tenqui.flowtone.data.online.ProviderSearchFailure
import ink.tenqui.flowtone.data.online.ProviderSearchLandingState
import ink.tenqui.flowtone.data.online.ProviderSearchRequest
import ink.tenqui.flowtone.data.online.normalizeProviderPaginationCursor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

interface ProviderSearchGateway {
    suspend fun searchPage(scope: SearchScope, request: ProviderSearchRequest): ProviderSearchCallResult
}

/** 仅协调 Provider 分页请求；状态仍直接写入现有 GlobalSearchUiState。 */
class ProviderSearchCoordinator(
    private val state: MutableStateFlow<GlobalSearchUiState>,
    private val gateway: ProviderSearchGateway,
    private val onFailure: (SearchScope, ProviderSearchCategory, Throwable) -> Unit = { _, _, _ -> }
) {
    suspend fun startSearch(keyword: String, scope: SearchScope, category: ProviderSearchCategory) {
        state.update { current ->
            current.copy(
                queryText = keyword,
                scope = scope,
                selectedProviderCategory = category,
                providerCategoryStates = ProviderSearchCategory.entries.associateWith { ProviderSearchCategoryState() },
                searchGeneration = current.searchGeneration + 1
            )
        }
        loadInitial()
    }

    fun invalidateAccountContext() {
        state.update { current ->
            current.copy(
                providerCategoryStates = ProviderSearchCategory.entries.associateWith {
                    ProviderSearchCategoryState()
                },
                landingState = ProviderSearchLandingState.Idle,
                isSearching = false,
                searchGeneration = current.searchGeneration + 1L
            )
        }
    }

    suspend fun selectCategory(category: ProviderSearchCategory) {
        state.update { it.copy(selectedProviderCategory = category) }
        loadInitial()
    }
    suspend fun loadInitial(acceptPreparedRequest: Boolean = false) {
        val current = state.value
        val category = current.selectedProviderCategory
        val categoryState = current.providerCategoryState(category)
        if (current.query.isBlank || current.scope == SearchScope.Local || categoryState.hasLoaded) return
        val requestWasPrepared = acceptPreparedRequest && categoryState.isInitialLoading
        if (categoryState.isInitialLoading && !requestWasPrepared) return
        load(category, null, current.searchGeneration, requestWasPrepared)
    }

    suspend fun loadMore(
        category: ProviderSearchCategory = state.value.selectedProviderCategory,
        manualRetry: Boolean = false
    ) {
        val current = state.value
        val categoryState = current.providerCategoryState(category)
        val allowed = if (manualRetry) categoryState.canRetryLoadMore else categoryState.canAutoLoadMore
        if (current.scope == SearchScope.Local || !allowed) return
        val cursor = normalizeProviderPaginationCursor(categoryState.nextCursor) ?: return
        load(category, cursor, current.searchGeneration, manualRetry = manualRetry)
    }

    private suspend fun load(
        category: ProviderSearchCategory,
        cursor: String?,
        generation: Long,
        requestWasPrepared: Boolean = false,
        manualRetry: Boolean = false
    ) {
        val before = state.value
        val keyword = before.query.text
        val scope = before.scope
        if (keyword.isBlank() || scope == SearchScope.Local) return
        val categoryState = before.providerCategoryState(category)
        if (cursor == null && (categoryState.hasLoaded || (categoryState.isInitialLoading && !requestWasPrepared))) return
        if (cursor != null) {
            val allowed = if (manualRetry) categoryState.canRetryLoadMore else categoryState.canAutoLoadMore
            if (!allowed || normalizeProviderPaginationCursor(categoryState.nextCursor) != cursor) return
        }
        if (!requestWasPrepared) {
            state.update { current ->
                if (!current.matches(generation, keyword, scope)) current
                else current.copy(providerCategoryStates = current.providerCategoryStates + (category to categoryState.startRequest(cursor)))
            }
        }
        val result = try {
            gateway.searchPage(scope, ProviderSearchRequest(keyword, category, cursor))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            ProviderSearchCallResult.Failure(error)
        }
        if (state.value.matches(generation, keyword, scope)) {
            val failures = when (result) {
                is ProviderSearchCallResult.Success -> result.failures
                is ProviderSearchCallResult.Failure -> result.failures.ifEmpty {
                    listOf(
                        ProviderSearchFailure(
                            extensionId = (scope as? SearchScope.Provider)?.extensionId,
                            exception = result.exception
                        )
                    )
                }
            }
            failures.forEach { failure ->
                onFailure(
                    failure.extensionId?.let(SearchScope::Provider) ?: scope,
                    category,
                    failure.exception
                )
            }
        }
        state.update { current ->
            if (!current.matches(generation, keyword, scope)) return@update current
            val previous = current.providerCategoryState(category)
            val next = when (result) {
                is ProviderSearchCallResult.Success -> {
                    logSearchDiagnostic(
                        "extension.music.search.page.state category=$category " +
                            "results=${result.page.results.size} " +
                            "hasNextCursor=${result.page.nextCursor != null} " +
                            "nextCursorLength=${result.page.nextCursor?.length ?: 0} " +
                            "allowNextPage=${scope != SearchScope.All}"
                    )
                    previous.acceptPage(result.page, scope != SearchScope.All).also { accepted ->
                        if (accepted.invalidCursorTerminated && !previous.invalidCursorTerminated) {
                            runCatching {
                                Log.w(
                                    "FlowtoneExtension",
                                    "extension.music.search.page.invalid_cursor category=$category " +
                                        "cursorLength=${result.page.nextCursor?.length ?: 0}"
                                )
                            }
                        }
                    }
                }
                is ProviderSearchCallResult.Failure -> previous.acceptFailure(
                    result.exception.stackTraceToString()
                )
            }
            logSearchDiagnostic(
                "extension.music.search.page.state.accepted category=$category " +
                    "hasNextCursor=${next.nextCursor != null} " +
                    "nextCursorLength=${next.nextCursor?.length ?: 0}"
            )
            current.copy(providerCategoryStates = current.providerCategoryStates + (category to next))
        }
    }
}

private fun logSearchDiagnostic(message: String) {
    // JVM tests 不提供 Android Log；真机上仍保留这条通用诊断日志。
    runCatching { Log.d("FlowtoneExtension", message) }
}

private fun GlobalSearchUiState.matches(generation: Long, keyword: String, scope: SearchScope): Boolean =
    searchGeneration == generation && query.text == keyword && this.scope == scope
