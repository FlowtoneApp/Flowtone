package ink.tenqui.flowtone.viewmodel

import android.util.Log
import ink.tenqui.flowtone.data.online.ProviderEntityIdentity
import ink.tenqui.flowtone.data.online.ProviderSong
import ink.tenqui.flowtone.data.online.providerScopedArtistSongs
import ink.tenqui.flowtone.data.online.sanitizePaginationDiagnosticText
import ink.tenqui.flowtone.playback.PlaybackSource

/**
 * 在线艺术家播放后的透明后台完整集合补齐器。
 *
 * 点击歌曲时立即基于当前有效分页缓存启动逻辑播放队列，并在仍存在有效下一页游标时，
 * 绑定当前逻辑队列会话身份（[queueSessionId]）在后台增量追加剩余远程歌曲。
 */
internal class ArtistPlaybackQueueCompleter(
    private val coordinator: ProviderLibraryCatalogCoordinator,
    private val startInitialPlayback: (
        queue: List<ProviderSong>,
        startIndex: Int,
        source: PlaybackSource
    ) -> Long?,
    private val appendToActiveQueue: (
        expectedQueueSessionId: Long,
        incomingSongs: List<ProviderSong>,
        source: PlaybackSource,
        onSessionRejected: () -> Unit
    ) -> IncrementalQueueAppendResult,
    private val isQueueSessionActive: (expectedQueueSessionId: Long) -> Boolean
) {
    private var taskSequence = 0L
    private var activeTask: ActiveCompletionTask? = null

    internal val hasActiveCompletion: Boolean
        get() = activeTask != null

    internal val activeQueueSessionId: Long?
        get() = activeTask?.queueSessionId

    fun playArtistSong(
        providerId: String,
        artistId: String,
        artistDisplayName: String,
        selectedSong: ProviderSong
    ) {
        val normalizedProviderId = providerId.trim()
        val normalizedArtistId = artistId.trim()
        if (normalizedProviderId.isEmpty() || normalizedArtistId.isEmpty()) return

        val artistIdentity = ProviderEntityIdentity(normalizedProviderId, normalizedArtistId)
        val safeArtistName = artistDisplayName.trim().ifBlank { "艺术家" }
        val playbackSource = PlaybackSource.providerArtist(
            providerId = normalizedProviderId,
            artistId = normalizedArtistId,
            displayName = safeArtistName
        )

        stopForNewPlaybackIntent()

        val existing = coordinator.currentArtistSongsPageState(artistIdentity)
        val cachedValidSongs = if (existing?.initialLoadState == ProviderCatalogLoadState.Loaded) {
            providerScopedArtistSongs(existing.items, normalizedProviderId)
        } else {
            emptyList()
        }
        val (initialQueue, selectedIndex) = buildInitialPlaybackQueue(
            cachedSongs = cachedValidSongs,
            selectedSong = selectedSong
        )

        val queueSessionId = startInitialPlayback(
            initialQueue,
            selectedIndex,
            playbackSource
        ) ?: return

        if (existing != null && existing.isEndReached) {
            return
        }
        if (existing != null && existing.hasProtocolError) {
            logQueueCompletionWarning(
                artistIdentity = artistIdentity,
                reason = "existing_protocol_error",
                totalLogicalCount = initialQueue.size
            )
            return
        }
        if (existing != null &&
            existing.initialLoadState == ProviderCatalogLoadState.Loaded &&
            existing.nextCursor == null
        ) {
            return
        }

        when (val inspection = coordinator.inspectArtistSongsForQueuePrep(artistIdentity)) {
            is ArtistSongsQueueSessionInspection.Unavailable -> {
                logQueueCompletionWarning(
                    artistIdentity = artistIdentity,
                    reason = "runtime_unavailable",
                    totalLogicalCount = initialQueue.size,
                    detail = inspection.message
                )
            }

            is ArtistSongsQueueSessionInspection.Ready -> {
                val latestPage = inspection.pageState
                if (latestPage != null && latestPage.hasProtocolError) {
                    logQueueCompletionWarning(
                        artistIdentity = artistIdentity,
                        reason = "existing_protocol_error",
                        totalLogicalCount = initialQueue.size
                    )
                    return
                }
                val knownIdentities = initialQueue.mapTo(HashSet()) { it.identity }
                var currentLogicalCount = initialQueue.size
                if (latestPage != null && latestPage.initialLoadState == ProviderCatalogLoadState.Loaded) {
                    val deltaSinceClick = providerScopedArtistSongs(latestPage.items, normalizedProviderId)
                        .filter { knownIdentities.add(it.identity) }
                    if (deltaSinceClick.isNotEmpty()) {
                        val syncOutcome = appendToActiveQueue(
                            queueSessionId,
                            deltaSinceClick,
                            playbackSource
                        ) {}
                        if (!syncOutcome.accepted) return
                        currentLogicalCount = syncOutcome.totalLogicalCount
                    }
                    if (latestPage.isEndReached || latestPage.nextCursor == null) {
                        return
                    }
                }

                val task = ActiveCompletionTask(
                    taskId = ++taskSequence,
                    queueSessionId = queueSessionId,
                    artistIdentity = artistIdentity,
                    playbackSource = playbackSource,
                    session = inspection.session,
                    knownIdentities = knownIdentities,
                    consumedCoordinatorCount = if (
                        latestPage?.initialLoadState == ProviderCatalogLoadState.Loaded
                    ) {
                        latestPage.items.size
                    } else {
                        0
                    },
                    logicalQueueCount = currentLogicalCount
                )
                activeTask = task
                attachToSession(task)
            }
        }
    }

    fun stopForNewPlaybackIntent() {
        val current = activeTask ?: return
        coordinator.detachArtistSongsQueuePrep(current.session)
        activeTask = null
        ++taskSequence
    }

    fun stopForManualQueueEdit() {
        val current = activeTask ?: return
        coordinator.detachArtistSongsQueuePrep(current.session)
        activeTask = null
        ++taskSequence
    }

    fun stopForRuntimeOrAccountChange() {
        val current = activeTask ?: return
        coordinator.detachArtistSongsQueuePrep(current.session)
        activeTask = null
        ++taskSequence
        logQueueCompletionWarning(
            artistIdentity = current.artistIdentity,
            reason = "runtime_changed",
            totalLogicalCount = current.logicalQueueCount
        )
    }

    fun close() {
        val current = activeTask ?: return
        coordinator.detachArtistSongsQueuePrep(current.session)
        activeTask = null
        ++taskSequence
    }

    private fun attachToSession(task: ActiveCompletionTask): Boolean {
        return coordinator.attachArtistSongsQueuePrep(
            session = task.session,
            listener = object : ArtistSongsQueuePrepListener {
                override fun onPageLoaded(
                    session: ArtistPaginationSessionKey,
                    items: List<ProviderSong>,
                    pageReceived: Int,
                    nextCursor: String?,
                    pausedAfterEmptyPages: Boolean
                ) {
                    if (!isTaskCurrent(task)) return
                    if (!coordinator.isArtistSongsSessionValid(session)) {
                        stopTaskIfCurrent(
                            task = task,
                            detach = true,
                            warningReason = "runtime_changed"
                        )
                        return
                    }
                    if (!isQueueSessionActive(task.queueSessionId)) {
                        stopTaskIfCurrent(task = task, detach = true)
                        return
                    }

                    val rawSlice = if (items.size >= task.consumedCoordinatorCount) {
                        items.subList(task.consumedCoordinatorCount, items.size)
                    } else {
                        items
                    }
                    task.consumedCoordinatorCount = items.size

                    val delta = ArrayList<ProviderSong>(rawSlice.size)
                    for (song in providerScopedArtistSongs(rawSlice, task.artistIdentity.providerId)) {
                        if (task.knownIdentities.add(song.identity)) {
                            delta += song
                        }
                    }

                    if (delta.isNotEmpty()) {
                        val outcome = appendToActiveQueue(
                            task.queueSessionId,
                            delta,
                            task.playbackSource
                        ) {
                            stopTaskIfCurrent(task = task, detach = true)
                        }
                        if (!outcome.accepted) {
                            stopTaskIfCurrent(task = task, detach = true)
                            return
                        }
                        task.logicalQueueCount = outcome.totalLogicalCount
                    }

                    if (!isTaskCurrent(task)) return
                    if (nextCursor == null) {
                        activeTask = null
                        ++taskSequence
                        return
                    }
                    if (pausedAfterEmptyPages) {
                        stopTaskIfCurrent(
                            task = task,
                            detach = false,
                            warningReason = "empty_page_limit"
                        )
                    }
                }

                override fun onInvalidCursor(
                    session: ArtistPaginationSessionKey,
                    items: List<ProviderSong>
                ) {
                    appendFinalItemsBeforeStopIfValid(task, session, items)
                    stopTaskIfCurrent(
                        task = task,
                        detach = false,
                        warningReason = "invalid_cursor"
                    )
                }

                override fun onFailed(
                    session: ArtistPaginationSessionKey,
                    items: List<ProviderSong>
                ) {
                    stopTaskIfCurrent(
                        task = task,
                        detach = false,
                        warningReason = "page_fetch_failed"
                    )
                }

                override fun onStale(session: ArtistPaginationSessionKey) {
                    stopTaskIfCurrent(
                        task = task,
                        detach = false,
                        warningReason = "runtime_changed"
                    )
                }
            }
        )
    }

    /**
     * 当某一页自身携带了合法的新歌曲，但其返回的 `nextCursor` 触发了重复/循环游标保护时，
     * 已通过归约的当页有效歌曲仍与 Coordinator 缓存保持一致地增量加入队列，随后立即终止后续分页。
     */
    private fun appendFinalItemsBeforeStopIfValid(
        task: ActiveCompletionTask,
        session: ArtistPaginationSessionKey,
        items: List<ProviderSong>
    ) {
        if (!isTaskCurrent(task)) return
        if (!coordinator.isArtistSongsSessionValid(session)) return
        if (!isQueueSessionActive(task.queueSessionId)) return
        val rawSlice = if (items.size >= task.consumedCoordinatorCount) {
            items.subList(task.consumedCoordinatorCount, items.size)
        } else {
            items
        }
        task.consumedCoordinatorCount = items.size
        val delta = ArrayList<ProviderSong>(rawSlice.size)
        for (song in providerScopedArtistSongs(rawSlice, task.artistIdentity.providerId)) {
            if (task.knownIdentities.add(song.identity)) {
                delta += song
            }
        }
        if (delta.isEmpty()) return
        val outcome = appendToActiveQueue(task.queueSessionId, delta, task.playbackSource) {}
        if (outcome.accepted && outcome.addedCount > 0) {
            task.logicalQueueCount = outcome.totalLogicalCount
        }
    }

    private fun isTaskCurrent(task: ActiveCompletionTask): Boolean =
        activeTask?.taskId == task.taskId && taskSequence == task.taskId

    private fun stopTaskIfCurrent(
        task: ActiveCompletionTask,
        detach: Boolean,
        warningReason: String? = null
    ) {
        if (!isTaskCurrent(task)) return
        if (detach) {
            coordinator.detachArtistSongsQueuePrep(task.session)
        }
        activeTask = null
        ++taskSequence
        if (warningReason != null) {
            logQueueCompletionWarning(
                artistIdentity = task.artistIdentity,
                reason = warningReason,
                totalLogicalCount = task.logicalQueueCount
            )
        }
    }

    private fun buildInitialPlaybackQueue(
        cachedSongs: List<ProviderSong>,
        selectedSong: ProviderSong
    ): Pair<List<ProviderSong>, Int> {
        if (cachedSongs.isEmpty()) {
            return listOf(selectedSong) to 0
        }
        val selectedIndex = cachedSongs.indexOfFirst { it.identity == selectedSong.identity }
        return if (selectedIndex >= 0) {
            cachedSongs to selectedIndex
        } else {
            (cachedSongs + selectedSong) to cachedSongs.size
        }
    }

    private class ActiveCompletionTask(
        val taskId: Long,
        val queueSessionId: Long,
        val artistIdentity: ProviderEntityIdentity,
        val playbackSource: PlaybackSource,
        val session: ArtistPaginationSessionKey,
        val knownIdentities: HashSet<ProviderEntityIdentity>,
        var consumedCoordinatorCount: Int,
        var logicalQueueCount: Int
    )
}

