package ink.tenqui.flowtone.playback

import kotlin.random.Random

internal fun canAddProviderItemsNext(existing: List<PlaybackQueueItem>, items: List<PlaybackQueueItem>): Boolean {
    val existingIds = existing.mapTo(mutableSetOf()) { it.queueId }
    return items.isNotEmpty() && items.all { it.runtimeProviderSong != null } &&
        items.map { it.queueId }.toSet().size == items.size && items.none { it.queueId in existingIds }
}

/** Service-owned logical queue. The exposed list is already in effective playback order. */
internal class SessionPlaybackQueue(
    private val shuffle: (List<PlaybackQueueItem>) -> List<PlaybackQueueItem> = { it.shuffled() },
    private val random: Random = Random.Default
) {
    private val knownQueueIds = HashSet<String>()
    private val knownStableIdentities = HashSet<String>()

    var sourceItems: List<PlaybackQueueItem> = emptyList()
        private set

    var playbackItems: List<PlaybackQueueItem> = emptyList()
        private set

    var currentIndex: Int = -1
        private set

    var orderMode: PlaybackOrderMode = PlaybackOrderMode.Sequence
        private set

    var queueSessionId: Long = 0L
        private set

    var isManuallyEdited: Boolean = false
        private set

    val currentItem: PlaybackQueueItem?
        get() = playbackItems.getOrNull(currentIndex)

    val previousIndex: Int?
        get() = (currentIndex - 1).takeIf { it in playbackItems.indices }

    val nextIndex: Int?
        get() = (currentIndex + 1).takeIf { it in playbackItems.indices }

    fun replace(
        items: List<PlaybackQueueItem>,
        selectedIndex: Int,
        mode: PlaybackOrderMode = orderMode,
        queueSessionId: Long = 0L
    ) {
        val normalized = items.mapIndexed { index, item -> item.withSourceIndex(index) }
        sourceItems = normalized
        syncKnownSetsFromSource()
        orderMode = mode
        this.queueSessionId = queueSessionId.coerceAtLeast(0L)
        isManuallyEdited = false
        val selected = normalized.getOrNull(selectedIndex)
        rebuild(selected?.queueId)
    }

    fun clear() {
        sourceItems = emptyList()
        playbackItems = emptyList()
        knownQueueIds.clear()
        knownStableIdentities.clear()
        currentIndex = -1
        queueSessionId = 0L
        isManuallyEdited = false
    }

    fun select(index: Int): PlaybackQueueItem? {
        if (index !in playbackItems.indices) return null
        currentIndex = index
        return playbackItems[index]
    }

    fun updateItem(updated: PlaybackQueueItem) {
        sourceItems = sourceItems.map { item ->
            if (item.queueId == updated.queueId) updated.withSourceIndex(item.sourceIndex) else item
        }
        playbackItems = playbackItems.map { item ->
            if (item.queueId == updated.queueId) updated.withSourceIndex(item.sourceIndex) else item
        }
    }

    fun setOrderMode(mode: PlaybackOrderMode) {
        if (mode == orderMode) return
        val currentQueueId = currentItem?.queueId
        orderMode = mode
        rebuild(currentQueueId)
    }

    fun append(items: List<PlaybackQueueItem>) {
        if (items.isEmpty()) return
        if (sourceItems.isEmpty() || currentIndex !in playbackItems.indices) {
            replace(items, 0, orderMode)
            isManuallyEdited = true
            return
        }
        isManuallyEdited = true
        val baseSourceIndex = sourceItems.size
        val normalizedNew = ArrayList<PlaybackQueueItem>(items.size)
        for (item in items) {
            val targetIndex = baseSourceIndex + normalizedNew.size
            val normalized = normalizeAppendedItem(item, targetIndex)
            knownQueueIds += normalized.queueId
            knownStableIdentities += normalized.stableIdentity
            normalizedNew += normalized
        }
        appendNormalizedItemsToQueues(normalizedNew)
    }

    /**
     * 针对匹配的逻辑队列会话增量追加尚未入队的歌曲。
     *
     * 队列已被新意图替换、已清空或发生过用户手动结构编辑时拒绝追加，避免晚到分页结果污染当前队列。
     */
    fun appendForSession(
        expectedSessionId: Long,
        items: List<PlaybackQueueItem>
    ): Int {
        if (expectedSessionId <= 0L ||
            expectedSessionId != queueSessionId ||
            isManuallyEdited ||
            items.isEmpty() ||
            sourceItems.isEmpty() ||
            currentIndex !in playbackItems.indices
        ) {
            return 0
        }
        val baseSourceIndex = sourceItems.size
        val accepted = ArrayList<PlaybackQueueItem>(items.size)
        for (item in items) {
            if (item.queueId in knownQueueIds || item.stableIdentity in knownStableIdentities) {
                continue
            }
            val targetIndex = baseSourceIndex + accepted.size
            val normalized = normalizeAppendedItem(item, targetIndex)
            if (normalized.queueId in knownQueueIds) {
                continue
            }
            knownQueueIds += normalized.queueId
            knownStableIdentities += normalized.stableIdentity
            accepted += normalized
        }
        if (accepted.isEmpty()) return 0
        appendNormalizedItemsToQueues(accepted)
        return accepted.size
    }

    fun addNext(items: List<PlaybackQueueItem>) {
        if (items.isEmpty()) return
        val current = currentItem
        if (current == null) {
            replace(items, 0, orderMode)
            isManuallyEdited = true
            return
        }
        isManuallyEdited = true
        val sourceInsertionIndex = (current.sourceIndex + 1).coerceIn(0, sourceItems.size)
        sourceItems = sourceItems.toMutableList().apply {
            addAll(sourceInsertionIndex, items)
        }.mapIndexed { index, item -> item.withSourceIndex(index) }
        syncKnownSetsFromSource()

        val currentQueueId = current.queueId
        if (orderMode == PlaybackOrderMode.Shuffle) {
            val normalizedById = sourceItems.associateBy(PlaybackQueueItem::queueId)
            val retained = playbackItems.mapNotNull { normalizedById[it.queueId] }.toMutableList()
            val playbackInsertionIndex = (currentIndex + 1).coerceIn(0, retained.size)
            retained.addAll(playbackInsertionIndex, items.mapIndexed { index, item ->
                item.withSourceIndex(sourceInsertionIndex + index)
            })
            playbackItems = retained
            currentIndex = playbackItems.indexOfFirst { it.queueId == currentQueueId }
        } else {
            rebuild(currentQueueId)
        }
    }

    fun removePlaybackRange(fromIndex: Int, toIndex: Int) {
        if (fromIndex !in 0..playbackItems.size || toIndex !in 0..playbackItems.size) return
        if (fromIndex >= toIndex) return
        val oldCurrentId = currentItem?.queueId
        val removedIds = playbackItems.subList(fromIndex, toIndex)
            .mapTo(mutableSetOf(), PlaybackQueueItem::queueId)
        val remainingSource = sourceItems.filterNot { it.queueId in removedIds }
        if (remainingSource.isEmpty()) {
            clear()
            return
        }
        isManuallyEdited = true
        val fallbackPlaybackIndex = fromIndex.coerceAtMost(playbackItems.size - removedIds.size - 1)
        val fallbackId = playbackItems.filterNot { it.queueId in removedIds }
            .getOrNull(fallbackPlaybackIndex)
            ?.queueId
        val selectedId = oldCurrentId?.takeUnless { it in removedIds } ?: fallbackId
        sourceItems = remainingSource.mapIndexed { index, item -> item.withSourceIndex(index) }
        syncKnownSetsFromSource()
        rebuild(selectedId)
    }

    private fun normalizeAppendedItem(
        item: PlaybackQueueItem,
        targetSourceIndex: Int
    ): PlaybackQueueItem {
        if (item.sourceIndex == targetSourceIndex && item.queueId !in knownQueueIds) {
            return item
        }
        val expectedDefaultQueueId = "${item.stableIdentity}@${item.sourceIndex}"
        val updatedQueueId = if (item.queueId == expectedDefaultQueueId || item.queueId in knownQueueIds) {
            "${item.stableIdentity}@$targetSourceIndex"
        } else {
            item.queueId
        }
        return item.copy(
            queueId = updatedQueueId,
            sourceIndex = targetSourceIndex
        )
    }

    private fun appendNormalizedItemsToQueues(accepted: List<PlaybackQueueItem>) {
        sourceItems = ArrayList<PlaybackQueueItem>(sourceItems.size + accepted.size).apply {
            addAll(sourceItems)
            addAll(accepted)
        }
        playbackItems = when (orderMode) {
            PlaybackOrderMode.Sequence,
            PlaybackOrderMode.RepeatOne -> {
                ArrayList<PlaybackQueueItem>(playbackItems.size + accepted.size).apply {
                    addAll(playbackItems)
                    addAll(accepted)
                }
            }

            PlaybackOrderMode.Shuffle -> interleaveIntoUpcomingPlaybackOrder(accepted)
        }
    }

    /**
     * 随机模式下保留 `0..currentIndex`（已播放历史 + 当前歌曲）不变，
     * 并保持既有待播序列的相对顺序，将新增歌曲均匀混入尚未播放的区间。
     */
    private fun interleaveIntoUpcomingPlaybackOrder(
        accepted: List<PlaybackQueueItem>
    ): List<PlaybackQueueItem> {
        val prefixEndExclusive = (currentIndex + 1).coerceIn(0, playbackItems.size)
        val existingUpcomingCount = playbackItems.size - prefixEndExclusive
        val shuffledNew = shuffle(accepted)
        val merged = ArrayList<PlaybackQueueItem>(playbackItems.size + shuffledNew.size)
        for (index in 0 until prefixEndExclusive) {
            merged += playbackItems[index]
        }
        var upcomingOffset = 0
        var newOffset = 0
        while (upcomingOffset < existingUpcomingCount && newOffset < shuffledNew.size) {
            val remainingUpcoming = existingUpcomingCount - upcomingOffset
            val remainingNew = shuffledNew.size - newOffset
            if (random.nextInt(remainingUpcoming + remainingNew) < remainingNew) {
                merged += shuffledNew[newOffset++]
            } else {
                merged += playbackItems[prefixEndExclusive + upcomingOffset++]
            }
        }
        while (upcomingOffset < existingUpcomingCount) {
            merged += playbackItems[prefixEndExclusive + upcomingOffset++]
        }
        while (newOffset < shuffledNew.size) {
            merged += shuffledNew[newOffset++]
        }
        return merged
    }

    private fun syncKnownSetsFromSource() {
        knownQueueIds.clear()
        knownStableIdentities.clear()
        for (item in sourceItems) {
            knownQueueIds += item.queueId
            knownStableIdentities += item.stableIdentity
        }
    }

    private fun rebuild(currentQueueId: String?) {
        playbackItems = when (orderMode) {
            PlaybackOrderMode.Sequence,
            PlaybackOrderMode.RepeatOne -> sourceItems
            PlaybackOrderMode.Shuffle -> {
                val current = sourceItems.firstOrNull { it.queueId == currentQueueId }
                val rest = sourceItems.filterNot { it.queueId == currentQueueId }
                if (current == null) shuffle(rest) else listOf(current) + shuffle(rest)
            }
        }
        currentIndex = when {
            playbackItems.isEmpty() -> -1
            currentQueueId == null -> 0
            else -> playbackItems.indexOfFirst { it.queueId == currentQueueId }
                .takeIf { it >= 0 } ?: 0
        }
    }
}
