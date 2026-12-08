package ink.tenqui.flowtone.playback

import android.net.testUri
import androidx.media3.common.C
import androidx.media3.common.Player
import ink.tenqui.flowtone.core.model.Song
import ink.tenqui.flowtone.core.model.SourceType
import ink.tenqui.flowtone.core.online.ExtensionImage
import ink.tenqui.flowtone.core.online.ExtensionTrackRef
import ink.tenqui.flowtone.data.online.ProviderSong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionPlaybackQueueTest {
    @Test
    fun `provider next preserves order identity and current in mixed shuffled queue`() {
        val queue = SessionPlaybackQueue(shuffle = { it.reversed() })
        queue.replace(listOf(local("A", 0), online("B", 1), local("C", 2)), 1)
        queue.setOrderMode(PlaybackOrderMode.Shuffle)
        val current = queue.currentItem
        val first = online("D", 10).copy(persistentTrack = null, queueId = "unique-1")
        val second = first.copy(queueId = "unique-2")
        assertTrue(canAddProviderItemsNext(queue.sourceItems, listOf(first, second)))
        queue.addNext(listOf(first, second))
        assertEquals(current?.queueId, queue.currentItem?.queueId)
        assertEquals(listOf("unique-1", "unique-2"), queue.playbackItems.drop(queue.currentIndex + 1).take(2).map { it.queueId })
        assertEquals(first.runtimeProviderSong, queue.playbackItems[queue.currentIndex + 1].runtimeProviderSong)
        assertEquals(null, queue.playbackItems[queue.currentIndex + 1].persistentTrack)
    }

    @Test
    fun `invalid provider insertion leaves queue untouched`() {
        val queue = SessionPlaybackQueue()
        queue.replace(listOf(local("A", 0), online("B", 1)), 0)
        val before = queue.playbackItems.toList()
        val duplicate = online("C", 3).copy(queueId = before.first().queueId)
        assertFalse(canAddProviderItemsNext(queue.sourceItems, listOf(duplicate)))
        assertFalse(canAddProviderItemsNext(queue.sourceItems, listOf(local("D", 4))))
        assertEquals(before, queue.playbackItems)
    }

    @Test
    fun `provider next inserts after current without replacing mixed queue`() {
        val queue = SessionPlaybackQueue()
        val current = local("A", 0)
        val tail = online("B", 1)
        val next = listOf(online("C", 2), online("D", 3))
        queue.replace(listOf(current, tail), 0)
        queue.addNext(next)
        assertEquals(listOf("A", "C", "D", "B"), queue.playbackItems.map { it.presentation.title })
        assertEquals(current.queueId, queue.currentItem?.queueId)
        assertEquals("https://image/C", queue.playbackItems[1].extensionArtwork?.url)
        assertEquals("persistent-C", (queue.playbackItems[1].persistentTrack as ink.tenqui.flowtone.core.model.PersistentTrack.Online).persistentId)
    }

    @Test
    fun `empty queue starts at first inserted provider item`() {
        val queue = SessionPlaybackQueue()
        queue.addNext(listOf(online("B", 0), online("C", 1)))
        assertEquals("B", queue.currentItem?.presentation?.title)
        assertEquals(listOf("B", "C"), queue.playbackItems.map { it.presentation.title })
    }
    @Test
    fun `mixed logical queue keeps local and online items`() {
        val items = listOf(local("A", 0), online("B", 1), online("C", 2), local("D", 3))
        val queue = SessionPlaybackQueue()

        queue.replace(items, selectedIndex = 1)

        assertEquals(items.map { it.stableIdentity }, queue.sourceItems.map { it.stableIdentity })
        assertEquals(items.map { it.stableIdentity }, queue.playbackItems.map { it.stableIdentity })
        assertEquals("B", queue.currentItem?.presentation?.title)
    }

    @Test
    fun `next and previous traverse the logical mixed queue`() {
        val queue = SessionPlaybackQueue()
        queue.replace(listOf(local("A", 0), online("B", 1), online("C", 2), local("D", 3)), 0)

        val forward = mutableListOf(queue.currentItem?.presentation?.title)
        while (queue.nextIndex != null) forward += queue.select(queue.nextIndex!!)?.presentation?.title
        val reverse = mutableListOf(queue.currentItem?.presentation?.title)
        while (queue.previousIndex != null) reverse += queue.select(queue.previousIndex!!)?.presentation?.title

        assertEquals(listOf("A", "B", "C", "D"), forward)
        assertEquals(listOf("D", "C", "B", "A"), reverse)
    }

    @Test
    fun `shuffle owns effective order and keeps current logical identity`() {
        val queue = SessionPlaybackQueue(shuffle = { it.reversed() })
        queue.replace(listOf(local("A", 0), online("B", 1), online("C", 2), local("D", 3)), 1)

        queue.setOrderMode(PlaybackOrderMode.Shuffle)

        assertEquals(listOf("B", "D", "C", "A"), queue.playbackItems.map { it.presentation.title })
        assertEquals(0, queue.currentIndex)
        assertEquals("D", queue.playbackItems[queue.nextIndex!!].presentation.title)
    }

    @Test
    fun `repeat one changes mode without replacing queue identities`() {
        val items = listOf(local("A", 0), online("B", 1), local("C", 2))
        val queue = SessionPlaybackQueue()
        queue.replace(items, 1)
        val identities = queue.playbackItems.map { it.queueId }

        queue.setOrderMode(PlaybackOrderMode.RepeatOne)

        assertEquals(identities, queue.playbackItems.map { it.queueId })
        assertEquals("B", queue.currentItem?.presentation?.title)
        assertEquals(PlaybackOrderMode.RepeatOne, queue.orderMode)
    }

    @Test
    fun `stale A resolve cannot commit after B and C targets`() {
        val gate = PlaybackRequestGate()
        val a = gate.begin("A")
        gate.begin("B")
        val c = gate.begin("C")
        var committedTarget = "C"
        var playWhenReady = true

        if (gate.isCurrent(a, committedTarget)) {
            committedTarget = "A"
            playWhenReady = false
        }

        assertEquals("C", committedTarget)
        assertTrue(playWhenReady)
        assertFalse(gate.isCurrent(a, "C"))
        assertTrue(gate.isCurrent(c, "C"))
    }

    @Test
    fun `stale artwork cannot replace current artwork`() {
        val gate = PlaybackRequestGate()
        val old = gate.begin("A")
        val current = gate.begin("C")
        var artwork = byteArrayOf(3)

        if (gate.isCurrent(old, "C")) artwork = byteArrayOf(1)
        if (gate.isCurrent(current, "C")) artwork = byteArrayOf(4)

        assertTrue(artwork.contentEquals(byteArrayOf(4)))
    }

    @Test
    fun `system metadata exists before online resource resolution`() {
        val item = online("B", 1)

        val metadata = systemQueueMetadata(item)

        assertEquals(item.queueId, metadata.mediaId)
        assertEquals("B", metadata.title)
        assertEquals("Artist", metadata.artist)
        assertEquals(item.extensionLargeArtwork, metadata.artwork)
    }

    @Test
    fun `heart targets persistent identity and rejects runtime only identity`() {
        val persistent = online("B", 0)
        val runtimeOnly = persistent.copy(persistentTrack = null)

        assertSame(persistent.persistentTrack, likeCommandTarget(persistent))
        assertEquals(null, likeCommandTarget(runtimeOnly))
    }

    @Test
    fun `queue artwork presentation uses provider extension image`() {
        val item = online("B", 0)

        assertEquals("provider", item.extensionArtwork?.extensionId)
        assertEquals("https://image/B", item.extensionArtwork?.url)
        assertEquals("https://image/B-large", item.extensionLargeArtwork?.url)
    }

    @Test
    fun `activity recreation restores playback order from active session`() {
        assertEquals(
            PlaybackOrderConnectionAction.RestoreFromSession,
            playbackOrderConnectionAction(sessionQueueSize = 4, hasPendingRequest = false)
        )
        assertEquals(
            PlaybackOrderConnectionAction.ApplyInitialPreference,
            playbackOrderConnectionAction(sessionQueueSize = 0, hasPendingRequest = false)
        )
        assertEquals(
            PlaybackOrderConnectionAction.ApplyPendingRequest,
            playbackOrderConnectionAction(sessionQueueSize = 4, hasPendingRequest = true)
        )
    }

    @Test
    fun `prepare does not restart the same resolving logical target`() {
        assertFalse(
            shouldActivateForPrepare(
                currentQueueId = "B",
                resolvingQueueId = "B",
                resolvedQueueId = null
            )
        )
        assertTrue(
            shouldActivateForPrepare(
                currentQueueId = "C",
                resolvingQueueId = "B",
                resolvedQueueId = null
            )
        )
    }

    @Test
    fun `old controller snapshot cannot replace expected logical target`() {
        assertFalse(canApplyLogicalSnapshot(expectedQueueId = "B", snapshotQueueId = "A"))
        assertTrue(canApplyLogicalSnapshot(expectedQueueId = "B", snapshotQueueId = "B"))
        assertTrue(canApplyLogicalSnapshot(expectedQueueId = null, snapshotQueueId = "C"))
    }

    @Test
    fun `progress snapshot must belong to current logical queue identity`() {
        assertFalse(playbackProgressBelongsToCurrentTarget("B", "A"))
        assertTrue(playbackProgressBelongsToCurrentTarget("B", "B"))
        assertFalse(playbackProgressBelongsToCurrentTarget(null, "B"))
        assertFalse(playbackProgressBelongsToCurrentTarget("B", null))
    }

    @Test
    fun `reconnect snapshot restores an already playing session without a playback command`() {
        val snapshot = controllerPlaybackSnapshot(
            isPlaying = true,
            playWhenReady = true,
            playbackState = Player.STATE_READY,
            positionMs = 12_000L,
            bufferedPositionMs = 18_000L,
            durationMs = 200_000L
        )

        assertTrue(snapshot.isPlaying)
        assertTrue(snapshot.playWhenReady)
        assertFalse(snapshot.isBuffering)
        assertEquals(12_000L, snapshot.positionMs)
        assertEquals(18_000L, snapshot.bufferedPositionMs)
        assertEquals(200_000L, snapshot.durationMs)
    }

    @Test
    fun `reconnect snapshot preserves an already paused session`() {
        val snapshot = controllerPlaybackSnapshot(
            isPlaying = false,
            playWhenReady = false,
            playbackState = Player.STATE_BUFFERING,
            positionMs = 5_000L,
            bufferedPositionMs = 6_000L,
            durationMs = C.TIME_UNSET
        )

        assertFalse(snapshot.isPlaying)
        assertFalse(snapshot.playWhenReady)
        assertTrue(snapshot.isBuffering)
        assertEquals(0L, snapshot.durationMs)
    }

    @Test
    fun `unresolved seek keeps the latest position for its logical target`() {
        val first = PendingLogicalSeek("B", desiredSeekPositionMs(60_000L, 240_000L))
        val latest = PendingLogicalSeek("B", desiredSeekPositionMs(180_000L, 240_000L))

        assertEquals(60_000L, pendingSeekForTarget(first, "B"))
        assertEquals(180_000L, pendingSeekForTarget(latest, "B"))
    }

    @Test
    fun `pending seek is isolated from a later logical target`() {
        val pendingForB = PendingLogicalSeek("B", desiredSeekPositionMs(120_000L, 0L))

        assertEquals(120_000L, pendingSeekForTarget(pendingForB, "B"))
        assertEquals(null, pendingSeekForTarget(pendingForB, "C"))
    }

    @Test
    fun `unresolved seek clamps known duration but retains unknown duration position`() {
        assertEquals(1_000L, desiredSeekPositionMs(positionMs = 2_000L, durationMs = 1_000L))
        assertEquals(2_000L, desiredSeekPositionMs(positionMs = 2_000L, durationMs = 0L))
        assertEquals(0L, desiredSeekPositionMs(positionMs = -1L, durationMs = 0L))
    }

    @Test
    fun `handle seek target is retained for unresolved logical item`() {
        val pendingSeek = PendingLogicalSeek(
            queueId = "B",
            positionMs = desiredSeekPositionMs(positionMs = 120_000L, durationMs = 240_000L)
        )

        assertEquals(120_000L, pendingSeekForTarget(pendingSeek, "B"))
    }

    @Test
    fun `resolve commit uses latest pending seek as its initial position`() {
        val latestPendingSeek = PendingLogicalSeek("B", 120_000L)

        assertEquals(120_000L, pendingSeekForTarget(latestPendingSeek, "B"))
    }

    @Test
    fun `appendForSession in sequence mode preserves current song and deduplicates`() {
        val queue = SessionPlaybackQueue()
        queue.replace(
            items = listOf(online("A", 0), online("B", 1), online("C", 2)),
            selectedIndex = 1,
            mode = PlaybackOrderMode.Sequence,
            queueSessionId = 7L
        )

        val added = queue.appendForSession(
            expectedSessionId = 7L,
            items = listOf(online("B", 1), online("D", 3), online("E", 4))
        )

        assertEquals(2, added)
        assertEquals(1, queue.currentIndex)
        assertEquals("B", queue.currentItem?.presentation?.title)
        assertEquals(listOf("A", "B", "C", "D", "E"), queue.sourceItems.map { it.presentation.title })
        assertEquals(listOf("A", "B", "C", "D", "E"), queue.playbackItems.map { it.presentation.title })
        assertEquals(listOf(0, 1, 2, 3, 4), queue.sourceItems.map { it.sourceIndex })
    }

    @Test
    fun `appendForSession in shuffle mode preserves history current song and existing upcoming relative order`() {
        val queue = SessionPlaybackQueue(
            shuffle = { it.reversed() },
            random = kotlin.random.Random(42)
        )
        queue.replace(
            items = (1..8).map { online("S$it", it - 1) },
            selectedIndex = 2,
            mode = PlaybackOrderMode.Shuffle,
            queueSessionId = 11L
        )
        // Advance two songs so indices 0..1 are already-played history and index 2 is current song
        queue.select(1)
        queue.select(2)
        val historyAndCurrentBefore = queue.playbackItems.subList(0, 3).map { it.queueId }
        val upcomingBefore = queue.playbackItems.subList(3, queue.playbackItems.size).map { it.queueId }

        val added = queue.appendForSession(
            expectedSessionId = 11L,
            items = (9..14).map { online("S$it", it - 1) }
        )

        assertEquals(6, added)
        assertEquals(2, queue.currentIndex)
        assertEquals(historyAndCurrentBefore, queue.playbackItems.subList(0, 3).map { it.queueId })
        val retainedUpcomingOrder = queue.playbackItems
            .drop(3)
            .map { it.queueId }
            .filter { it in upcomingBefore.toSet() }
        assertEquals(upcomingBefore, retainedUpcomingOrder)
        assertEquals(14, queue.sourceItems.size)
        assertEquals(14, queue.playbackItems.size)
    }

    @Test
    fun `appendForSession rejects mismatched session manual edits and cleared queue`() {
        val queue = SessionPlaybackQueue()
        queue.replace(
            items = listOf(online("A", 0), online("B", 1)),
            selectedIndex = 0,
            queueSessionId = 3L
        )

        // Wrong session ID is rejected
        assertEquals(0, queue.appendForSession(expectedSessionId = 2L, items = listOf(online("C", 2))))
        assertEquals(2, queue.playbackItems.size)

        // Manual removal marks queue edited and blocks subsequent background session append
        queue.removePlaybackRange(1, 2)
        assertTrue(queue.isManuallyEdited)
        assertEquals(0, queue.appendForSession(expectedSessionId = 3L, items = listOf(online("D", 3))))
        assertEquals(listOf("A"), queue.playbackItems.map { it.presentation.title })

        // Cleared queue blocks append
        queue.clear()
        assertEquals(0, queue.appendForSession(expectedSessionId = 3L, items = listOf(online("E", 4))))
        assertTrue(queue.playbackItems.isEmpty())
    }

    @Test
    fun `selectOnlinePreloadTargets stays bounded to preload window`() {
        val items = (1..500).map { online("Track-$it", it - 1) }
        val targets = selectOnlinePreloadTargets(
            playbackItems = items,
            currentIndex = 0,
            preloadCount = 2
        )
        assertEquals(listOf("Track-2", "Track-3"), targets.map { it.presentation.title })
    }

    private fun local(title: String, index: Int): PlaybackQueueItem {
        val song = song(title, SourceType.Local)
        return PlaybackQueueItem.local(song, PlaybackSource.LocalLibrary, index)
    }

    private fun online(title: String, index: Int): PlaybackQueueItem {
        val providerSong = ProviderSong(
            trackRef = ExtensionTrackRef("provider", title),
            title = title,
            artist = "Artist",
            durationMs = 1_000L,
            artwork = ExtensionImage("provider", "https://image/$title"),
            largeArtwork = ExtensionImage("provider", "https://image/$title-large"),
            persistentId = "persistent-$title",
            sourceHost = "music.example"
        )
        return PlaybackQueueItem.provider(
            providerSong,
            song(title, SourceType.Online),
            PlaybackSource.Search,
            index
        )
    }

    private fun song(title: String, sourceType: SourceType) = Song(
        id = title.first().code.toLong(),
        sourceType = sourceType,
        title = title,
        artist = "Artist",
        durationMs = 1_000L,
        uri = testUri("song-$title")
    )
}