private const val LibraryLogTag = "FlowtoneLibrary"
private val DigitSequencePattern = Regex("""\d+""")
private val SafeShapePattern = Regex("""^[A-Za-z0-9:._<>-]+$""")

/** 严格脱敏实体标识：仅保留命名空间结构，隐藏具体数字 ID，拒绝输出任何 URL、查询串或长令牌。 */
private fun redactArtistIdShape(rawId: String): String {
    val trimmed = rawId.trim()
    if (trimmed.isEmpty()) return "empty"
    if ("://" in trimmed || '?' in trimmed || '&' in trimmed || '=' in trimmed || trimmed.length > 64) {
        return "<opaque>"
    }
    val shaped = trimmed.replace(DigitSequencePattern, "<digits>")
    return if (SafeShapePattern.matches(shaped)) shaped else "<opaque>"
}

private fun logQueueCompletionWarning(
    artistIdentity: ProviderEntityIdentity,
    reason: String,
    totalLogicalCount: Int,
    detail: String? = null
) {
    val detailSuffix = detail
        ?.let { " detail=\"${sanitizePaginationDiagnosticText(it)}\"" }
        .orEmpty()
    runCatching {
        Log.w(
            LibraryLogTag,
            "artist.queue_complete.stopped provider=${artistIdentity.providerId} " +
                "artistIdShape=${redactArtistIdShape(artistIdentity.remoteId)} " +
                "reason=$reason totalLogicalCount=$totalLogicalCount$detailSuffix"
        )
    }
}
