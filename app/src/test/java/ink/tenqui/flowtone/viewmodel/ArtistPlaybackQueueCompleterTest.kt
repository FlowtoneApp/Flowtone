package ink.tenqui.flowtone.viewmodel

import android.net.testUri
import ink.tenqui.flowtone.app.ArtistDestinationIdentity
import ink.tenqui.flowtone.app.SecondaryDestination
import ink.tenqui.flowtone.app.SecondaryNavigationState
import ink.tenqui.flowtone.app.activeProviderArtistDemand
import ink.tenqui.flowtone.app.dispatchProviderArtistSongClick
import ink.tenqui.flowtone.core.model.PersistentTrack
import ink.tenqui.flowtone.core.model.Song
import ink.tenqui.flowtone.core.model.SourceType
import ink.tenqui.flowtone.core.online.ExtensionImage
import ink.tenqui.flowtone.core.online.ExtensionTrackRef
import ink.tenqui.flowtone.data.listening.ListeningStatsSnapshot
import ink.tenqui.flowtone.data.online.DefaultArtistSongsPreviewCount
import ink.tenqui.flowtone.data.online.ExtensionRuntimeState
import ink.tenqui.flowtone.data.online.ProviderAlbum
import ink.tenqui.flowtone.data.online.ProviderCollectionPage
import ink.tenqui.flowtone.data.online.ProviderCollectionPageRequest
import ink.tenqui.flowtone.data.online.ProviderEntityIdentity
import ink.tenqui.flowtone.data.online.ProviderLikedSongs
import ink.tenqui.flowtone.data.online.ProviderPlaylist
import ink.tenqui.flowtone.data.online.ProviderSong
import ink.tenqui.flowtone.data.online.capability.AtomicCapabilityId
import ink.tenqui.flowtone.data.online.capability.CanonicalAtomicCapabilitySet
import ink.tenqui.flowtone.playback.PlaybackOrderMode
import ink.tenqui.flowtone.playback.PlaybackQueueItem
import ink.tenqui.flowtone.playback.PlaybackSessionController
import ink.tenqui.flowtone.playback.PlaybackSnapshot
import ink.tenqui.flowtone.playback.PlaybackSource
import ink.tenqui.flowtone.playback.PlaybackState
import ink.tenqui.flowtone.playback.SessionPlaybackQueue
import ink.tenqui.flowtone.playback.canAddProviderItemsNext
import ink.tenqui.flowtone.playback.selectOnlinePreloadTargets
import ink.tenqui.flowtone.ui.library.artistSongPreview
import ink.tenqui.flowtone.ui.player.QueueDisplayOrder
import ink.tenqui.flowtone.ui.player.buildQueueDisplayCache
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtistPlaybackQueueCompleterTest {

    @Test
    fun scenario01_firstPageCached47SongsWithNextCursorStartsPlaybackImmediatelyWithAll47CachedSongs() = runHarnessTest { harness ->
        val artist = ArtistDestinationIdentity.Provider(
            providerId = "sc",
            artistId = "soundcloud:users:90001",
            displayName = "Immediate Artist",
            avatar = null
        )
        val artistKey = ProviderEntityIdentity("sc", "soundcloud:users:90001")

        // Artist Home loads Page 1 -> 47 valid songs + nextCursor (preview only displays 10)
        val nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
        harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
        harness.settle()
        val page1Songs = (1..47).map { song("track-$it") }
        harness.gateway.artistSongCalls[0].result.complete(
            ProviderCollectionPage(items = page1Songs, nextCursor = "cursor-2")
        )
        harness.settle()

        val previewSongs = artistSongPreview(
            harness.coordinator.state.value.providerArtistSongPages.getValue(artistKey).items
        )
        assertEquals(DefaultArtistSongsPreviewCount, previewSongs.size)

        // Click 6th song on Artist Home -> MUST immediately start playing with all 47 cached songs
        dispatchProviderArtistSongClick(
            providerIdentity = artist,
            songs = previewSongs,
            index = 5,
            onProviderArtistSongClick = harness.completer::playArtistSong
        )
        harness.settle()

        assertEquals(1, harness.controller.playLogicalQueueCallCount)
        assertTrue(harness.controller.playbackState.value.isPlaying)
        assertTrue(harness.controller.playbackState.value.playWhenReady)
        assertEquals("Title track-6", harness.controller.playbackState.value.currentSong?.title)
        assertEquals(5, harness.controller.sessionQueue.currentIndex)
        assertEquals(47, harness.controller.sessionQueue.playbackItems.size)
        assertEquals(47, harness.assembleUiState().playbackQueueItems.size)
        assertEquals(47, harness.assembleUiState().sourceQueueItems.size)

        // Background completion already started for cursor-2 while song #6 is playing
        assertTrue(harness.completer.hasActiveCompletion)
        assertEquals(2, harness.gateway.artistSongCalls.size)
        assertEquals("cursor-2", harness.gateway.artistSongCalls[1].request.cursor)
    }

    @Test
    fun scenario02_19_20_backgroundCompletionTo1500SongsGrowsQueueAccuratelyWithoutEagerAudioResolutionAndMatchesQueueUi() =
        runHarnessTest(onlinePreloadCount = 2) { harness ->
            val artist = ArtistDestinationIdentity.Provider("sc", "soundcloud:users:1500", "Large Artist", null)
            val artistKey = ProviderEntityIdentity("sc", "soundcloud:users:1500")

            val nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
            harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            harness.settle()

            // Page 1 caches 47 valid songs + c2
            harness.gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage(
                    items = (1..47).map { song("s-$it") },
                    nextCursor = "c2"
                )
            )
            harness.settle()

            val preview = artistSongPreview(
                harness.coordinator.state.value.providerArtistSongPages.getValue(artistKey).items
            )
            dispatchProviderArtistSongClick(
                providerIdentity = artist,
                songs = preview,
                index = 0,
                onProviderArtistSongClick = harness.completer::playArtistSong
            )
            harness.settle()

            assertEquals(47, harness.controller.sessionQueue.playbackItems.size)
            assertEquals(1, harness.controller.playLogicalQueueCallCount)

            // Stream 29 more pages (48..1500 -> total 1,500 songs)
            var nextStart = 48
            var pageNumber = 2
            while (nextStart <= 1500) {
                val end = (nextStart + 50 - 1).coerceAtMost(1500)
                val nextCursor = if (end < 1500) "c${pageNumber + 1}" else null
                val callIndex = harness.gateway.artistSongCalls.lastIndex
                assertEquals("c$pageNumber", harness.gateway.artistSongCalls[callIndex].request.cursor)
                harness.gateway.artistSongCalls[callIndex].result.complete(
                    ProviderCollectionPage(
                        items = (nextStart..end).map { song("s-$it") },
                        nextCursor = nextCursor
                    )
                )
                harness.settle()

                // Verify UI queue cache matches true logical queue at every single page step
                val uiState = harness.assembleUiState()
                val queueCache = buildQueueDisplayCache(
                    playbackQueue = uiState.playbackQueueItems,
                    sourceQueue = uiState.sourceQueueItems
                )
                assertEquals(end, harness.controller.sessionQueue.playbackItems.size)
                assertEquals(end, queueCache.queueFor(QueueDisplayOrder.PlaybackOrder).size)
                assertEquals(end, queueCache.queueFor(QueueDisplayOrder.ListOrder).size)

                nextStart = end + 1
                pageNumber += 1
            }

            assertFalse(harness.completer.hasActiveCompletion)
            assertEquals(1500, harness.controller.sessionQueue.sourceItems.size)
            assertEquals(1500, harness.controller.sessionQueue.playbackItems.size)
            assertEquals((1..1500).map { "Title s-$it" }, harness.assembleUiState().sourceQueue.map { it.title })

            // Never resubmitted full MediaItem list via playLogicalQueue (1 initial + 30 incremental pages for 1,453 remaining songs)
            assertEquals(1, harness.controller.playLogicalQueueCallCount)
            assertEquals(30, harness.controller.incrementalAppendCallCount)

            // Scenario 19: Only current song (s-1) + bounded preload window (s-2, s-3) resolved audio resources!
            assertEquals(1, harness.controller.activeTargetActivationCount)
            assertEquals(
                setOf("runtime:sc:s-1@0", "runtime:sc:s-2@1", "runtime:sc:s-3@2"),
                harness.controller.resolvedAudioQueueIds
            )
        }

    @Test
    fun scenario03_04_incrementalAppendPreservesCurrentSongProgressAndPausedState() = runHarnessTest { harness ->
        val artist = ArtistDestinationIdentity.Provider("sc", "user-progress", "Progress Artist", null)

        val nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
        harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
        harness.settle()
        val page1 = (1..47).map { song("p-$it", durationMs = 240_000L) }
        harness.gateway.artistSongCalls[0].result.complete(
            ProviderCollectionPage(items = page1, nextCursor = "c2")
        )
        harness.settle()

        harness.completer.playArtistSong("sc", "user-progress", "Progress Artist", page1[3])
        harness.settle()

        val initialQueueId = harness.controller.playbackState.value.currentQueueId
        assertNotNull(initialQueueId)
        assertEquals(1, harness.controller.activeTargetActivationCount)

        // User seeks to 95.5s while playing; Page 2 appends -> current song & progress untouched
        harness.playbackSession.seekTo(95_500L)
        assertEquals(95_500L, harness.controller.playbackState.value.positionMs)

        harness.gateway.artistSongCalls[1].result.complete(
            ProviderCollectionPage(
                items = (48..95).map { song("p-$it", durationMs = 240_000L) },
                nextCursor = "c3"
            )
        )
        harness.settle()

        assertEquals(95, harness.controller.sessionQueue.playbackItems.size)
        assertEquals(initialQueueId, harness.controller.playbackState.value.currentQueueId)
        assertEquals("Title p-4", harness.controller.playbackState.value.currentSong?.title)
        assertEquals(95_500L, harness.controller.playbackState.value.positionMs)
        assertTrue(harness.controller.playbackState.value.playWhenReady)
        assertTrue(harness.controller.playbackState.value.isPlaying)
        assertEquals(1, harness.controller.activeTargetActivationCount)

        // Scenario 4: User pauses playback -> Page 3 appends -> MUST remain paused at exact progress
        harness.playbackSession.togglePlayPause()
        assertFalse(harness.controller.playbackState.value.playWhenReady)
        assertFalse(harness.controller.playbackState.value.isPlaying)

        harness.gateway.artistSongCalls[2].result.complete(
            ProviderCollectionPage(
                items = (96..120).map { song("p-$it", durationMs = 240_000L) },
                nextCursor = null
            )
        )
        harness.settle()

        assertEquals(120, harness.controller.sessionQueue.playbackItems.size)
        assertFalse(harness.controller.playbackState.value.playWhenReady)
        assertFalse(harness.controller.playbackState.value.isPlaying)
        assertEquals(95_500L, harness.controller.playbackState.value.positionMs)
        assertEquals(initialQueueId, harness.controller.playbackState.value.currentQueueId)
        assertEquals(1, harness.controller.activeTargetActivationCount)
    }

    @Test
    fun scenario05_06_browseAndBackgroundCompletionShareInFlightRunnerAndPageNavigationDoesNotTerminateCompletion() =
        runHarnessTest { harness ->
            val artist = ArtistDestinationIdentity.Provider("sc", "user-nav", "Nav Artist", null)
            val artistKey = ProviderEntityIdentity("sc", "user-nav")

            // Artist Home loads Page 1 with 4 songs (< 10 preview target) -> Browse automatically starts in-flight "c2"
            var nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
            harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            harness.settle()
            val page1 = (1..4).map { song("n-$it") }
            harness.gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage(items = page1, nextCursor = "c2")
            )
            harness.settle()
            assertEquals(2, harness.gateway.artistSongCalls.size)
            assertEquals("c2", harness.gateway.artistSongCalls[1].request.cursor)

            // Click song #2 while Browse's "c2" is still in-flight -> joins same runner (still 2 calls, NOT 3!)
            harness.completer.playArtistSong("sc", "user-nav", "Nav Artist", page1[1])
            harness.settle()
            assertEquals(4, harness.controller.sessionQueue.playbackItems.size)
            assertEquals(2, harness.gateway.artistSongCalls.size)

            // Scenario 6: User navigates to ArtistSongsPage, then exits secondary page completely back to MainTabs
            nav = nav.push(SecondaryDestination.ArtistSongs(artist))
            harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            nav = SecondaryNavigationState()
            harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            harness.coordinator.cancelArtistBrowseLoads(artistKey)
            harness.settle()

            // Background completion stays alive despite leaving artist pages!
            assertTrue(harness.completer.hasActiveCompletion)

            harness.gateway.artistSongCalls[1].result.complete(
                ProviderCollectionPage(items = (5..15).map { song("n-$it") }, nextCursor = "c3")
            )
            harness.settle()
            assertEquals(15, harness.controller.sessionQueue.playbackItems.size)
            assertEquals(3, harness.gateway.artistSongCalls.size)

            harness.gateway.artistSongCalls[2].result.complete(
                ProviderCollectionPage(items = (16..25).map { song("n-$it") }, nextCursor = null)
            )
            harness.settle()

            assertFalse(harness.completer.hasActiveCompletion)
            assertEquals(25, harness.controller.sessionQueue.playbackItems.size)
            assertEquals("Title n-2", harness.controller.playbackState.value.currentSong?.title)
        }

    @Test
    fun scenario07_08_newPlaybackIntentTerminatesOldCompletionAndBlocksLateResultsFromPollutingNewQueue() =
        runHarnessTest(
            localLibrary = listOf(
                localSong(101L, "Local Song 1"),
                localSong(102L, "Local Song 2")
            )
        ) { harness ->
            val localSong1 = localSong(101L, "Local Song 1")
            val artist = ArtistDestinationIdentity.Provider("sc", "user-old", "Old Artist", null)

            val nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
            harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            harness.settle()
            val page1 = (1..47).map { song("old-$it") }
            harness.gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage(items = page1, nextCursor = "old-c2")
            )
            harness.settle()

            // Navigate away so only background completion holds the session runner
            harness.coordinator.setActiveProviderArtistDemand(null)
            harness.completer.playArtistSong("sc", "user-old", "Old Artist", page1[0])
            harness.settle()
            val oldSessionId = requireNotNull(harness.completer.activeQueueSessionId)
            val inFlightOldCall = harness.gateway.artistSongCalls[1]
            assertEquals("old-c2", inFlightOldCall.request.cursor)

            // User starts a new local playback intent -> immediately terminates old completion
            harness.playLocalSongIntent(localSong1)
            harness.settle()

            assertFalse(harness.completer.hasActiveCompletion)
            assertFalse(harness.playbackSession.isQueueSessionActive(oldSessionId))
            assertEquals(listOf("Local Song 1", "Local Song 2"), harness.assembleUiState().playbackQueue.map { it.title })

            // Even if late result resolves AND a stale append with oldSessionId is attempted, new queue stays 100% clean
            inFlightOldCall.result.complete(
                ProviderCollectionPage(items = (48..90).map { song("old-$it") }, nextCursor = null)
            )
            val staleAppend = harness.playbackSession.appendProviderSongsToActiveQueue(
                expectedQueueSessionId = oldSessionId,
                incomingSongs = listOf(song("stale-999")),
                source = PlaybackSource.providerArtist("sc", "user-old", "Old Artist")
            )
            harness.settle()

            assertFalse(staleAppend.accepted)
            assertEquals(0, staleAppend.addedCount)
            assertEquals(listOf("Local Song 1", "Local Song 2"), harness.assembleUiState().playbackQueue.map { it.title })
            assertEquals(2, harness.controller.sessionQueue.playbackItems.size)
        }

    @Test
    fun scenario09_switchingSongsWithinCurrentQueueDoesNotTerminateBackgroundCompletion() = runHarnessTest { harness ->
        val artist = ArtistDestinationIdentity.Provider("sc", "user-inqueue", "InQueue Artist", null)

        val nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
        harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
        harness.settle()
        val page1 = (1..47).map { song("iq-$it") }
        harness.gateway.artistSongCalls[0].result.complete(
            ProviderCollectionPage(items = page1, nextCursor = "iq-c2")
        )
        harness.settle()

        harness.completer.playArtistSong("sc", "user-inqueue", "InQueue Artist", page1[0])
        harness.settle()
        val initialSessionId = harness.playbackSession.currentQueueSessionId

        // Next, Previous, and selecting another song inside PlayerQueueBottomSheet
        harness.playbackSession.playNext()
        harness.settle()
        assertEquals("Title iq-2", harness.controller.playbackState.value.currentSong?.title)

        harness.playbackSession.playPrevious()
        harness.settle()
        assertEquals("Title iq-1", harness.controller.playbackState.value.currentSong?.title)

        val tenthSongInQueue = harness.assembleUiState().playbackQueue[9]
        harness.playQueueSongIntent(tenthSongInQueue)
        harness.settle()
        assertEquals("Title iq-10", harness.controller.playbackState.value.currentSong?.title)

        // Queue session ID and active background completion remain intact!
        assertEquals(initialSessionId, harness.playbackSession.currentQueueSessionId)
        assertTrue(harness.completer.hasActiveCompletion)

        harness.gateway.artistSongCalls[1].result.complete(
            ProviderCollectionPage(items = (48..80).map { song("iq-$it") }, nextCursor = null)
        )
        harness.settle()

        assertFalse(harness.completer.hasActiveCompletion)
        assertEquals(80, harness.controller.sessionQueue.playbackItems.size)
        assertEquals("Title iq-10", harness.controller.playbackState.value.currentSong?.title)
    }

    @Test
    fun scenario10_11_shuffleIncrementalCompletionPreservesHistoryAndUpcomingOrderAndSupportsLiveOrderModeToggling() =
        runHarnessTest(
            shuffle = { it.reversed() },
            random = Random(20261208)
        ) { harness ->
            // Start in Shuffle mode before clicking artist song
            harness.controller.setPlaybackOrderMode(PlaybackOrderMode.Shuffle)

            val artist = ArtistDestinationIdentity.Provider("sc", "user-shuffle", "Shuffle Artist", null)
            val nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
            harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            harness.settle()

            val page1 = (1..20).map { song("sh-$it") }
            harness.gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage(items = page1, nextCursor = "sh-c2")
            )
            harness.settle()

            // Click sh-5 -> selected song placed at playback index 0, remaining 19 songs shuffled
            harness.completer.playArtistSong("sc", "user-shuffle", "Shuffle Artist", page1[4])
            harness.settle()
            assertEquals(0, harness.controller.sessionQueue.currentIndex)
            assertEquals("Title sh-5", harness.controller.playbackState.value.currentSong?.title)

            // User advances two songs in Shuffle mode -> indices 0..1 become played history, index 2 is current
            harness.playbackSession.playNext()
            harness.playbackSession.playNext()
            harness.settle()
            assertEquals(2, harness.controller.sessionQueue.currentIndex)

            val historyAndCurrentBefore = harness.controller.sessionQueue.playbackItems
                .subList(0, 3)
                .map { it.stableIdentity }
            val upcomingBefore = harness.controller.sessionQueue.playbackItems
                .drop(3)
                .map { it.stableIdentity }

            // Page 2 arrives while in Shuffle mode
            harness.gateway.artistSongCalls[1].result.complete(
                ProviderCollectionPage(items = (21..35).map { song("sh-$it") }, nextCursor = "sh-c3")
            )
            harness.settle()

            // Current song & played history untouched; existing upcoming relative order preserved; total 35 songs
            assertEquals(2, harness.controller.sessionQueue.currentIndex)
            assertEquals(
                historyAndCurrentBefore,
                harness.controller.sessionQueue.playbackItems.subList(0, 3).map { it.stableIdentity }
            )
            val upcomingSetBefore = upcomingBefore.toSet()
            val retainedUpcomingAfter = harness.controller.sessionQueue.playbackItems
                .drop(3)
                .map { it.stableIdentity }
                .filter { it in upcomingSetBefore }
            assertEquals(upcomingBefore, retainedUpcomingAfter)
            assertEquals(35, harness.controller.sessionQueue.playbackItems.size)

            // Scenario 11: User toggles Shuffle -> Sequence while Page 3 is still in-flight!
            val currentIdentityBeforeToggle = harness.controller.sessionQueue.currentItem?.stableIdentity
            harness.playbackSession.togglePlaybackOrderMode()
            harness.settle()
            assertEquals(PlaybackOrderMode.Sequence, harness.controller.playbackState.value.playbackOrderMode)
            assertEquals(currentIdentityBeforeToggle, harness.controller.sessionQueue.currentItem?.stableIdentity)
            assertEquals(
                (1..35).map { "Title sh-$it" },
                harness.controller.sessionQueue.playbackItems.map { it.presentation.title }
            )

            // Page 3 arrives after switching to Sequence -> uses live Sequence mode (appends at tail in remote order)
            harness.gateway.artistSongCalls[2].result.complete(
                ProviderCollectionPage(items = (36..50).map { song("sh-$it") }, nextCursor = null)
            )
            harness.settle()

            assertFalse(harness.completer.hasActiveCompletion)
            assertEquals(
                (1..50).map { "Title sh-$it" },
                harness.controller.sessionQueue.playbackItems.map { it.presentation.title }
            )
            assertEquals(currentIdentityBeforeToggle, harness.controller.sessionQueue.currentItem?.stableIdentity)
        }

    @Test
    fun scenario12_manualQueueEditsAndClearStopBackgroundCompletionAndPreserveUserEdits() =
        runHarnessTest(localLibrary = listOf(localSong(501L, "Inserted Next Local"))) { harness ->
            val insertedLocal = localSong(501L, "Inserted Next Local")

            // Case A: "Play Next" manual insertion stops background completion and preserves manual order
            val artistA = ArtistDestinationIdentity.Provider("sc", "artist-edit-a", "Edit Artist A", null)
            val navA = SecondaryNavigationState().push(SecondaryDestination.Artist(artistA))
            harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(navA.currentEntry))
            harness.settle()
            val pageA1 = (1..10).map { song("ea-$it") }
            harness.gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage(items = pageA1, nextCursor = "ea-c2")
            )
            harness.settle()
            harness.coordinator.setActiveProviderArtistDemand(null)

            harness.completer.playArtistSong("sc", "artist-edit-a", "Edit Artist A", pageA1[0])
            harness.settle()
            assertTrue(harness.completer.hasActiveCompletion)

            assertTrue(harness.addLocalSongsToNextIntent(listOf(insertedLocal)))
            harness.settle()
            assertFalse(harness.completer.hasActiveCompletion)
            assertEquals("Inserted Next Local", harness.controller.sessionQueue.playbackItems[1].presentation.title)

            // Case B: Deleting a song from SessionPlaybackQueue & clearing queue prevents re-adding or refilling
            val artistB = ArtistDestinationIdentity.Provider("sc", "artist-edit-b", "Edit Artist B", null)
            val navB = SecondaryNavigationState().push(SecondaryDestination.Artist(artistB))
            harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(navB.currentEntry))
            harness.settle()
            val callB1 = harness.gateway.artistSongCalls.last()
            val pageB1 = (1..10).map { song("eb-$it") }
            callB1.result.complete(ProviderCollectionPage(items = pageB1, nextCursor = "eb-c2"))
            harness.settle()
            harness.coordinator.setActiveProviderArtistDemand(null)

            harness.completer.playArtistSong("sc", "artist-edit-b", "Edit Artist B", pageB1[0])
            harness.settle()
            val sessionB = harness.playbackSession.currentQueueSessionId
            val callB2 = harness.gateway.artistSongCalls.last()

            // Remove index 1 ("eb-2") directly in service queue -> marks queue manually edited
            harness.controller.removeMediaItemsRange(1, 2)
            callB2.result.complete(
                ProviderCollectionPage(
                    items = listOf(song("eb-2"), song("eb-11"), song("eb-12")),
                    nextCursor = "eb-c3"
                )
            )
            harness.settle()

            // Deleted "eb-2" is NOT added back, late page is rejected, and background completion stops!
            assertFalse(harness.completer.hasActiveCompletion)
            assertFalse(harness.controller.sessionQueue.playbackItems.any { it.presentation.title == "Title eb-2" })
            assertEquals(9, harness.controller.sessionQueue.playbackItems.size)

            // Clearing queue keeps queue empty even if an old append is attempted
            harness.playbackSession.clearQueue()
            harness.settle()
            val appendAfterClear = harness.playbackSession.appendProviderSongsToActiveQueue(
                expectedQueueSessionId = sessionB,
                incomingSongs = listOf(song("eb-99")),
                source = PlaybackSource.providerArtist("sc", "artist-edit-b", "Edit Artist B")
            )
            assertFalse(appendAfterClear.accepted)
            assertTrue(harness.controller.sessionQueue.playbackItems.isEmpty())
        }

    @Test
    fun scenario13_14_networkFailurePreservesCurrentPlaybackAndCacheAndReplayingResumesFromCachedCursor() =
        runHarnessTest { harness ->
            val artist = ArtistDestinationIdentity.Provider("sc", "user-fail", "Fail Artist", null)
            val artistKey = ProviderEntityIdentity("sc", "user-fail")

            val nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
            harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
            harness.settle()

            // Page 1: 47 songs
            val page1 = (1..47).map { song("f-$it") }
            harness.gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage(items = page1, nextCursor = "f-c2")
            )
            harness.settle()

            harness.completer.playArtistSong("sc", "user-fail", "Fail Artist", page1[2])
            harness.settle()
            harness.playbackSession.seekTo(42_000L)

            // Page 2 succeeds (48..95 -> 95 songs total), Page 3 fails with network exception
            harness.gateway.artistSongCalls[1].result.complete(
                ProviderCollectionPage(items = (48..95).map { song("f-$it") }, nextCursor = "f-c3")
            )
            harness.settle()
            assertEquals(95, harness.controller.sessionQueue.playbackItems.size)

            harness.gateway.artistSongCalls[2].result.completeExceptionally(
                IllegalStateException("HTTP 503 Service Unavailable")
            )
            harness.settle()

            // Scenario 13: Task stops silently; current playback & 95 queued songs & cached cursor "f-c3" remain intact
            assertFalse(harness.completer.hasActiveCompletion)
            assertTrue(harness.controller.playbackState.value.isPlaying)
            assertEquals("Title f-3", harness.controller.playbackState.value.currentSong?.title)
            assertEquals(42_000L, harness.controller.playbackState.value.positionMs)
            assertEquals(95, harness.controller.sessionQueue.playbackItems.size)
            assertTrue(harness.reportedFailures.isEmpty())

            val cachedAfterFailure = harness.coordinator.state.value.providerArtistSongPages.getValue(artistKey)
            assertEquals(95, cachedAfterFailure.items.size)
            assertEquals("f-c3", cachedAfterFailure.nextCursor)
            assertEquals(ProviderPaginationAppendState.Failed, cachedAfterFailure.appendState)

            // Scenario 14: User clicks song #60 ("f-60") on that artist -> immediately starts with all 95 cached songs
            // and resumes background completion directly from "f-c3" (no duplicate Page 1 / Page 2 fetches!)
            val song60 = cachedAfterFailure.items[59]
            harness.completer.playArtistSong("sc", "user-fail", "Fail Artist", song60)
            harness.settle()

            assertEquals(95, harness.controller.sessionQueue.playbackItems.size)
            assertEquals("Title f-60", harness.controller.playbackState.value.currentSong?.title)
            assertEquals(4, harness.gateway.artistSongCalls.size)
            assertEquals("f-c3", harness.gateway.artistSongCalls[3].request.cursor)

            harness.gateway.artistSongCalls[3].result.complete(
                ProviderCollectionPage(items = (96..120).map { song("f-$it") }, nextCursor = null)
            )
            harness.settle()

            assertFalse(harness.completer.hasActiveCompletion)
            assertEquals(120, harness.controller.sessionQueue.playbackItems.size)
        }

    @Test
    fun scenario15_runtimeGenerationAndAccountContextChangesStopCompletionAndKeepExistingQueuedSongs() =
        runHarnessTest { harness ->
            val artist1 = ArtistDestinationIdentity.Provider("sc", "user-runtime-1", "Runtime Artist 1", null)
            val nav1 = SecondaryNavigationState().push(SecondaryDestination.Artist(artist1))
            harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav1.currentEntry))
            harness.settle()

            val page1 = (1..30).map { song("rt-$it") }
            harness.gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage(items = page1, nextCursor = "rt-c2")
            )
            harness.settle()

            harness.completer.playArtistSong("sc", "user-runtime-1", "Runtime Artist 1", page1[0])
            harness.settle()
            assertTrue(harness.completer.hasActiveCompletion)
            val staleCall1 = harness.gateway.artistSongCalls[1]

            // Part A: Account context changes -> stops completion immediately while keeping the 30 already-queued songs
            harness.gateway.runtimeState.value = ExtensionRuntimeState(
                generation = 1L,
                accountContextGeneration = 2L
            )
            harness.completer.stopForRuntimeOrAccountChange()
            staleCall1.result.complete(
                ProviderCollectionPage(items = (31..60).map { song("rt-$it") }, nextCursor = null)
            )
            harness.settle()

            assertFalse(harness.completer.hasActiveCompletion)
            assertEquals(30, harness.controller.sessionQueue.playbackItems.size)

            // Part B: Load a fresh artist under accountContextGeneration=2, then simulate extension reload (generation 1 -> 2)
            val artist2 = ArtistDestinationIdentity.Provider("sc", "user-runtime-2", "Runtime Artist 2", null)
            val nav2 = SecondaryNavigationState().push(SecondaryDestination.Artist(artist2))
            harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav2.currentEntry))
            harness.settle()
            val gen1Acc2Page1 = harness.gateway.artistSongCalls.last()
            gen1Acc2Page1.result.complete(
                ProviderCollectionPage(items = (1..25).map { song("acc2-$it") }, nextCursor = "acc2-c2")
            )
            harness.settle()

            harness.completer.playArtistSong("sc", "user-runtime-2", "Runtime Artist 2", song("acc2-1"))
            harness.settle()
            assertTrue(harness.completer.hasActiveCompletion)
            val staleCall2 = harness.gateway.artistSongCalls.last()

            harness.gateway.runtimeState.value = ExtensionRuntimeState(
                generation = 2L,
                accountContextGeneration = 2L
            )
            harness.completer.stopForRuntimeOrAccountChange()
            harness.coordinator.invalidateRuntime()
            staleCall2.result.complete(
                ProviderCollectionPage(items = (26..50).map { song("acc2-$it") }, nextCursor = null)
            )
            harness.settle()

            assertFalse(harness.completer.hasActiveCompletion)
            assertEquals(25, harness.controller.sessionQueue.playbackItems.size)
        }

    @Test
    fun scenario16_consecutiveEmptyPagesAndCycleCursorSilentlyStopWithoutMarkingIncompleteCollectionAsEnd() =
        runHarnessTest { harness ->
            // Part A: 3 consecutive empty pages stop background completion silently
            val artistEmpty = ArtistDestinationIdentity.Provider("sc", "user-empty", "Empty Run Artist", null)
            val emptyKey = ProviderEntityIdentity("sc", "user-empty")
            val navEmpty = SecondaryNavigationState().push(SecondaryDestination.Artist(artistEmpty))
            harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(navEmpty.currentEntry))
            harness.settle()

            val emptyPage1 = (1..15).map { song("em-$it") }
            harness.gateway.artistSongCalls[0].result.complete(
                ProviderCollectionPage(items = emptyPage1, nextCursor = "em-c2")
            )
            harness.settle()

            harness.completer.playArtistSong("sc", "user-empty", "Empty Run Artist", emptyPage1[0])
            harness.settle()

            for (step in 2..4) {
                assertTrue(harness.completer.hasActiveCompletion)
                harness.gateway.artistSongCalls.last().result.complete(
                    ProviderCollectionPage(items = emptyList(), nextCursor = "em-c${step + 1}")
                )
                harness.settle()
            }

            assertFalse(harness.completer.hasActiveCompletion)
            assertEquals(15, harness.controller.sessionQueue.playbackItems.size)
            val emptyState = harness.coordinator.state.value.providerArtistSongPages.getValue(emptyKey)
            assertFalse(emptyState.isEndReached)
            assertEquals(ProviderPaginationAppendState.PausedAfterEmptyPages, emptyState.appendState)

            // Part B: Cycle cursor appends valid new songs from that page, stops silently, and sets TerminatedByInvalidCursor
            val artistCycle = ArtistDestinationIdentity.Provider("sc", "user-cycle", "Cycle Artist", null)
            val cycleKey = ProviderEntityIdentity("sc", "user-cycle")
            val navCycle = SecondaryNavigationState().push(SecondaryDestination.Artist(artistCycle))
            harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(navCycle.currentEntry))
            harness.settle()

            val cyclePage1 = (1..15).map { song("cy-$it") }
            harness.gateway.artistSongCalls.last().result.complete(
                ProviderCollectionPage(items = cyclePage1, nextCursor = "cy-c2")
            )
            harness.settle()

            harness.completer.playArtistSong("sc", "user-cycle", "Cycle Artist", cyclePage1[0])
            harness.settle()

            // Request for "cy-c2" returns 5 valid new songs + repeated cursor "cy-c2"
            harness.gateway.artistSongCalls.last().result.complete(
                ProviderCollectionPage(items = (16..20).map { song("cy-$it") }, nextCursor = "cy-c2")
            )
            harness.settle()

            assertFalse(harness.completer.hasActiveCompletion)
            assertEquals(20, harness.controller.sessionQueue.playbackItems.size)
            val cycleState = harness.coordinator.state.value.providerArtistSongPages.getValue(cycleKey)
            assertTrue(cycleState.hasProtocolError)
            assertFalse(cycleState.isEndReached)
        }

    @Test
    fun scenario17_completeCachedCollectionPlaysImmediatelyWithZeroBackgroundRequests() = runHarnessTest { harness ->
        val artist = ArtistDestinationIdentity.Provider("sc", "user-complete", "Complete Artist", null)

        val nav = SecondaryNavigationState().push(SecondaryDestination.Artist(artist))
        harness.coordinator.setActiveProviderArtistDemand(activeProviderArtistDemand(nav.currentEntry))
        harness.settle()

        val completeSongs = (1..23).map { song("done-$it") }
        harness.gateway.artistSongCalls[0].result.complete(
            ProviderCollectionPage(items = completeSongs, nextCursor = null)
        )
        harness.settle()
        assertEquals(1, harness.gateway.artistSongCalls.size)

        dispatchProviderArtistSongClick(
            providerIdentity = artist,
            songs = completeSongs,
            index = 12,
            onProviderArtistSongClick = harness.completer::playArtistSong
        )
        harness.settle()

        assertEquals(1, harness.gateway.artistSongCalls.size)
        assertFalse(harness.completer.hasActiveCompletion)
        assertEquals(23, harness.controller.sessionQueue.playbackItems.size)
        assertEquals("Title done-13", harness.controller.playbackState.value.currentSong?.title)
    }

    @Test
    fun scenario18_localMusicOrdinaryPlaylistsAndAlbumQueuesPlayWithoutRegression() =
        runHarnessTest(
            localLibrary = listOf(
                localSong(1L, "Local Track 1"),
                localSong(2L, "Local Track 2"),
                localSong(3L, "Local Track 3")
            )
        ) { harness ->
            val local2 = localSong(2L, "Local Track 2")
            val local3 = localSong(3L, "Local Track 3")

            // 1. Local library click
            harness.playLocalSongIntent(local2)
            harness.settle()
            assertEquals("Local Track 2", harness.controller.playbackState.value.currentSong?.title)
            assertEquals(listOf("Local Track 1", "Local Track 2", "Local Track 3"), harness.assembleUiState().playbackQueue.map { it.title })

            // 2. Local album song queue
            harness.completer.stopForNewPlaybackIntent()
            harness.playbackSession.playSongQueue(listOf(local2, local3), 1, PlaybackSource.album(10L, "Album X"))
            harness.settle()
            assertEquals("Local Track 3", harness.controller.playbackState.value.currentSong?.title)
            assertEquals(2, harness.assembleUiState().playbackQueue.size)

            // 3. Persistent user playlist (mixed local + online persistent tracks)
            val persistentTracks = listOf(
                PersistentTrack.Local(songId = "1", cachedTitle = "Local Track 1", cachedArtist = "Local Artist"),
                PersistentTrack.Online(
                    sourceHost = "soundcloud.com",
                    persistentId = "soundcloud:tracks:777",
                    cachedTitle = "Saved Online Track",
                    cachedArtist = "Online Artist"
                )
            )
            harness.completer.stopForNewPlaybackIntent()
            harness.playbackSession.playPersistentTrackQueue(
                tracks = persistentTracks,
                startIndex = 1,
                source = PlaybackSource.userPlaylist("pl-1", "My Playlist")
            )
            harness.settle()
            assertEquals("Saved Online Track", harness.controller.playbackState.value.currentSong?.title)
            assertEquals(2, harness.assembleUiState().playbackQueueItems.size)

            // 4. Online provider album / playlist direct queue
            val albumSongs = (1..8).map { song("album-song-$it") }
            harness.completer.stopForNewPlaybackIntent()
            harness.playbackSession.playProviderSongQueue(
                queue = albumSongs,
                startIndex = 3,
                source = PlaybackSource.providerAlbum("sc", "album-9", "Online Album")
            )
            harness.settle()
            assertEquals("Title album-song-4", harness.controller.playbackState.value.currentSong?.title)
            assertEquals(8, harness.assembleUiState().playbackQueueItems.size)
        }

    private fun song(id: String, durationMs: Long = 180_000L) = ProviderSong(
        trackRef = ExtensionTrackRef("sc", id),
        title = "Title $id",
        artist = "Artist",
        durationMs = durationMs
    )

    private fun localSong(id: Long, title: String) = Song(
        id = id,
        sourceType = SourceType.Local,
        title = title,
        artist = "Local Artist",
        durationMs = 200_000L,
        uri = testUri("local-song-$id")
    )

    private fun runHarnessTest(
        localLibrary: List<Song> = emptyList(),
        onlinePreloadCount: Int = 2,
        shuffle: (List<PlaybackQueueItem>) -> List<PlaybackQueueItem> = { it.shuffled() },
        random: Random = Random.Default,
        block: suspend (CompletionHarness) -> Unit
    ) = runBlocking {
        withTimeout(10_000L) {
            val harnessJob = SupervisorJob(coroutineContext[Job])
            val harnessScope = CoroutineScope(coroutineContext + harnessJob)
            val harness = CompletionHarness(
                scope = harnessScope,
                localLibrary = localLibrary,
                onlinePreloadCount = onlinePreloadCount,
                shuffle = shuffle,
                random = random
            )
            try {
                harness.settle()
                block(harness)
            } finally {
                harness.completer.close()
                harness.playbackSession.close()
                harnessScope.cancel()
            }
        }
    }

    private class CompletionHarness(
        scope: CoroutineScope,
        localLibrary: List<Song> = emptyList(),
        onlinePreloadCount: Int = 2,
        shuffle: (List<PlaybackQueueItem>) -> List<PlaybackQueueItem> = { it.shuffled() },
        random: Random = Random.Default
    ) {
        val reportedFailures = mutableListOf<String>()
        val gateway = FakeArtistSongsGateway()
        val coordinator = ProviderLibraryCatalogCoordinator(
            scope = scope,
            gateway = gateway,
            onFailure = { title, _, _ -> reportedFailures += title }
        )
        val controller = FakePlaybackSessionController(
            onlinePreloadCount = onlinePreloadCount,
            shuffle = shuffle,
            random = random
        )
        var persistedOrderMode: PlaybackOrderMode = PlaybackOrderMode.Sequence
        val playbackSession = MusicPlaybackSession(
            scope = scope,
            playbackController = controller,
            persistPlaybackOrderMode = { persistedOrderMode = it },
            localSongs = { localLibrary },
            onQueueChanged = {},
            presentProviderSong = ::testPresentProviderSong,
            presentPersistentTrack = ::testPresentPersistentTrack
        ).also { it.start() }

        val completer = ArtistPlaybackQueueCompleter(
            coordinator = coordinator,
            startInitialPlayback = { queue, startIndex, source ->
                playbackSession.playProviderSongQueue(queue, startIndex, source)
            },
            appendToActiveQueue = playbackSession::appendProviderSongsToActiveQueue,
            isQueueSessionActive = playbackSession::isQueueSessionActive
        )

        fun playLocalSongIntent(song: Song) {
            completer.stopForNewPlaybackIntent()
            playbackSession.playSong(song, PlaybackSource.LocalLibrary)
        }

        fun playQueueSongIntent(song: Song) {
            playbackSession.playQueueSong(song)
        }

        fun addLocalSongsToNextIntent(songs: List<Song>): Boolean {
            if (songs.isNotEmpty()) {
                if (controller.playbackState.value.currentSong == null) {
                    completer.stopForNewPlaybackIntent()
                } else {
                    completer.stopForManualQueueEdit()
                }
            }
            return playbackSession.addSongsToNext(songs)
        }

        fun assembleUiState(): MusicUiState = assembleMusicUiState(
            local = LocalLibraryState(),
            provider = coordinator.state.value,
            queue = playbackSession.queueState.value,
            feedback = MusicFeedbackState(),
            likedTracks = emptyList(),
            listeningStats = ListeningStatsSnapshot()
        )

        suspend fun settle() {
            repeat(3) { yield() }
        }
    }

    private class FakePlaybackSessionController(
        private val onlinePreloadCount: Int,
        shuffle: (List<PlaybackQueueItem>) -> List<PlaybackQueueItem>,
        random: Random
    ) : PlaybackSessionController {
        val sessionQueue = SessionPlaybackQueue(shuffle = shuffle, random = random)
        private val _playbackState = MutableStateFlow(PlaybackState())
        private val _isConnected = MutableStateFlow(true)
        override val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()
        override val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private var activeSessionId = 0L
        var playLogicalQueueCallCount = 0
            private set
        var incrementalAppendCallCount = 0
            private set
        var activeTargetActivationCount = 0
            private set
        val resolvedAudioQueueIds = LinkedHashSet<String>()

        override fun clearPendingPlaybackRequest() = Unit

        override fun clearPlayback() {
            activeSessionId = 0L
            sessionQueue.clear()
            _playbackState.value = PlaybackState(playbackOrderMode = sessionQueue.orderMode)
        }

        override fun playLogicalQueue(
            items: List<PlaybackQueueItem>,
            startIndex: Int,
            playWhenReady: Boolean,
            queueSessionId: Long
        ) {
            playLogicalQueueCallCount += 1
            activeSessionId = queueSessionId
            sessionQueue.replace(
                items = items,
                selectedIndex = startIndex,
                mode = sessionQueue.orderMode,
                queueSessionId = queueSessionId
            )
            activateCurrentTarget(playWhenReady = playWhenReady, resetPosition = true)
        }

        override fun appendLogicalQueueItems(
            expectedQueueSessionId: Long,
            items: List<PlaybackQueueItem>,
            onResult: (Boolean) -> Unit
        ) {
            if (!isQueueSessionActive(expectedQueueSessionId)) {
                onResult(false)
                return
            }
            val added = sessionQueue.appendForSession(expectedQueueSessionId, items)
            if (added <= 0) {
                activeSessionId = 0L
                onResult(false)
                return
            }
            incrementalAppendCallCount += 1
            syncStateFromQueueWithoutInterruptingCurrentPlayback()
            scheduleSimulatedPreload()
            onResult(true)
        }

        override fun isQueueSessionActive(expectedQueueSessionId: Long): Boolean =
            expectedQueueSessionId > 0L && expectedQueueSessionId == activeSessionId

        override fun playAt(index: Int, playWhenReady: Boolean): Boolean {
            if (sessionQueue.select(index) == null) return false
            activateCurrentTarget(playWhenReady = playWhenReady, resetPosition = true)
            return true
        }

        override fun addSongsNext(songs: List<Song>, source: PlaybackSource): Boolean {
            if (songs.isEmpty() || sessionQueue.currentItem == null) return false
            activeSessionId = 0L
            val base = sessionQueue.sourceItems.size
            sessionQueue.addNext(
                songs.mapIndexed { offset, song ->
                    PlaybackQueueItem.local(song, source, base + offset)
                }
            )
            syncStateFromQueueWithoutInterruptingCurrentPlayback()
            scheduleSimulatedPreload()
            return true
        }

        override fun addProviderItemsNext(items: List<PlaybackQueueItem>, onResult: (Boolean) -> Unit) {
            if (!canAddProviderItemsNext(sessionQueue.sourceItems, items)) {
                onResult(false)
                return
            }
            activeSessionId = 0L
            sessionQueue.addNext(items)
            syncStateFromQueueWithoutInterruptingCurrentPlayback()
            scheduleSimulatedPreload()
            onResult(true)
        }

        override fun appendSongsToQueue(songs: List<Song>, source: PlaybackSource): Boolean {
            if (songs.isEmpty()) return false
            activeSessionId = 0L
            val base = sessionQueue.sourceItems.size
            sessionQueue.append(
                songs.mapIndexed { offset, song ->
                    PlaybackQueueItem.local(song, source, base + offset)
                }
            )
            syncStateFromQueueWithoutInterruptingCurrentPlayback()
            scheduleSimulatedPreload()
            return true
        }

        fun removeMediaItemsRange(fromIndex: Int, toIndex: Int) {
            val oldId = sessionQueue.currentItem?.queueId
            sessionQueue.removePlaybackRange(fromIndex, toIndex)
            if (sessionQueue.currentItem == null) {
                activeSessionId = 0L
                _playbackState.value = PlaybackState(playbackOrderMode = sessionQueue.orderMode)
            } else if (sessionQueue.currentItem?.queueId != oldId) {
                activateCurrentTarget(playWhenReady = _playbackState.value.playWhenReady, resetPosition = true)
            } else {
                syncStateFromQueueWithoutInterruptingCurrentPlayback()
                scheduleSimulatedPreload()
            }
        }

        override fun updateCurrentSong(
            song: Song,
            extensionArtwork: ExtensionImage?,
            extensionLargeArtwork: ExtensionImage?,
            persistentTrack: PersistentTrack?
        ) {
            _playbackState.update { it.copy(currentSong = song, currentTrack = persistentTrack) }
        }

        override fun getPlaybackSnapshot(): PlaybackSnapshot? = null

        override fun updateFromSnapshot(
            currentSong: Song,
            isPlaying: Boolean,
            playWhenReady: Boolean,
            isBuffering: Boolean,
            positionMs: Long,
            bufferedPositionMs: Long,
            durationMs: Long,
            playbackOrderMode: PlaybackOrderMode
        ) = Unit

        override fun getPlaybackOrderMode(): PlaybackOrderMode = sessionQueue.orderMode

        override fun togglePlayPause() {
            val next = !_playbackState.value.playWhenReady
            _playbackState.update { it.copy(playWhenReady = next, isPlaying = next) }
        }

        override fun setPlaybackOrderMode(mode: PlaybackOrderMode) {
            sessionQueue.setOrderMode(mode)
            _playbackState.update { it.copy(playbackOrderMode = mode) }
            if (sessionQueue.playbackItems.isNotEmpty()) {
                syncStateFromQueueWithoutInterruptingCurrentPlayback()
                scheduleSimulatedPreload()
            }
        }

        override fun seekTo(positionMs: Long) {
            _playbackState.update { it.copy(positionMs = positionMs) }
        }

        override fun updateProgress(positionMs: Long, bufferedPositionMs: Long, durationMs: Long) {
            _playbackState.update {
                it.copy(
                    positionMs = positionMs,
                    bufferedPositionMs = bufferedPositionMs,
                    durationMs = durationMs
                )
            }
        }

        override fun playNext(playWhenReady: Boolean): Boolean {
            val next = sessionQueue.nextIndex ?: return false
            sessionQueue.select(next)
            activateCurrentTarget(
                playWhenReady = if (playWhenReady) true else _playbackState.value.playWhenReady,
                resetPosition = true
            )
            return true
        }

        override fun playPrevious(playWhenReady: Boolean): Boolean {
            val prev = sessionQueue.previousIndex ?: return false
            sessionQueue.select(prev)
            activateCurrentTarget(
                playWhenReady = if (playWhenReady) true else _playbackState.value.playWhenReady,
                resetPosition = true
            )
            return true
        }

        private fun activateCurrentTarget(playWhenReady: Boolean, resetPosition: Boolean) {
            val current = sessionQueue.currentItem ?: return
            activeTargetActivationCount += 1
            if (current.isOnline) {
                resolvedAudioQueueIds += current.queueId
            }
            _playbackState.update { state ->
                state.copy(
                    currentSong = current.presentation,
                    currentTrack = current.persistentTrack,
                    extensionArtwork = current.extensionArtwork,
                    extensionLargeArtwork = current.extensionLargeArtwork,
                    isPlaying = playWhenReady,
                    playWhenReady = playWhenReady,
                    isBuffering = false,
                    positionMs = if (resetPosition) 0L else state.positionMs,
                    durationMs = current.presentation.durationMs,
                    playbackOrderMode = sessionQueue.orderMode,
                    sourceQueue = sessionQueue.sourceItems,
                    playbackQueue = sessionQueue.playbackItems,
                    currentQueueIndex = sessionQueue.currentIndex,
                    currentQueueId = current.queueId
                )
            }
            scheduleSimulatedPreload()
        }

        private fun syncStateFromQueueWithoutInterruptingCurrentPlayback() {
            val current = sessionQueue.currentItem
            _playbackState.update { state ->
                state.copy(
                    currentSong = current?.presentation ?: state.currentSong,
                    currentTrack = current?.persistentTrack ?: state.currentTrack,
                    playbackOrderMode = sessionQueue.orderMode,
                    sourceQueue = sessionQueue.sourceItems,
                    playbackQueue = sessionQueue.playbackItems,
                    currentQueueIndex = sessionQueue.currentIndex,
                    currentQueueId = current?.queueId ?: state.currentQueueId
                )
            }
        }

        private fun scheduleSimulatedPreload() {
            val preloadTargets = selectOnlinePreloadTargets(
                playbackItems = sessionQueue.playbackItems,
                currentIndex = sessionQueue.currentIndex,
                preloadCount = onlinePreloadCount
            )
            for (target in preloadTargets) {
                resolvedAudioQueueIds += target.queueId
            }
        }
    }

    private class FakeArtistSongsGateway : ProviderLibraryCatalogGateway {
        override val runtimeState = MutableStateFlow(ExtensionRuntimeState(generation = 1))
        private val capabilities = CanonicalAtomicCapabilitySet.of(
            AtomicCapabilityId.ArtistSongsList
        )
        val artistSongCalls = mutableListOf<ArtistSongCall>()

        override fun providerCapabilities(extensionId: String): CanonicalAtomicCapabilitySet =
            capabilities

        override fun isMusicProviderRuntimeAvailable(extensionId: String): Boolean =
            !runtimeState.value.isReloading && runtimeState.value.generation > 0L

        override suspend fun getProviderSongs(extensionId: String, refresh: Boolean): List<ProviderSong>? =
            emptyList()

        override suspend fun getProviderAlbums(extensionId: String, refresh: Boolean): List<ProviderAlbum>? =
            emptyList()

        override suspend fun getProviderArtistSongs(
            extensionId: String,
            request: ProviderCollectionPageRequest
        ): ProviderCollectionPage<ProviderSong>? {
            val call = ArtistSongCall(extensionId, request)
            artistSongCalls += call
            return call.result.await()
        }

        override suspend fun getProviderUserPlaylists(extensionId: String): List<ProviderPlaylist>? =
            emptyList()

        override suspend fun getProviderLikedSongs(collection: ProviderLikedSongs): List<ProviderSong>? =
            emptyList()

        override suspend fun getProviderPlaylistSongs(
            extensionId: String,
            playlistId: String
        ): List<ProviderSong>? = emptyList()

        class ArtistSongCall(
            val extensionId: String,
            val request: ProviderCollectionPageRequest,
            val result: CompletableDeferred<ProviderCollectionPage<ProviderSong>?> = CompletableDeferred()
        )
    }
}

private fun testPresentProviderSong(song: ProviderSong): Song = Song(
    id = -(("${song.providerId}:${song.id}").hashCode().toLong().let { kotlin.math.abs(it) + 1L }),
    sourceType = SourceType.Online,
    title = song.title,
    artist = song.artist,
    durationMs = song.durationMs ?: 0L,
    uri = testUri("flowtone-extension://track/${song.providerId}/${song.id}"),
    albumTitle = song.album?.title,
    displayName = song.title
)

private fun testPresentPersistentTrack(track: PersistentTrack): Song? = when (track) {
    is PersistentTrack.Local -> null
    is PersistentTrack.Online -> Song(
        id = -(track.identityKey.hashCode().toLong().let { kotlin.math.abs(it) + 1L }),
        sourceType = SourceType.Online,
        title = track.cachedTitle ?: track.persistentId,
        artist = track.cachedArtist ?: track.sourceHost,
        durationMs = track.cachedDurationMs ?: 0L,
        uri = testUri("flowtone-persistent://${track.sourceHost}/${track.persistentId}")
    )
}
