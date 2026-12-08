package ink.tenqui.flowtone.playback

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.core.content.ContextCompat
import ink.tenqui.flowtone.core.model.Song
import ink.tenqui.flowtone.core.model.SourceType
import ink.tenqui.flowtone.core.model.PersistentTrack
import ink.tenqui.flowtone.core.model.toPersistentTrack
import ink.tenqui.flowtone.core.online.ExtensionImage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class PlaybackSnapshot(
    val currentMediaItem: MediaItem?,
    val currentMediaItemIndex: Int,
    val mediaItemCount: Int,
    val queueMediaItems: List<MediaItem>,
    val isPlaying: Boolean,
    val playWhenReady: Boolean,
    val isBuffering: Boolean,
    val positionMs: Long,
    val bufferedPositionMs: Long,
    val durationMs: Long,
    val playbackOrderMode: PlaybackOrderMode,
    val logicalQueue: List<PlaybackQueueItem> = emptyList(),
    val sourceQueue: List<PlaybackQueueItem> = emptyList()
)

internal data class PlaybackProgressSnapshot(
    val mediaId: String? = null,
    val positionMs: Long = 0L,
    val bufferedPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val belongsToCurrentLogicalTarget: Boolean = false
)

internal interface PlaybackSessionController {
    val playbackState: StateFlow<PlaybackState>
    val isConnected: StateFlow<Boolean>

    fun clearPendingPlaybackRequest()
    fun clearPlayback()
    fun playLogicalQueue(
        items: List<PlaybackQueueItem>,
        startIndex: Int,
        playWhenReady: Boolean = true,
        queueSessionId: Long = 0L
    )
    fun appendLogicalQueueItems(
        expectedQueueSessionId: Long,
        items: List<PlaybackQueueItem>,
        onResult: (Boolean) -> Unit = {}
    )
    fun isQueueSessionActive(expectedQueueSessionId: Long): Boolean
    fun playAt(index: Int, playWhenReady: Boolean = true): Boolean
    fun addSongsNext(songs: List<Song>, source: PlaybackSource = PlaybackSource.Unknown): Boolean
    fun addProviderItemsNext(items: List<PlaybackQueueItem>, onResult: (Boolean) -> Unit)
    fun appendSongsToQueue(songs: List<Song>, source: PlaybackSource = PlaybackSource.Unknown): Boolean
    fun updateCurrentSong(
        song: Song,
        extensionArtwork: ExtensionImage? = null,
        extensionLargeArtwork: ExtensionImage? = null,
        persistentTrack: PersistentTrack? = null
    )
    fun getPlaybackSnapshot(): PlaybackSnapshot?
    fun updateFromSnapshot(
        currentSong: Song,
        isPlaying: Boolean,
        playWhenReady: Boolean,
        isBuffering: Boolean,
        positionMs: Long,
        bufferedPositionMs: Long,
        durationMs: Long,
        playbackOrderMode: PlaybackOrderMode = getPlaybackOrderMode()
    )
    fun getPlaybackOrderMode(): PlaybackOrderMode
    fun togglePlayPause()
    fun setPlaybackOrderMode(mode: PlaybackOrderMode)
    fun seekTo(positionMs: Long)
    fun updateProgress(positionMs: Long, bufferedPositionMs: Long, durationMs: Long)
    fun playNext(playWhenReady: Boolean = false): Boolean
    fun playPrevious(playWhenReady: Boolean = false): Boolean
}

