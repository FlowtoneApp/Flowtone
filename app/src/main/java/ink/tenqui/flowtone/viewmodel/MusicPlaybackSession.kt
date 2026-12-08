package ink.tenqui.flowtone.viewmodel

import ink.tenqui.flowtone.core.model.PersistentTrack
import ink.tenqui.flowtone.core.model.Song
import ink.tenqui.flowtone.core.model.SourceType
import ink.tenqui.flowtone.core.model.toPersistentTrack
import ink.tenqui.flowtone.core.model.toPresentationSong
import ink.tenqui.flowtone.data.online.ProviderSong
import ink.tenqui.flowtone.data.online.toPresentationSong
import ink.tenqui.flowtone.playback.PlaybackOrderMode
import ink.tenqui.flowtone.playback.PlaybackQueueItem
import ink.tenqui.flowtone.playback.PlaybackSessionController
import ink.tenqui.flowtone.playback.PlaybackSource
import ink.tenqui.flowtone.playback.toPlaybackSource
import ink.tenqui.flowtone.playback.toSongOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 应用侧播放意图和队列展示映射；确认的播放事实始终来自 PlaybackController。 */
internal class MusicPlaybackSession(
    private val scope: CoroutineScope,
    private val playbackController: PlaybackSessionController,
    private val persistPlaybackOrderMode: (PlaybackOrderMode) -> Unit,
    private val localSongs: () -> List<Song>,
    private val onQueueChanged: () -> Unit,
    private val presentProviderSong: (ProviderSong) -> Song = ProviderSong::toPresentationSong,
    private val presentPersistentTrack: (PersistentTrack) -> Song? = {
        it.toPresentationSong(emptyList())
    }
) {
    private val playbackState = playbackController.playbackState
    private val _queueState = MutableStateFlow(PlaybackQueuePresentation())
    val queueState: StateFlow<PlaybackQueuePresentation> = _queueState.asStateFlow()
    private var sourceQueue: List<Song> = emptyList()
    private var playbackQueue: List<Song> = emptyList()
    private var sourceTrackQueue: List<QueueTrackEntry> = emptyList()
    private var playbackTrackQueue: List<QueueTrackEntry> = emptyList()
    private var currentQueueIndex = -1
    private var currentPlaybackSource: PlaybackSource = PlaybackSource.Unknown
    private var playbackOrderModeJob: Job? = null

    private var queueSessionSequence = 0L
    private var activeQueueSessionId = 0L
    private var activeQueueManuallyEdited = false
    private val activeQueueIdentities = HashSet<String>()
    private var nextLogicalSourceIndex = 0
    private val hydratedRuntimeSongs = HashMap<String, ProviderSong>()

    val currentQueueSessionId: Long
        get() = activeQueueSessionId

    fun start() {
        observeControllerConnection()
        observeLogicalQueue()
    }

    fun preloadSnapshot(): PlaybackPreloadSnapshot = PlaybackPreloadSnapshot(
        sourceQueue, playbackQueue, playbackTrackQueue, currentQueueIndex
    )

    fun prepareLibraryQueue(songs: List<Song>, preservePlayback: Boolean) {
        if (!preservePlayback && playbackState.value.playbackQueue.isEmpty()) {
            sourceQueue = songs
            sourceTrackQueue = songs.map { song -> QueueTrackEntry(song.toPersistentTrack(), song) }
            rebuildPlaybackQueueForMode(
                mode = playbackState.value.playbackOrderMode,
                currentSong = playbackState.value.currentSong
            )
        }
        _queueState.update {
            it.copy(sourceQueue = sourceQueue, playbackQueue = playbackQueue, currentQueueIndex = currentQueueIndex)
        }
    }

    fun publishConfirmedQueueIndex() {
        _queueState.update { it.copy(currentQueueIndex = confirmedPlaybackQueueIndex()) }
    }

    fun applyHydratedMetadata(hydratedByIdentity: Map<String, ProviderSong>) {
        if (hydratedByIdentity.isEmpty()) return
        var anyUpdated = false
        for ((identity, song) in hydratedByIdentity) {
            val previous = hydratedRuntimeSongs[identity]
            if (previous != song) {
                val matchedWithoutSameRuntime = sourceTrackQueue.any { entry ->
                    entry.stableIdentity == identity && entry.runtimeProviderSong != song
                }
                if (matchedWithoutSameRuntime) {
                    hydratedRuntimeSongs[identity] = song
                    anyUpdated = true
                }
            }
        }
        if (!anyUpdated) return
        sourceTrackQueue = sourceTrackQueue.map { entry ->
            hydratedRuntimeSongs[entry.stableIdentity]?.let { entry.copy(runtimeProviderSong = it) } ?: entry
        }
        playbackTrackQueue = playbackTrackQueue.map { entry ->
            hydratedRuntimeSongs[entry.stableIdentity]?.let { entry.copy(runtimeProviderSong = it) } ?: entry
        }
        publishPlaybackQueue()
    }

    fun isQueueSessionActive(expectedQueueSessionId: Long): Boolean =
        expectedQueueSessionId > 0L &&
            expectedQueueSessionId == activeQueueSessionId &&
            !activeQueueManuallyEdited &&
            sourceTrackQueue.isNotEmpty() &&
            playbackController.isQueueSessionActive(expectedQueueSessionId)

    fun markActiveQueueManuallyEdited() {
        activeQueueManuallyEdited = true
    }

    fun clearQueue() {
        activeQueueSessionId = 0L
        activeQueueManuallyEdited = false
        activeQueueIdentities.clear()
        nextLogicalSourceIndex = 0
        hydratedRuntimeSongs.clear()
        playbackController.clearPlayback()
        sourceQueue = emptyList()
        sourceTrackQueue = emptyList()
        playbackQueue = emptyList()
        playbackTrackQueue = emptyList()
        currentQueueIndex = -1
        currentPlaybackSource = PlaybackSource.Unknown
        publishPlaybackQueue()
        onQueueChanged()
    }

    private fun beginPlaybackRequest() {
        playbackController.clearPendingPlaybackRequest()
    }

    private fun rebuildPlaybackQueueForMode(
        mode: PlaybackOrderMode,
        currentSong: Song?
    ) {
        playbackQueue = buildPlaybackQueueForMode(sourceQueue, mode, currentSong)
        val entriesById = HashMap<Long, QueueTrackEntry>(sourceTrackQueue.size)
        val entriesByUri = HashMap<String, QueueTrackEntry>(sourceTrackQueue.size)
        for (entry in sourceTrackQueue) {
            val song = entry.presentation
            val uriKey = song.uri.toString()
            if (!entriesByUri.containsKey(uriKey)) {
                entriesByUri[uriKey] = entry
            }
            if (!entriesById.containsKey(song.id)) {
                entriesById[song.id] = entry
            }
        }
        playbackTrackQueue = playbackQueue.mapNotNull { queuedSong ->
            val uriKey = queuedSong.uri.toString()
            if (queuedSong.sourceType == SourceType.Online) {
                entriesByUri[uriKey] ?: entriesById[queuedSong.id]
            } else {
                entriesById[queuedSong.id] ?: entriesByUri[uriKey]
            }
        }
        currentQueueIndex = findSongIndex(playbackQueue, currentSong)
    }

    private fun buildPlaybackQueueForMode(
        queue: List<Song>,
        mode: PlaybackOrderMode,
        currentSong: Song?
    ): List<Song> {
        return when (mode) {
            PlaybackOrderMode.Shuffle -> buildShuffledPlaybackQueue(queue, currentSong)
            PlaybackOrderMode.Sequence,
            PlaybackOrderMode.RepeatOne -> queue
        }
    }

    private fun buildShuffledPlaybackQueue(
        queue: List<Song>,
        currentSong: Song?
    ): List<Song> {
        if (queue.isEmpty()) {
            return emptyList()
        }

        val officialCurrentSong = currentSong?.let { findSong(queue, it) }
        return if (officialCurrentSong == null) {
            queue.shuffled()
        } else {
            listOf(officialCurrentSong) + queue
                .filterNot { isSameSong(it, officialCurrentSong) }
                .shuffled()
        }
    }

    private fun findSong(queue: List<Song>, song: Song): Song? {
        return queue.firstOrNull { isSameSong(it, song) }
    }

    private fun findSongIndex(queue: List<Song>, song: Song?): Int {
        song ?: return -1
        return queue.indexOfFirst { isSameSong(it, song) }
    }

    private fun isSameSong(first: Song, second: Song): Boolean {
        if (first.sourceType != second.sourceType) return false
        val firstUri = first.uri.toString()
        val secondUri = second.uri.toString()
        if (first.sourceType == SourceType.Online) {
            if (firstUri.isNotEmpty() && secondUri.isNotEmpty()) {
                return firstUri == secondUri
            }
        }
        return first.id == second.id || firstUri == secondUri
    }

    fun handleLocalSongsDeleted(deletedSongs: List<Song>): Boolean {
        if (deletedSongs.isEmpty()) {
            return false
        }
        val currentSong = playbackState.value.currentSong
        if (currentSong != null && deletedSongs.any { deletedSong ->
                isSameSong(deletedSong, currentSong)
            }
        ) {
            clearQueue()
            return true
        }
        return false
    }

    fun playSong(
        song: Song,
        source: PlaybackSource = PlaybackSource.LocalLibrary
    ) {
        val queue = localSongs()
        val songIndex = queue.indexOfFirst { isSameSong(it, song) }
        if (songIndex == -1) {
            sourceQueue = listOf(song)
            sourceTrackQueue = listOf(QueueTrackEntry(song.toPersistentTrack(), song))
            playbackQueue = listOf(song)
            playbackTrackQueue = sourceTrackQueue
            playSongAt(index = 0, source = source)
            return
        }

        sourceQueue = queue
        sourceTrackQueue = queue.map { QueueTrackEntry(it.toPersistentTrack(), it) }
        rebuildPlaybackQueueForMode(
            mode = playbackState.value.playbackOrderMode,
            currentSong = song
        )
        val playbackIndex = findSongIndex(playbackQueue, song)
        playSongAt(index = playbackIndex, source = source)
    }

    fun playSongQueue(
        songs: List<Song>,
        startIndex: Int,
        source: PlaybackSource = PlaybackSource.Unknown
    ) {
        if (songs.isEmpty() || startIndex !in songs.indices) {
            return
        }

        val startSong = songs[startIndex]
        sourceQueue = songs
        sourceTrackQueue = songs.map { QueueTrackEntry(it.toPersistentTrack(), it) }
        rebuildPlaybackQueueForMode(
            mode = playbackState.value.playbackOrderMode,
            currentSong = startSong
        )
        val playbackIndex = findSongIndex(playbackQueue, startSong)
        playSongAt(index = playbackIndex, source = source)
    }

    fun playProviderSongQueue(
        queue: List<ProviderSong>,
        startIndex: Int,
        source: PlaybackSource
    ): Long? {
        val selected = queue.getOrNull(startIndex) ?: return null
        val displayQueue = queue.map(presentProviderSong)
        val selectedDisplaySong = displayQueue[startIndex]
        sourceQueue = displayQueue
        sourceTrackQueue = queue.zip(displayQueue) { providerSong, presentation ->
            QueueTrackEntry(providerSong.toPersistentTrack(), presentation, providerSong)
        }
        rebuildPlaybackQueueForMode(
            mode = playbackState.value.playbackOrderMode,
            currentSong = selectedDisplaySong
        )
        val selectedIndex = findSongIndex(playbackQueue, selectedDisplaySong)
        if (selectedIndex == -1) return null
        return playSongAt(index = selectedIndex, source = source)
    }

    fun appendProviderSongsToActiveQueue(
        expectedQueueSessionId: Long,
        incomingSongs: List<ProviderSong>,
        source: PlaybackSource,
        onSessionRejected: () -> Unit = {}
    ): IncrementalQueueAppendResult {
        if (!isQueueSessionActive(expectedQueueSessionId)) {
            return IncrementalQueueAppendResult(
                accepted = false,
                addedCount = 0,
                totalLogicalCount = sourceTrackQueue.size
            )
        }
        if (incomingSongs.isEmpty()) {
            return IncrementalQueueAppendResult(
                accepted = true,
                addedCount = 0,
                totalLogicalCount = nextLogicalSourceIndex
            )
        }
        val deltaLogicalItems = ArrayList<PlaybackQueueItem>(incomingSongs.size)
        for (providerSong in incomingSongs) {
            val presentation = presentProviderSong(providerSong)
            val entry = QueueTrackEntry(providerSong.toPersistentTrack(), presentation, providerSong)
            if (!activeQueueIdentities.add(entry.stableIdentity)) {
                continue
            }
            val sourceIndex = nextLogicalSourceIndex++
            deltaLogicalItems += entry.toPlaybackQueueItem(source, sourceIndex)
        }
        if (deltaLogicalItems.isEmpty()) {
            return IncrementalQueueAppendResult(
                accepted = true,
                addedCount = 0,
                totalLogicalCount = nextLogicalSourceIndex
            )
        }
        val predictedTotalCount = nextLogicalSourceIndex
        playbackController.appendLogicalQueueItems(
            expectedQueueSessionId = expectedQueueSessionId,
            items = deltaLogicalItems,
            onResult = { accepted ->
                if (!accepted && activeQueueSessionId == expectedQueueSessionId) {
                    activeQueueManuallyEdited = true
                    onSessionRejected()
                }
            }
        )
        return IncrementalQueueAppendResult(
            accepted = true,
            addedCount = deltaLogicalItems.size,
            totalLogicalCount = predictedTotalCount
        )
    }

    fun playQueueSong(song: Song) {
        val playbackIndex = findSongIndex(playbackQueue, song)
        if (playbackIndex != -1) {
            if (!playbackController.playAt(playbackIndex, playWhenReady = true)) {
                playSongAt(playbackIndex, source = currentPlaybackSource, preserveQueueSession = true)
            }
        }
    }

    fun addSongsToNext(songs: List<Song>): Boolean {
        if (songs.isEmpty()) return false
        val currentSong = playbackState.value.currentSong
        if (currentSong == null) {
            playSongQueue(songs, 0, PlaybackSource.Unknown)
            return true
        }
        markActiveQueueManuallyEdited()
        syncCurrentQueueIndex()
        val insertionIndex = (currentQueueIndex + 1).coerceIn(0, playbackQueue.size)
        if (!playbackController.addSongsNext(songs, currentPlaybackSource)) return false
        playbackQueue = playbackQueue.toMutableList().apply {
            addAll(insertionIndex, songs)
        }
        playbackTrackQueue = playbackTrackQueue.toMutableList().apply {
            addAll(insertionIndex, songs.map { QueueTrackEntry(it.toPersistentTrack(), it) })
        }
        sourceQueue = playbackQueue
        sourceTrackQueue = playbackTrackQueue
        publishPlaybackQueue()
        onQueueChanged()
        return true
    }

    fun addProviderSongsToNext(songs: List<ProviderSong>, onResult: (Boolean) -> Unit) {
        if (songs.isEmpty()) { onResult(false); return }
        markActiveQueueManuallyEdited()
        val items = songs.mapIndexed { index, song ->
            PlaybackQueueItem.provider(song, presentProviderSong(song), PlaybackSource.Unknown, index)
                .copy(queueId = java.util.UUID.randomUUID().toString())
        }
        playbackController.addProviderItemsNext(items, onResult)
    }

    fun appendSongsToQueue(songs: List<Song>): Boolean {
        if (songs.isEmpty()) return false
        if (playbackState.value.currentSong == null) {
            playSongQueue(songs, 0, PlaybackSource.Unknown)
            return true
        }
        markActiveQueueManuallyEdited()
        if (!playbackController.appendSongsToQueue(songs, currentPlaybackSource)) return false
        playbackQueue = playbackQueue + songs
        playbackTrackQueue = playbackTrackQueue + songs.map {
            QueueTrackEntry(it.toPersistentTrack(), it)
        }
        sourceQueue = playbackQueue
        sourceTrackQueue = playbackTrackQueue
        publishPlaybackQueue()
        onQueueChanged()
        return true
    }

    private fun playSongAt(
        index: Int,
        source: PlaybackSource = currentPlaybackSource,
        preserveQueueSession: Boolean = false
    ): Long? {
        if (playbackQueue.isEmpty() || index !in playbackQueue.indices) {
            currentQueueIndex = -1
            publishPlaybackQueue()
            return null
        }

        val selectedEntry = playbackTrackQueue.getOrNull(index) ?: return null
        beginPlaybackRequest()
        currentQueueIndex = index
        currentPlaybackSource = source
        val logicalItems = sourceTrackQueue.mapIndexed { sourceIndex, entry ->
            entry.toPlaybackQueueItem(source, sourceIndex)
        }
        val selectedSourceIndex = sourceTrackQueue.indexOfFirst { entry ->
            entry.stableIdentity == selectedEntry.stableIdentity
        }
        if (selectedSourceIndex == -1) return null

        val sessionId = if (preserveQueueSession && activeQueueSessionId > 0L && !activeQueueManuallyEdited) {
            activeQueueSessionId
        } else {
            ++queueSessionSequence
        }
        activeQueueSessionId = sessionId
        activeQueueManuallyEdited = false
        hydratedRuntimeSongs.clear()
        activeQueueIdentities.clear()
        for (entry in sourceTrackQueue) {
            activeQueueIdentities += entry.stableIdentity
        }
        nextLogicalSourceIndex = logicalItems.size

        playbackController.playLogicalQueue(
            items = logicalItems,
            startIndex = selectedSourceIndex,
            playWhenReady = true,
            queueSessionId = sessionId
        )
        publishPlaybackQueue()
        onQueueChanged()
        return sessionId
    }

    private fun syncCurrentQueueIndex() {
        val currentSong = playbackState.value.currentSong
        currentQueueIndex = if (currentSong == null) {
            -1
        } else {
            findSongIndex(playbackQueue, currentSong)
        }
    }

    fun syncCurrentSongFromMediaId(mediaId: String) {
        val songIndex = playbackQueue.indexOfFirst { song ->
            song.id.toString() == mediaId || song.uri.toString() == mediaId
        }
        if (songIndex == -1) {
            return
        }

        currentQueueIndex = songIndex
        playbackController.updateCurrentSong(playbackQueue[songIndex])
        publishPlaybackQueue()
        onQueueChanged()
    }

    private fun observeControllerConnection() {
        scope.launch {
            playbackController.isConnected.collect { connected ->
                if (connected) {
                    restoreFromControllerIfPossible()
                }
            }
        }
    }

    fun restoreFromControllerIfPossible() {
        val snapshot = playbackController.getPlaybackSnapshot() ?: return
        if (snapshot.logicalQueue.isNotEmpty()) {
            sourceTrackQueue = snapshot.sourceQueue.map(PlaybackQueueItem::toQueueTrackEntry)
            playbackTrackQueue = snapshot.logicalQueue.map(PlaybackQueueItem::toQueueTrackEntry)
            sourceQueue = sourceTrackQueue.map(QueueTrackEntry::presentation)
            playbackQueue = playbackTrackQueue.map(QueueTrackEntry::presentation)
            currentQueueIndex = snapshot.currentMediaItemIndex
                .coerceIn(0, playbackQueue.lastIndex.coerceAtLeast(0))
            currentPlaybackSource = snapshot.logicalQueue
                .getOrNull(currentQueueIndex)
                ?.source
                ?: PlaybackSource.Unknown
            publishPlaybackQueue()
            onQueueChanged()
            return
        }
        val currentMediaItem = snapshot.currentMediaItem ?: return
        val scannedSongs = localSongs()
        val currentSong = currentMediaItem.toSongOrNull(scannedSongs) ?: return
        currentPlaybackSource = currentMediaItem.toPlaybackSource()

        val restoredQueue = if (snapshot.queueMediaItems.isNotEmpty()) {
            snapshot.queueMediaItems.mapNotNull { mediaItem ->
                mediaItem.toSongOrNull(scannedSongs)
            }
        } else {
            listOf(currentSong)
        }
        if (restoredQueue.isEmpty()) {
            return
        }

        sourceQueue = restoredQueue
        playbackQueue = buildPlaybackQueueForMode(
            queue = sourceQueue,
            mode = snapshot.playbackOrderMode,
            currentSong = currentSong
        )
        currentQueueIndex = findSongIndex(playbackQueue, currentSong)
            .takeIf { it != -1 } ?: 0

        val duration = when {
            snapshot.durationMs > 0L -> snapshot.durationMs
            currentSong.durationMs > 0L -> currentSong.durationMs
            else -> 0L
        }
        val position = if (duration > 0L) {
            snapshot.positionMs.coerceIn(0L, duration)
        } else {
            0L
        }

        playbackController.updateFromSnapshot(
            currentSong = currentSong,
            isPlaying = snapshot.isPlaying,
            playWhenReady = snapshot.playWhenReady,
            isBuffering = snapshot.isBuffering,
            positionMs = position,
            bufferedPositionMs = snapshot.bufferedPositionMs.coerceIn(0L, duration),
            durationMs = duration,
            playbackOrderMode = snapshot.playbackOrderMode
        )
        publishPlaybackQueue()
        onQueueChanged()
    }

    fun reconcileCurrentSongWithLibrary() {
        val scannedSongs = localSongs()
        val currentSong = playbackState.value.currentSong ?: return
        val officialSong = scannedSongs.firstOrNull { isSameSong(it, currentSong) } ?: return

        sourceQueue = sourceQueue.map { queuedSong ->
            scannedSongs.firstOrNull { isSameSong(it, queuedSong) }
                ?: queuedSong
        }.ifEmpty {
            scannedSongs
        }
        playbackQueue = playbackQueue.map { queuedSong ->
            scannedSongs.firstOrNull { isSameSong(it, queuedSong) }
                ?: queuedSong
        }
        currentQueueIndex = playbackQueue.indexOfFirst { isSameSong(it, officialSong) }
        playbackController.updateFromSnapshot(
            currentSong = officialSong,
            isPlaying = playbackState.value.isPlaying,
            playWhenReady = playbackState.value.playWhenReady,
            isBuffering = playbackState.value.isBuffering,
            positionMs = playbackState.value.positionMs,
            bufferedPositionMs = playbackState.value.bufferedPositionMs,
            durationMs = playbackState.value.durationMs.takeIf { it > 0L }
                ?: officialSong.durationMs.coerceAtLeast(0L),
            playbackOrderMode = playbackState.value.playbackOrderMode
        )
        publishPlaybackQueue()
        onQueueChanged()
    }

    private fun publishPlaybackQueue() {
        val controllerState = playbackState.value
        val sourceItems = controllerState.sourceQueue.takeIf { it.isNotEmpty() }
            ?.let { items ->
                if (hydratedRuntimeSongs.isEmpty()) {
                    items
                } else {
                    items.map { item ->
                        if (item.runtimeProviderSong != null) {
                            item
                        } else {
                            hydratedRuntimeSongs[item.stableIdentity]
                                ?.let { item.copy(runtimeProviderSong = it) }
                                ?: item
                        }
                    }
                }
            }
            ?: sourceTrackQueue.mapIndexed { index, entry ->
                entry.toPlaybackQueueItem(currentPlaybackSource, index)
            }
        val playbackItems = controllerState.playbackQueue.takeIf { it.isNotEmpty() }
            ?.let { items ->
                if (hydratedRuntimeSongs.isEmpty()) {
                    items
                } else {
                    items.map { item ->
                        if (item.runtimeProviderSong != null) {
                            item
                        } else {
                            hydratedRuntimeSongs[item.stableIdentity]
                                ?.let { item.copy(runtimeProviderSong = it) }
                                ?: item
                        }
                    }
                }
            }
            ?: playbackTrackQueue.mapIndexed { index, entry ->
                entry.toPlaybackQueueItem(currentPlaybackSource, index)
            }
        _queueState.update {
            it.copy(
                sourceQueue = sourceQueue,
                playbackQueue = playbackQueue,
                sourceQueueItems = sourceItems,
                playbackQueueItems = playbackItems,
                currentQueueIndex = currentQueueIndex
            )
        }
    }

    private fun observeLogicalQueue() {
        scope.launch {
            playbackState
                .map { state ->
                    LogicalQueueSnapshot(
                        sourceQueue = state.sourceQueue,
                        playbackQueue = state.playbackQueue,
                        currentIndex = state.currentQueueIndex
                    )
                }
                .distinctUntilChanged()
                .collect { snapshot ->
                    if (snapshot.playbackQueue.isEmpty()) return@collect
                    sourceTrackQueue = snapshot.sourceQueue.map(PlaybackQueueItem::toQueueTrackEntry)
                    playbackTrackQueue = snapshot.playbackQueue.map(PlaybackQueueItem::toQueueTrackEntry)
                    sourceQueue = sourceTrackQueue.map(QueueTrackEntry::presentation)
                    playbackQueue = playbackTrackQueue.map(QueueTrackEntry::presentation)
                    currentQueueIndex = snapshot.currentIndex
                    publishPlaybackQueue()
                    onQueueChanged()
                }
        }
    }

    private fun confirmedPlaybackQueueIndex(): Int {
        val confirmedSong = playbackState.value.currentSong ?: return -1
        return findSongIndex(playbackQueue, confirmedSong)
    }

    fun playPersistentTrackQueue(
        tracks: List<PersistentTrack>,
        startIndex: Int,
        source: PlaybackSource = PlaybackSource.Unknown
    ) {
        if (startIndex !in tracks.indices) return
        val entries = tracks.mapNotNull(::queueEntryForPersistentTrack)
        val selectedIdentity = tracks[startIndex].identityKey
        val selectedEntry = entries.firstOrNull {
            it.persistentTrack?.identityKey == selectedIdentity
        } ?: run {
            publishTrackPlaybackError("该本地歌曲已不可用")
            return
        }
        sourceTrackQueue = entries.toList()
        sourceQueue = entries.map(QueueTrackEntry::presentation)
        rebuildPlaybackQueueForMode(
            playbackState.value.playbackOrderMode,
            selectedEntry.presentation
        )
        val index = playbackTrackQueue.indexOfFirst {
            it.persistentTrack?.identityKey == selectedIdentity
        }
        playSongAt(index, source)
    }

    fun playPersistentTrack(track: PersistentTrack) = playPersistentTrackQueue(listOf(track), 0)

    private fun queueEntryForPersistentTrack(track: PersistentTrack): QueueTrackEntry? = when (track) {
        is PersistentTrack.Local -> localSongs()
            .firstOrNull { it.id.toString() == track.songId }
            ?.let { QueueTrackEntry(track, it) }
        is PersistentTrack.Online -> QueueTrackEntry(
            track,
            requireNotNull(presentPersistentTrack(track))
        )
    }

    private fun publishTrackPlaybackError(message: String) {
        val confirmedQueueIndex = confirmedPlaybackQueueIndex()
        _queueState.update { state ->
            state.copy(
                trackPlaybackErrorMessage = message,
                trackPlaybackErrorEventId = state.trackPlaybackErrorEventId + 1L,
                currentQueueIndex = confirmedQueueIndex
            )
        }
    }

    fun togglePlayPause() {
        playbackController.togglePlayPause()
    }

    fun togglePlaybackOrderMode() {
        val currentMode = playbackState.value.playbackOrderMode
        val nextMode = when (currentMode) {
            PlaybackOrderMode.Sequence -> PlaybackOrderMode.RepeatOne
            PlaybackOrderMode.RepeatOne -> PlaybackOrderMode.Shuffle
            PlaybackOrderMode.Shuffle -> PlaybackOrderMode.Sequence
        }
        playbackOrderModeJob?.cancel()
        playbackOrderModeJob = scope.launch {
            applyPlaybackOrderMode(nextMode)
        }
    }

    private fun applyPlaybackOrderMode(mode: PlaybackOrderMode) {
        if (mode == playbackState.value.playbackOrderMode) {
            return
        }
        playbackController.setPlaybackOrderMode(mode)
        persistPlaybackOrderMode(mode)
    }

    fun seekTo(positionMs: Long) {
        val durationMs = playbackState.value.durationMs
        val clampedPosition = if (durationMs > 0L) {
            positionMs.coerceIn(0L, durationMs)
        } else {
            0L
        }

        playbackController.seekTo(clampedPosition)
        playbackController.updateProgress(
            positionMs = clampedPosition,
            bufferedPositionMs = playbackState.value.bufferedPositionMs,
            durationMs = durationMs
        )
    }

    fun playNext() {
        playNext(playWhenReady = true)
    }

    fun handlePlaybackEnded() {
        playNext(playWhenReady = false)
    }

    fun playPrevious() {
        if (playbackController.playPrevious(playWhenReady = true)) {
            return
        }

        syncCurrentQueueIndex()
        if (playbackQueue.isEmpty() || currentQueueIndex !in playbackQueue.indices) {
            return
        }

        val previousIndex = currentQueueIndex - 1
        if (previousIndex !in playbackQueue.indices) {
            return
        }

        playSongAt(index = previousIndex, preserveQueueSession = true)
    }

    private fun playNext(playWhenReady: Boolean) {
        if (playbackController.playNext(playWhenReady = playWhenReady)) {
            return
        }

        syncCurrentQueueIndex()
        if (playbackQueue.isEmpty() || currentQueueIndex !in playbackQueue.indices) {
            return
        }

        val nextIndex = currentQueueIndex + 1
        if (nextIndex !in playbackQueue.indices) {
            return
        }

        playSongAt(index = nextIndex, preserveQueueSession = true)
    }

    fun close() {
        playbackOrderModeJob?.cancel()
    }
}