class PlaybackController(
    context: Context,
    initialPlaybackOrderMode: PlaybackOrderMode = PlaybackOrderMode.Sequence,
    private val onPlaybackEnded: () -> Unit,
    private val onMediaItemChanged: (String) -> Unit = {}
) : PlaybackSessionController {
    private val mainExecutor = ContextCompat.getMainExecutor(context.applicationContext)
    private val mediaControllerConnection = FlowtoneMediaControllerConnection(context.applicationContext)
    private val _playbackState = MutableStateFlow(
        PlaybackState(playbackOrderMode = initialPlaybackOrderMode)
    )
    private var pendingPlaybackRequest: PendingPlaybackRequest? = null
    private var pendingPlaybackOrderMode: PlaybackOrderMode? = null
    private var logicalPlaybackOrderMode: PlaybackOrderMode = initialPlaybackOrderMode
    private var logicalRequestGeneration = 0L
    private var activeQueueSessionId = 0L
    private var expectedLogicalTarget: ExpectedLogicalTarget? = null
    private var playbackStateMediaId: String? = null
    private var playbackErrorEventId = 0L
    private var isReleased = false
    private val setPlaybackOrderCommand = SessionCommand(
        ACTION_SET_PLAYBACK_ORDER,
        Bundle.EMPTY
    )

    override val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()
    override val isConnected: StateFlow<Boolean> = mediaControllerConnection.isConnected

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _playbackState.update {
                it.copy(isPlaying = isPlaying)
            }
            if (!isPlaying) {
                syncCurrentControllerPlaybackState()
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            _playbackState.update {
                it.copy(playWhenReady = playWhenReady)
            }
            if (!playWhenReady) {
                syncCurrentControllerPlaybackState()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val errorEventId = ++playbackErrorEventId
            _playbackState.update {
                it.withPlayerError(
                    message = error.message ?: "\u64ad\u653e\u5931\u8d25",
                    details = error.extras.getString(PlaybackErrorDetailsExtraKey)
                        ?: error.stackTraceToString(),
                    eventId = errorEventId
                )
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val ended = playbackState == Player.STATE_ENDED
            _playbackState.update {
                it.copy(
                    isPlaying = if (ended) false else it.isPlaying,
                    isBuffering = playbackState == Player.STATE_BUFFERING
                )
            }
            // Logical auto-advance is owned by SessionPlaybackPlayer, including online items.
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            Log.d(
                LOG_TAG,
                "onMediaItemTransition time=${SystemClock.elapsedRealtime()} " +
                    "mediaId=${mediaItem?.mediaId} reason=$reason"
            )
            syncLogicalQueueState()
            val mediaId = mediaItem?.mediaId
            if (!mediaId.isNullOrBlank()) {
                onMediaItemChanged(mediaId)
            }
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            syncPlaybackOrderMode()
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            syncPlaybackOrderMode()
            syncLogicalQueueState()
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            Log.d(
                LOG_TAG,
                "onTimelineChanged time=${SystemClock.elapsedRealtime()} " +
                    "windows=${timeline.windowCount} reason=$reason"
            )
            syncLogicalQueueState()
        }
    }

    init {
        mediaControllerConnection.connect(
            onConnected = { controller ->
                if (isReleased) {
                    return@connect
                }

                controller.addListener(listener)
                val pendingOrderMode = pendingPlaybackOrderMode
                when (playbackOrderConnectionAction(controller.mediaItemCount, pendingOrderMode != null)) {
                    PlaybackOrderConnectionAction.ApplyPendingRequest -> {
                        pendingPlaybackOrderMode = null
                        applyPlaybackOrderMode(controller, checkNotNull(pendingOrderMode))
                    }
                    PlaybackOrderConnectionAction.ApplyInitialPreference ->
                        applyPlaybackOrderMode(controller, logicalPlaybackOrderMode)
                    PlaybackOrderConnectionAction.RestoreFromSession ->
                        syncPlaybackOrderMode(controller)
                }
                playPendingRequest()
                syncLogicalQueueState(controller)
                syncControllerPlaybackState(controller)
            },
            onConnectionFailed = { error ->
                if (isReleased) {
                    return@connect
                }

                if (pendingPlaybackRequest is PendingPlaybackRequest.SingleSong) {
                    val errorEventId = ++playbackErrorEventId
                    _playbackState.update {
                        it.copy(
                            isPlaying = false,
                            playWhenReady = false,
                            isBuffering = false,
                            errorMessage = error.message ?: "\u64ad\u653e\u5668\u8fde\u63a5\u5931\u8d25",
                            errorDetails = error.stackTraceToString(),
                            errorEventId = errorEventId
                        )
                    }
                }
            }
        )
    }

    fun play(
        song: Song,
        source: PlaybackSource = PlaybackSource.Unknown
    ) {
        activeQueueSessionId = 0L
        val controller = currentControllerOrNull()
        if (controller == null) {
            setPendingSingleSong(song, source)
            return
        }

        runCatching {
            val mediaItem = song.toMediaItem(source)
            controller.setMediaItem(mediaItem)
            controller.prepare()
            controller.play()
            updatePlaybackStarted(song, mediaId = mediaItem.mediaId)
        }.onFailure { error ->
            updatePlaybackFailed(song, error)
        }
    }

    fun playQueue(
        songs: List<Song>,
        startIndex: Int,
        source: PlaybackSource = PlaybackSource.Unknown
    ) {
        if (songs.isEmpty() || startIndex !in songs.indices) {
            return
        }

        val controller = currentControllerOrNull()
        if (controller == null) {
            activeQueueSessionId = 0L
            pendingPlaybackRequest = PendingPlaybackRequest.Queue(songs, startIndex, source)
            return
        }

        playLogicalQueue(
            items = songs.mapIndexed { index, song ->
                PlaybackQueueItem.local(song, source, index)
            },
            startIndex = startIndex
        )
    }

    override fun playLogicalQueue(
        items: List<PlaybackQueueItem>,
        startIndex: Int,
        playWhenReady: Boolean,
        queueSessionId: Long
    ) {
        if (items.isEmpty() || startIndex !in items.indices) return
        val normalizedSessionId = queueSessionId.coerceAtLeast(0L)
        activeQueueSessionId = normalizedSessionId
        val controller = currentControllerOrNull()
        if (controller == null) {
            pendingPlaybackRequest = PendingPlaybackRequest.LogicalQueue(
                items = items,
                startIndex = startIndex,
                playWhenReady = playWhenReady,
                queueSessionId = normalizedSessionId
            )
            val target = items[startIndex]
            updateCurrentSong(
                song = target.presentation,
                extensionArtwork = target.extensionArtwork,
                extensionLargeArtwork = target.extensionLargeArtwork,
                persistentTrack = target.persistentTrack
            )
            _playbackState.update {
                it.copy(
                    sourceQueue = items.sortedBy(PlaybackQueueItem::sourceIndex),
                    playbackQueue = items,
                    currentQueueIndex = startIndex,
                    currentQueueId = target.queueId,
                    playWhenReady = playWhenReady,
                    isBuffering = target.isOnline
                )
            }
            return
        }
        val mediaItems = items.mapIndexed { index, item ->
            PlaybackQueueMediaItemCodec.encode(
                item = item,
                queueSessionId = if (index == 0) normalizedSessionId else 0L
            )
        }
        val target = items[startIndex]
        val request = ExpectedLogicalTarget(++logicalRequestGeneration, target.queueId)
        expectedLogicalTarget = request
        runCatching {
            Log.d(
                LOG_TAG,
                "submit.before generation=${request.generation} expected=${request.queueId} " +
                    "current=${controller.currentMediaItem?.mediaId} count=${controller.mediaItemCount}"
            )
            controller.setMediaItems(mediaItems, startIndex, C.TIME_UNSET)
            Log.d(
                LOG_TAG,
                "submit.afterImmediate generation=${request.generation} expected=${request.queueId} " +
                    "current=${controller.currentMediaItem?.mediaId} count=${controller.mediaItemCount}"
            )
            applyPlaybackOrderMode(controller, logicalPlaybackOrderMode)
            controller.prepare()
            if (playWhenReady) controller.play() else controller.pause()
            updatePlaybackStarted(
                song = target.presentation,
                extensionArtwork = target.extensionArtwork,
                extensionLargeArtwork = target.extensionLargeArtwork,
                persistentTrack = target.persistentTrack,
                mediaId = target.queueId,
                playWhenReady = playWhenReady
            )
        }.onFailure {
            if (expectedLogicalTarget == request) expectedLogicalTarget = null
            updatePlaybackFailed(target.presentation, it)
        }
    }

    /** ViewModel 开始了更新的切歌请求时，丢弃尚未连接 Controller 的旧请求。 */
    override fun clearPendingPlaybackRequest() {
        pendingPlaybackRequest = null
    }

    override fun isQueueSessionActive(expectedQueueSessionId: Long): Boolean =
        expectedQueueSessionId > 0L && expectedQueueSessionId == activeQueueSessionId

    override fun appendLogicalQueueItems(
        expectedQueueSessionId: Long,
        items: List<PlaybackQueueItem>,
        onResult: (Boolean) -> Unit
    ) {
        if (!isQueueSessionActive(expectedQueueSessionId) || items.isEmpty()) {
            onResult(false)
            return
        }
        val controller = currentControllerOrNull()
        if (controller == null) {
            val pending = pendingPlaybackRequest as? PendingPlaybackRequest.LogicalQueue
            if (pending == null || pending.queueSessionId != expectedQueueSessionId) {
                onResult(false)
                return
            }
            val mergedItems = pending.items + items
            pendingPlaybackRequest = pending.copy(items = mergedItems)
            _playbackState.update { state ->
                state.copy(
                    sourceQueue = mergedItems.sortedBy(PlaybackQueueItem::sourceIndex),
                    playbackQueue = mergedItems
                )
            }
            onResult(true)
            return
        }
        val request = runCatching {
            val payload = ArrayList(items.map { PlaybackQueueMediaItemCodec.encode(it).toBundle() })
            controller.sendCustomCommand(
                SessionCommand(ACTION_APPEND_LOGICAL_QUEUE_ITEMS, Bundle.EMPTY),
                Bundle().apply {
                    putLong(EXTRA_QUEUE_SESSION_ID, expectedQueueSessionId)
                    putParcelableArrayList(EXTRA_PROVIDER_QUEUE_ITEMS, payload)
                }
            )
        }.getOrNull()
        if (request == null) {
            onResult(false)
            return
        }
        request.addListener(
            {
                val accepted = runCatching {
                    request.get().resultCode == SessionResult.RESULT_SUCCESS
                }.getOrDefault(false)
                if (!accepted && activeQueueSessionId == expectedQueueSessionId) {
                    activeQueueSessionId = 0L
                }
                onResult(accepted)
            },
            mainExecutor
        )
    }

    override fun addSongsNext(
        songs: List<Song>,
        source: PlaybackSource
    ): Boolean {
        if (songs.isEmpty()) return false
        val controller = currentControllerOrNull() ?: return false
        val currentIndex = controller.currentMediaItemIndex
        if (currentIndex == C.INDEX_UNSET) return false
        return runCatching {
            controller.addMediaItems(
                currentIndex + 1,
                songs.mapIndexed { offset, song ->
                    PlaybackQueueMediaItemCodec.encode(
                        PlaybackQueueItem.local(
                            song = song,
                            source = source,
                            sourceIndex = controller.mediaItemCount + offset
                        )
                    )
                }
            )
            activeQueueSessionId = 0L
            true
        }.getOrDefault(false)
    }

    override fun addProviderItemsNext(items: List<PlaybackQueueItem>, onResult: (Boolean) -> Unit) {
        val controller = currentControllerOrNull()
        if (controller == null || items.isEmpty()) {
            onResult(false)
            return
        }
        activeQueueSessionId = 0L
        val request = runCatching {
            val payload = ArrayList(items.map { PlaybackQueueMediaItemCodec.encode(it).toBundle() })
            controller.sendCustomCommand(
                SessionCommand(ACTION_ADD_PROVIDER_NEXT, Bundle.EMPTY),
                Bundle().apply { putParcelableArrayList(EXTRA_PROVIDER_QUEUE_ITEMS, payload) }
            )
        }.getOrNull()
        if (request == null) {
            onResult(false)
            return
        }
        request.addListener({
            onResult(runCatching { request.get().resultCode == SessionResult.RESULT_SUCCESS }.getOrDefault(false))
        }, mainExecutor)
    }

    override fun appendSongsToQueue(
        songs: List<Song>,
        source: PlaybackSource
    ): Boolean {
        if (songs.isEmpty()) return false
        val controller = currentControllerOrNull() ?: return false
        return runCatching {
            controller.addMediaItems(songs.mapIndexed { offset, song ->
                PlaybackQueueMediaItemCodec.encode(
                    PlaybackQueueItem.local(
                        song = song,
                        source = source,
                        sourceIndex = controller.mediaItemCount + offset
                    )
                )
            })
            activeQueueSessionId = 0L
            true
        }.getOrDefault(false)
    }

    override fun updateCurrentSong(
        song: Song,
        extensionArtwork: ExtensionImage?,
        extensionLargeArtwork: ExtensionImage?,
        persistentTrack: PersistentTrack?
    ) {
        playbackStateMediaId = currentControllerOrNull()?.currentMediaItem?.mediaId
        _playbackState.update {
            it.copy(
                currentSong = song,
                currentQueueId = playbackStateMediaId,
                currentTrack = persistentTrack
                    ?: song.takeIf { it.sourceType == SourceType.Local }?.toPersistentTrack(),
                extensionArtwork = extensionArtwork,
                extensionLargeArtwork = extensionLargeArtwork,
                positionMs = 0L,
                bufferedPositionMs = 0L,
                durationMs = song.durationMs.coerceAtLeast(0L)
            )
        }
    }

    override fun updateProgress(
        positionMs: Long,
        bufferedPositionMs: Long,
        durationMs: Long
    ) {
        _playbackState.update {
            it.copy(
                positionMs = positionMs.coerceAtLeast(0L),
                bufferedPositionMs = bufferedPositionMs.coerceAtLeast(0L),
                durationMs = durationMs.coerceAtLeast(0L)
            )
        }
    }

    fun updatePlaybackOrderMode(mode: PlaybackOrderMode) {
        logicalPlaybackOrderMode = mode
        _playbackState.update {
            it.copy(playbackOrderMode = mode)
        }
    }

    override fun updateFromSnapshot(
        currentSong: Song,
        isPlaying: Boolean,
        playWhenReady: Boolean,
        isBuffering: Boolean,
        positionMs: Long,
        bufferedPositionMs: Long,
        durationMs: Long,
        playbackOrderMode: PlaybackOrderMode
    ) {
        playbackStateMediaId = currentControllerOrNull()?.currentMediaItem?.mediaId
        _playbackState.update {
            it.copy(
                currentSong = currentSong,
                currentQueueId = playbackStateMediaId,
                isPlaying = isPlaying,
                playWhenReady = playWhenReady,
                isBuffering = isBuffering,
                positionMs = positionMs.coerceAtLeast(0L),
                bufferedPositionMs = bufferedPositionMs.coerceAtLeast(0L),
                durationMs = durationMs.coerceAtLeast(0L),
                playbackOrderMode = playbackOrderMode
            )
        }
    }

    fun getCurrentPositionMs(): Long {
        val snapshot = getProgressSnapshot()
        return snapshot.positionMs.takeIf { snapshot.belongsToCurrentLogicalTarget } ?: 0L
    }

    internal fun getProgressSnapshot(): PlaybackProgressSnapshot {
        val controller = currentControllerOrNull() ?: return PlaybackProgressSnapshot()
        val mediaId = controller.currentMediaItem?.mediaId
        val belongsToCurrentLogicalTarget = playbackProgressBelongsToCurrentTarget(
            currentQueueId = playbackStateMediaId,
            snapshotMediaId = mediaId
        )
        return PlaybackProgressSnapshot(
            mediaId = mediaId,
            positionMs = controller.currentPosition.coerceAtLeast(0L),
            bufferedPositionMs = controller.bufferedPosition.coerceAtLeast(0L),
            durationMs = safeDuration(controller.duration),
            belongsToCurrentLogicalTarget = belongsToCurrentLogicalTarget
        )
    }

    fun getCurrentPositionSnapshot(): PlaybackPositionSnapshot {
        val controller = currentControllerOrNull()
            ?: return PlaybackPositionSnapshot()
        return PlaybackPositionSnapshot(
            mediaId = controller.currentMediaItem?.mediaId,
            positionMs = controller.currentPosition.coerceAtLeast(0L)
        )
    }

    fun getDurationMs(): Long {
        val duration = currentControllerOrNull()?.duration ?: 0L
        return safeDuration(duration)
    }

    fun getBufferedPositionMs(): Long {
        val controller = currentControllerOrNull() ?: return 0L
        val expectedMediaId = playbackStateMediaId ?: return 0L
        if (controller.currentMediaItem?.mediaId != expectedMediaId) {
            return 0L
        }
        return controller.bufferedPosition.coerceAtLeast(0L)
    }

    override fun seekTo(positionMs: Long) {
        val controller = currentControllerOrNull() ?: return
        val targetPositionMs = positionMs.coerceAtLeast(0L)
        val seekInCurrentAvailable =
            controller.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
        Log.d(
            LOG_TAG,
            "seekTo.request targetPositionMs=$targetPositionMs current=${controller.currentMediaItem?.mediaId} " +
                "seekInCurrentAvailable=$seekInCurrentAvailable"
        )
        controller.seekTo(targetPositionMs)
    }

    override fun getPlaybackSnapshot(): PlaybackSnapshot? {
        val controller = currentControllerOrNull() ?: return null
        val mediaItemCount = controller.mediaItemCount
        val queueMediaItems = (0 until mediaItemCount).mapNotNull { index ->
            runCatching { controller.getMediaItemAt(index) }.getOrNull()
        }

        return PlaybackSnapshot(
            currentMediaItem = controller.currentMediaItem,
            currentMediaItemIndex = controller.currentMediaItemIndex,
            mediaItemCount = mediaItemCount,
            queueMediaItems = queueMediaItems,
            isPlaying = controller.isPlaying,
            playWhenReady = controller.playWhenReady,
            isBuffering = controller.playbackState == Player.STATE_BUFFERING,
            positionMs = controller.currentPosition.coerceAtLeast(0L),
            bufferedPositionMs = controller.bufferedPosition.coerceAtLeast(0L),
            durationMs = safeDuration(controller.duration),
            playbackOrderMode = playbackOrderModeFromController(controller),
            logicalQueue = queueMediaItems.mapNotNull(PlaybackQueueMediaItemCodec::decode),
            sourceQueue = queueMediaItems.mapNotNull(PlaybackQueueMediaItemCodec::decode)
                .sortedBy(PlaybackQueueItem::sourceIndex)
        )
    }

    override fun playNext(playWhenReady: Boolean): Boolean {
        return skipToNext(playWhenReady)
    }

    fun skipToNext(playWhenReady: Boolean = false): Boolean {
        val controller = currentControllerOrNull() ?: return false
        return if (controller.hasNextMediaItem()) {
            expectLogicalTarget(controller.currentMediaItemIndex + 1, controller)
            controller.seekToNextMediaItem()
            if (playWhenReady) {
                resume()
            }
            true
        } else {
            false
        }
    }

    override fun playPrevious(playWhenReady: Boolean): Boolean {
        return skipToPrevious(playWhenReady)
    }

    fun skipToPrevious(playWhenReady: Boolean = false): Boolean {
        val controller = currentControllerOrNull() ?: return false
        return if (controller.hasPreviousMediaItem()) {
            expectLogicalTarget(controller.currentMediaItemIndex - 1, controller)
            controller.seekToPreviousMediaItem()
            if (playWhenReady) {
                resume()
            }
            true
        } else {
            false
        }
    }

    override fun getPlaybackOrderMode(): PlaybackOrderMode {
        val controller = currentControllerOrNull()
        pendingPlaybackOrderMode?.let { pendingMode ->
            if (controller != null) {
                pendingPlaybackOrderMode = null
                applyPlaybackOrderMode(controller, pendingMode)
                return pendingMode
            }
            return pendingMode
        }

        return controller?.let(::playbackOrderModeFromController)
            ?: logicalPlaybackOrderMode
    }

    override fun setPlaybackOrderMode(mode: PlaybackOrderMode) {
        val controller = currentControllerOrNull()
        if (controller == null) {
            pendingPlaybackOrderMode = mode
            updatePlaybackOrderMode(mode)
            return
        }

        pendingPlaybackOrderMode = null
        applyPlaybackOrderMode(controller, mode)
    }

    fun togglePlaybackOrderMode() {
        setPlaybackOrderMode(nextPlaybackOrderMode(getPlaybackOrderMode()))
    }

    fun play() {
        resume()
    }

    fun resume() {
        currentControllerOrNull()?.play()
        pendingPlaybackRequest = pendingPlaybackRequest.withPlayWhenReady(true)
        _playbackState.update {
            it.copy(
                playWhenReady = true,
                errorMessage = null,
                errorDetails = null
            )
        }
    }

    fun pause() {
        currentControllerOrNull()?.pause()
        pendingPlaybackRequest = pendingPlaybackRequest.withPlayWhenReady(false)
        _playbackState.update {
            it.copy(isPlaying = false, playWhenReady = false)
        }
    }

    fun getCurrentMediaItemIndex(): Int? {
        return currentControllerOrNull()?.currentMediaItemIndex
    }

    fun getUpcomingMediaIdsInPlaybackOrder(limit: Int): List<String>? {
        val controller = currentControllerOrNull() ?: return null
        if (limit <= 0 || controller.currentMediaItemIndex == C.INDEX_UNSET) {
            return emptyList()
        }

        val timeline = controller.currentTimeline
        val mediaIds = ArrayList<String>(limit)
        val visitedIndices = mutableSetOf(controller.currentMediaItemIndex)
        var index = controller.currentMediaItemIndex
        for (ignored in 0 until limit) {
            index = timeline.getNextWindowIndex(
                index,
                Player.REPEAT_MODE_OFF,
                controller.shuffleModeEnabled
            )
            if (index == C.INDEX_UNSET || !visitedIndices.add(index)) {
                break
            }
            controller.getMediaItemAt(index).mediaId
                .takeIf(String::isNotBlank)
                ?.let(mediaIds::add)
        }
        return mediaIds
    }

    fun getPreviousMediaIdsInPlaybackOrder(limit: Int): List<String>? {
        val controller = currentControllerOrNull() ?: return null
        if (limit <= 0 || controller.currentMediaItemIndex == C.INDEX_UNSET) {
            return emptyList()
        }

        val timeline = controller.currentTimeline
        val mediaIds = ArrayList<String>(limit)
        val visitedIndices = mutableSetOf(controller.currentMediaItemIndex)
        var index = controller.currentMediaItemIndex
        for (ignored in 0 until limit) {
            index = timeline.getPreviousWindowIndex(
                index,
                Player.REPEAT_MODE_OFF,
                controller.shuffleModeEnabled
            )
            if (index == C.INDEX_UNSET || !visitedIndices.add(index)) {
                break
            }
            controller.getMediaItemAt(index).mediaId
                .takeIf(String::isNotBlank)
                ?.let(mediaIds::add)
        }
        return mediaIds
    }

    override fun clearPlayback() {
        activeQueueSessionId = 0L
        pendingPlaybackRequest = null
        expectedLogicalTarget = null
        currentControllerOrNull()?.apply {
            pause()
            clearMediaItems()
        }
        playbackStateMediaId = null
        _playbackState.update { currentState ->
            currentState.copy(
                currentSong = null,
                currentTrack = null,
                extensionArtwork = null,
                extensionLargeArtwork = null,
                sourceQueue = emptyList(),
                playbackQueue = emptyList(),
                currentQueueIndex = -1,
                currentQueueId = null,
                isPlaying = false,
                playWhenReady = false,
                isBuffering = false,
                positionMs = 0L,
                bufferedPositionMs = 0L,
                durationMs = 0L
            )
        }
    }

    override fun togglePlayPause() {
        val controller = currentControllerOrNull()
        val playWhenReady = controller?.playWhenReady ?: playbackState.value.playWhenReady
        if (playWhenReady) {
            pause()
        } else {
            play()
        }
    }

    fun release() {
        if (isReleased) {
            return
        }

        isReleased = true
        pendingPlaybackRequest = null
        pendingPlaybackOrderMode = null
        currentControllerOrNull()?.removeListener(listener)
        mediaControllerConnection.release()
    }

    private fun currentControllerOrNull(): MediaController? {
        return mediaControllerConnection.currentController
    }

    private fun setPendingSingleSong(
        song: Song,
        source: PlaybackSource
    ) {
        pendingPlaybackRequest = PendingPlaybackRequest.SingleSong(song, source)
        playbackStateMediaId = null
        _playbackState.update {
            it.copy(
                currentSong = song,
                currentQueueId = null,
                isPlaying = false,
                playWhenReady = true,
                isBuffering = false,
                positionMs = 0L,
                bufferedPositionMs = 0L,
                durationMs = song.durationMs.coerceAtLeast(0L),
                errorMessage = null,
                errorDetails = null
            )
        }
    }

    private fun playPendingRequest() {
        when (val request = pendingPlaybackRequest) {
            is PendingPlaybackRequest.Queue -> {
                pendingPlaybackRequest = null
                playQueue(request.songs, request.startIndex, request.source)
            }

            is PendingPlaybackRequest.SingleSong -> {
                pendingPlaybackRequest = null
                play(request.song, request.source)
            }

            is PendingPlaybackRequest.LogicalQueue -> {
                pendingPlaybackRequest = null
                playLogicalQueue(
                    items = request.items,
                    startIndex = request.startIndex,
                    playWhenReady = request.playWhenReady,
                    queueSessionId = request.queueSessionId
                )
            }

            null -> Unit
        }
    }

    private fun updatePlaybackStarted(
        song: Song,
        extensionArtwork: ExtensionImage? = null,
        extensionLargeArtwork: ExtensionImage? = null,
        persistentTrack: PersistentTrack? = null,
        mediaId: String? = currentControllerOrNull()?.currentMediaItem?.mediaId,
        playWhenReady: Boolean = true
    ) {
        playbackStateMediaId = mediaId
        _playbackState.update {
            it.copy(
                currentSong = song,
                currentQueueId = mediaId,
                currentTrack = persistentTrack
                    ?: song.takeIf { it.sourceType == SourceType.Local }?.toPersistentTrack(),
                extensionArtwork = extensionArtwork,
                extensionLargeArtwork = extensionLargeArtwork,
                isPlaying = currentControllerOrNull()?.isPlaying == true,
                playWhenReady = playWhenReady,
                isBuffering = currentControllerOrNull()?.playbackState == Player.STATE_BUFFERING,
                positionMs = 0L,
                bufferedPositionMs = 0L,
                durationMs = song.durationMs.coerceAtLeast(0L),
                errorMessage = null,
                errorDetails = null
            )
        }
    }

    private fun updatePlaybackFailed(song: Song, error: Throwable) {
        playbackStateMediaId = null
        val errorEventId = ++playbackErrorEventId
        _playbackState.update {
            it.copy(
                currentSong = song,
                currentQueueId = null,
                isPlaying = false,
                playWhenReady = false,
                isBuffering = false,
                bufferedPositionMs = 0L,
                durationMs = song.durationMs.coerceAtLeast(0L),
                errorMessage = error.message ?: "\u64ad\u653e\u5931\u8d25",
                errorDetails = error.stackTraceToString(),
                errorEventId = errorEventId
            )
        }
    }

    private fun safeDuration(durationMs: Long): Long {
        return if (durationMs == C.TIME_UNSET || durationMs < 0L) {
            0L
        } else {
            durationMs
        }
    }

    private fun syncPlaybackOrderMode(
        controller: MediaController? = currentControllerOrNull()
    ) {
        controller ?: return
        updatePlaybackOrderMode(playbackOrderModeFromController(controller))
    }

    /** A newly attached listener does not receive the Session's existing stable state as callbacks. */
    private fun syncControllerPlaybackState(controller: MediaController) {
        val progressBelongsToCurrentTarget = playbackProgressBelongsToCurrentTarget(
            currentQueueId = playbackStateMediaId,
            snapshotMediaId = controller.currentMediaItem?.mediaId
        )
        val snapshot = controllerPlaybackSnapshot(
            isPlaying = controller.isPlaying,
            playWhenReady = controller.playWhenReady,
            playbackState = controller.playbackState,
            positionMs = controller.currentPosition,
            bufferedPositionMs = controller.bufferedPosition,
            durationMs = controller.duration
        )
        _playbackState.update { state ->
            state.copy(
                isPlaying = snapshot.isPlaying,
                playWhenReady = snapshot.playWhenReady,
                isBuffering = snapshot.isBuffering,
                positionMs = snapshot.positionMs
                    .takeIf { progressBelongsToCurrentTarget }
                    ?: state.positionMs,
                bufferedPositionMs = snapshot.bufferedPositionMs
                    .takeIf { progressBelongsToCurrentTarget }
                    ?: state.bufferedPositionMs,
                durationMs = snapshot.durationMs
                    .takeIf { progressBelongsToCurrentTarget && it > 0L }
                    ?: state.durationMs
            )
        }
    }

    private fun syncCurrentControllerPlaybackState() {
        currentControllerOrNull()?.let(::syncControllerPlaybackState)
    }

    override fun playAt(index: Int, playWhenReady: Boolean): Boolean {
        val controller = currentControllerOrNull() ?: return false
        if (index !in 0 until controller.mediaItemCount) return false
        return runCatching {
            expectLogicalTarget(index, controller)
            controller.seekTo(index, C.TIME_UNSET)
            if (playWhenReady) controller.play()
            true
        }.getOrDefault(false)
    }

    private fun syncLogicalQueueState(
        controller: MediaController? = currentControllerOrNull()
    ) {
        controller ?: return
        val logicalQueue = (0 until controller.mediaItemCount).mapNotNull { index ->
            runCatching { controller.getMediaItemAt(index) }
                .getOrNull()
                ?.let(PlaybackQueueMediaItemCodec::decode)
        }
        if (logicalQueue.isEmpty()) return
        val currentIndex = controller.currentMediaItemIndex
        val current = logicalQueue.getOrNull(currentIndex)
        val expected = expectedLogicalTarget
        Log.d(
            LOG_TAG,
            "sync attempt current=${current?.queueId} index=$currentIndex size=${logicalQueue.size} " +
                "expected=${expected?.queueId} generation=${expected?.generation}"
        )
        if (!canApplyLogicalSnapshot(expected?.queueId, current?.queueId)) {
            Log.d(LOG_TAG, "sync ignored stale current=${current?.queueId} expected=${expected?.queueId}")
            return
        }
        if (expected != null) expectedLogicalTarget = null
        playbackStateMediaId = current?.queueId
        _playbackState.update { state ->
            state.copy(
                currentSong = current?.presentation ?: state.currentSong,
                currentTrack = current?.persistentTrack,
                extensionArtwork = current?.extensionArtwork,
                extensionLargeArtwork = current?.extensionLargeArtwork,
                sourceQueue = logicalQueue.sortedBy(PlaybackQueueItem::sourceIndex),
                playbackQueue = logicalQueue,
                currentQueueIndex = currentIndex,
                currentQueueId = current?.queueId,
                durationMs = controller.duration.safeDurationOr(
                    current?.presentation?.durationMs ?: state.durationMs
                )
            )
        }
    }

    private fun Long.safeDurationOr(fallback: Long): Long =
        if (this == C.TIME_UNSET || this < 0L) fallback.coerceAtLeast(0L) else this

    private fun applyPlaybackOrderMode(
        controller: MediaController,
        mode: PlaybackOrderMode
    ) {
        val args = Bundle().apply {
            putString(EXTRA_PLAYBACK_ORDER_MODE, mode.name)
        }

        val commandResult = runCatching {
            controller.sendCustomCommand(setPlaybackOrderCommand, args)
        }
        if (commandResult.isFailure) {
            applyPlaybackOrderModeDirectly(controller, mode)
        }
    }

    private fun applyPlaybackOrderModeDirectly(
        controller: MediaController,
        mode: PlaybackOrderMode
    ) {
        when (mode) {
            PlaybackOrderMode.Sequence -> {
                controller.shuffleModeEnabled = false
                controller.repeatMode = Player.REPEAT_MODE_OFF
            }

            PlaybackOrderMode.RepeatOne -> {
                controller.repeatMode = Player.REPEAT_MODE_ONE
                controller.shuffleModeEnabled = false
            }

            PlaybackOrderMode.Shuffle -> {
                controller.shuffleModeEnabled = true
                controller.repeatMode = Player.REPEAT_MODE_OFF
            }
        }
    }

    private fun playbackOrderModeFromController(controller: MediaController): PlaybackOrderMode {
        return when {
            controller.repeatMode == Player.REPEAT_MODE_ONE -> PlaybackOrderMode.RepeatOne
            controller.shuffleModeEnabled -> PlaybackOrderMode.Shuffle
            else -> PlaybackOrderMode.Sequence
        }
    }

    private fun nextPlaybackOrderMode(mode: PlaybackOrderMode): PlaybackOrderMode {
        return when (mode) {
            PlaybackOrderMode.Sequence -> PlaybackOrderMode.RepeatOne
            PlaybackOrderMode.RepeatOne -> PlaybackOrderMode.Shuffle
            PlaybackOrderMode.Shuffle -> PlaybackOrderMode.Sequence
        }
    }

    private sealed interface PendingPlaybackRequest {
        data class SingleSong(
            val song: Song,
            val source: PlaybackSource
        ) : PendingPlaybackRequest

        data class Queue(
            val songs: List<Song>,
            val startIndex: Int,
            val source: PlaybackSource
        ) : PendingPlaybackRequest

        data class LogicalQueue(
            val items: List<PlaybackQueueItem>,
            val startIndex: Int,
            val playWhenReady: Boolean,
            val queueSessionId: Long = 0L
        ) : PendingPlaybackRequest
    }

    private fun PendingPlaybackRequest?.withPlayWhenReady(
        playWhenReady: Boolean
    ): PendingPlaybackRequest? = when (this) {
        is PendingPlaybackRequest.LogicalQueue -> copy(playWhenReady = playWhenReady)
        else -> this
    }

    private fun expectLogicalTarget(index: Int, controller: MediaController) {
        val queueId = runCatching { controller.getMediaItemAt(index) }
            .getOrNull()
            ?.let(PlaybackQueueMediaItemCodec::decode)
            ?.queueId
            ?: return
        expectedLogicalTarget = ExpectedLogicalTarget(++logicalRequestGeneration, queueId)
    }

    private data class ExpectedLogicalTarget(
        val generation: Long,
        val queueId: String
    )

    private companion object {
        const val LOG_TAG = "FlowtoneLogicalQueue"
    }
}

internal fun playbackProgressBelongsToCurrentTarget(
    currentQueueId: String?,
    snapshotMediaId: String?
): Boolean = currentQueueId != null && currentQueueId == snapshotMediaId