internal data class IncrementalQueueAppendResult(
    val accepted: Boolean,
    val addedCount: Int,
    val totalLogicalCount: Int
)

internal data class QueueTrackEntry(
    val persistentTrack: PersistentTrack?,
    val presentation: Song,
    val runtimeProviderSong: ProviderSong? = null
) {
    val stableIdentity: String
        get() = persistentTrack?.identityKey
            ?: runtimeProviderSong?.trackRef?.let { "runtime:${it.extensionId}:${it.opaqueId}" }
            ?: "song:${presentation.sourceType}:${presentation.id}:${presentation.uri}"
}

internal data class PlaybackQueuePresentation(
    val sourceQueue: List<Song> = emptyList(),
    val playbackQueue: List<Song> = emptyList(),
    val sourceQueueItems: List<PlaybackQueueItem> = emptyList(),
    val playbackQueueItems: List<PlaybackQueueItem> = emptyList(),
    val currentQueueIndex: Int = -1,
    val trackPlaybackErrorMessage: String? = null,
    val trackPlaybackErrorEventId: Long = 0L
)

private data class LogicalQueueSnapshot(
    val sourceQueue: List<PlaybackQueueItem>,
    val playbackQueue: List<PlaybackQueueItem>,
    val currentIndex: Int
)

private fun QueueTrackEntry.toPlaybackQueueItem(
    source: PlaybackSource,
    sourceIndex: Int
): PlaybackQueueItem = when {
    runtimeProviderSong != null -> PlaybackQueueItem.provider(
        song = runtimeProviderSong,
        presentation = presentation,
        source = source,
        sourceIndex = sourceIndex
    )
    persistentTrack != null -> PlaybackQueueItem.persistent(
        track = persistentTrack,
        presentation = presentation,
        source = source,
        sourceIndex = sourceIndex
    )
    else -> PlaybackQueueItem.local(presentation, source, sourceIndex)
}

private fun PlaybackQueueItem.toQueueTrackEntry(): QueueTrackEntry = QueueTrackEntry(
    persistentTrack = persistentTrack,
    presentation = presentation,
    runtimeProviderSong = runtimeProviderSong
)

private fun ProviderSong.toPersistentTrack(): PersistentTrack.Online? {
    val identity = persistentTrackRef ?: return null
    return PersistentTrack.Online(
        sourceHost = identity.sourceHost,
        persistentId = identity.persistentId,
        cachedTitle = title,
        cachedArtist = artist,
        cachedDurationMs = durationMs
    )
}
